"""Shared authority, completion and provider recovery regressions on PostgreSQL."""

import json
from datetime import timedelta
from io import StringIO
from unittest.mock import Mock
from urllib.parse import parse_qs, urlsplit

import pytest
from django.core.management import call_command
from django.db import connection, transaction
from django.test import Client
from test_privacy_api import (
    frozen_clock as frozen_clock,
    http_signer as http_signer,
    world as world,
)
from test_workspace_lifecycle_round4 import cutoff, post, workspace

from apps.orgs.activity import touch_matrix_workspace_activity
from apps.orgs.erasure_services import advance_erasure, database_now, purge_core
from apps.orgs.lifecycle_models import MatrixErasureRoom, OpsWebhookDelivery, WorkspaceActivity
from apps.workspaces.models import Channel
from core.idempotency.models import IdempotencyRecord

pytestmark = pytest.mark.django_db(transaction=True)


def test_shared_realm_erasure_completes_with_same_principal_sibling_and_community_replays():
    from test_core_erasure import ControlledAdapter

    org, _, _, identity = workspace("round-five-complete")
    peer, _, _, _ = workspace("round-five-peer")
    host, _, _, _ = workspace("community", community=True)
    for target in (org, peer, host):
        assert (
            post(
                target,
                f"/api/v1/organisations/{target.id}/workspace/channels",
                "shared-completion-001",
                subject=identity.subject,
            ).status_code
            == 201
        )
    survivors = list(IdempotencyRecord.objects.exclude(path__contains=str(org.id)).values())
    journal = cutoff(org, identity)
    adapters = {d: ControlledAdapter(d) for d in journal.inventory["required_domains"]}
    assert advance_erasure(journal.id, adapters)["complete"]
    journal.refresh_from_db()
    identity.refresh_from_db()
    assert journal.status == "complete" and journal.completed_at
    assert identity.subject.startswith("erased:")
    assert list(IdempotencyRecord.objects.order_by("id").values()) == sorted(
        survivors, key=lambda row: row["id"]
    )


@pytest.mark.parametrize("organisation_hint", [True, False])
def test_sibling_shared_credential_cannot_refresh_another_workspace(organisation_hint):
    sibling, _, _, _ = workspace("round-five-sibling")
    org, ws, _, _ = workspace("round-five-target")
    channel = Channel.objects.create(
        workspace=ws, name="Audio", kind="audio", position=0, lifecycle="active"
    )
    touch_matrix_workspace_activity(
        sibling.id,
        channel_id=str(channel.id),
        room_id="!audio:example.test",
        organisation_id=str(org.id) if organisation_hint else "",
    )
    assert not WorkspaceActivity.objects.exists()


@pytest.mark.parametrize("organisation_hint", [True, False])
def test_audio_grant_through_core_credits_canonical_hosts_workspace(monkeypatch, organisation_hint):
    from test_room_access import AGENT, AUDIO, POLICY, FakeLiveKit, FakeMatrix

    from apps.engine_intents import services
    from apps.workspaces import bridges
    from room_access import clients
    from room_access.service import Service

    host, _, _, _ = workspace("community", community=True)
    org, ws, _, _ = workspace("round-five-audio")
    channel = Channel.objects.create(
        workspace=ws, name="Audio", kind="audio", position=0, lifecycle="active"
    )
    _, token = services.issue_credential(organisation_id=host.id)
    monkeypatch.setattr(bridges, "matrix_authority", lambda **kw: {"allowed": True})
    queries = []
    client = Client()

    def request(url, method, headers, body, timeout, ok):
        parts = urlsplit(url)
        queries.append(parse_qs(parts.query))
        response = client.get(
            parts.path + "?" + parts.query, HTTP_AUTHORIZATION=headers["Authorization"]
        )
        assert response.status_code == 200
        return response.status_code, response.json()

    monkeypatch.setattr(clients, "_request", request)
    matrix = FakeMatrix()
    matrix.rooms[AUDIO]["state"][POLICY]["channel_id"] = str(channel.id)
    if organisation_hint:
        matrix.rooms[AUDIO]["state"][POLICY]["organisation_id"] = str(org.id)
    authority = clients.CoreAuthority("https://core.example.test", token)
    service = Service(matrix, FakeLiveKit(), "wss://media.example.test", AGENT, authority=authority)
    service.grant("tok-alice", AUDIO)
    assert queries[-1]["channel_id"] == [str(channel.id)]
    assert queries[-1].get("organisation_id") == ([str(org.id)] if organisation_hint else None)
    assert WorkspaceActivity.objects.filter(pk=org.id).exists()
    assert not WorkspaceActivity.objects.filter(pk=host.id).exists()


