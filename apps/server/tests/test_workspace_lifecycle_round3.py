"""Regression cases for deletion authority, isolation and bounded lifecycle workers."""

import hashlib
from datetime import timedelta
from io import StringIO
from unittest.mock import Mock
from uuid import uuid4

import pytest
from django.core.management import call_command
from django.db import IntegrityError, connection, transaction
from test_intake_writer_role import acting_as, refused
from test_privacy_api import (
    api as api,
    frozen_clock as frozen_clock,
    http_signer as http_signer,
    world as world,
)
from test_workspace_lifecycle_and_finops_guard import (
    boost,
    matrix_scope,
    old_activity,
    set_delivery_state,
    shared,
)
from test_workspace_writer_role import _role

from apps.orgs.erasure_services import database_now
from apps.orgs.lifecycle_models import OpsWebhookDelivery, WorkspaceActivity
from apps.orgs.management.commands.reap_inactive_freemium_workspaces import reap_one
from apps.orgs.models import Organisation
from apps.orgs.privacy_models import PrivacyErasure
from apps.tenancy.models import Tenant

pytestmark = pytest.mark.django_db(transaction=True)


def peer_workspace(world):
    from apps.orgs.models import Membership, SlugReservation
    from apps.workspaces.models import Workspace

    org = world[0]
    with transaction.atomic():
        peer = Organisation.objects.create(
            slug="synthetic-peer",
            realm=org.realm,
            name="Peer",
            state="active",
            issuer=org.issuer,
            shared_realm=True,
            plan_tier="freemium_pme",
        )
        SlugReservation.objects.create(
            organisation=peer,
            slug=peer.slug,
            namespace="organisation",
            state="permanent",
            protected_at=database_now(),
        )
        Membership.objects.create(
            organisation=peer,
            user_id=world[2][0].user_id,
            role="org_owner",
            state="active",
            accepted_at=database_now(),
        )
        return peer, Workspace.objects.create(organisation=peer)


def test_legacy_retirement_prefix_can_update_authority_and_cut_off(world):
    org = shared(world)
    tenant = Tenant.objects.get(organisation_id=org.id)
    with transaction.atomic(), connection.cursor() as cursor:
        for table in ("orgs_organisation", "tenancy_tenant", "orgs_slugreservation"):
            cursor.execute(f"ALTER TABLE {table} DISABLE TRIGGER USER")  # noqa: S608 - fixed tables
        try:
            Organisation.objects.filter(pk=org.id).update(slug="ret-sales")
            from apps.orgs.models import SlugReservation

            SlugReservation.objects.filter(organisation_id=org.id).update(slug="ret-sales")
            Tenant.objects.filter(pk=tenant.id).update(slug="ret-sales")
        finally:
            for table in ("orgs_organisation", "tenancy_tenant", "orgs_slugreservation"):
                cursor.execute(f"ALTER TABLE {table} ENABLE TRIGGER USER")  # noqa: S608 - fixed tables
    Organisation.objects.filter(pk=org.id).update(authority_revision=org.authority_revision + 1)
    Tenant.objects.filter(pk=tenant.id).update(updated_at=database_now())
    old_activity(org, days=40, warned=True)
    assert reap_one(org.id) == "cutoff"
    assert PrivacyErasure.objects.get(organisation_reference=org.id).status == "cutoff"


def test_other_tenant_reserved_recovery_never_holds_this_workspace(world, api):
    from apps.billing.models import CreatorConnectAccount

    org = shared(world)
    peer, workspace = peer_workspace(world)
    CreatorConnectAccount.objects.create(
        organisation=peer,
        workspace=workspace,
        operation_idempotency_key="reserved-peer-0001",
        seller_legal_name="Synthetic Seller",
        tax_residence_country="FR",
        negative_balance_minor=100,
        reserved_recovery_minor=100,
    )
    old_activity(org, days=40, warned=True)
    assert api("workspace", "deletions", body={"confirmation": "delete"}).status_code == 202
    assert reap_one(org.id) == "cutoff"


@pytest.mark.parametrize("state", ["draft", "issued", "countersigned", "invoiced"])
def test_enterprise_purchase_order_holds_even_without_core_invoice(world, api, state):
    org = shared(world)
    try:
        with connection.cursor() as cursor:
            cursor.execute(
                """INSERT INTO ee_billing_purchase_orders
            (po_id,po_number,organisation_id,customer_po_reference,plan_code,billing_months,
            committed_seats,committed_storage_gb,subtotal_excl_vat_minor,vat_rate_bps,vat_amount_minor,
            total_incl_vat_minor,estimated_cogs_minor,gross_margin_bps,currency,state,created_at,expires_at,countersigned_at)
            VALUES (%s,%s,%s,'synthetic-ref','enterprise',12,10,10,100,2000,20,120,10,9000,'EUR',%s,now(),now()+interval '30 days',now())""",
                [uuid4().hex, uuid4().hex, str(org.id), state],
            )
        assert api("workspace", "deletions", body={"confirmation": "delete"}).status_code == 409
        old_activity(org, days=40, warned=True)
        assert reap_one(org.id) == "skipped"
    finally:
        with connection.cursor() as cursor:
            cursor.execute("TRUNCATE TABLE ee_billing_purchase_orders CASCADE")


