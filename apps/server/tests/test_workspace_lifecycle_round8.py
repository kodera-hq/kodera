"""Durable room ownership, dedicated scope migration and database-clock delivery."""

import time
from datetime import timedelta
from io import StringIO
from unittest.mock import Mock
from uuid import uuid4

import pytest
from django.core.management import call_command
from django.db import IntegrityError, transaction
from django.test import Client
from django.utils import timezone
from test_intake_writer_role import acting_as
from test_workspace_lifecycle_round4 import cutoff, workspace
from test_workspace_lifecycle_round5 import serialized_own_channel_command
from test_workspace_writer_role import _role

from apps.audit.models import AuditEvent
from apps.engine_intents import services
from apps.engine_intents.channel_sets import emit_channel_set
from apps.engine_intents.models import EngineCommand
from apps.orgs.erasure_services import ErasureScope, database_now
from apps.orgs.lifecycle_models import OpsWebhookDelivery
from apps.orgs.matrix_erasure import MatrixWorkspaceErasureAdapter
from apps.workspaces.channel_sets import apply_result
from apps.workspaces.models import Channel

pytestmark = pytest.mark.django_db(transaction=True)


@pytest.fixture
def api_writer():
    yield from _role()


def deliver(org, token):
    credential = services.authenticate(token)
    assert credential is not None
    [command] = services.pull(credential, kinds=("engine_set_channel_members",), limit=5).commands
    return command


def report_http(command, token, outcome):
    response = Client().post(
        f"/agent/v1/commands/{command['command_id']}/result",
        {
            "command_id": command["command_id"],
            "reported_at": database_now().isoformat(),
            "status": outcome.status,
            "error_code": outcome.error_code,
            "artefacts": outcome.artefacts,
        },
        content_type="application/json",
        HTTP_AUTHORIZATION=f"Bearer {token}",
    )
    assert response.status_code == 200, response.content


def erasure_remote(homeserver):
    """Expose the converged fake's state through the production erasure protocol."""
    remote = Mock(server_name=homeserver.server_name)
    deleted = set()
    remote.resolve_for_erasure.side_effect = lambda channel, **kw: (
        None if homeserver.resolve(channel) in deleted else homeserver.resolve(channel)
    )

    def request(method, path, *args, **kwargs):
        from urllib.parse import unquote

        if path.endswith("/whoami"):
            return 200, {"user_id": homeserver.me()}
        room = next((unquote(p) for p in path.split("/") if unquote(p).startswith("!")), "")
        if path.endswith("/state"):
            if room in deleted:
                return 404, {}
            return 200, {
                "state": [
                    {"type": kind, "sender": homeserver.me(), "content": content}
                    for (kind, _), content in homeserver.rooms[room]["state"].items()
                ]
            }
        if method == "DELETE":
            deleted.add(room)
            return 200, {"delete_id": "verified-purge"}
        if path.endswith("/block"):
            return 200, {"block": room in deleted}
        return (404 if room in deleted else 200), {}

    remote.erasure_request.side_effect = request
    return remote, deleted