@pytest.mark.parametrize("qualified", [True, False])
def test_acknowledged_matrix_purge_recovers_after_room_disappears(world, qualified):
    from test_workspace_lifecycle_and_finops_guard import matrix_scope

    from apps.orgs.matrix_erasure import MatrixWorkspaceErasureAdapter

    org, channel, scope = matrix_scope(world)
    row = MatrixErasureRoom.objects.create(
        erasure_id=scope.request_id,
        channel_id=channel.id,
        server_name="example.test",
        room_id="!gone:example.test",
        deletion_id="acknowledged-job",
        local_only_verified=qualified,
    )
    remote = Mock(server_name="example.test")
    remote.resolve_for_erasure.return_value = None

    def request(method, path, *args, **kwargs):
        assert method == "GET", "recovery must never issue another destructive request"
        if path.endswith("/whoami"):
            return 200, {"user_id": "@agent:example.test"}
        if path.endswith("/block"):
            return 200, {"block": True}
        return 404, {}

    remote.erasure_request.side_effect = request
    adapter = MatrixWorkspaceErasureAdapter(remote, org.issuer)
    proof = adapter.erase_and_verify(scope)
    assert adapter.verify_proof(scope, proof)
    row.refresh_from_db()
    assert row.absent_at and row.local_only_verified
    assert row.deletion_id == "acknowledged-job"


@pytest.mark.parametrize("route", ["preview", "redeem"])
@pytest.mark.parametrize(
    "binding",
    ["organisationId", "organisation_id", "workspace_id", "workspace", "organisationSlug"],
)
def test_workspace_invite_replays_are_scoped_fenced_and_purged(route, binding):
    org, ws, _, identity = workspace("round-five-invite")
    peer, peer_ws, _, _ = workspace("r5-invite-peer")
    path = f"/api/v1/workspace-invites/{route}"

    def body(target, workspace):
        value = (
            {"id": str(workspace.id)}
            if binding == "workspace"
            else str(workspace.id if binding == "workspace_id" else target.id)
        )
        if binding == "organisationSlug":
            value = target.slug
        return json.dumps({binding: value, "organisationName": "Synthetic name"}).encode()

    own_body, peer_body = body(org, ws), body(peer, peer_ws)
    assert post(org, path, "invite-target-00001", body=own_body).status_code == 201
    assert post(peer, path, "invite-sibling-0001", body=peer_body).status_code == 201
    survivor = IdempotencyRecord.objects.get(body=peer_body)
    before = {field.attname: getattr(survivor, field.attname) for field in survivor._meta.fields}
    journal = cutoff(org, identity)
    assert post(org, path, "invite-cutoff-00001", body=own_body).status_code == 403
    assert purge_core(journal.id)["idempotency_records"] == 1
    assert post(org, path, "invite-purged-00001", body=own_body).status_code == 403
    replay = post(peer, path, "invite-sibling-0001", body=peer_body)
    assert replay.status_code == 201 and replay["Idempotency-Replayed"] == "true"
    survivor.refresh_from_db()
    assert before == {
        field.attname: getattr(survivor, field.attname) for field in survivor._meta.fields
    }


