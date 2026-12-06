"""Lifecycle admission, activity, paid holds and durable aggregate operations on PostgreSQL."""

import hashlib
import json
from datetime import timedelta
from io import StringIO
from unittest.mock import Mock
from uuid import UUID, uuid4

import pytest
from django.core.exceptions import ImproperlyConfigured
from django.core.management import call_command
from django.db import connection, transaction
from test_intake_writer_role import INSUFFICIENT_PRIVILEGE, acting_as, refused
from test_privacy_api import (
    api as api,
    frozen_clock as frozen_clock,
    http_signer as http_signer,
    world as world,
)
from test_workspace_writer_role import _role

from apps.identity.models import Identity
from apps.orgs.activity import touch_workspace_activity
from apps.orgs.erasure_services import database_now, purge_core
from apps.orgs.lifecycle_models import (
    OpsWebhookDelivery,
    WorkspaceActivity,
    WorkspaceDeletionRequest,
)
from apps.orgs.management.commands.reap_inactive_freemium_workspaces import reap_one
from apps.orgs.management.commands.run_ops_webhooks import discord_payload
from apps.orgs.models import Organisation, SlugReservation
from apps.orgs.ops_events import enqueue_created
from apps.orgs.privacy_models import PrivacyErasure
from apps.orgs.workspace_deletion import principal_digest
from apps.tenancy.models import Tenant
from apps.tenancy.services import create_active_self_serve_tenant
from config.environment import ops_discord_webhook_url

pytestmark = pytest.mark.django_db(transaction=True)


def advance_workspace_deletion(request_id):
    from apps.orgs.workspace_deletion import advance_workspace_deletion as advance

    row = WorkspaceDeletionRequest.objects.get(pk=request_id)
    if not row.authorization_sha256:
        from apps.orgs.workspace_deletion import admission_authorization

        WorkspaceDeletionRequest.objects.filter(pk=row.id).update(
            authorization_sha256=admission_authorization(
                request_id=row.id,
                organisation_id=row.organisation_reference,
                user_id=row.requester_user_id,
                principal=row.requester_principal_sha256,
                audience=row.requester_audience,
                digest=row.request_sha256,
                key=row.idempotency_key,
            )
        )
    return advance(request_id, now=row.created_at + timedelta(days=1))


def shared(world):
    with transaction.atomic():
        org = world[0]
        Organisation.objects.filter(pk=org.id).update(shared_realm=True, plan_tier="freemium_pme")
        org.refresh_from_db()
        create_active_self_serve_tenant(
            organisation_id=org.id,
            slug=org.slug,
            name=org.name,
            locale="en",
            realm=org.realm,
            now=database_now(),
        )
        return org


def cutoff(api, *, execute=True):
    result = api("workspace", "deletions", body={"confirmation": "delete"})
    assert result.status_code == 202, result.content
    assert "Idempotency-Replayed" not in result.headers
    assert result.json()["status"] == "queued"
    request_id = UUID(result.json()["id"])
    if execute:
        assert advance_workspace_deletion(request_id)
    return request_id


def test_owner_cutoff_replay_poll_and_shared_slug_release(api, world):
    org = shared(world)
    original_slug = org.slug
    request_id = cutoff(api)
    replay = api("workspace", "deletions", body={"confirmation": "delete"})
    assert replay.status_code == 202
    assert replay["Idempotency-Replayed"] == "true"
    assert replay.json()["id"] == str(request_id)
    polled = api("workspace", "deletions", request_id=request_id)
    assert polled.status_code == 200 and polled["ETag"]
    assert WorkspaceDeletionRequest.objects.count() == 1
    purge_core(request_id)
    org.refresh_from_db()
    tombstone = "ret-" + hashlib.sha256(str(org.id).encode()).hexdigest()[:16]
    assert org.slug == tombstone and len(tombstone) == 20
    assert SlugReservation.objects.get(organisation=org).slug == tombstone
    tenant = Tenant.objects.get(organisation_id=org.id)
    assert (tenant.slug, tenant.status) == (tombstone, "deleted")
    assert not Organisation.objects.filter(slug=original_slug).exists()
    assert not SlugReservation.objects.filter(slug=original_slug).exists()
    assert not Tenant.objects.filter(slug=original_slug).exists()
    assert api("workspace", "deletions", request_id=request_id).status_code == 200
    from apps.workspaces.self_serve import (
        SelfServeCaller,
        SelfServeRequest,
        create_self_serve_workspace,
    )

    created = create_self_serve_workspace(
        caller=SelfServeCaller(
            org.issuer, org.realm, str(uuid4()), "replacement-owner@example.test"
        ),
        payload=SelfServeRequest("Replacement workspace", original_slug, "en"),
        request_id=str(uuid4()),
    )
    assert created["organisation_slug"] == original_slug
    replacement = Organisation.objects.get(pk=created["organisation_id"])
    assert replacement.plan_tier == "freemium_pme" and replacement.id != org.id
    from apps.orgs.models import Membership
    from apps.outbox.models import OutboxDelivery

    assert not Membership.objects.filter(
        organisation=replacement, user_id=world[2][0].user_id
    ).exists()
    assert not OutboxDelivery.objects.filter(organisation=replacement, changes_realm=True).exists()


def test_dedicated_name_is_never_released(api, world):
    org = world[0]
    original = org.slug
    request_id = cutoff(api)
    purge_core(request_id)
    org.refresh_from_db()
    assert org.slug == original
    assert SlugReservation.objects.get(organisation=org).slug == original


def test_actual_api_role_can_admit_but_cannot_write_erasure_journals(api):
    roles = _role()
    role = next(roles)
    try:
        with acting_as(role):
            cutoff(api, execute=False)
            assert not PrivacyErasure.objects.exists()
            for table in ("orgs_privacyerasure", "orgs_privacyexport", "orgs_accounterasure"):
                assert refused(f"DELETE FROM {table}") == INSUFFICIENT_PRIVILEGE  # noqa: S608 - fixed table names
            assert (
                refused("UPDATE orgs_workspaceactivity SET inactivity_warning_sent_at=now()")
                == INSUFFICIENT_PRIVILEGE
            )
            with connection.cursor() as cursor:
                cursor.execute(
                    "SELECT EXISTS(SELECT 1 FROM pg_proc p WHERE p.proname IN ('privacy_workspace_cutoff','workspace_deletion_admit','workspace_activity_guard','workspace_release_erased_slug','workspace_commercial_hold','privacy_mark_lifecycle_attempt') AND p.prosecdef AND has_function_privilege(current_user,p.oid,'EXECUTE'))"
                )
                assert cursor.fetchone()[0] is False
    finally:
        next(roles, None)


def test_other_principal_cannot_replay_or_poll_after_cutoff(api):
    request_id = cutoff(api)
    assert api("workspace", "deletions", request_id=request_id, actor=1).status_code == 403
    assert (
        api("workspace", "deletions", body={"confirmation": "delete"}, actor=1).status_code == 403
    )


def test_activity_is_throttled_and_cannot_modify_warning_cycle(world):
    org = shared(world)
    touch_workspace_activity(org.id)
    first = WorkspaceActivity.objects.get(pk=org.id)
    touch_workspace_activity(org.id)
    assert WorkspaceActivity.objects.get(pk=org.id).last_activity_at == first.last_activity_at
    WorkspaceActivity.objects.filter(pk=org.id).update(
        last_activity_at=database_now() - timedelta(hours=2)
    )
    touch_workspace_activity(org.id)
    assert WorkspaceActivity.objects.get(pk=org.id).last_activity_at > first.last_activity_at


