"""Workspace isolation and resumable lifecycle regression tests on PostgreSQL."""

import json
from datetime import timedelta
from io import StringIO
from unittest.mock import Mock
from uuid import uuid4

import pytest
from django.core.management import call_command
from django.db import connection, transaction
from django.test import RequestFactory
from test_privacy_api import (
    frozen_clock as frozen_clock,
    http_signer as http_signer,
    world as world,
)
from test_workspace_lifecycle_and_finops_guard import matrix_scope

from apps.identity.models import Identity, User
from apps.orgs.activity import touch_matrix_workspace_activity
from apps.orgs.erasure_services import database_now, purge_core
from apps.orgs.lifecycle_models import ObjectErasureProgress, OpsWebhookDelivery, WorkspaceActivity
from apps.orgs.models import Membership, Organisation, SlugReservation
from apps.orgs.privacy_models import PrivacyErasure
from apps.workspaces.models import Channel, Workspace
from core.api.idempotency import StoredResponse, respond_once
from core.idempotency.models import IdempotencyRecord

pytestmark = pytest.mark.django_db(transaction=True)
ISSUER = "https://auth.example.test/realms/community"


def workspace(slug, *, community=False):
    with transaction.atomic():
        org = Organisation.objects.create(
            slug=slug,
            realm="community",
            issuer=ISSUER,
            name="Example",
            state="active",
            shared_realm=not community,
            is_default_community=community,
            plan_tier="community" if community else "freemium_pme",
        )
        SlugReservation.objects.create(
            organisation=org,
            slug=slug,
            namespace="organisation",
            state="permanent",
            protected_at=database_now(),
        )
        user = User.objects.create(email=f"{uuid4()}@example.test")
        identity = Identity.objects.create(
            user=user,
            organisation=org,
            issuer=ISSUER,
            realm="community",
            subject=str(uuid4()),
            email=user.email,
        )
        member = Membership.objects.create(
            organisation=org,
            user=user,
            role="org_owner",
            state="active",
            accepted_at=database_now(),
        )
        ws = Workspace.objects.create(organisation=org)
    return org, ws, member, identity


def cutoff(org, identity):
    request_id = uuid4()
    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT privacy_workspace_cutoff(%s,%s,'DEL-400',%s,clock_timestamp(),%s)",
            [request_id, org.id, "a" * 64, identity.id],
        )
    return PrivacyErasure.objects.get(pk=request_id)


def post(org, path, key, *, location=None, body=b'{"saved":true}', subject="same-shared-person"):
    request = RequestFactory().post(
        path, data=b"{}", content_type="application/json", HTTP_IDEMPOTENCY_KEY=key
    )
    return respond_once(
        request,
        issuer=org.issuer,
        subject=subject,
        request_id=str(uuid4()),
        handler=lambda: StoredResponse(201, body, "application/json", location=location),
    )