@pytest.mark.parametrize("provider", ["verifier", "deleter"])
def test_explicit_object_timeout_takes_precedence_over_kwargs(monkeypatch, provider):
    from apps.orgs import object_erasure

    monkeypatch.setattr(object_erasure.time, "monotonic", lambda: 10.0)
    observed = []

    def bounded(key, timeout=None, **options):
        observed.append((key, timeout, options))
        return {"deleted": True}

    if provider == "deleter":
        object_erasure.invoke_gateway_delete("key", deleter=bounded, deadline=12.5)
    else:
        object_erasure._bounded_verifier(bounded, "key", deadline=12.5)
    assert observed == [("key", 2.5, {})]


def test_explicit_object_deleter_deadline_is_bound(monkeypatch):
    from apps.orgs import object_erasure

    monkeypatch.setattr(object_erasure.time, "monotonic", lambda: 10.0)
    observed = []

    def bounded(key, *, deadline):
        observed.append(deadline)
        return {"deleted": True}

    object_erasure.invoke_gateway_delete("key", deleter=bounded, deadline=12.5)
    assert observed == [12.5]


def test_webhook_retry_and_destination_cooldown_roll_back_together(settings, monkeypatch):
    from apps.orgs.management.commands import run_ops_webhooks
    from apps.orgs.ops_events import enqueue_event

    org, _, _, _ = workspace("round-five-atomic")
    settings.KODERA_OPS_DISCORD_WEBHOOK_URL = (
        "https://discord.com/api/webhooks/12345678901234567/" + "a" * 30
    )
    now = database_now()
    with transaction.atomic():
        enqueue_event("workspace.created", org.id, dedup_key=f"workspace.created:{org.id}:atomic")
    response = Mock(status=429)
    response.getheader.return_value = "60"
    monkeypatch.setattr(run_ops_webhooks.outbound, "request", Mock(return_value=(Mock(), response)))

    def fail_cooldown(execute, sql, params, many, context):
        if sql.startswith('UPDATE "orgs_opswebhookdelivery"') and '"throttled_until" =' in sql:
            assert connection.in_atomic_block
            raise RuntimeError("worker interrupted before cooldown persisted")
        return execute(sql, params, many, context)

    with (
        pytest.raises(RuntimeError, match="interrupted"),
        connection.execute_wrapper(fail_cooldown),
    ):
        call_command("run_ops_webhooks", "--once", stdout=StringIO())
    row = OpsWebhookDelivery.objects.get(dedup_key__endswith=":atomic")
    assert row.attempts == 1 and row.throttled_until is None
    # The independently committed network lease survives; the 429 retry update did not.
    assert (
        now + timedelta(seconds=120)
        <= row.next_attempt_at
        <= database_now() + timedelta(seconds=120)
    )


@pytest.mark.parametrize("lifecycle", ["provisioning", "archived", "deletion_pending", "deleted"])
def test_canonical_host_does_not_credit_inactive_channels(lifecycle):
    host, _, _, _ = workspace("community", community=True)
    org, ws, _, _ = workspace("r5-inactive")
    channel = Channel.objects.create(
        workspace=ws, name="Audio", kind="audio", position=0, lifecycle=lifecycle
    )
    touch_matrix_workspace_activity(
        host.id, channel_id=str(channel.id), room_id="!room:example.test"
    )
    assert not WorkspaceActivity.objects.filter(pk=org.id).exists()


def serialized_own_channel_command(org, channel):
    from test_engine_channel_sets import channel as wire_channel

    from apps.engine_intents import services
    from apps.engine_intents.channel_sets import emit_channel_set
    from apps.engine_intents.models import EngineCommand

    _, token = services.issue_credential(organisation_id=org.id)
    with transaction.atomic():
        issued = emit_channel_set(
            organisation_id=org.id,
            reason="test",
            all_members=["alice", "bob", "carol"],
            channels=[
                wire_channel(
                    channel_id=str(channel.id), kind=channel.kind, members=[], audience="all"
                )
            ],
        )
    command = EngineCommand.objects.get(channel_set=issued)
    payload = services._as_command(command)["payload"]
    if org.shared_realm and not org.is_default_community:
        assert payload["organisation_id"] == str(org.id) and payload["shared_realm"]
    else:
        assert "organisation_id" not in payload
    return payload, token