def old_activity(org, *, days=24, warned=False):
    now = database_now()
    delivery_id = None
    if warned:
        from apps.outbox.models import OutboxDelivery

        delivery_id = uuid4()
        with connection.cursor() as cursor:
            cursor.execute("ALTER TABLE outbox_outboxdelivery DISABLE TRIGGER USER")
            try:
                OutboxDelivery.objects.create(
                    id=delivery_id,
                    organisation=org,
                    category="message",
                    changes_realm=False,
                    status="succeeded",
                    created_at=now - timedelta(days=9),
                    updated_at=now - timedelta(days=8),
                    started_at=now - timedelta(days=8),
                    finished_at=now - timedelta(days=8),
                )
            finally:
                cursor.execute("ALTER TABLE outbox_outboxdelivery ENABLE TRIGGER USER")
    return WorkspaceActivity.objects.create(
        organisation=org,
        warning_delivery_id=delivery_id,
        last_activity_at=now - timedelta(days=days),
        inactivity_warning_sent_at=now - timedelta(days=8) if warned else None,
        warning_cycle_activity_at=now - timedelta(days=days) if warned else None,
    )


def test_warning_enqueued_once_and_new_activity_resets_cycle(world, settings):
    settings.KODERA_OUTBOX_SEAL_KEY = hashlib.sha256(b"lifecycle-test-seal").digest()
    org = shared(world)
    old_activity(org)
    assert reap_one(org.id) == "warned"
    assert reap_one(org.id) == "skipped"
    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT count(*) FROM outbox_message WHERE template_id='freemium_inactivity_warning'"
        )
        assert cursor.fetchone()[0] == 1
    touch_workspace_activity(org.id)
    assert reap_one(org.id) == "skipped"
    activity = WorkspaceActivity.objects.get(pk=org.id)
    assert activity.inactivity_warning_sent_at is None
    assert activity.warning_cycle_activity_at is None
    assert not PrivacyErasure.objects.exists()


def test_warning_must_be_at_least_seven_days_old(world):
    org = shared(world)
    activity = old_activity(org, days=40, warned=True)
    activity.inactivity_warning_sent_at = database_now() - timedelta(days=6)
    activity.save()
    assert reap_one(org.id) == "skipped"
    assert not PrivacyErasure.objects.exists()


def test_due_inactivity_cutoff_purge_and_event(world):
    org = shared(world)
    original = org.slug
    old_activity(org, days=31, warned=True)
    call_command("reap_inactive_freemium_workspaces", "--once", stdout=StringIO())
    org.refresh_from_db()
    assert org.state == "closed"
    assert org.slug != original
    assert OpsWebhookDelivery.objects.filter(
        event_type="workspace.auto_purged_inactive", organisation_id=org.id
    ).exists()


@pytest.mark.parametrize("host", ["discord.com", "canary.discord.com", "ptb.discord.com"])
def test_webhook_url_accepts_only_exact_discord_hosts(host):
    url = f"https://{host}/api/webhooks/12345678901234567/" + "a" * 30
    assert ops_discord_webhook_url({"KODERA_OPS_DISCORD_WEBHOOK_URL": url}) == url
    assert ops_discord_webhook_url({}) is None


@pytest.mark.parametrize(
    "url",
    [
        "http://discord.com/api/webhooks/12345678901234567/" + "a" * 30,
        "https://discord.com.evil.test/api/webhooks/12345678901234567/" + "a" * 30,
        "https://discord.com/api/webhooks/12345678901234567/" + "a" * 30 + "?secret=hidden",
        "https://discord.com/api/webhooks/12345678901234567/" + "a" * 30 + "#hidden",
        "https://user@discord.com/api/webhooks/12345678901234567/" + "a" * 30,
    ],
)
def test_invalid_webhook_never_leaks_credential(url):
    with pytest.raises(ImproperlyConfigured) as failure:
        ops_discord_webhook_url({"KODERA_OPS_DISCORD_WEBHOOK_URL": url})
    assert url not in str(failure.value)


def test_created_deleted_payloads_have_no_pii_and_mentions_are_disabled(world, api):
    org = world[0]
    with transaction.atomic():
        enqueue_created(org.id)
        enqueue_created(org.id)
    cutoff(api)
    assert OpsWebhookDelivery.objects.count() == 2
    for row in OpsWebhookDelivery.objects.all():
        assert set(row.payload) == {
            "event_type",
            "organisation_id",
            "plan_tier",
            "shared_realm",
        }
        body = json.loads(discord_payload(row))
        assert body["allowed_mentions"] == {"parse": []}
        assert len(body["content"]) <= 1900
        assert org.name not in body["content"]


def test_unconfigured_webhook_leaves_pending_rows(world):
    with transaction.atomic():
        enqueue_created(world[0].id)
    out = StringIO()
    call_command("run_ops_webhooks", "--once", stdout=out)
    assert "skipped=unconfigured" in out.getvalue()
    assert OpsWebhookDelivery.objects.get().attempts == 0


@pytest.mark.parametrize(
    "status,expected",
    [(200, "sent"), (204, "sent"), (429, "pending"), (500, "pending"), (400, "failed")],
)
def test_delivery_backoff_and_success(world, settings, monkeypatch, status, expected):
    from apps.orgs.management.commands import run_ops_webhooks

    settings.KODERA_OPS_DISCORD_WEBHOOK_URL = (
        "https://discord.com/api/webhooks/12345678901234567/" + "a" * 30
    )
    with transaction.atomic():
        enqueue_created(world[0].id)
    response = Mock(status=status)
    response.getheader.return_value = "120"
    send = Mock(return_value=(Mock(), response))
    monkeypatch.setattr(run_ops_webhooks.outbound, "request", send)
    call_command("run_ops_webhooks", "--once", stdout=StringIO())
    row = OpsWebhookDelivery.objects.get()
    assert (row.status, row.attempts) == (expected, 1)
    if status == 429:
        assert row.next_attempt_at >= database_now() + timedelta(seconds=119)
    assert send.call_args.kwargs["pool"] == "webhook"
    assert json.loads(send.call_args.kwargs["body"])["allowed_mentions"] == {"parse": []}


def boost(world, state="pending_payment"):
    from apps.billing.models import WorkspaceBoostGrant

    org, workspace, members, _ = world
    return WorkspaceBoostGrant.objects.create(
        organisation=org,
        workspace=workspace,
        purchaser_user_id=members[0].user_id,
        pack_code="boost_starter",
        customer_kind="b2b",
        customer_country="FR",
        currency="EUR",
        vat_regime="fr_standard",
        vat_rate_bp=2000,
        net_amount_minor=1000,
        vat_amount_minor=200,
        gross_amount_minor=1200,
        credit_amount_minor=1000,
        state=state,
        idempotency_key="lifecycle-boost-0001",
        request_sha256="a" * 64,
    )


@pytest.mark.parametrize("kind", ["boost", "hosting_credit", "order"])
def test_paid_holds_refuse_owner_and_exclude_inactivity(api, world, kind):
    from order_fixtures import commit_order

    from apps.billing.models import WorkspaceHostingCredit

    org = shared(world)
    old_activity(org, days=40, warned=True)
    if kind == "boost":
        boost(world)
    elif kind == "hosting_credit":
        grant = boost(world, "cancelled")
        WorkspaceHostingCredit.objects.create(
            organisation=org,
            workspace=world[1],
            boost_grant=grant,
            granted_minor=1000,
            remaining_minor=1000,
        )
    else:
        commit_order(org.id, org.issuer, world[3][0].subject)
    response = api("workspace", "deletions", body={"confirmation": "delete"})
    assert response.status_code == 409
    assert reap_one(org.id) == "skipped"
    assert not PrivacyErasure.objects.exists()