def test_shared_issuer_cutoff_and_core_purge_preserve_sibling_and_community_replays():
    a, ws_a, member, identity = workspace("round-four-a")
    b, ws_b, _, _ = workspace("round-four-b")
    community, _, _, _ = workspace("community", community=True)
    from apps.docs.models import Collection, Document

    channel = Channel.objects.create(workspace=ws_a, kind="text", name="One", position=0)
    doc = Document.objects.create(workspace=ws_a, creator=member, title="One", markdown="text")
    collection = Collection.objects.create(workspace=ws_a, creator=member, title="One")
    # Every routing style, plus global creation Location and response bindings.
    paths = [
        f"/api/v1/organisations/{a.id}/workspace/calendar/events",
        f"/api/v1/orgs/{a.slug}/settings",
        f"/api/v1/workspaces/{ws_a.id}/channels",
        f"/api/v1/channels/{channel.id}/ai",
        f"/api/v1/documents/{doc.id}/collab-session",
        f"/api/v1/collections/{collection.id}/query",
        f"/api/v1/organisations/{a.id}/confidential/rooms",
        f"/api/v1/organisations/{a.id}/workspace/attachments/uploads",
    ]
    for path in paths:
        assert post(a, path, "target-existing-0001").status_code == 201
    assert (
        post(
            a,
            "/api/v1/workspaces",
            "creation-location-01",
            location=f"/api/v1/organisations/{a.id}",
        ).status_code
        == 201
    )
    assert (
        post(
            a,
            "/api/v1/workspaces/self-serve",
            "creation-body-00001",
            body=json.dumps({"organisation_id": str(a.id)}).encode(),
        ).status_code
        == 201
    )
    assert (
        post(
            a,
            "/api/v1/workspaces/instant-claim",
            "creation-workspace-01",
            body=json.dumps({"workspaceId": str(ws_a.id)}).encode(),
        ).status_code
        == 201
    )
    sibling = f"/api/v1/organisations/{b.id}/workspace/channels"
    public = f"/api/v1/organisations/{community.id}/workspace/channels"
    # Use the erased workspace's principal too: it must remain usable elsewhere.
    subject = identity.subject
    assert post(b, sibling, "sibling-existing-01", subject=subject).status_code == 201
    assert post(community, public, "community-existing1", subject=subject).status_code == 201
    journal = cutoff(a, identity)
    for phase in ("cutoff", "purged"):
        if phase == "purged":
            counts = purge_core(journal.id)
            assert counts["idempotency_records"] == len(paths) + 3
            assert not Document.objects.filter(pk=doc.id).exists()
            assert not Collection.objects.filter(pk=collection.id).exists()
            assert Workspace.objects.filter(pk=ws_b.id).exists()
            assert IdempotencyRecord.objects.count() == 4
        for path in paths:
            assert post(a, path, f"target-after-{phase}-01").status_code == 403
        for org, path, existing in (
            (b, sibling, "sibling-existing-01"),
            (community, public, "community-existing1"),
        ):
            replay = post(org, path, existing, subject=subject)
            assert replay.status_code == 201 and replay["Idempotency-Replayed"] == "true"
            assert post(org, path, f"fresh-after-{phase}-01", subject=subject).status_code == 201


@pytest.mark.parametrize("wrong", ["channel", "organisation", "room"])
def test_matrix_activity_requires_consistent_room_and_workspace_binding(wrong):
    from apps.workspaces.models import PartnerChannelAgreement

    host, _, _, _ = workspace("community", community=True)
    org, ws, _, _ = workspace("round-four-active")
    channel = Channel.objects.create(
        workspace=ws, kind="text", name="Active", position=0, lifecycle="active"
    )
    kwargs = {
        "channel_id": str(channel.id),
        "room_id": "!room:example.test",
        "organisation_id": str(org.id),
    }
    if wrong == "organisation":
        kwargs["organisation_id"] = str(host.id)
    if wrong == "channel":
        kwargs["channel_id"] = str(uuid4())
    if wrong == "room":
        # An existing persisted mapping must override even a signed policy hint.
        from unittest.mock import patch

        with patch.object(PartnerChannelAgreement.objects, "filter") as lookup:
            lookup.return_value.exclude.return_value.exists.return_value = True
            touch_matrix_workspace_activity(host.id, **kwargs)
    else:
        touch_matrix_workspace_activity(host.id, **kwargs)
    assert not WorkspaceActivity.objects.filter(pk=org.id).exists()


def test_production_community_host_flags_credit_hosted_channel():
    host, _, _, _ = workspace("community", community=True)
    org, ws, _, _ = workspace("round-four-active")
    channel = Channel.objects.create(
        workspace=ws, kind="text", name="Active", position=0, lifecycle="active"
    )
    assert host.is_default_community and not host.shared_realm
    touch_matrix_workspace_activity(
        host.id,
        channel_id=str(channel.id),
        room_id="!room:example.test",
        organisation_id=str(org.id),
    )
    assert WorkspaceActivity.objects.filter(pk=org.id).exists()
    assert not WorkspaceActivity.objects.filter(pk=host.id).exists()


@pytest.mark.parametrize("fault", ["organisation", "authority"])
def test_policy_from_another_workspace_never_qualifies_for_matrix_purge(world, fault):
    from apps.orgs.matrix_erasure import MatrixErasureHoldError, MatrixWorkspaceErasureAdapter

    org, channel, scope = matrix_scope(world)
    agent = "@agent:example.test"
    remote = Mock(server_name="example.test")
    remote.resolve_for_erasure.return_value = "!peer:example.test"
    remote.erasure_request.side_effect = [
        (200, {} if fault == "authority" else {"user_id": agent}),
        (
            200,
            {
                "state": [
                    {"type": "m.room.create", "sender": agent, "content": {"m.federate": False}},
                    {
                        "type": "io.kodera.room.policy",
                        "sender": agent,
                        "content": {"channel_id": str(channel.id), "organisation_id": str(uuid4())},
                    },
                ]
            },
        ),
    ]
    with pytest.raises(MatrixErasureHoldError, match="unverifiable"):
        MatrixWorkspaceErasureAdapter(remote, org.issuer).erase_and_verify(scope)
    assert not any(call.args[0] == "DELETE" for call in remote.erasure_request.call_args_list)