def test_serialized_own_shared_credential_audio_activity(monkeypatch, tmp_path):
    from test_room_access import AGENT, AUDIO, POLICY, FakeLiveKit, FakeMatrix
    from test_tenant_agent_channels import CHANNEL_KIND, build

    from apps.workspaces import bridges
    from room_access import clients
    from room_access.service import Service

    workspace("community", community=True)
    org, ws, _, _ = workspace("r6-own-audio")
    channel = Channel.objects.create(
        workspace=ws, name="Audio", kind="audio", position=0, lifecycle="active"
    )
    payload, token = serialized_own_channel_command(org, channel)
    handlers, homeserver, _, _ = build(tmp_path)
    assert handlers.handle(CHANNEL_KIND, payload).status == "succeeded"
    policy = homeserver.room_of(str(channel.id))["state"][(POLICY, "")]
    assert policy["organisation_id"] == str(org.id)
    monkeypatch.setattr(bridges, "matrix_authority", lambda **kw: {"allowed": True})
    queries = []
    client = Client()

    def request(url, method, headers, body, timeout, ok):
        parts = urlsplit(url)
        queries.append(parse_qs(parts.query))
        response = client.get(
            parts.path + "?" + parts.query, HTTP_AUTHORIZATION=headers["Authorization"]
        )
        assert response.status_code == 200
        return response.status_code, response.json()

    monkeypatch.setattr(clients, "_request", request)
    matrix = FakeMatrix()
    matrix.rooms[AUDIO]["state"][POLICY] = policy
    service = Service(
        matrix,
        FakeLiveKit(),
        "wss://media.example.test",
        AGENT,
        authority=clients.CoreAuthority("https://core.example.test", token),
    )
    service.grant("tok-alice", AUDIO)
    assert queries[-1]["channel_id"] == [str(channel.id)]
    assert queries[-1]["organisation_id"] == [str(org.id)]
    assert WorkspaceActivity.objects.filter(pk=org.id).exists()


@pytest.mark.parametrize("policy", [{}, {"channel_id": "foreign"}])
def test_serialized_community_room_without_durable_mapping_requires_policy(tmp_path, policy):
    from copy import deepcopy

    from test_tenant_agent_channels import CHANNEL_KIND, POLICY, build

    org, ws, _, _ = workspace("community", community=True)
    channel = Channel.objects.create(workspace=ws, name="Text", kind="text", position=0)
    payload, _ = serialized_own_channel_command(org, channel)
    handlers, homeserver, _, state = build(tmp_path)
    assert handlers.handle(CHANNEL_KIND, payload).status == "succeeded"
    room = homeserver.room_of(str(channel.id))
    room["state"][(POLICY, "")] = policy.copy()
    state.keep_channel_rooms({})
    before = deepcopy(room)
    result = handlers.handle(CHANNEL_KIND, {**payload, "revision": payload["revision"] + 1})
    assert result.status == "failed"
    assert room == before
    assert not state.channel_rooms()