def test_final_commercial_conflict_is_replayed_after_hold_clears(world, api):
    grant = boost(world)
    first = api("workspace", "deletions", body={"confirmation": "delete"})
    assert first.status_code == 409
    grant.state = "cancelled"
    grant.save(update_fields=["state"])
    replay = api("workspace", "deletions", body={"confirmation": "delete"})
    assert replay.status_code == 409 and replay["Idempotency-Replayed"] == "true"
    assert replay.content == first.content
    assert (
        api(
            "workspace",
            "deletions",
            body={"confirmation": "delete"},
            idem_header="fresh-request-00000001",
        ).status_code
        == 202
    )


@pytest.mark.parametrize("minutes,expected", [(30, "skipped"), (61, "cutoff")])
def test_cutoff_allows_for_hourly_activity_coalescing(world, minutes, expected):
    org = shared(world)
    old_activity(org, days=30, warned=True)
    last = database_now() - timedelta(days=30, minutes=minutes)
    WorkspaceActivity.objects.filter(pk=org.id).update(
        last_activity_at=last, warning_cycle_activity_at=last
    )
    assert reap_one(org.id) == expected


def test_one_bounced_owner_does_not_resend_successful_warning_or_block_cutoff(world, settings):
    from apps.orgs.models import Membership
    from apps.outbox.models import OutboxDelivery

    settings.KODERA_OUTBOX_SEAL_KEY = hashlib.sha256(b"round-three-seal").digest()
    org = shared(world)
    Membership.objects.filter(pk=world[2][1].id).update(role="org_owner")
    activity = old_activity(org, days=40)
    assert reap_one(org.id) == "warned"
    activity.refresh_from_db()
    ids = activity.warning_delivery_ids
    assert len(ids) == 2
    set_delivery_state(ids[0], state="failed", age_days=8)
    set_delivery_state(ids[1], state="succeeded", age_days=8)
    WorkspaceActivity.objects.filter(pk=org.id).update(
        inactivity_warning_sent_at=database_now() - timedelta(days=8)
    )
    assert reap_one(org.id) == "cutoff"
    assert OutboxDelivery.objects.filter(pk__in=ids).count() == 2


def test_reaper_takes_advisory_lock_before_activity_attempt_row(world, settings):
    settings.KODERA_OUTBOX_SEAL_KEY = hashlib.sha256(b"round-three-seal").digest()
    org = shared(world)
    old_activity(org, days=24)
    queries = []

    def capture(execute, sql, params, many, context):
        queries.append(sql)
        return execute(sql, params, many, context)

    with connection.execute_wrapper(capture):
        reap_one(org.id)
    advisory = next(i for i, q in enumerate(queries) if "pg_advisory_xact_lock(" in q)
    writes = [i for i, q in enumerate(queries) if q.startswith('UPDATE "orgs_workspaceactivity"')]
    assert writes and advisory < min(writes)


@pytest.mark.parametrize("fault", ["creator", "channel"])
def test_rebound_unowned_alias_is_never_adopted_or_purged(world, fault):
    from apps.orgs.lifecycle_models import MatrixErasureRoom
    from apps.orgs.matrix_erasure import MatrixErasureHoldError, MatrixWorkspaceErasureAdapter

    org, channel, scope = matrix_scope(world)
    agent = "@kodera-agent:community.example.test"
    remote = Mock(server_name="community.example.test")
    remote.resolve_for_erasure.return_value = "!foreign:community.example.test"
    remote.erasure_request.side_effect = [
        (200, {"user_id": agent}),
        (
            200,
            {
                "state": [
                    {
                        "type": "m.room.create",
                        "sender": "@foreign:community.example.test"
                        if fault == "creator"
                        else agent,
                        "content": {"m.federate": False},
                    },
                    {
                        "type": "io.kodera.room.policy",
                        "sender": agent,
                        "content": {
                            "channel_id": str(uuid4()) if fault == "channel" else str(channel.id)
                        },
                    },
                ]
            },
        ),
    ]
    with pytest.raises(MatrixErasureHoldError, match="ownership"):
        MatrixWorkspaceErasureAdapter(remote, org.issuer).erase_and_verify(scope)
    assert not MatrixErasureRoom.objects.get(erasure_id=scope.request_id).room_id
    assert all(c.args[0] != "DELETE" for c in remote.erasure_request.call_args_list)