def test_later_inserted_webhook_event_cannot_bypass_destination_cooldown(settings, monkeypatch):
    from apps.orgs.management.commands import run_ops_webhooks
    from apps.orgs.ops_events import enqueue_event

    org, _, _, _ = workspace("round-four-ops")
    settings.KODERA_OPS_DISCORD_WEBHOOK_URL = (
        "https://discord.com/api/webhooks/12345678901234567/" + "a" * 30
    )
    with transaction.atomic():
        enqueue_event("workspace.created", org.id, dedup_key=f"workspace.created:{org.id}:first")
    response = Mock(status=429)
    response.getheader.return_value = "60"
    send = Mock(return_value=(Mock(), response))
    monkeypatch.setattr(run_ops_webhooks.outbound, "request", send)
    call_command("run_ops_webhooks", "--once", stdout=StringIO())
    assert send.call_count == 1
    with transaction.atomic():
        enqueue_event(
            "workspace.created", org.id, dedup_key=f"workspace.created:{org.id}:brand-new"
        )
    call_command("run_ops_webhooks", "--once", stdout=StringIO())
    assert send.call_count == 1
    assert OpsWebhookDelivery.objects.get(dedup_key__endswith=":brand-new").attempts == 0
    # The admission predicate uses the database clock, independent of Python time.
    expired = database_now() - timedelta(seconds=1)
    OpsWebhookDelivery.objects.update(throttled_until=expired, next_attempt_at=expired)
    response.status = 204
    call_command("run_ops_webhooks", "--once", stdout=StringIO())
    assert send.call_count == 3


def test_object_inventory_progress_survives_deadline_and_new_adapter_instances(monkeypatch):
    from apps.media.models import Attachment
    from apps.orgs import object_erasure
    from apps.orgs.erasure_services import ErasureScope

    org, ws, member, identity = workspace("round-four-objects")
    for _ in range(27):
        Attachment.objects.create(
            organisation=org,
            uploader=member,
            filename="file.txt",
            content_type="text/plain",
            size_bytes=1,
            sha256="a" * 64,
            upload_expires_at=database_now() - timedelta(seconds=601),
        )
    journal = cutoff(org, identity)
    scope = ErasureScope(journal.id, org.id, journal.cutoff_at, journal.inventory)
    clock = [0.0]
    monkeypatch.setattr(object_erasure.time, "monotonic", lambda: clock[0])
    calls = []

    def delete(key, *, deadline):
        assert not connection.in_atomic_block
        if clock[0] + 1 > deadline:
            raise object_erasure.ObjectErasureBudgetError("Object erasure deadline exhausted")
        clock[0] += 1
        calls.append(key)
        return {"deleted": True}

    sweep = Mock()
    monkeypatch.setattr(object_erasure, "sweep_attachment_prefix", sweep)
    for _ in range(4):
        adapter = object_erasure.ObjectWorkspaceErasureAdapter(
            deleter=delete,
            deadline=clock[0] + 10.5,
            upload_drain=object_erasure.BoundedStreamUploadDrainVerifier(
                max_stream_duration=timedelta(seconds=300),
                has_in_flight_uploads=object_erasure.has_in_flight_uploads,
            ),
        )
        try:
            proof = adapter.erase_and_verify(scope)
        except object_erasure.ObjectErasureBudgetError:
            assert not sweep.called
            assert ObjectErasureProgress.objects.get(pk=journal.id).last_deleted_key == calls[-1]
        else:
            assert adapter.verify_proof(scope, proof)
            sweep.assert_called_once()
            break
    else:
        pytest.fail("bounded passes failed to reach the inventory tail")
    assert len(calls) == len(set(calls)) == 27


def test_every_organisation_route_resolves_workspace_scope():
    import re

    from django.urls import URLResolver, get_resolver

    org, _, _, _ = workspace("round-four-routes")
    paths = []

    def walk(patterns, prefix=""):
        for pattern in patterns:
            route = prefix + str(pattern.pattern)
            if isinstance(pattern, URLResolver):
                walk(pattern.url_patterns, route)
            elif "<uuid:organisation_id>" in route:
                route = route.replace("<uuid:organisation_id>", str(org.id))
                paths.append("/" + re.sub(r"<[^>]+>", str(uuid4()), route))

    walk(get_resolver("config.customer_urls").url_patterns)
    assert len(paths) > 100
    with connection.cursor() as cursor:
        for path in paths:
            cursor.execute(
                "SELECT public.idempotency_target_orgs(%s,'shared-person',%s,NULL,''::bytea)",
                [org.issuer, path],
            )
            assert org.id in {row[0] for row in cursor.fetchall()}, path