@pytest.mark.parametrize("policy_org", [None, ""])
def test_serialized_community_recovery_accepts_its_positive_channel_policy(tmp_path, policy_org):
    from test_tenant_agent_channels import CHANNEL_KIND, POLICY, build

    org, ws, _, _ = workspace("community", community=True)
    channel = Channel.objects.create(workspace=ws, name="Text", kind="text", position=0)
    payload, _ = serialized_own_channel_command(org, channel)
    handlers, homeserver, _, state = build(tmp_path)
    assert handlers.handle(CHANNEL_KIND, payload).status == "succeeded"
    room = homeserver.room_of(str(channel.id))
    room["state"][(POLICY, "")]["organisation_id"] = policy_org
    state.keep_channel_rooms({})
    result = handlers.handle(CHANNEL_KIND, {**payload, "revision": payload["revision"] + 1})
    assert result.status == "succeeded"
    assert state.channel_rooms()[str(channel.id)]


def test_unknown_matrix_authority_is_ignored():
    from uuid import uuid4

    _, ws, _, _ = workspace("r6-unknown-authority")
    channel = Channel.objects.create(workspace=ws, name="Audio", kind="audio", position=0)
    touch_matrix_workspace_activity(
        uuid4(), channel_id=str(channel.id), room_id="!room:example.test"
    )
    assert not WorkspaceActivity.objects.exists()


def test_budgeted_key_only_object_deleter_is_held_without_calling_it():
    import time

    from apps.orgs.object_erasure import ObjectErasureBudgetError, invoke_gateway_delete

    called = []

    def legacy(key):
        called.append(key)
        return {"deleted": True}

    with pytest.raises(ObjectErasureBudgetError, match="support deadline or timeout"):
        invoke_gateway_delete("key", deleter=legacy, deadline=time.monotonic() + 1)
    assert called == []
    assert invoke_gateway_delete("key", deleter=legacy) == {"deleted": True}


@pytest.mark.parametrize("first_retry", [180, 600])
def test_two_webhook_workers_preserve_longest_cooldown_without_cross_row_locks(
    settings, monkeypatch, first_retry
):
    from concurrent.futures import ThreadPoolExecutor
    from threading import Barrier

    from django.db import connections

    from apps.orgs.management.commands import run_ops_webhooks
    from apps.orgs.ops_events import enqueue_event

    org, _, _, _ = workspace("r6-webhooks")
    settings.KODERA_OPS_DISCORD_WEBHOOK_URL = (
        "https://discord.com/api/webhooks/12345678901234567/" + "a" * 30
    )
    now = database_now()
    with transaction.atomic():
        for suffix in ("first", "second"):
            enqueue_event(
                "workspace.created", org.id, dedup_key=f"workspace.created:{org.id}:{suffix}"
            )
    barrier = Barrier(2)
    publishing = Barrier(2)
    updates = []

    retries = iter([first_retry, 780 - first_retry])

    def request(*args, **kwargs):
        retry = next(retries)
        barrier.wait(timeout=5)
        response = Mock(status=429)
        response.getheader.return_value = str(retry)
        return Mock(), response

    monkeypatch.setattr(run_ops_webhooks.outbound, "request", request)

    def worker():
        def capture(execute, sql, params, many, context):
            if sql.startswith('UPDATE "orgs_opswebhookdelivery"'):
                # A single claimed-row predicate is mandatory on every update.
                assert '"orgs_opswebhookdelivery"."id" =' in sql
                updates.append(sql)
            if "SELECT pg_advisory_xact_lock(" in sql:
                # Both responses are ready; publication serializes before row locks.
                publishing.wait(timeout=5)
            return execute(sql, params, many, context)

        try:
            with connection.cursor() as cursor:
                cursor.execute("SET lock_timeout='250ms'")
            with connection.execute_wrapper(capture):
                call_command("run_ops_webhooks", "--once", stdout=StringIO())
        finally:
            connections.close_all()

    with ThreadPoolExecutor(max_workers=2) as pool:
        futures = [pool.submit(worker) for _ in range(2)]
        for future in futures:
            future.result(timeout=15)
    rows = list(OpsWebhookDelivery.objects.order_by("throttled_until"))
    assert len(rows) == 2 and updates
    assert [row.attempts for row in rows] == [1, 1]
    assert (
        now + timedelta(seconds=600)
        <= rows[-1].throttled_until
        <= database_now() + timedelta(seconds=600)
    )
    # An unrelated due row must remain unclaimed until the longest cooldown expires.
    with transaction.atomic():
        enqueue_event("workspace.created", org.id, dedup_key=f"workspace.created:{org.id}:third")
    call_command("run_ops_webhooks", "--once", stdout=StringIO())
    assert OpsWebhookDelivery.objects.get(dedup_key__endswith=":third").attempts == 0