def test_shared_sibling_credential_cannot_credit_target_channel(world, monkeypatch):
    from apps.engine_intents import services
    from apps.workspaces import bridges
    from apps.workspaces.models import Channel

    org = shared(world)
    peer, workspace = peer_workspace(world)
    channel = Channel.objects.create(
        workspace=workspace, kind="text", name="Peer", position=0, lifecycle="active"
    )
    monkeypatch.setattr(services, "authenticate", Mock(return_value=Mock(organisation_id=org.id)))
    monkeypatch.setattr(bridges, "matrix_authority", Mock(return_value={"allowed": True}))
    services.channel_authority(
        token="synthetic",
        room_id="!peer:example.test",
        channel_id=str(channel.id),
        organisation_id=str(peer.id),
        user_id="@person:example.test",
        action="event",
    )
    assert not WorkspaceActivity.objects.exists()


def test_api_event_grants_and_initial_state_cannot_suppress_operator_delivery(world):
    from apps.orgs.ops_events import enqueue_created

    role_gen = _role()
    role = next(role_gen)
    try:
        with acting_as(role), transaction.atomic():
            enqueue_created(world[0].id)
            org = world[0].id
            payload = f"jsonb_build_object('event_type','workspace.created','organisation_id','{org}','plan_tier','freemium_pme','shared_realm',true)"
            assert (
                refused(
                    f"INSERT INTO orgs_opswebhookdelivery(id,event_type,dedup_key,organisation_id,payload,status) VALUES(gen_random_uuid(),'workspace.created','workspace.created:{org}:terminal','{org}',{payload},'sent')"
                )
                == "42501"
            )  # noqa: S608 - synthetic UUID
            deleted = payload.replace("'workspace.created'", "'workspace.deleted'")
            assert (
                refused(
                    f"INSERT INTO orgs_opswebhookdelivery(id,event_type,dedup_key,organisation_id,payload) VALUES(gen_random_uuid(),'workspace.deleted','workspace.deleted:{org}','{org}',{deleted})"
                )
                == "23514"
            )  # noqa: S608 - synthetic UUID
            assert (
                refused(
                    f"INSERT INTO orgs_opswebhookdelivery(id,event_type,dedup_key,organisation_id,payload) VALUES(gen_random_uuid(),'workspace.created','workspace.deleted:{org}','{org}',{payload})"
                )
                == "23514"
            )  # noqa: S608 - synthetic UUID
    finally:
        next(role_gen, None)
    with pytest.raises(IntegrityError), transaction.atomic():
        OpsWebhookDelivery.objects.create(
            event_type="workspace.created",
            dedup_key=f"workspace.created:{world[0].id}:terminal",
            organisation_id=world[0].id,
            payload=OpsWebhookDelivery.objects.first().payload,
            status="sent",
        )


def test_destination_throttle_defers_fresh_events_without_spending_attempts(
    world, settings, monkeypatch
):
    from apps.orgs.management.commands import run_ops_webhooks
    from apps.orgs.ops_events import enqueue_event

    settings.KODERA_OPS_DISCORD_WEBHOOK_URL = (
        "https://discord.com/api/webhooks/12345678901234567/" + "a" * 30
    )
    with transaction.atomic():
        for n in range(3):
            enqueue_event(
                "workspace.created", world[0].id, dedup_key=f"workspace.created:{world[0].id}:{n}"
            )
    response = Mock(status=429)
    response.getheader.return_value = "120"
    send = Mock(return_value=(Mock(), response))
    monkeypatch.setattr(run_ops_webhooks.outbound, "request", send)
    call_command("run_ops_webhooks", "--once", stdout=StringIO())
    assert send.call_count == 1
    assert sorted(OpsWebhookDelivery.objects.values_list("attempts", flat=True)) == [0, 0, 1]
    # Only the claimed row changes. The destination fence defers its untouched peers.
    assert (
        OpsWebhookDelivery.objects.filter(
            attempts=0, next_attempt_at__lt=database_now() + timedelta(seconds=119)
        ).count()
        == 2
    )
    assert (
        OpsWebhookDelivery.objects.filter(
            throttled_until__gt=database_now() + timedelta(seconds=119)
        ).count()
        == 1
    )
    call_command("run_ops_webhooks", "--once", stdout=StringIO())
    assert send.call_count == 1