@pytest.mark.parametrize("verifier", ["drain", "replica"])
def test_remote_object_verifiers_receive_deadline_outside_journal_lock(monkeypatch, verifier):
    from apps.media.models import Attachment
    from apps.orgs import object_erasure
    from apps.orgs.erasure_services import ErasureScope

    org, _, member, identity = workspace("round-four-budget")
    Attachment.objects.create(
        organisation=org,
        uploader=member,
        filename="file.txt",
        content_type="text/plain",
        size_bytes=1,
        sha256="a" * 64,
        upload_expires_at=database_now() - timedelta(seconds=601),
    )
    journal = cutoff(org, identity)
    scope = ErasureScope(journal.id, org.id, journal.cutoff_at, journal.inventory)
    clock = [1.0]
    monkeypatch.setattr(object_erasure.time, "monotonic", lambda: clock[0])
    observed = []

    def slow(*args, deadline):
        assert not connection.in_atomic_block
        observed.append(deadline)
        clock[0] = deadline
        return "a" * 64

    drain = object_erasure.BoundedStreamUploadDrainVerifier(
        max_stream_duration=timedelta(seconds=300),
        has_in_flight_uploads=object_erasure.has_in_flight_uploads,
    )
    delete, sweep = Mock(return_value={"deleted": True}), Mock()
    monkeypatch.setattr(object_erasure, "sweep_attachment_prefix", sweep)
    adapter = object_erasure.ObjectWorkspaceErasureAdapter(
        deadline=4.0,
        deleter=delete,
        upload_drain=Mock(verify_drained=slow) if verifier == "drain" else drain,
        replicas=Mock(verify_absent=slow) if verifier == "replica" else None,
    )
    with pytest.raises(object_erasure.ObjectErasureBudgetError, match="deadline"):
        adapter.erase_and_verify(scope)
    assert observed == [4.0]
    if verifier == "drain":
        delete.assert_not_called()
        sweep.assert_not_called()
    else:
        delete.assert_called_once()
        sweep.assert_called_once()
    assert not adapter._verified


def test_api_role_cannot_forge_resource_tombstones_progress_or_destination_cooldown():
    from test_intake_writer_role import acting_as, refused
    from test_workspace_writer_role import _role

    roles = _role()
    role = next(roles)
    try:
        with acting_as(role), transaction.atomic():
            assert refused("SELECT * FROM public.idempotency_erasure_resource") == "42501"
            assert (
                refused(
                    "INSERT INTO public.idempotency_erasure_resource VALUES(gen_random_uuid(),'workspaces/forged')"
                )
                == "42501"
            )
            assert refused("SELECT * FROM public.orgs_objecterasureprogress") == "42501"
            assert (
                refused("UPDATE public.orgs_opswebhookdelivery SET throttled_until=now()")
                == "42501"
            )
    finally:
        next(roles, None)