@pytest.mark.parametrize("lost_disk", [False, True])
def test_legacy_dedicated_agent_reports_durable_bindings_and_erases(
    tmp_path, monkeypatch, api_writer, lost_disk
):
    import test_tenant_agent_channels as agent

    monkeypatch.setattr(agent, "SERVER", "community.example.test")
    monkeypatch.setattr(agent, "AGENT", "@dedicated:community.example.test")
    monkeypatch.setattr(agent, "ROOMS", "@rooms:community.example.test")
    org, ws, _, identity = workspace("r8-dedicated")
    channel = Channel.objects.create(workspace=ws, name="Current", kind="audio", position=0)
    payload, token = serialized_own_channel_command(org, channel)
    assert payload["dedicated_agent"] is True
    handlers, homeserver, livekit, state = agent.build(tmp_path, active=("alice", "bob", "carol"))
    legacy = {
        k: v
        for k, v in payload.items()
        if k not in {"organisation_id", "shared_realm", "dedicated_agent"}
    }
    removed_id = str(uuid4())
    if not lost_disk:
        removed = Channel.objects.create(
            workspace=ws, name="Deleted legacy", kind="audio", position=1, lifecycle="deleted"
        )
        removed_id = str(removed.id)
        legacy["channels"] = [
            *legacy["channels"],
            agent.channel(channel_id=removed_id, kind="audio", audience="all", members=[]),
        ]
    assert handlers.handle(agent.CHANNEL_KIND, legacy).status == "succeeded"
    room = state.channel_rooms()[str(channel.id)]
    assert homeserver.rooms[room]["state"][(agent.JOIN_RULES, "")] == {"join_rule": "public"}
    assert channel.matrix_room_id == ""
    # A revoked member and an owed audio removal must survive the transition.
    homeserver.rooms[room]["members"][agent.mx("revoked")] = "join"
    livekit.rooms_[agent.livekit_room(room)] = [agent.mx("revoked")]
    state.keep_calls_owed({room})
    if lost_disk:
        for path in tmp_path.glob("channel*.json"):
            path.unlink()
        (tmp_path / "calls_owed.json").unlink()
    command = deliver(org, token)
    outcome = handlers.handle(agent.CHANNEL_KIND, command["payload"])
    assert outcome.status == "succeeded"
    assert outcome.artefacts["channel_rooms"] == {str(channel.id): room}
    assert homeserver.rooms[room]["state"][(agent.JOIN_RULES, "")] == {"join_rule": "invite"}
    policy = homeserver.rooms[room]["state"][(agent.POLICY, "")]
    assert policy["organisation_id"] == str(org.id)
    assert policy["local_members"] == sorted(agent.mx(s) for s in ["alice", "bob", "carol"])
    assert agent.mx("revoked") not in homeserver.joined(str(channel.id))
    assert livekit.rooms_[agent.livekit_room(room)] == []
    assert state.channel_set() is None and state.channel_rooms() == {}
    assert state.channel_fingerprints() == {} and state.calls_owed() == set()
    assert state.channel_rooms(scope_id=str(org.id)) == {str(channel.id): room}
    assert state.calls_owed(scope_id=str(org.id)) == set()
    if not lost_disk:
        assert homeserver.room_of(removed_id)["state"][(agent.POLICY, "")]["archived"]
        assert homeserver.room_of(removed_id)["state"][(agent.POLICY, "")][
            "organisation_id"
        ] == str(org.id)
        assert homeserver.room_of(removed_id)["state"][(agent.POLICY, "")]["local_members"] == []
        assert homeserver.joined(removed_id) <= {agent.AGENT, agent.ROOMS}
    with acting_as(api_writer):
        report_http(command, token, outcome)
    channel.refresh_from_db()
    assert (channel.matrix_room_id, channel.room_state) == (room, "ready")
    event = AuditEvent.objects.get(action="engine_channel_set.applied")
    assert "channel_rooms" not in event.metadata
    assert room not in str(event.metadata)
    journal = cutoff(org, identity)
    scope = ErasureScope(journal.id, org.id, journal.cutoff_at, journal.inventory)
    remote, deleted = erasure_remote(homeserver)
    adapter = MatrixWorkspaceErasureAdapter(remote, org.issuer)
    assert adapter.verify_proof(scope, adapter.erase_and_verify(scope))
    assert deleted == {room} | ({homeserver.resolve(removed_id)} if not lost_disk else set())


def test_community_credential_never_adopts_unbound_unscoped_rooms(tmp_path, monkeypatch):
    import test_tenant_agent_channels as agent

    monkeypatch.setattr(agent, "SERVER", "community.example.test")
    host, _, _, _ = workspace("community", community=True)
    org, ws, _, _ = workspace("r8-hosted")
    _, token = services.issue_credential(organisation_id=host.id)
    channel = Channel.objects.create(workspace=ws, name="Hosted", kind="text", position=0)
    handlers, homeserver, _, state = agent.build(tmp_path)
    legacy = agent.channel_set(1, agent.channel(channel_id=str(channel.id)))
    assert handlers.handle(agent.CHANNEL_KIND, legacy).status == "succeeded"
    old_rooms = state.channel_rooms()
    old_prints = state.channel_fingerprints()
    state.keep_calls_owed(set(old_rooms.values()))
    with transaction.atomic():
        emit_channel_set(
            organisation_id=org.id,
            reason="test",
            all_members=legacy["all_members"],
            channels=legacy["channels"],
        )
    command = deliver(org, token)
    assert "dedicated_agent" not in command["payload"]
    writes = list(homeserver.writes)
    outcome = handlers.handle(agent.CHANNEL_KIND, command["payload"])
    assert outcome.status == "failed" and outcome.artefacts["channel_rooms"] == {}
    assert homeserver.writes == writes
    assert state.channel_set() == legacy
    assert state.channel_rooms() == old_rooms and state.channel_fingerprints() == old_prints
    assert state.calls_owed() == set(old_rooms.values())
    assert state.channel_rooms(scope_id=str(org.id)) == {}
    report_http(command, token, outcome)
    channel.refresh_from_db()
    assert channel.matrix_room_id == "" and channel.room_state == "failed"