def test_migrator_lifecycle_commands_run_without_tenant_agent(world, settings, monkeypatch):
    import importlib.abc
    import sys

    class BlockTenantAgent(importlib.abc.MetaPathFinder):
        def find_spec(self, fullname, path=None, target=None):
            if fullname == "tenant_agent" or fullname.startswith("tenant_agent."):
                raise ModuleNotFoundError(fullname)
            return None

    # Remove cached modules too: a merely cached import would hide the image defect.
    hidden = {
        name: module
        for name, module in sys.modules.items()
        if name == "tenant_agent" or name.startswith("tenant_agent.")
    }
    for name in hidden:
        monkeypatch.delitem(sys.modules, name)
    blocker = BlockTenantAgent()
    sys.meta_path.insert(0, blocker)
    try:
        from apps.orgs import lifecycle_erasure, matrix_erasure
        from apps.orgs.management.commands import (
            reap_inactive_freemium_workspaces,
            run_operator_schedule,
            run_ops_webhooks,
        )

        for module in (
            matrix_erasure,
            lifecycle_erasure,
            reap_inactive_freemium_workspaces,
            run_ops_webhooks,
            run_operator_schedule,
        ):
            importlib.reload(module)
        settings.KODERA_SYNAPSE_URL = "http://synapse.invalid"
        settings.KODERA_SYNAPSE_ADMIN_TOKEN = "synthetic"
        settings.KODERA_SYNAPSE_SERVER_NAME = "community.example.test"
        settings.KODERA_DEFAULT_COMMUNITY_ISSUER = world[0].issuer
        assert "matrix" not in lifecycle_erasure.configured_adapters()
        call_command("reap_inactive_freemium_workspaces", "--once", stdout=StringIO())
        call_command("run_ops_webhooks", "--once", stdout=StringIO())
        monkeypatch.setattr(run_operator_schedule, "call_command", lambda *args, **kwargs: None)
        call_command("run_operator_schedule", "--passes", "1", stdout=StringIO())
    finally:
        sys.meta_path.remove(blocker)


def test_internal_matrix_without_live_callback_never_infers_inactivity(world, settings):
    from apps.workspaces.models import Channel

    org = shared(world)
    Channel.objects.create(workspace=world[1], kind="text", name="Internal", position=0)
    old_activity(org, days=40, warned=True)
    settings.KODERA_GOVERNANCE_AUTHORITY_CONFIGURED = False
    assert reap_one(org.id) == "skipped"
    assert not PrivacyErasure.objects.exists()
    settings.KODERA_GOVERNANCE_AUTHORITY_CONFIGURED = True
    assert reap_one(org.id) == "cutoff"


def test_inactivity_cutoff_audit_uses_identity_instead_of_person_uuid(world):
    from apps.audit.models import AuditEvent
    from apps.identity.models import Identity

    org = shared(world)
    old_activity(org, days=40, warned=True)
    assert reap_one(org.id) == "cutoff"
    event = AuditEvent.objects.get(organisation_id=org.id, action="privacy.erasure_cutoff")
    assert event.actor_id in Identity.objects.filter(organisation_id=org.id).values_list(
        "id", flat=True
    )
    assert event.actor_id not in [member.user_id for member in world[2]]


def test_workspace_bootstrap_and_channel_access_count_authenticated_matrix_use(
    world, api, http_signer
):
    from customer_http_fixtures import token
    from django.test import Client

    from apps.workspaces.models import Channel, ResourcePolicy, Workspace

    org, workspace = world[:2]
    policy = ResourcePolicy.objects.create(workspace=workspace, visibility="organisation")
    Workspace.objects.filter(pk=workspace.id).update(default_policy=policy)
    channel = Channel.objects.create(workspace=workspace, kind="text", name="Internal", position=0)
    credential = token(http_signer, org.issuer, world[3][0].subject)
    client = Client()
    for suffix in ("", f"/channels/{channel.id}/access"):
        WorkspaceActivity.objects.filter(pk=org.id).update(
            last_activity_at=database_now() - timedelta(days=31)
        )
        response = client.get(
            f"/api/v1/organisations/{org.id}/workspace{suffix}",
            HTTP_AUTHORIZATION="Bearer " + credential,
        )
        assert response.status_code == 200, response.content
        assert WorkspaceActivity.objects.get(
            pk=org.id
        ).last_activity_at >= database_now() - timedelta(seconds=5)


def test_missing_enterprise_purchase_order_table_fails_closed(world):
    with transaction.atomic(), connection.cursor() as cursor:
        cursor.execute(
            "ALTER TABLE ee_billing_purchase_orders RENAME TO unavailable_purchase_orders"
        )
        try:
            cursor.execute("SELECT workspace_commercial_hold(%s,false)", [world[0].id])
            assert cursor.fetchone()[0] is True
        finally:
            cursor.execute(
                "ALTER TABLE unavailable_purchase_orders RENAME TO ee_billing_purchase_orders"
            )