def test_real_channel_posts_replay_and_commit_in_shared_peers_after_cutoff_and_purge(
    settings, http_signer, frozen_clock
):
    from customer_http_fixtures import configure, token, trust_entry
    from django.test import Client

    from apps.workspaces.models import ResourcePolicy

    a, a_ws, _, a_identity = workspace("round-four-http-a")
    b, b_ws, _, b_identity = workspace("round-four-http-b")
    host, host_ws, _, host_identity = workspace("community", community=True)
    for ws in (a_ws, b_ws, host_ws):
        policy = ResourcePolicy.objects.create(workspace=ws, visibility="organisation")
        Workspace.objects.filter(pk=ws.id).update(default_policy=policy)
    configure(settings, [trust_entry(http_signer, ISSUER)])
    settings.KODERA_DEFAULT_COMMUNITY_ISSUER = ISSUER
    client = Client()

    def create(org, identity, key, name):
        return client.post(
            f"/api/v1/organisations/{org.id}/workspace/channels",
            data=json.dumps({"category_id": None, "kind": "text", "name": name}),
            content_type="application/json",
            HTTP_IDEMPOTENCY_KEY=key,
            HTTP_AUTHORIZATION="Bearer " + token(http_signer, ISSUER, identity.subject),
        )

    originals = []
    for org, identity in ((a, a_identity), (b, b_identity), (host, host_identity)):
        response = create(org, identity, "real-channel-existing1", "existing")
        assert response.status_code == 201, response.content
        originals.append(response.json()["id"])
    journal = cutoff(a, a_identity)
    for phase in ("cutoff", "purged"):
        if phase == "purged":
            purge_core(journal.id)
            assert not IdempotencyRecord.objects.filter(path__contains=str(a.id)).exists()
        assert create(a, a_identity, "target-refused-0001", "refused").status_code == 403
        for (org, identity), original in zip(
            ((b, b_identity), (host, host_identity)), originals[1:], strict=True
        ):
            replay = create(org, identity, "real-channel-existing1", "existing")
            assert replay.status_code == 201, replay.content
            assert replay["Idempotency-Replayed"] == "true"
            assert replay.json()["id"] == original
            fresh = create(org, identity, f"fresh-channel-{phase}-01", phase)
            assert fresh.status_code == 201, fresh.content
            assert Channel.objects.filter(pk=fresh.json()["id"]).exists()


def test_outer_workspace_scope_wins_over_foreign_nested_resource_ids():
    from apps.docs.models import Document

    a, ws_a, member_a, _ = workspace("round-four-outer-a")
    b, _, _, _ = workspace("round-four-outer-b")
    doc = Document.objects.create(
        workspace=ws_a, creator=member_a, title="Private", markdown="body"
    )
    with connection.cursor() as cursor:
        for path in (
            f"/api/v1/organisations/{b.id}/workspace/documents/{doc.id}/collab-session",
            f"/api/v1/orgs/{b.slug}/documents/{doc.id}",
        ):
            cursor.execute(
                "SELECT public.idempotency_target_orgs(%s,'shared-person',%s,%s,''::bytea)",
                [ISSUER, path, f"/api/v1/documents/{doc.id}"],
            )
            assert {r[0] for r in cursor.fetchall()} == {b.id}


def test_public_booking_and_calendar_resource_paths_keep_erasure_scope_after_core_purge():
    from apps.calendar.models import BookingPage, CalendarEvent

    org, ws, member, identity = workspace("round-four-calendar")
    peer, peer_ws, peer_member, _ = workspace("round-four-cal-peer")
    page = BookingPage.objects.create(
        organisation=org,
        workspace=ws,
        host_membership=member,
        slug="round-four-booking",
        title="Book",
    )
    other = BookingPage.objects.create(
        organisation=peer,
        workspace=peer_ws,
        host_membership=peer_member,
        slug="round-four-peer",
        title="Peer",
    )
    event = CalendarEvent.objects.create(
        organisation=org,
        workspace=ws,
        organizer_membership=member,
        uid="round-four-event",
        title="Event",
        starts_at=database_now(),
        ends_at=database_now() + timedelta(hours=1),
    )
    paths = [
        f"/api/v1/booking/{page.slug}/reservations",
        f"/api/v1/calendar/events/{event.id}/actions/update",
        f"/api/v1/events/{event.id}/actions/update",
    ]
    for path in paths:
        assert post(org, path, "calendar-existing-0001").status_code == 201
    peer_path = f"/api/v1/booking/{other.slug}/reservations"
    assert post(peer, peer_path, "calendar-existing-0001").status_code == 201
    journal = cutoff(org, identity)
    counts = purge_core(journal.id)
    assert counts["idempotency_records"] == len(paths)
    for path in paths:
        assert post(org, path, "calendar-refused-0001").status_code == 403
    response = post(peer, peer_path, "calendar-existing-0001")
    assert response.status_code == 201 and response["Idempotency-Replayed"] == "true"


def test_released_slug_tombstone_cannot_block_its_new_workspace_owner():
    org, _, _, identity = workspace("round-four-reused")
    path = f"/api/v1/orgs/{org.slug}/settings"
    assert post(org, path, "old-slug-owner-0001").status_code == 201
    journal = cutoff(org, identity)
    purge_core(journal.id)
    replacement, _, _, _ = workspace("round-four-reused")
    assert replacement.id != org.id
    response = post(replacement, path, "new-slug-owner-0001")
    assert response.status_code == 201
    replay = post(replacement, path, "new-slug-owner-0001")
    assert replay.status_code == 201 and replay["Idempotency-Replayed"] == "true"