@pytest.mark.parametrize("own_credential", [False, True])
def test_immediate_erasure_requires_positive_matrix_ownership(tmp_path, own_credential):
    import test_tenant_agent_channels as agent

    from apps.orgs.matrix_erasure import MatrixErasureHoldError, MatrixWorkspaceErasureAdapter

    org, ws, _, identity = workspace("r8-before-migration")
    channel = Channel.objects.create(workspace=ws, name="Legacy", kind="text", position=0)
    if own_credential:
        services.issue_credential(organisation_id=org.id)
    handlers, homeserver, _, _ = agent.build(tmp_path)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND, agent.channel_set(1, agent.channel(channel_id=str(channel.id)))
        ).status
        == "succeeded"
    )
    journal = cutoff(org, identity)
    scope = ErasureScope(journal.id, org.id, journal.cutoff_at, journal.inventory)
    remote, deleted = erasure_remote(homeserver)
    with pytest.raises(MatrixErasureHoldError, match="ownership unverifiable"):
        MatrixWorkspaceErasureAdapter(remote, org.issuer).erase_and_verify(scope)
    assert not deleted


@pytest.mark.parametrize(
    "invalid", ["type", "uuid", "unknown", "room", "failed", "collision", "oversize"]
)
def test_report_rejects_unqualified_room_bindings(invalid):
    org, ws, _, _ = workspace("r8-validation")
    channel = Channel.objects.create(workspace=ws, name="Text", kind="text", position=0)
    _, token = serialized_own_channel_command(org, channel)
    command = deliver(org, token)
    key = str(channel.id)
    rooms = {key: "!room:example.test"}
    failed = []
    if invalid == "type":
        rooms = []
    elif invalid == "uuid":
        rooms = {"bad": "!room:example.test"}
    elif invalid == "unknown":
        rooms = {str(uuid4()): "!room:example.test"}
    elif invalid == "room":
        rooms = {key: "!room:bad host"}
    elif invalid == "failed":
        failed = [key]
    elif invalid == "collision":
        rooms[key.upper()] = "!other:example.test"
    elif invalid == "oversize":
        rooms = {str(uuid4()): "!room:example.test" for _ in range(501)}
    with pytest.raises(services.InvalidResultError):
        services.report(
            services.authenticate(token),
            command["command_id"],
            {
                "status": "failed",
                "error_code": "service_unhealthy",
                "artefacts": {"channel_rooms": rooms, "failed_channel_ids": failed},
            },
        )
    assert EngineCommand.objects.get(pk=command["command_id"]).state == "dispatched"


def test_partial_agent_failure_persists_only_converged_rooms(tmp_path, api_writer):
    import test_tenant_agent_channels as agent

    org, ws, _, _ = workspace("r8-partial")
    first = Channel.objects.create(workspace=ws, name="Ready", kind="text", position=0)
    second = Channel.objects.create(workspace=ws, name="Broken", kind="text", position=1)
    _, token = services.issue_credential(organisation_id=org.id)
    wire = [agent.channel(channel_id=str(c.id)) for c in (first, second)]
    handlers, homeserver, _, _ = agent.build(tmp_path)
    legacy = agent.channel_set(1, *wire)
    assert handlers.handle(agent.CHANNEL_KIND, legacy).status == "succeeded"
    homeserver.broken.add(homeserver.resolve(str(second.id)))
    with transaction.atomic():
        emit_channel_set(
            organisation_id=org.id, reason="test", all_members=legacy["all_members"], channels=wire
        )
    command = deliver(org, token)
    outcome = handlers.handle(agent.CHANNEL_KIND, command["payload"])
    assert outcome.status == "failed"
    assert outcome.artefacts["failed_channel_ids"] == [str(second.id)]
    assert outcome.artefacts["channel_rooms"] == {str(first.id): homeserver.resolve(str(first.id))}
    # UUIDs are case-insensitive on the wire and canonical in stored results.
    outcome.artefacts["channel_rooms"] = {
        key.upper(): value for key, value in outcome.artefacts["channel_rooms"].items()
    }
    with acting_as(api_writer):
        report_http(command, token, outcome)
    first.refresh_from_db()
    second.refresh_from_db()
    assert first.matrix_room_id == homeserver.resolve(str(first.id)) and first.room_state == "ready"
    assert second.matrix_room_id == "" and second.room_state == "failed"
    stored = EngineCommand.objects.get(pk=command["command_id"]).artefacts
    assert stored["channel_rooms"] == {str(first.id): first.matrix_room_id}
    assert (
        "channel_rooms" not in AuditEvent.objects.get(action="engine_channel_set.failed").metadata
    )