def test_community_owner_deletion_is_protected(api, world, settings, http_signer):
    from customer_http_fixtures import configure, token, trust_entry

    from apps.orgs.models import Membership

    issuer = "https://identity.example.org/realms/community"
    configure(
        settings, [trust_entry(http_signer, world[0].issuer), trust_entry(http_signer, issuer)]
    )
    with transaction.atomic():
        org = Organisation.objects.create(
            slug="community",
            realm="community",
            issuer=issuer,
            name="Community",
            shared_realm=True,
            is_default_community=True,
            plan_tier="community",
            state="active",
        )
        SlugReservation.objects.create(
            organisation=org,
            namespace="organisation",
            slug="community",
            state="permanent",
            protected_at=database_now(),
        )
        Identity.objects.create(
            user_id=world[2][0].user_id,
            organisation=org,
            issuer=org.issuer,
            realm=org.realm,
            subject=world[3][0].subject,
            email="synthetic-owner@example.test",
        )
        Membership.objects.create(
            organisation=org,
            user_id=world[2][0].user_id,
            role="org_owner",
            state="active",
            accepted_at=database_now(),
        )
    result = api(
        "workspace",
        "deletions",
        target=org.id,
        credential=token(http_signer, issuer, world[3][0].subject),
        body={"confirmation": "delete"},
    )
    assert result.status_code == 409
    assert reap_one(org.id) == "skipped"


def test_burst_alert_is_deduplicated_for_the_hour(world):
    from apps.orgs.models import Membership

    first = shared(world)
    # Aggregate counters use the database clock, independent of bearer-test time travel.
    Organisation.objects.filter(pk=first.id).update(created_at=database_now())
    with transaction.atomic():
        for n in range(9):
            slug = f"burst-{n:05d}"
            org = Organisation.objects.create(
                slug=slug,
                realm=first.realm,
                issuer=first.issuer,
                name="Synthetic workspace",
                shared_realm=True,
                plan_tier="freemium_pme",
                state="active",
            )
            Organisation.objects.filter(pk=org.id).update(created_at=database_now())
            SlugReservation.objects.create(
                organisation=org,
                namespace="organisation",
                slug=slug,
                state="permanent",
                protected_at=database_now(),
            )
            Membership.objects.create(
                organisation=org,
                user_id=world[2][0].user_id,
                role="org_owner",
                state="active",
                accepted_at=database_now(),
            )
    with transaction.atomic():
        enqueue_created(first.id)
        enqueue_created(first.id)
    assert OpsWebhookDelivery.objects.filter(event_type="workspace.created").count() == 1
    alert = OpsWebhookDelivery.objects.get(event_type="workspace.creation_burst_alert")
    assert alert.payload["count"] == 10


def test_webhook_fails_after_ten_attempts_and_network_errors_retry(world, settings, monkeypatch):
    from apps.orgs.management.commands import run_ops_webhooks

    settings.KODERA_OPS_DISCORD_WEBHOOK_URL = (
        "https://discord.com/api/webhooks/12345678901234567/" + "a" * 30
    )
    with transaction.atomic():
        enqueue_created(world[0].id)
    monkeypatch.setattr(
        run_ops_webhooks.outbound,
        "request",
        Mock(side_effect=run_ops_webhooks.outbound.FetchError()),
    )
    for attempt in range(1, 11):
        OpsWebhookDelivery.objects.update(next_attempt_at=database_now() - timedelta(seconds=1))
        call_command("run_ops_webhooks", "--once", stdout=StringIO())
        row = OpsWebhookDelivery.objects.get()
        assert row.attempts == attempt
        assert row.status == ("pending" if attempt < 10 else "failed")
    call_command("run_ops_webhooks", "--once", stdout=StringIO())
    assert OpsWebhookDelivery.objects.get().attempts == 10


def test_pii_cannot_be_smuggled_into_operational_payloads(world):
    from django.db import IntegrityError

    with transaction.atomic():
        enqueue_created(world[0].id)
    row = OpsWebhookDelivery.objects.get()
    with pytest.raises(IntegrityError), transaction.atomic():
        OpsWebhookDelivery.objects.filter(pk=row.pk).update(
            payload={**row.payload, "email": "synthetic@example.test"}
        )


@pytest.mark.parametrize("kind", ["subscription", "invoice", "statutory"])
def test_independent_commercial_journals_exclude_reaper(world, api, kind):
    from apps.billing import catalogue
    from apps.billing.models import Invoice, Order, Price, StatutoryRecord, Subscription

    org = shared(world)
    old_activity(org, days=40, warned=True)
    now = database_now()
    if kind == "statutory":
        # Statutory evidence excludes automation, while owner admission retains its
        # separate commercial policy and does not erase the statutory journal.
        StatutoryRecord.objects.create(
            source_table="billing_order",
            source_id=uuid4(),
            organisation_reference=org.id,
            basis="contract",
            event_at=now,
            purge_after=now + timedelta(days=3650),
            authority_ref="POLICY-1",
            payload={},
            payload_sha256=hashlib.sha256(b"{}").hexdigest(),
        )
        assert reap_one(org.id) == "skipped"
        return
    if kind == "subscription":
        catalogue.load(catalogue.read(catalogue.PLACEHOLDER), allow_placeholder=True)
        price = Price.objects.select_related("plan", "pack", "capacity_tier").first()
        snap = dict(
            price=price,
            plan_code=price.plan.code,
            plan_version=price.plan.version,
            pack_code=price.pack.code,
            capacity_tier_code=price.capacity_tier.code,
            apps=price.pack.apps,
            billing_period=price.billing_period,
            currency=price.currency,
            unit_amount_minor=price.amount_minor,
            quantity=1,
            vat_regime="fr_standard",
            vat_rate_bp=0,
            total_excl_vat_minor=price.amount_minor,
            vat_amount_minor=0,
            total_incl_vat_minor=price.amount_minor,
            captured_at=now,
        )
        # A cancelled order cannot cause this hold; only the live subscription can.
        order = Order.objects.create(
            organisation=org,
            state="cancelled",
            placed_by=world[2][0].user_id,
            idempotency_key="cancelled-order-0001",
            request_sha256="a" * 64,
            **snap,
        )
        Subscription.objects.create(
            organisation=org,
            order=order,
            state="active",
            current_period_start=now,
            current_period_end=now + timedelta(days=30),
            price_change_notice_days=90,
            **snap,
        )
    else:
        from billing_fiscal_fixtures import register_test_fiscal_periods

        register_test_fiscal_periods()
        invoice = Invoice.objects.create(
            organisation=org,
            state="draft",
            currency="EUR",
            vat_regime="fr_standard",
            issuer_legal_name="Synthetic Issuer",
            issuer_address="1 Test Street",
            issuer_siren="000000000",
            issuer_vat_number="FR00000000000",
            customer_legal_name="Synthetic Customer",
            customer_address_line1="2 Test Street",
            customer_postal_code="75000",
            customer_city="Paris",
            customer_country="FR",
        )
        from apps.billing.models import InvoiceLine
        from apps.billing.services import issue_invoice

        InvoiceLine.objects.create(
            invoice=invoice,
            position=1,
            description="Synthetic line",
            plan_code="test",
            plan_version=1,
            pack_code="test",
            capacity_tier_code="S",
            quantity=1,
            unit_amount_minor=0,
            total_excl_vat_minor=0,
            vat_rate_bp=0,
            vat_amount_minor=0,
        )
        with transaction.atomic():
            issue_invoice(invoice)
    assert api("workspace", "deletions", body={"confirmation": "delete"}).status_code == 409
    assert reap_one(org.id) == "skipped"