@pytest.mark.parametrize("community", [False, True])
def test_serialized_own_credential_room_policy_follows_workspace_scope(
    tmp_path, monkeypatch, community
):
    import test_tenant_agent_channels as agent_tests

    monkeypatch.setattr(agent_tests, "SERVER", "community.example.test")
    org, ws, _, _ = workspace("community" if community else "r7-own-policy", community=community)
    channel = Channel.objects.create(workspace=ws, name="Text", kind="text", position=0)
    payload, _ = serialized_own_channel_command(org, channel)
    handlers, homeserver, _, _ = agent_tests.build(tmp_path)
    assert handlers.handle(agent_tests.CHANNEL_KIND, payload).status == "succeeded"
    state = homeserver.room_of(str(channel.id))["state"]
    policy = state[(agent_tests.POLICY, "")]
    assert state[("m.room.join_rules", "")] == {"join_rule": "public" if community else "invite"}
    if community:
        assert "organisation_id" not in policy and "local_members" not in policy
    else:
        assert policy["organisation_id"] == str(org.id)
        assert policy["local_members"] == sorted(
            agent_tests.mx(s) for s in ["alice", "bob", "carol"]
        )


@pytest.mark.parametrize("fault", [None, "no_core_binding", "creator", "channel", "organisation"])
@pytest.mark.parametrize("empty_org", [None, ""])
def test_scoped_agent_repairs_legacy_policy_only_with_core_binding_and_ownership(
    tmp_path, monkeypatch, fault, empty_org
):
    import test_tenant_agent_channels as agent_tests

    from apps.engine_intents.models import EngineCommand
    from apps.engine_intents.services import _as_command

    monkeypatch.setattr(agent_tests, "SERVER", "community.example.test")
    org, ws, _, _ = workspace("r7-repair")
    channel = Channel.objects.create(workspace=ws, name="Text", kind="text", position=0)
    payload, _ = serialized_own_channel_command(org, channel)
    legacy = {
        k: v
        for k, v in payload.items()
        if k not in {"organisation_id", "shared_realm", "dedicated_agent"}
    }
    handlers, homeserver, _, state = agent_tests.build(tmp_path)
    assert handlers.handle(agent_tests.CHANNEL_KIND, legacy).status == "succeeded"
    room_id = state.channel_rooms()[str(channel.id)]
    room = homeserver.rooms[room_id]
    assert room["state"][("m.room.join_rules", "")] == {"join_rule": "public"}
    policy = room["state"][(agent_tests.POLICY, "")]
    policy["organisation_id"] = "foreign" if fault == "organisation" else empty_org
    if fault == "channel":
        policy["channel_id"] = "foreign"
    if fault == "creator":
        homeserver.creators[room_id] = "@foreign:community.example.test"
    if fault != "no_core_binding":
        channel.matrix_room_id = room_id
        channel.save(update_fields=["matrix_room_id"])
    # Simulate an agent restart with only its old unscoped mapping. It is not Core evidence.
    command = EngineCommand.objects.get(channel_set__organisation_id=org.id)
    repaired = _as_command(command)["payload"]
    # Exercise the Core-bound repair path independently of dedicated-agent migration.
    repaired.pop("dedicated_agent", None)
    repaired["revision"] += 1
    writes_before = len(homeserver.writes)
    result = handlers.handle(agent_tests.CHANNEL_KIND, repaired)
    if fault:
        assert result.status == "failed"
        assert len(homeserver.writes) == writes_before
    else:
        assert result.status == "succeeded"
        assert room["state"][("m.room.join_rules", "")] == {"join_rule": "invite"}
        assert room["state"][(agent_tests.POLICY, "")]["organisation_id"] == str(org.id)
        assert room["state"][(agent_tests.POLICY, "")]["local_members"]