@pytest.mark.parametrize("fault", ["creator", "channel", "organisation"])
def test_dedicated_disk_recovery_still_requires_matching_remote_ownership(tmp_path, fault):
    import test_tenant_agent_channels as agent

    org, ws, _, _ = workspace("r8-unowned")
    channel = Channel.objects.create(workspace=ws, name="Text", kind="text", position=0)
    _, token = serialized_own_channel_command(org, channel)
    handlers, homeserver, _, state = agent.build(tmp_path)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND, agent.channel_set(1, agent.channel(channel_id=str(channel.id)))
        ).status
        == "succeeded"
    )
    room = state.channel_rooms()[str(channel.id)]
    for path in tmp_path.glob("channel*.json"):
        path.unlink()
    policy = homeserver.rooms[room]["state"][(agent.POLICY, "")]
    if fault == "creator":
        homeserver.creators[room] = "@foreign:acme.kodera.io"
    else:
        policy["channel_id" if fault == "channel" else "organisation_id"] = "foreign"
    writes = list(homeserver.writes)
    outcome = handlers.handle(agent.CHANNEL_KIND, deliver(org, token)["payload"])
    assert outcome.status == "failed" and outcome.artefacts["channel_rooms"] == {}
    assert homeserver.writes == writes


def test_room_binding_conflicts_and_stale_results_preserve_ownership(api_writer):
    org, ws, _, _ = workspace("r8-conflict")
    channel = Channel.objects.create(workspace=ws, name="Text", kind="text", position=0)

    def apply(revision, room):
        with acting_as(api_writer), transaction.atomic():
            apply_result(
                organisation_id=org.id,
                revision=revision,
                ready={str(channel.id): f"etag-{revision}"},
                failed=[],
                notices_posted=[],
                channel_rooms={str(channel.id): room},
            )
        channel.refresh_from_db()

    apply(3, "!first:example.test")
    apply(2, "!stale:example.test")
    assert channel.room_state_revision == 3 and channel.room_state == "ready"
    apply(4, "!conflict:example.test")
    assert channel.matrix_room_id == "!first:example.test"
    assert channel.room_state == "failed" and channel.applied_access_etag == "etag-3"
    apply(5, "!first:example.test")
    assert channel.room_state == "ready" and channel.room_state_revision == 5
    with pytest.raises(IntegrityError), transaction.atomic():
        Channel.objects.filter(pk=channel.id).update(matrix_room_id="not-a-room")


@pytest.mark.slow
def test_webhook_cooldown_waits_for_database_time_despite_lagging_python(settings, monkeypatch):
    from apps.orgs.management.commands import run_ops_webhooks
    from apps.orgs.ops_events import enqueue_event

    org, _, _, _ = workspace("r8-clock-skew")
    settings.KODERA_OPS_DISCORD_WEBHOOK_URL = (
        "https://discord.com/api/webhooks/12345678901234567/" + "a" * 30
    )
    with transaction.atomic():
        for suffix in ("first", "second"):
            enqueue_event(
                "workspace.created", org.id, dedup_key=f"workspace.created:{org.id}:{suffix}"
            )
    lagging = database_now() - timedelta(seconds=60)
    monkeypatch.setattr(timezone, "now", lambda: lagging)
    response = Mock(status=429)
    response.getheader.return_value = "30"
    send = Mock(return_value=(Mock(), response))
    monkeypatch.setattr(run_ops_webhooks.outbound, "request", send)
    started = database_now()
    call_command("run_ops_webhooks", "--once", stdout=StringIO())
    first = OpsWebhookDelivery.objects.get(attempts=1)
    assert first.throttled_until >= started + timedelta(seconds=30)
    assert first.next_attempt_at >= started + timedelta(seconds=30)
    for _ in range(3):
        call_command("run_ops_webhooks", "--once", stdout=StringIO())
    assert send.call_count == 1, "no database cooldown time elapsed"
    time.sleep(max(0, (first.throttled_until - database_now()).total_seconds()) + 0.02)
    assert database_now() >= first.throttled_until
    response.status = 204
    call_command("run_ops_webhooks", "--once", stdout=StringIO())
    assert send.call_count == 3
    assert OpsWebhookDelivery.objects.filter(status="sent", sent_at__gte=started).count() == 2


def test_webhook_never_shortens_existing_same_row_cooldown(settings, monkeypatch):
    from apps.orgs.management.commands import run_ops_webhooks
    from apps.orgs.ops_events import enqueue_event

    org, _, _, _ = workspace("r8-longer-cooldown")
    settings.KODERA_OPS_DISCORD_WEBHOOK_URL = (
        "https://discord.com/api/webhooks/12345678901234567/" + "a" * 30
    )
    with transaction.atomic():
        enqueue_event("workspace.created", org.id)
    longer = database_now() + timedelta(seconds=600)

    def request(*args, **kwargs):
        OpsWebhookDelivery.objects.update(throttled_until=longer)
        response = Mock(status=503)
        response.getheader.return_value = "30"
        return Mock(), response

    monkeypatch.setattr(run_ops_webhooks.outbound, "request", request)
    call_command("run_ops_webhooks", "--once", stdout=StringIO())
    assert OpsWebhookDelivery.objects.get().throttled_until == longer