@pytest.mark.django_db(transaction=True)
def test_matrix_recovery_survives_alias_removal_and_requires_actual_purge(world):
    from apps.orgs.erasure_services import ErasureScope, persist_absence
    from apps.orgs.lifecycle_models import MatrixErasureRoom
    from apps.orgs.matrix_erasure import MatrixWorkspaceErasureAdapter
    from apps.workspaces.models import Channel
    from core.db.ids import new_uuid7

    org = shared(world)
    channel = Channel.objects.create(
        workspace=world[1], kind="text", name="synthetic-room", position=0
    )
    request_id = new_uuid7()
    WorkspaceDeletionRequest.objects.create(
        id=request_id,
        organisation_reference=org.id,
        requester_user_id=world[2][0].user_id,
        requester_principal_sha256=principal_digest(org.issuer, world[3][0].subject),
        requester_audience=org.oidc_audience,
        request_sha256="a" * 64,
        idempotency_key="matrix-erasure-0001",
    )
    assert advance_workspace_deletion(request_id)
    journal = PrivacyErasure.objects.get(pk=request_id)
    scope = ErasureScope(journal.id, org.id, journal.cutoff_at, journal.inventory)

    class Remote:
        server_name = "community.example.test"
        _timeout = 2.0
        alias = "!synthetic-room:community.example.test"
        present = True
        delete_calls = 0

        def resolve_for_erasure(self, channel_id, *, timeout):
            assert not connection.in_atomic_block
            assert channel_id == str(channel.id)
            return self.alias

        def erasure_request(self, method, path, body=None, *, ok=(200,), timeout=2):
            assert not connection.in_atomic_block
            if path.endswith("/whoami"):
                return 200, {"user_id": "@kodera-agent:community.example.test"}
            if path.endswith("/state"):
                if not self.present:
                    return 404, {}
                return 200, {
                    "state": [
                        {
                            "type": "m.room.create",
                            "sender": "@kodera-agent:community.example.test",
                            "content": {"m.federate": False},
                        },
                        {
                            "type": "io.kodera.room.policy",
                            "sender": "@kodera-agent:community.example.test",
                            "content": {
                                "channel_id": str(channel.id),
                                "organisation_id": str(org.id),
                            },
                        },
                    ]
                }
            if method == "DELETE":
                # The ID is durable before the request can remove the alias.
                assert MatrixErasureRoom.objects.get(erasure_id=request_id).room_id == self.alias
                assert body == {"block": True, "purge": True}
                self.alias = None
                self.delete_calls += 1
                return 200, {"delete_id": "synthetic-purge"}
            if path.endswith("/block"):
                return 200, {"block": True}
            return (200, {}) if self.present else (404, {})

    remote = Remote()
    adapter = MatrixWorkspaceErasureAdapter(remote, org.issuer)
    with pytest.raises(ValueError, match="in progress"):
        adapter.erase_and_verify(scope)
    assert MatrixErasureRoom.objects.get(erasure_id=request_id).deletion_id == "synthetic-purge"
    remote.present = False
    proof = adapter.erase_and_verify(scope)
    persist_absence(scope, proof, adapter)
    assert remote.delete_calls == 1
    assert MatrixErasureRoom.objects.get(erasure_id=request_id).absent_at is not None


@pytest.mark.django_db(transaction=True)
def test_zero_matrix_rooms_have_a_verified_bounded_absence_receipt(world):
    from apps.orgs.erasure_services import ErasureScope, persist_absence
    from apps.orgs.matrix_erasure import MatrixWorkspaceErasureAdapter
    from core.db.ids import new_uuid7

    org = shared(world)
    request_id = new_uuid7()
    WorkspaceDeletionRequest.objects.create(
        id=request_id,
        organisation_reference=org.id,
        requester_user_id=world[2][0].user_id,
        requester_principal_sha256=principal_digest(org.issuer, world[3][0].subject),
        requester_audience=org.oidc_audience,
        request_sha256="a" * 64,
        idempotency_key="matrix-empty-00001",
    )
    assert advance_workspace_deletion(request_id)
    journal = PrivacyErasure.objects.get(pk=request_id)
    scope = ErasureScope(journal.id, org.id, journal.cutoff_at, journal.inventory)
    remote = Mock(server_name="community.example.test")
    adapter = MatrixWorkspaceErasureAdapter(remote, org.issuer)
    proof = adapter.erase_and_verify(scope)
    persist_absence(scope, proof, adapter)
    remote.resolve_for_erasure.assert_not_called()
    remote.erasure_request.assert_not_called()


def test_explicit_person_disable_revokes_post_cutoff_polling(api, world):
    from apps.identity.models import User

    request_id = cutoff(api)
    User.objects.filter(pk=world[2][0].user_id).update(enabled=False)
    response = api("workspace", "deletions", request_id=request_id)
    assert response.status_code == 403
    assert response.json()["type"].endswith("/identity-unknown")


def test_held_erasure_pages_rotate_without_starving_later_owner_requests(api, world):
    from apps.orgs.models import Membership
    from apps.workspaces.models import Workspace
    from core.db.ids import new_uuid7

    first = shared(world)
    with transaction.atomic():
        second = Organisation.objects.create(
            slug="other-held",
            realm=first.realm,
            issuer=first.issuer,
            name="Synthetic second workspace",
            shared_realm=True,
            plan_tier="freemium_pme",
            state="active",
        )
        SlugReservation.objects.create(
            organisation=second,
            namespace="organisation",
            slug=second.slug,
            state="permanent",
            protected_at=database_now(),
        )
        Workspace.objects.create(organisation=second)
        Membership.objects.create(
            organisation=second,
            user_id=world[2][0].user_id,
            role="org_owner",
            state="active",
            accepted_at=database_now(),
        )
        Identity.objects.create(
            organisation=second,
            user_id=world[2][0].user_id,
            issuer=first.issuer,
            realm=first.realm,
            subject=world[3][0].subject,
            email="synthetic-owner@example.test",
        )
    first_id = cutoff(api)
    second_id = new_uuid7()
    WorkspaceDeletionRequest.objects.create(
        id=second_id,
        organisation_reference=second.id,
        requester_user_id=world[2][0].user_id,
        requester_principal_sha256=principal_digest(first.issuer, world[3][0].subject),
        requester_audience=first.oidc_audience,
        request_sha256="a" * 64,
        idempotency_key="second-erasure-0001",
    )
    assert advance_workspace_deletion(second_id)
    purge_core(first_id)
    purge_core(second_id)
    earlier, later = list(PrivacyErasure.objects.order_by("updated_at"))
    call_command("reap_inactive_freemium_workspaces", "--once", "--limit", "1", stdout=StringIO())
    earlier.refresh_from_db()
    assert PrivacyErasure.objects.order_by("updated_at").first().id == later.id
    call_command("reap_inactive_freemium_workspaces", "--once", "--limit", "1", stdout=StringIO())
    later.refresh_from_db()
    assert later.updated_at > earlier.updated_at


def test_admission_is_queue_only_and_cooling_off_preserves_access(api, world):
    from apps.orgs.workspace_deletion import advance_workspace_deletion as advance

    request_id = cutoff(api, execute=False)
    row = WorkspaceDeletionRequest.objects.get(pk=request_id)
    assert row.erasure_id is None and row.status == "queued"
    assert not advance(row.id, now=row.created_at + timedelta(hours=23))
    world[0].refresh_from_db()
    assert world[0].state == "active" and not PrivacyErasure.objects.exists()
    assert not hasattr(row, "requester_subject") and not hasattr(row, "requester_issuer")
    assert len(row.requester_principal_sha256) == len(row.request_sha256) == 64


def test_replay_binds_body_before_and_after_operator_cutoff(api):
    request_id = cutoff(api, execute=False)
    assert (
        api(
            "workspace", "deletions", body={"confirmation": "delete", "reason": "changed"}
        ).status_code
        == 409
    )
    assert (
        api("workspace", "deletions", body={"confirmation": "delete"})["Idempotency-Replayed"]
        == "true"
    )
    assert advance_workspace_deletion(request_id)
    assert (
        api(
            "workspace", "deletions", body={"confirmation": "delete", "reason": "changed"}
        ).status_code
        == 409
    )
    assert (
        api("workspace", "deletions", body={"confirmation": "delete"})["Idempotency-Replayed"]
        == "true"
    )