@pytest.mark.parametrize("fault", [None, "no_core_binding", "creator", "channel", "organisation"])
@pytest.mark.parametrize("empty_org", [None, ""])
def test_matrix_erases_legacy_room_only_with_core_binding_and_ownership(world, fault, empty_org):
    from test_workspace_lifecycle_and_finops_guard import matrix_scope

    from apps.orgs.matrix_erasure import MatrixErasureHoldError, MatrixWorkspaceErasureAdapter

    room_id = "!legacy:example.test"
    org, channel, scope = matrix_scope(
        world, matrix_room_id="" if fault == "no_core_binding" else room_id
    )
    remote = Mock(server_name="example.test")
    deleted = False
    remote.resolve_for_erasure.side_effect = lambda *a, **kw: None if deleted else room_id
    agent = "@agent:example.test"

    def request(method, path, *args, **kwargs):
        nonlocal deleted
        if path.endswith("/whoami"):
            return 200, {"user_id": agent}
        if path.endswith("/state"):
            if deleted:
                return 404, {}
            return 200, {
                "state": [
                    {
                        "type": "m.room.create",
                        "sender": "@foreign:example.test" if fault == "creator" else agent,
                        "content": {"m.federate": False},
                    },
                    {
                        "type": "io.kodera.room.policy",
                        "sender": agent,
                        "content": {
                            "channel_id": "foreign" if fault == "channel" else str(channel.id),
                            "organisation_id": "foreign" if fault == "organisation" else empty_org,
                        },
                    },
                ]
            }
        if method == "DELETE":
            deleted = True
            return 200, {"delete_id": "new-job"}
        if path.endswith("/block"):
            return 200, {"block": True}
        return (404 if deleted else 200), {}

    remote.erasure_request.side_effect = request
    adapter = MatrixWorkspaceErasureAdapter(remote, org.issuer)
    if fault:
        with pytest.raises(MatrixErasureHoldError, match="ownership unverifiable"):
            adapter.erase_and_verify(scope)
        assert not deleted
    else:
        assert adapter.verify_proof(scope, adapter.erase_and_verify(scope))
        assert deleted
        assert MatrixErasureRoom.objects.get(erasure_id=scope.request_id).absent_at


@pytest.mark.parametrize("interruption", ["request_failure", "deadline", "missing_ack"])
def test_interrupted_matrix_replacement_preserves_ack_and_requalifies_next_pass(
    world, monkeypatch, interruption
):
    from test_workspace_lifecycle_and_finops_guard import matrix_scope

    from apps.orgs import matrix_erasure
    from apps.orgs.matrix_erasure import MatrixErasureHoldError, MatrixWorkspaceErasureAdapter

    clock = [0.0]
    monkeypatch.setattr(matrix_erasure.time, "monotonic", lambda: clock[0])
    org, channel, scope = matrix_scope(world)
    room_id = "!retry:example.test"
    row = MatrixErasureRoom.objects.create(
        erasure_id=scope.request_id,
        channel_id=channel.id,
        server_name="example.test",
        room_id=room_id,
        deletion_id="old-job",
        local_only_verified=True,
    )
    remote = Mock(server_name="example.test")
    remote.resolve_for_erasure.return_value = room_id
    changed = False
    agent = "@agent:example.test"
    adapter = MatrixWorkspaceErasureAdapter(remote, org.issuer)

    def request(method, path, *args, **kwargs):
        if path.endswith("/whoami"):
            return 200, {"user_id": agent}
        if path.endswith("/state"):
            return 200, {
                "state": [
                    {"type": "m.room.create", "sender": agent, "content": {"m.federate": False}},
                    {
                        "type": "io.kodera.room.policy",
                        "sender": agent,
                        "content": {
                            "channel_id": str(channel.id),
                            "organisation_id": "foreign" if changed else str(org.id),
                        },
                    },
                ]
            }
        if path.endswith("/delete_status"):
            if interruption == "deadline":
                clock[0] = 11.0
            return 200, {"results": [{"status": "failed"}]}
        if method == "DELETE":
            if interruption == "missing_ack":
                return 200, {}
            raise OSError("replacement response lost")
        return 200, {}

    remote.erasure_request.side_effect = request
    with pytest.raises((OSError, ValueError)):
        adapter.erase_and_verify(scope)
    row.refresh_from_db()
    assert row.deletion_id == "old-job" and row.absent_at is None
    changed = True
    remote.erasure_request.reset_mock()
    with pytest.raises(MatrixErasureHoldError, match="ownership unverifiable"):
        MatrixWorkspaceErasureAdapter(remote, org.issuer).erase_and_verify(scope)
    assert not any(c.args[0] == "DELETE" for c in remote.erasure_request.call_args_list)