def test_poll_and_replay_require_the_original_audience(api, world):
    from dataclasses import replace

    from apps.orgs.privacy_selectors import PrivacyHttpError
    from apps.orgs.workspace_deletion import read_admission

    request_id = cutoff(api)
    wrong = replace(world[3][0], audience=("another-client",))
    with pytest.raises(PrivacyHttpError, match="forbidden"):
        read_admission(world[0].id, wrong, request_id=request_id)
    with pytest.raises(PrivacyHttpError, match="forbidden"):
        read_admission(world[0].id, wrong, key="x" * 24)


def test_operator_refuses_a_revoked_requester_and_scrubs_reason(api, world):
    result = api(
        "workspace", "deletions", body={"confirmation": "delete", "reason": "personal detail"}
    )
    row = WorkspaceDeletionRequest.objects.get(pk=result.json()["id"])
    Identity.objects.filter(user_id=row.requester_user_id).update(enabled=False)
    assert not advance_workspace_deletion(row.id)
    row.refresh_from_db()
    assert (row.status, row.reason, row.erasure_id) == ("conflict", "", None)
    assert not PrivacyErasure.objects.exists()


def test_cutoff_inherits_encryption_proximity_and_export_inventory_and_scrubs_reason(api, world):
    response = api(
        "workspace", "deletions", body={"confirmation": "delete", "reason": "personal detail"}
    )
    request_id = UUID(response.json()["id"])
    assert advance_workspace_deletion(request_id)
    row = WorkspaceDeletionRequest.objects.get(pk=request_id)
    journal = PrivacyErasure.objects.get(pk=row.erasure_id)
    assert row.reason == ""
    assert "proximity_ephemeral" in journal.inventory["required_domains"]
    assert "proximity_workspaces" in journal.inventory
    assert set(journal.inventory["e2ee"]) == {
        "key_backups",
        "mls_epochs",
        "guest_grants",
        "partner_agreements",
        "verification_bundles",
        "devices",
        "rooms",
        "packages",
        "participants",
        "envelopes",
        "relay_operations",
    }
    assert "private_export_expiries" in journal.inventory
    assert "matrix_channels" in journal.inventory


def test_actual_role_cannot_plant_warning_or_forge_operator_state(api, world):
    role_generator = _role()
    role = next(role_generator)
    org = world[0]
    try:
        with acting_as(role):
            with connection.cursor() as cursor:
                cursor.execute(
                    "INSERT INTO orgs_workspaceactivity(organisation_id,last_activity_at,updated_at) VALUES(%s,now()-interval '40 days',now())",
                    [org.id],
                )
                cursor.execute(
                    "UPDATE orgs_workspaceactivity SET last_activity_at=now()-interval '40 days' WHERE organisation_id=%s",
                    [org.id],
                )
            assert (
                refused("UPDATE orgs_workspaceactivity SET warning_delivery_id=gen_random_uuid()")
                == INSUFFICIENT_PRIVILEGE
            )
            assert (
                refused(
                    "INSERT INTO orgs_workspaceactivity(organisation_id,inactivity_warning_sent_at) VALUES(gen_random_uuid(),now())"
                )
                == INSUFFICIENT_PRIVILEGE
            )
            assert (
                refused(
                    "INSERT INTO orgs_workspacedeletionrequest(id,status) VALUES(gen_random_uuid(),'running')"
                )
                == INSUFFICIENT_PRIVILEGE
            )
            assert (
                refused("UPDATE orgs_workspacedeletionrequest SET erasure_id=gen_random_uuid()")
                == INSUFFICIENT_PRIVILEGE
            )
            assert (
                refused("SELECT privacy_execute_cutoff_internal(NULL,NULL,NULL,NULL,NULL,NULL)")
                == INSUFFICIENT_PRIVILEGE
            )
            cutoff(api, execute=False)
        assert WorkspaceActivity.objects.get(
            pk=org.id
        ).last_activity_at > database_now() - timedelta(seconds=10)
        assert not PrivacyErasure.objects.exists()
    finally:
        next(role_generator, None)


def test_activity_on_cutoff_org_is_a_safe_noop_inside_a_transaction(api, world):
    request_id = cutoff(api)
    with transaction.atomic():
        touch_workspace_activity(world[0].id)
        with connection.cursor() as cursor:
            cursor.execute("SELECT 1")
            assert cursor.fetchone()[0] == 1
    assert not WorkspaceActivity.objects.filter(pk=world[0].id).exists()
    assert PrivacyErasure.objects.filter(pk=request_id).exists()


def test_retirement_slug_prefix_is_reserved_in_services_and_database(world):
    from django.db import IntegrityError

    from apps.tenancy.models import is_reserved_tenant_slug
    from apps.workspaces.warm_pool import workspace_slug_is_reserved

    slug = "ret-" + "a" * 16
    assert is_reserved_tenant_slug(slug) and workspace_slug_is_reserved(slug)
    with pytest.raises(IntegrityError), transaction.atomic():
        Organisation.objects.create(
            slug=slug, issuer=world[0].issuer, realm="community", name="Reserved", state="active"
        )
    org = shared(world)
    tenant = Tenant.objects.get(organisation_id=org.id)
    tenant.pk = uuid4()
    tenant.slug = slug
    with pytest.raises(IntegrityError), transaction.atomic():
        tenant.save(force_insert=True)


def test_missing_commercial_tables_fail_closed(world):
    with connection.cursor() as cursor:
        cursor.execute("ALTER TABLE billing_invoice RENAME TO missing_billing_invoice")
        try:
            cursor.execute("SELECT workspace_commercial_hold(%s,false)", [world[0].id])
            assert cursor.fetchone()[0] is True
        finally:
            cursor.execute("ALTER TABLE missing_billing_invoice RENAME TO billing_invoice")


def test_rollout_backfills_recent_activity_for_old_workspaces(world):
    import importlib

    org = shared(world)
    Organisation.objects.filter(pk=org.id).update(created_at=database_now() - timedelta(days=400))
    sql = importlib.import_module(
        "apps.orgs.migrations.0038_workspace_lifecycle_and_finops_guard"
    ).FORWARD
    backfill = sql[sql.index("INSERT INTO public.orgs_workspaceactivity(") :].split(";", 1)[0]
    with connection.cursor() as cursor:
        cursor.execute(backfill)
    assert WorkspaceActivity.objects.get(pk=org.id).last_activity_at > database_now() - timedelta(
        minutes=1
    )
    assert reap_one(org.id) == "skipped"


def set_delivery_state(delivery_id, *, state, age_days):
    from apps.outbox.models import OutboxDelivery

    with connection.cursor() as cursor:
        cursor.execute("ALTER TABLE outbox_outboxdelivery DISABLE TRIGGER USER")
        try:
            OutboxDelivery.objects.filter(pk=delivery_id).update(
                status=state, finished_at=database_now() - timedelta(days=age_days)
            )
        finally:
            cursor.execute("ALTER TABLE outbox_outboxdelivery ENABLE TRIGGER USER")


@pytest.mark.parametrize("state,age", [("pending", 8), ("succeeded", 6)])
def test_warning_enqueue_is_not_a_seven_day_delivered_notice(world, state, age):
    org = shared(world)
    activity = old_activity(org, days=40, warned=True)
    set_delivery_state(activity.warning_delivery_id, state=state, age_days=age)
    assert reap_one(org.id) == "skipped"
    assert not PrivacyErasure.objects.exists()


def test_failed_warning_starts_a_new_deliverable_notice_cycle(world, settings):
    settings.KODERA_OUTBOX_SEAL_KEY = hashlib.sha256(b"lifecycle-test-seal").digest()
    org = shared(world)
    activity = old_activity(org, days=40, warned=True)
    old_id = activity.warning_delivery_id
    set_delivery_state(old_id, state="failed", age_days=8)
    assert reap_one(org.id) == "warned"
    activity.refresh_from_db()
    assert activity.warning_delivery_id != old_id
    assert activity.inactivity_warning_sent_at > database_now() - timedelta(minutes=1)
    assert not PrivacyErasure.objects.exists()


def test_warning_failures_rotate_before_later_candidates(world, settings):
    settings.KODERA_OUTBOX_SEAL_KEY = None
    org = shared(world)
    old_activity(org, days=40)
    call_command(
        "reap_inactive_freemium_workspaces",
        "--once",
        "--limit",
        "1",
        stdout=StringIO(),
        stderr=StringIO(),
    )
    assert WorkspaceActivity.objects.get(pk=org.id).last_reaper_attempt_at is not None


def test_reaper_observes_wall_clock_budget_before_claiming_work(world, monkeypatch):
    from apps.orgs.management.commands import reap_inactive_freemium_workspaces as command

    org = shared(world)
    old_activity(org, days=40, warned=True)
    monkeypatch.setattr(command.time, "monotonic", Mock(side_effect=[0, 11]))
    call_command("reap_inactive_freemium_workspaces", "--once", stdout=StringIO())
    assert not PrivacyErasure.objects.exists()


@pytest.mark.parametrize("state", ["fulfilled", "cancelled"])
def test_historical_orders_and_cancelled_subscriptions_allow_core_purge(api, world, state):

    from apps.billing import catalogue
    from apps.billing.models import Order, Price, Subscription

    org = shared(world)
    catalogue.load(catalogue.read(catalogue.PLACEHOLDER), allow_placeholder=True)
    price = Price.objects.select_related("plan", "pack", "capacity_tier").first()
    snap = dict(
        price=price,
        plan_code=price.plan.code,
        plan_version=price.plan.version,
        pack_code=price.pack.code,
        capacity_tier_code=price.capacity_tier.code,
        apps=price.pack.apps,
        billing_period=price.billing_period,
        currency=price.currency,
        unit_amount_minor=price.amount_minor,
        quantity=1,
        vat_regime="fr_standard",
        vat_rate_bp=0,
        total_excl_vat_minor=price.amount_minor,
        vat_amount_minor=0,
        total_incl_vat_minor=price.amount_minor,
        captured_at=database_now(),
    )
    order = Order.objects.create(
        organisation=org,
        state=state,
        placed_by=world[2][0].user_id,
        idempotency_key=str(uuid4()),
        request_sha256="a" * 64,
        **snap,
    )
    Subscription.objects.create(
        organisation=org,
        order=order,
        state="cancelled",
        cancelled_at=database_now(),
        current_period_start=database_now(),
        current_period_end=database_now() + timedelta(days=30),
        price_change_notice_days=90,
        **snap,
    )
    request_id = cutoff(api)
    purge_core(request_id)
    assert Order.objects.get(pk=order.id).state == state
    assert PrivacyErasure.objects.get(pk=request_id).core_purged_at is not None


@pytest.mark.parametrize(
    "kind", ["vip_pending", "vip_active", "negative_balance", "reserved_recovery"]
)
def test_vip_and_unsettled_creator_obligations_hold_owner_deletion(api, world, kind):
    from apps.billing.models import CreatorConnectAccount, VipMembershipEntitlement, VipTierOffer

    org = shared(world)
    account = CreatorConnectAccount.objects.create(
        organisation=org,
        workspace=world[1],
        operation_idempotency_key="creator-request-0001",
        seller_legal_name="Synthetic Seller",
        tax_residence_country="FR",
        negative_balance_minor=100 if kind in {"negative_balance", "reserved_recovery"} else 0,
        reserved_recovery_minor=100 if kind == "reserved_recovery" else 0,
    )
    if kind.startswith("vip_"):
        tier = VipTierOffer.objects.create(
            organisation=org,
            workspace=world[1],
            connect_account=account,
            code="synthetic-vip",
            name="Synthetic VIP",
            billing_period="monthly",
            currency="EUR",
            price_excl_vat_minor=1000,
            granted_workspace_role_id=uuid4(),
            granted_channel_ids=[],
        )
        VipMembershipEntitlement.objects.create(
            organisation=org,
            workspace=world[1],
            tier=tier,
            membership_id=world[2][0].id,
            buyer_user_id=world[2][0].user_id,
            buyer_country="FR",
            customer_kind="b2b",
            vat_regime="fr_standard",
            vat_rate_bp=2000,
            gross_excl_vat_minor=1000,
            vat_amount_minor=200,
            total_incl_vat_minor=1200,
            application_fee_amount_minor=100,
            state="active" if kind == "vip_active" else "pending_payment",
            idempotency_key="vip-request-0001",
            request_sha256="a" * 64,
        )
    assert api("workspace", "deletions", body={"confirmation": "delete"}).status_code == 409
    old_activity(org, days=40, warned=True)
    assert reap_one(org.id) == "skipped"


def test_global_presence_does_not_touch_any_workspace_activity(world):
    from apps.notifications.services import put_presence

    put_presence(
        verified=world[3][0], device_id=uuid4(), body={"platform": "web"}, request_id=str(uuid4())
    )
    assert not WorkspaceActivity.objects.exists()


def test_authenticated_matrix_activity_requires_a_resolved_channel(world, monkeypatch):
    from apps.engine_intents import services
    from apps.workspaces import bridges

    monkeypatch.setattr(
        services, "authenticate", Mock(return_value=Mock(organisation_id=world[0].id))
    )
    monkeypatch.setattr(bridges, "matrix_authority", Mock(return_value={"allowed": True}))
    services.channel_authority(
        token="synthetic",
        room_id="!synthetic:example.test",
        user_id="@synthetic:example.test",
        action="event",
    )
    assert not WorkspaceActivity.objects.exists()


@pytest.mark.django_db(transaction=True)
def test_account_erasure_scrubs_queued_workspace_reasons(world):
    from test_account_erasure import admit as admit_account, transfer

    org = world[0]
    row = WorkspaceDeletionRequest.objects.create(
        organisation_reference=org.id,
        requester_user_id=world[2][0].user_id,
        requester_principal_sha256=principal_digest(org.issuer, world[3][0].subject),
        requester_audience=org.oidc_audience,
        request_sha256="a" * 64,
        idempotency_key="account-scrub-0001",
        reason="Personal information",
    )
    transfer(world)
    admit_account(world)
    row.refresh_from_db()
    assert row.reason == ""


def matrix_scope(world, *, extra_channel=False, matrix_room_id=""):
    from apps.orgs.erasure_services import ErasureScope
    from apps.workspaces.models import Channel

    org = shared(world)
    channel = Channel.objects.create(
        workspace=world[1],
        kind="text",
        name="matrix-regression",
        position=0,
        matrix_room_id=matrix_room_id,
    )
    if extra_channel:
        Channel.objects.create(
            workspace=world[1], kind="text", name="later-federated-room", position=1
        )
    row = WorkspaceDeletionRequest.objects.create(
        organisation_reference=org.id,
        requester_user_id=world[2][0].user_id,
        requester_principal_sha256=principal_digest(org.issuer, world[3][0].subject),
        requester_audience=org.oidc_audience,
        request_sha256="a" * 64,
        idempotency_key="matrix-hold-0001",
    )
    assert advance_workspace_deletion(row.id)
    journal = PrivacyErasure.objects.get(pk=row.id)
    return org, channel, ErasureScope(journal.id, org.id, journal.cutoff_at, journal.inventory)