@pytest.mark.parametrize("during_claim", [False, True])
def test_webhook_cooldown_publication_fences_claim_admission(settings, monkeypatch, during_claim):
    from concurrent.futures import ThreadPoolExecutor
    from threading import Event

    from django.db import connections

    from apps.orgs.management.commands import run_ops_webhooks
    from apps.orgs.ops_events import enqueue_event

    org, _, _, _ = workspace("r7-webhook-fence")
    settings.KODERA_OPS_DISCORD_WEBHOOK_URL = (
        "https://discord.com/api/webhooks/12345678901234567/" + "a" * 30
    )
    with transaction.atomic():
        for suffix in ["first", "second"]:
            enqueue_event(
                "workspace.created", org.id, dedup_key=f"workspace.created:{org.id}:{suffix}"
            )
    response = Mock(status=429)
    response.getheader.return_value = "120"
    send = Mock(return_value=(Mock(), response))
    monkeypatch.setattr(run_ops_webhooks.outbound, "request", send)
    publishing, release, claiming, admitted = Event(), Event(), Event(), Event()

    def publisher():
        def capture(execute, sql, params, many, context):
            result = execute(sql, params, many, context)
            if sql.startswith('UPDATE "orgs_opswebhookdelivery"') and '"throttled_until" =' in sql:
                publishing.set()
                assert release.wait(5)
            return result

        try:
            with connection.execute_wrapper(capture):
                call_command("run_ops_webhooks", "--once", stdout=StringIO())
        finally:
            connections.close_all()

    def claimant():
        def capture(execute, sql, params, many, context):
            if "pg_advisory_xact_lock_shared" in sql:
                claiming.set()
            result = execute(sql, params, many, context)
            if "pg_advisory_xact_lock_shared" in sql:
                admitted.set()
            if "SKIP LOCKED" in sql:
                assert "NOT EXISTS" in sql and "clock_timestamp()" in sql
            return result

        try:
            with connection.execute_wrapper(capture):
                call_command("run_ops_webhooks", "--once", stdout=StringIO())
        finally:
            connections.close_all()

    with ThreadPoolExecutor(max_workers=2) as pool:
        first = pool.submit(publisher)
        try:
            assert publishing.wait(5)
            if during_claim:
                second = pool.submit(claimant)
                assert claiming.wait(5)
                assert not admitted.wait(0.1), "claim entered before cooldown commit"
            release.set()
            first.result(timeout=10)
            if not during_claim:
                second = pool.submit(claimant)
            second.result(timeout=10)
        finally:
            release.set()
    assert admitted.is_set()
    assert send.call_count == 1
    assert sorted(OpsWebhookDelivery.objects.values_list("attempts", flat=True)) == [0, 1]