@pytest.mark.django_db(transaction=True)
@pytest.mark.parametrize("kind", ["missing_alias", "federated", "static_partner"])
def test_unverifiable_matrix_room_holds_receipt_but_allows_core_slug_release(world, kind):
    from apps.orgs.erasure_services import advance_erasure
    from apps.orgs.lifecycle_models import MatrixErasureRoom
    from apps.orgs.matrix_erasure import MatrixWorkspaceErasureAdapter
    from apps.orgs.privacy_models import ErasureReceipt

    org, channel, scope = matrix_scope(world)
    original_slug = org.slug
    remote = Mock(server_name="community.example.test")
    remote.resolve_for_erasure.return_value = (
        None if kind == "missing_alias" else "!room:community.example.test"
    )
    remote.erasure_request.side_effect = [
        (200, {"user_id": "@kodera-agent:community.example.test"}),
        (
            200,
            {
                "state": [
                    {
                        "type": "m.room.create",
                        "content": {
                            "m.federate": kind == "federated",
                            "io.kodera.room.federation": "partner"
                            if kind == "static_partner"
                            else "internal",
                        },
                    }
                ]
            },
        ),
    ]
    progress = advance_erasure(
        scope.request_id, {"matrix": MatrixWorkspaceErasureAdapter(remote, org.issuer)}
    )
    assert progress["core_purged"] and not progress["complete"]
    assert "matrix" in progress["held_domains"]
    row = MatrixErasureRoom.objects.get(erasure_id=scope.request_id, channel_id=channel.id)
    assert row.absent_at is None and row.unverifiable_reason
    assert not ErasureReceipt.objects.filter(erasure_id=scope.request_id, domain="matrix").exists()
    org.refresh_from_db()
    assert org.slug != original_slug and org.slug.startswith("ret-")


@pytest.mark.django_db(transaction=True)
def test_matrix_retry_does_not_requery_verified_rooms(world):
    from apps.orgs.lifecycle_models import MatrixErasureRoom
    from apps.orgs.matrix_erasure import MatrixWorkspaceErasureAdapter

    org, channel, scope = matrix_scope(world)
    MatrixErasureRoom.objects.create(
        erasure_id=scope.request_id,
        channel_id=channel.id,
        server_name="community.example.test",
        room_id="!verified:community.example.test",
        absent_at=database_now(),
        local_only_verified=True,
        state_absent_verified=True,
    )
    remote = Mock(server_name="community.example.test")
    MatrixWorkspaceErasureAdapter(remote, org.issuer).erase_and_verify(scope)
    remote.resolve_for_erasure.assert_not_called()
    remote.erasure_request.assert_not_called()


def test_in_flight_delivery_is_retryable_and_never_creates_an_admission(api, world):
    from apps.outbox.models import OutboxDelivery

    now = database_now()
    with connection.cursor() as cursor:
        cursor.execute("ALTER TABLE outbox_outboxdelivery DISABLE TRIGGER USER")
        try:
            OutboxDelivery.objects.create(
                organisation=world[0],
                category="message",
                changes_realm=False,
                status="in_flight",
                started_at=now,
                finished_at=None,
                created_at=now,
                updated_at=now,
            )
        finally:
            cursor.execute("ALTER TABLE outbox_outboxdelivery ENABLE TRIGGER USER")
    response = api("workspace", "deletions", body={"confirmation": "delete"})
    assert response.status_code == 503 and response["Retry-After"] == "60"
    assert not WorkspaceDeletionRequest.objects.exists() and not PrivacyErasure.objects.exists()


@pytest.mark.django_db(transaction=True)
def test_cutoff_lock_timeout_is_a_retryable_problem(api, world):
    other = connection.copy(alias="cutoff_lock_regression")
    try:
        with other.cursor() as cursor:
            cursor.execute(
                "SELECT pg_advisory_lock(hashtextextended('privacy_erasure_cutoff:' || %s,0))",
                [str(world[0].id)],
            )
            response = api("workspace", "deletions", body={"confirmation": "delete"})
            assert response.status_code == 503 and response["Retry-After"] == "60"
    finally:
        other.close()
    assert not WorkspaceDeletionRequest.objects.exists()


def test_operator_refuses_deleted_identity_even_if_enabled(api, world):
    request_id = cutoff(api, execute=False)
    Identity.objects.filter(organisation=world[0], user_id=world[2][0].user_id).update(
        deleted_at=database_now(), purge_after=database_now() + timedelta(days=1)
    )
    assert not advance_workspace_deletion(request_id)
    assert not PrivacyErasure.objects.exists()


def test_null_actor_has_an_explicit_non_null_audit_label(world):
    from apps.audit.models import AuditEvent

    with connection.cursor() as cursor:
        request_id = uuid4()
        cursor.execute(
            "SELECT privacy_workspace_cutoff(%s,%s,'INACT-1',%s,clock_timestamp(),NULL)",
            [request_id, world[0].id, "a" * 64],
        )
    event = AuditEvent.objects.get(action="privacy.erasure_cutoff")
    assert event.actor_label == f"urn:kodera:erasure:{request_id}"


def test_expired_operator_budget_prevents_gateway_remote_calls(monkeypatch, tmp_path):
    from apps.media import storage_gateway
    from apps.media.storage import StorageRefusedError

    remote = Mock()
    monkeypatch.setattr(storage_gateway, "_Connection", remote)
    with pytest.raises(StorageRefusedError):
        storage_gateway.attachment_prefix(
            uuid4(), socket_path=str(tmp_path / "unused.sock"), deadline=0
        )
    remote.assert_not_called()


def test_warning_failures_do_not_starve_the_next_workspace(world, settings):
    settings.KODERA_OUTBOX_SEAL_KEY = None
    org = shared(world)
    old_activity(org, days=40)
    with transaction.atomic():
        second = Organisation.objects.create(
            slug="second-warning",
            issuer=org.issuer,
            realm=org.realm,
            name="Second warning",
            shared_realm=True,
            plan_tier="freemium_pme",
            state="active",
        )
        SlugReservation.objects.create(
            organisation=second,
            namespace="organisation",
            slug=second.slug,
            state="permanent",
            protected_at=database_now(),
        )
        from apps.orgs.models import Membership

        Membership.objects.create(
            organisation=second,
            user_id=world[2][0].user_id,
            role="org_owner",
            state="active",
            accepted_at=database_now(),
        )
    old_activity(second, days=35)
    for _ in range(2):
        call_command(
            "reap_inactive_freemium_workspaces",
            "--once",
            "--limit",
            "1",
            stdout=StringIO(),
            stderr=StringIO(),
        )
    assert WorkspaceActivity.objects.filter(last_reaper_attempt_at__isnull=False).count() == 2


def test_pending_paid_marketplace_purchase_is_a_commercial_hold(api, world):
    from apps.extensions.models import ExtensionMarketplaceListing, MarketplaceEntitlement

    listing = ExtensionMarketplaceListing.objects.create(
        organisation=world[0],
        workspace=world[1],
        creator=world[2][0],
        slug="synthetic-paid-extension",
        title="Synthetic extension",
        summary="Test",
        manifest={},
        pricing_mode="one_time",
        price_excl_vat_minor=1000,
        seller_connect_account_id="acct_synthetic_seller",
    )
    MarketplaceEntitlement.objects.create(
        organisation=world[0],
        workspace=world[1],
        buyer_membership=world[2][0],
        listing=listing,
        state="pending",
        gross_excl_vat_minor=1000,
        total_incl_vat_minor=1000,
        idempotency_key=str(uuid4()),
        request_sha256="a" * 64,
    )
    assert api("workspace", "deletions", body={"confirmation": "delete"}).status_code == 409


@pytest.mark.django_db(transaction=True)
def test_a_later_federated_channel_prevents_absence_for_the_entire_workspace(world):
    from urllib.parse import unquote

    from apps.orgs.lifecycle_models import MatrixErasureRoom
    from apps.orgs.matrix_erasure import MatrixErasureHoldError, MatrixWorkspaceErasureAdapter

    org, channel, scope = matrix_scope(world, extra_channel=True)
    remote = Mock(server_name="community.example.test")
    deleted = set()
    local_room = f"!{channel.id}:community.example.test"
    remote.resolve_for_erasure.side_effect = lambda channel_id, **kwargs: (
        None
        if f"!{channel_id}:community.example.test" in deleted
        else f"!{channel_id}:community.example.test"
    )

    def observe(method, path, *args, **kwargs):
        if path.endswith("/whoami"):
            return 200, {"user_id": "@kodera-agent:community.example.test"}
        room = next(unquote(part) for part in path.split("/") if unquote(part).startswith("!"))
        if path.endswith("/state"):
            return 200, {
                "state": [
                    {
                        "type": "m.room.create",
                        "sender": "@kodera-agent:community.example.test",
                        "content": {"m.federate": room != local_room},
                    },
                    {
                        "type": "io.kodera.room.policy",
                        "sender": "@kodera-agent:community.example.test",
                        "content": {
                            "channel_id": room[1:].split(":", 1)[0],
                            "organisation_id": str(org.id),
                        },
                    },
                ]
            }
        if method == "DELETE":
            assert room == local_room, "a federated room must never be purged"
            deleted.add(room)
            return 200, {"delete_id": "local-purge"}
        if path.endswith("/block"):
            return 200, {"block": room in deleted}
        return (404 if room in deleted else 200), {}

    remote.erasure_request.side_effect = observe
    adapter = MatrixWorkspaceErasureAdapter(remote, org.issuer)
    for _ in range(2):
        with pytest.raises(MatrixErasureHoldError, match="federation"):
            adapter.erase_and_verify(scope)
        assert deleted == set()
        assert not any(call.args[0] == "DELETE" for call in remote.erasure_request.call_args_list)
        rows = MatrixErasureRoom.objects.filter(erasure_id=scope.request_id)
        assert rows.filter(channel_id=channel.id, absent_at__isnull=True).exists()
        assert (
            rows.exclude(channel_id=channel.id)
            .filter(absent_at__isnull=True, unverifiable_reason="federated_or_unqualified_room")
            .exists()
        )
        assert scope.request_id not in adapter._verified


def test_forged_database_admission_cannot_authorize_later_operator_cutoff(world):
    from apps.orgs.workspace_deletion import advance_workspace_deletion as advance

    roles = _role()
    role = next(roles)
    request_id = uuid4()
    try:
        with acting_as(role), connection.cursor() as cursor:
            cursor.execute(
                "INSERT INTO orgs_workspacedeletionrequest(id,created_at,updated_at,organisation_reference,requester_user_id,requester_principal_sha256,requester_audience,request_sha256,authorization_sha256,idempotency_key,reason) "
                "VALUES(%s,now()-interval '40 days',now(),%s,%s,%s,%s,%s,%s,%s,'')",
                [
                    request_id,
                    world[0].id,
                    world[2][0].user_id,
                    principal_digest(world[0].issuer, world[3][0].subject),
                    world[0].oidc_audience,
                    "a" * 64,
                    "0" * 64,
                    "forged-admission-0001",
                ],
            )
        row = WorkspaceDeletionRequest.objects.get(pk=request_id)
        assert row.created_at > database_now() - timedelta(seconds=10)
        assert not advance(row.id, now=row.created_at + timedelta(days=1))
        row.refresh_from_db()
        assert row.status == "conflict" and row.erasure_id is None
        assert not PrivacyErasure.objects.exists()
        world[0].refresh_from_db()
        assert world[0].state == "active"
    finally:
        next(roles, None)


def test_person_erasure_revokes_post_cutoff_polling_even_after_contact_pseudonymisation(
    api, world, monkeypatch
):
    from apps.orgs.privacy_models import AccountErasure

    request_id = cutoff(api)
    purge_core(request_id)
    # A workspace purge alone retains principal-bound polling. A separately
    # admitted person-erasure journal is an unconditional global revocation.
    monkeypatch.setattr(
        AccountErasure.objects, "filter", Mock(return_value=Mock(exists=Mock(return_value=True)))
    )
    response = api("workspace", "deletions", request_id=request_id)
    assert response.status_code == 403 and response.json()["type"].endswith("/identity-unknown")


def test_completion_updates_only_the_admission_bound_to_that_erasure(api, world):
    from test_core_erasure import ControlledAdapter

    from apps.orgs.erasure_services import advance_erasure

    first = api("workspace", "deletions", body={"confirmation": "delete", "reason": "First reason"})
    second = api(
        "workspace",
        "deletions",
        body={"confirmation": "delete", "reason": "Other reason"},
        idem_header="other-admission-0001",
    )
    first_id, second_id = UUID(first.json()["id"]), UUID(second.json()["id"])
    assert advance_workspace_deletion(first_id)
    row = PrivacyErasure.objects.get(pk=first_id)
    adapters = {domain: ControlledAdapter(domain) for domain in row.inventory["required_domains"]}
    assert advance_erasure(row.id, adapters)["complete"]
    first_row, second_row = (
        WorkspaceDeletionRequest.objects.get(pk=first_id),
        WorkspaceDeletionRequest.objects.get(pk=second_id),
    )
    assert (first_row.status, first_row.reason) == ("completed", "")
    assert (second_row.status, second_row.erasure_id, second_row.reason) == ("queued", None, "")


def test_e2ee_inventory_guard_and_unknown_caller_key_indistinguishability(
    api, world, http_signer, settings
):
    from customer_http_fixtures import token
    from django.db import DatabaseError
    from test_core_erasure import begin

    first = api(
        "workspace",
        "deletions",
        body={"confirmation": "delete"},
        idem_header="owner-shared-key-0001",
    )
    assert first.status_code == 202

    unknown_cred = token(http_signer, world[0].issuer, "unknown-subject-probe")
    probe = api(
        "workspace",
        "deletions",
        body={"confirmation": "delete"},
        idem_header="owner-shared-key-0001",
        credential=unknown_cred,
    )
    assert probe.status_code == 403
    assert probe.json()["type"] == "https://kodera.io/problems/identity-unknown"

    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT pg_get_functiondef('public.e2ee_organisation_inventory(uuid)'::regprocedure)"
        )
        saved_fn = cursor.fetchone()[0]
        cursor.execute(
            "SELECT pg_get_functiondef('public.privacy_begin_erasure(uuid,uuid,text,text,timestamptz,uuid)'::regprocedure)"
        )
        saved_begin = cursor.fetchone()[0]
    try:
        with (
            pytest.raises(DatabaseError, match="e2ee erasure inventory unavailable"),
            transaction.atomic(),
        ):
            with connection.cursor() as cursor:
                cursor.execute("DROP FUNCTION public.e2ee_organisation_inventory(uuid)")
                cursor.execute(
                    saved_begin.replace(
                        "inventory:=inventory||public.e2ee_organisation_inventory(p_org);\n", ""
                    )
                )
            begin(world[0])
    finally:
        with connection.cursor() as cursor:
            cursor.execute(saved_fn)
            cursor.execute(saved_begin)

    assert advance_workspace_deletion(UUID(first.json()["id"]))
    for post_cutoff_key in ("owner-shared-key-0001", "absent-shared-key-0002"):
        post_probe = api(
            "workspace",
            "deletions",
            body={"confirmation": "delete"},
            idem_header=post_cutoff_key,
            credential=unknown_cred,
        )
        assert post_probe.status_code == 403
        assert post_probe.json()["type"] == "https://kodera.io/problems/identity-unknown"

    WorkspaceDeletionRequest.objects.filter(idempotency_key="owner-shared-key-0001").update(
        authorization_sha256="0" * 64
    )
    forged_unknown = api(
        "workspace",
        "deletions",
        body={"confirmation": "delete"},
        idem_header="owner-shared-key-0001",
        credential=unknown_cred,
    )
    assert forged_unknown.status_code == 403
    assert forged_unknown.json()["type"] == "https://kodera.io/problems/identity-unknown"
    assert (
        api(
            "workspace",
            "deletions",
            body={"confirmation": "delete"},
            idem_header="owner-shared-key-0001",
        ).status_code
        == 409
    )
