"""Room formats, scope migration and bounded erasure regressions."""

import json
from uuid import uuid4

import pytest
import test_tenant_agent_channels as agent
from django.db import DatabaseError, transaction
from test_intake_writer_role import acting_as
from test_workspace_lifecycle_round4 import cutoff, workspace
from test_workspace_lifecycle_round5 import serialized_own_channel_command
from test_workspace_lifecycle_round8 import deliver, erasure_remote, report_http
from test_workspace_writer_role import _role

from apps.engine_intents import services
from apps.engine_intents.channel_sets import emit_channel_set
from apps.engine_intents.models import EngineCommand
from apps.orgs import matrix_erasure
from apps.orgs.erasure_services import ErasureScope
from apps.orgs.lifecycle_models import MatrixErasureRoom
from apps.workspaces.models import Channel

pytestmark = pytest.mark.django_db(transaction=True)
V12_ROOM = "!Nhcu5BS-UMnFX7hBVfVSoXiD7OgH6iRT-xyIuqDnpYQ"


@pytest.fixture
def api_writer():
    yield from _role()


class ModerationHomeserver(agent.FakeHomeserver):
    def moderation_bans(self, room):
        banned = {u for u, membership in self.rooms[room]["members"].items() if membership == "ban"}
        return banned, banned

    def ban(self, room, user):
        self.rooms[room]["members"][user] = "ban"
        self.writes.append(f"ban {room} {user}")

    def unban(self, room, user):
        self.rooms[room]["members"][user] = "leave"
        self.writes.append(f"unban {room} {user}")


def scope_for(org, identity):
    journal = cutoff(org, identity)
    return ErasureScope(journal.id, org.id, journal.cutoff_at, journal.inventory)


def test_v12_creation_http_writer_persistence_command_and_erasure(
    tmp_path, monkeypatch, api_writer
):
    org, ws, _, identity = workspace("r10-v12")
    channel = Channel.objects.create(workspace=ws, name="V12", kind="text", position=0)
    _, token = serialized_own_channel_command(org, channel)
    handlers, homeserver, _, _ = agent.build(tmp_path)
    original = homeserver.create

    def create(*args, **kwargs):
        old = original(*args, **kwargs)
        homeserver.rooms[V12_ROOM] = homeserver.rooms.pop(old)
        for alias in homeserver.aliases:
            if homeserver.aliases[alias] == old:
                homeserver.aliases[alias] = V12_ROOM
        return V12_ROOM

    monkeypatch.setattr(homeserver, "create", create)
    command = deliver(org, token)
    outcome = handlers.handle(agent.CHANNEL_KIND, command["payload"])
    assert outcome.status == "succeeded"
    assert outcome.artefacts["channel_rooms"] == {str(channel.id): V12_ROOM}
    with acting_as(api_writer):
        report_http(command, token, outcome)
    channel.refresh_from_db()
    assert channel.matrix_room_id == V12_ROOM and channel.room_state == "ready"
    payload = services._as_command(EngineCommand.objects.get(id=command["command_id"]))["payload"]
    assert payload["channels"][0]["matrix_room_id"] == V12_ROOM
    assert agent.parse(payload) is not None
    scope = scope_for(org, identity)
    remote, deleted = erasure_remote(homeserver)
    adapter = matrix_erasure.MatrixWorkspaceErasureAdapter(remote, org.issuer)
    assert adapter.verify_proof(scope, adapter.erase_and_verify(scope))
    assert deleted == {V12_ROOM}


@pytest.mark.parametrize(
    "room", ["!x", "!" + "a" * 254, "!legacy:example.test", "!" + "a" * 240 + ":example.test"]
)
def test_supported_room_ids_in_parser_core_and_database(room):
    org, ws, _, _ = workspace("r10-format")
    assert agent.parse(agent.channel_set(1, agent.channel(matrix_room_id=room)))
    assert services._valid_artefacts({"channel_rooms": {agent.TEXT: room}}, services.CHANNELS)
    Channel.objects.create(workspace=ws, name="Room", kind="text", position=0, matrix_room_id=room)


@pytest.mark.parametrize(
    "room",
    [
        "!",
        "!:example.test",
        "!has space:example.test",
        "!a\x01:example.test",
        "!a\x7f:example.test",
        "!a\x80:example.test",
        "!a:example.test\n",
        "!hash\n",
        "!not+base64",
        "!" + "a" * 255,
    ],
)
def test_invalid_room_ids_rejected_across_layers(room):
    org, ws, _, _ = workspace("r10-invalid")
    assert agent.parse(agent.channel_set(1, agent.channel(matrix_room_id=room))) is None
    assert not services._valid_artefacts({"channel_rooms": {agent.TEXT: room}}, services.CHANNELS)
    with pytest.raises(DatabaseError), transaction.atomic():
        Channel.objects.create(
            workspace=ws, name="Invalid", kind="text", position=0, matrix_room_id=room
        )


@pytest.mark.parametrize("fresh", [False, True])
def test_binding_conflict_precedes_removal_calls_and_fingerprint(tmp_path, fresh):
    handlers, homeserver, livekit, state = agent.build(tmp_path)
    channel = agent.channel(kind="audio")
    payload = agent.channel_set(1, channel)
    assert handlers.handle(agent.CHANNEL_KIND, payload).status == "succeeded"
    room = homeserver.resolve(agent.TEXT)
    homeserver.rooms[room]["members"][agent.mx("revoked")] = "join"
    livekit.rooms_[agent.livekit_room(room)] = [agent.mx("revoked")]
    state.keep_calls_owed({room})
    if not fresh:
        state.keep_channel_fingerprints({})
    writes = list(homeserver.writes)
    calls = dict(livekit.rooms_)
    outcome = handlers.handle(
        agent.CHANNEL_KIND,
        {**payload, "channels": [{**channel, "matrix_room_id": "!other:example.test"}]},
    )
    assert outcome.status == "failed"
    assert outcome.artefacts["failed_channel_ids"] == [agent.TEXT]
    assert outcome.artefacts["channel_rooms"] == {}
    assert homeserver.writes == writes and livekit.rooms_ == calls
    assert agent.TEXT not in state.channel_fingerprints()
    # Webhooks and member-set application independently invoke roster enforcement.
    guard = agent.RosterGuard(livekit, None, state, homeserver)
    assert not guard.enforce().removed
    assert not guard.enforce(agent.livekit_room(room)).removed
    handlers.apply(state.member_set(), received=False)
    assert livekit.rooms_ == calls
    assert room in agent.State(tmp_path).disputed_rooms()
    resolved = handlers.handle(
        agent.CHANNEL_KIND,
        {**payload, "channels": [{**channel, "matrix_room_id": room}]},
    )
    assert resolved.status == "succeeded"
    assert state.disputed_rooms() == {"!other:example.test"}
    assert not state.channel_disputes()


@pytest.mark.parametrize("scoped_revision", [None, 3])
def test_dedicated_scope_preserves_legacy_revision_and_moderation(tmp_path, scoped_revision):
    state = agent.State(tmp_path)
    org_id = str(uuid4())
    legacy = state.keep_channel_set(
        5,
        [agent.channel()],
        [agent.ALICE, agent.BOB, agent.CAROL],
        moderation={"banned_subjects": [agent.BOB], "muted_subjects": []},
    )
    if scoped_revision:
        state.keep_channel_set(
            scoped_revision, [], [], scope_id=org_id, shared_realm=True, dedicated_agent=True
        )
    stored = state.keep_channel_set(
        4, [], [], scope_id=org_id, shared_realm=True, dedicated_agent=True
    )
    assert stored == {
        **legacy,
        "organisation_id": org_id,
        "shared_realm": True,
        "dedicated_agent": True,
    }
    state.migrate_dedicated_channel_scope(org_id)
    assert state.channel_set() is None
    assert state.channel_set(scope_id=org_id) == stored


@pytest.mark.parametrize("room_id", ["!" + "a" * 254, "!" + "\U0001f680" * 241 + ":example.test"])
def test_500_maximum_length_bindings_through_http(api_writer, room_id):
    from tenant_agent.handlers import Outcome

    org, ws, _, _ = workspace("r10-large")
    channels = [
        Channel(workspace=ws, name=f"Room {i}", kind="text", position=i) for i in range(500)
    ]
    Channel.objects.bulk_create(channels)
    _, token = services.issue_credential(organisation_id=org.id)
    with transaction.atomic():
        emit_channel_set(
            organisation_id=org.id,
            reason="test",
            all_members=[],
            channels=[agent.channel(channel_id=str(c.id), members=[]) for c in channels],
        )
    command = deliver(org, token)
    rooms = {str(c.id): room_id for c in channels}
    outcome = Outcome("succeeded", artefacts={"revision_applied": 1, "channel_rooms": rooms})
    assert len(room_id) == 255
    assert 16000 < len(json.dumps(outcome.as_dict())) < 2 * 1024 * 1024
    with acting_as(api_writer):
        report_http(command, token, outcome)
    assert (
        Channel.objects.filter(workspace=ws, room_state="ready", matrix_room_id=room_id).count()
        == 500
    )


@pytest.mark.parametrize("old_agent_result", [False, True])
def test_newer_set_before_delayed_command_closes_without_projection(tmp_path, old_agent_result):
    org, ws, _, _ = workspace("r10-delayed")
    first = Channel.objects.create(workspace=ws, name="First", kind="text", position=0)
    _, token = serialized_own_channel_command(org, first)
    older = deliver(org, token)
    added = Channel.objects.create(workspace=ws, name="Added", kind="text", position=1)
    with transaction.atomic():
        emit_channel_set(
            organisation_id=org.id,
            reason="test",
            all_members=[agent.ALICE, agent.BOB, agent.CAROL],
            channels=[agent.channel(channel_id=str(c.id)) for c in (first, added)],
        )
    newer = deliver(org, token)
    handlers, _, _, _ = agent.build(tmp_path)
    outcome = handlers.handle(agent.CHANNEL_KIND, newer["payload"])
    report_http(newer, token, outcome)
    before = list(Channel.objects.filter(workspace=ws).order_by("id").values())
    late = handlers.handle(agent.CHANNEL_KIND, older["payload"])
    assert late.status == "succeeded" and late.artefacts == {
        "revision_applied": newer["payload"]["revision"]
    }
    if old_agent_result:
        late = outcome
    # Exercise a dispatched old command too, rather than only the superseded fast path.
    EngineCommand.objects.filter(id=older["command_id"]).update(state="dispatched")
    report_http(older, token, late)
    assert list(Channel.objects.filter(workspace=ws).order_by("id").values()) == before
    assert EngineCommand.objects.get(id=older["command_id"]).state == "succeeded"


@pytest.mark.parametrize("ownership", ["owned", "creator", "policy", "organisation"])
def test_recover_preupgrade_closed_evicted_deleted_room(tmp_path, api_writer, ownership):
    org, ws, _, identity = workspace("r10-closed")
    current = Channel.objects.create(workspace=ws, name="Current", kind="text", position=0)
    removed = Channel.objects.create(
        workspace=ws, name="Deleted", kind="text", position=1, lifecycle="deleted"
    )
    handlers, homeserver, _, state = agent.build(tmp_path)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND, agent.channel_set(1, agent.channel(channel_id=str(removed.id)))
        ).status
        == "succeeded"
    )
    room = homeserver.resolve(str(removed.id))
    assert handlers.handle(agent.CHANNEL_KIND, agent.channel_set(1)).status == "succeeded"
    assert str(removed.id) not in state.channel_rooms()
    policy = homeserver.rooms[room]["state"][(agent.POLICY, "")]
    assert policy["archived"] and not policy.get("organisation_id")
    if ownership == "creator":
        homeserver.creators[room] = agent.mx("somebody")
    elif ownership == "policy":
        policy["channel_id"] = str(uuid4())
    elif ownership == "organisation":
        policy["organisation_id"] = str(uuid4())
    _, token = serialized_own_channel_command(org, current)
    command = deliver(org, token)
    assert command["payload"]["legacy_deleted_channel_ids"] == [str(removed.id)]
    outcome = handlers.handle(agent.CHANNEL_KIND, command["payload"])
    with acting_as(api_writer):
        report_http(command, token, outcome)
    removed.refresh_from_db()
    if ownership != "owned":
        assert outcome.status == "succeeded" and removed.matrix_room_id == ""
        assert outcome.artefacts["checked_deleted_channel_ids"] == [str(removed.id)]
        assert not outcome.artefacts.get("deleted_channel_rooms")
        return
    assert outcome.status == "succeeded" and removed.matrix_room_id == room
    scope = scope_for(org, identity)
    remote, deleted = erasure_remote(homeserver)
    adapter = matrix_erasure.MatrixWorkspaceErasureAdapter(remote, org.issuer)
    assert adapter.verify_proof(scope, adapter.erase_and_verify(scope))
    assert room in deleted


@pytest.mark.parametrize("conflicting_alias", [False, True])
def test_erasure_uses_durable_binding_without_alias(tmp_path, conflicting_alias):
    org, ws, _, identity = workspace("r10-noalias")
    channel = Channel.objects.create(workspace=ws, name="Legacy", kind="text", position=0)
    handlers, homeserver, _, _ = agent.build(tmp_path)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND, agent.channel_set(1, agent.channel(channel_id=str(channel.id)))
        ).status
        == "succeeded"
    )
    room = homeserver.resolve(str(channel.id))
    channel.matrix_room_id = room
    channel.save(update_fields=["matrix_room_id"])
    scope = scope_for(org, identity)
    remote, deleted = erasure_remote(homeserver)
    remote.resolve_for_erasure.side_effect = lambda *a, **kw: (
        "!other:example.test" if conflicting_alias else None
    )
    adapter = matrix_erasure.MatrixWorkspaceErasureAdapter(remote, org.issuer)
    if conflicting_alias:
        with pytest.raises(matrix_erasure.MatrixErasureHoldError, match="ownership mismatch"):
            adapter.erase_and_verify(scope)
        assert not deleted
    else:
        assert adapter.verify_proof(scope, adapter.erase_and_verify(scope))
        assert deleted == {room}


def test_fifty_rooms_advance_under_tight_budget(tmp_path, monkeypatch):
    org, ws, _, identity = workspace("r10-budget")
    channels = [Channel(workspace=ws, name=f"Room {i}", kind="text", position=i) for i in range(50)]
    Channel.objects.bulk_create(channels)
    handlers, homeserver, _, _ = agent.build(tmp_path)
    payload = agent.channel_set(1, *(agent.channel(channel_id=str(c.id)) for c in channels))
    payload.update(organisation_id=str(org.id), shared_realm=True, dedicated_agent=True)
    assert handlers.handle(agent.CHANNEL_KIND, payload).status == "succeeded"
    scope = scope_for(org, identity)
    remote, deleted = erasure_remote(homeserver)
    clock = [0.0]
    original = remote.erasure_request.side_effect
    verified = set()

    def request(method, path, *args, **kwargs):
        from urllib.parse import unquote

        clock[0] += 0.02
        room = next((unquote(p) for p in path.split("/") if unquote(p).startswith("!")), "")
        if path.endswith("/state"):
            verified.add(room)
        if method == "DELETE":
            assert room in verified
            assert (
                MatrixErasureRoom.objects.filter(
                    erasure_id=scope.request_id, local_only_verified=True
                ).count()
                == 50
            )
        return original(method, path, *args, **kwargs)

    remote.erasure_request.side_effect = request
    monkeypatch.setattr("apps.orgs.matrix_erasure.time.monotonic", lambda: clock[0])
    adapter = matrix_erasure.MatrixWorkspaceErasureAdapter(remote, org.issuer, budget_s=0.5)
    counts = []
    for _ in range(30):
        verified.clear()
        try:
            proof = adapter.erase_and_verify(scope)
            break
        except (ValueError, matrix_erasure.MatrixErasureHoldError):
            rows = MatrixErasureRoom.objects.filter(erasure_id=scope.request_id)
            count = (
                rows.filter(local_only_verified=True).count()
                + rows.filter(absent_at__isnull=False).count()
            )
            assert count > (counts[-1] if counts else 0)
            counts.append(count)
    else:
        pytest.fail("bounded erasure failed to make steady progress")
    assert counts and len(deleted) == 50
    assert adapter.verify_proof(scope, proof)


def test_delayed_scope_transition_applies_highest_legacy_moderation(tmp_path):
    handlers, homeserver, _, state = agent.build(tmp_path, homeserver=ModerationHomeserver())
    legacy = {
        **agent.channel_set(5, agent.channel()),
        "banned_subjects": [agent.BOB],
        "muted_subjects": [],
    }
    assert handlers.handle(agent.CHANNEL_KIND, legacy).status == "succeeded"
    org_id = str(uuid4())
    delayed = {
        **agent.channel_set(4),
        "organisation_id": org_id,
        "shared_realm": True,
        "dedicated_agent": True,
    }
    outcome = handlers.handle(agent.CHANNEL_KIND, delayed)
    assert outcome.status == "succeeded" and outcome.artefacts == {"revision_applied": 5}
    stored = state.channel_set(scope_id=org_id)
    assert state.channel_set() is None
    assert stored["revision"] == 5 and stored["banned_subjects"] == [agent.BOB]
    assert stored["channels"] == legacy["channels"]
    policy = homeserver.room_of(agent.TEXT)["state"][(agent.POLICY, "")]
    assert policy["organisation_id"] == org_id and policy["banned"] == [agent.mx(agent.BOB)]
    assert agent.mx(agent.BOB) not in homeserver.joined(agent.TEXT)
    assert handlers.handle(agent.CHANNEL_KIND, {**delayed, "revision": 6}).status == "failed"
    assert state.channel_set(scope_id=org_id) == stored


def test_community_agent_cannot_recover_deleted_unscoped_room():
    from tenant_agent.handlers import Outcome

    host, _, _, _ = workspace("community", community=True)
    org, ws, _, _ = workspace("r10-recovery")
    deleted = Channel.objects.create(
        workspace=ws, name="Deleted", kind="text", position=0, lifecycle="deleted"
    )
    _, token = services.issue_credential(organisation_id=host.id)
    with transaction.atomic():
        emit_channel_set(organisation_id=org.id, reason="test", all_members=[], channels=[])
    command = deliver(org, token)
    assert "dedicated_agent" not in command["payload"]
    assert "legacy_deleted_channel_ids" not in command["payload"]
    assert (
        agent.parse({**command["payload"], "legacy_deleted_channel_ids": [str(deleted.id)]}) is None
    )
    forged = Outcome(
        "succeeded", artefacts={"deleted_channel_rooms": {str(deleted.id): "!legacy:example.test"}}
    )
    with pytest.raises(services.InvalidResultError):
        services.report(services.authenticate(token), command["command_id"], forged.as_dict())
    deleted.refresh_from_db()
    assert deleted.matrix_room_id == ""


def test_restart_migration_preserves_legacy_set_before_deleting_source(tmp_path):
    handlers, homeserver, _, state = agent.build(tmp_path, homeserver=ModerationHomeserver())
    legacy = {
        **agent.channel_set(5, agent.channel()),
        "banned_subjects": [agent.BOB],
        "muted_subjects": [],
    }
    assert handlers.handle(agent.CHANNEL_KIND, legacy).status == "succeeded"
    org_id = str(uuid4())
    scoped = {
        **agent.channel_set(4),
        "organisation_id": org_id,
        "shared_realm": True,
        "dedicated_agent": True,
    }
    # Reproduce an interrupted migration written by the pre-upgrade process.
    destination = tmp_path / "orgs" / org_id / "channel_set.json"
    destination.parent.mkdir(parents=True)
    destination.write_text(json.dumps(scoped))
    outcome = handlers.apply_channels(scoped)
    assert outcome.status == "succeeded" and outcome.artefacts["revision_applied"] == 5
    stored = state.channel_set(scope_id=org_id)
    assert stored["channels"] == legacy["channels"] and stored["banned_subjects"] == [agent.BOB]
    assert state.channel_set() is None
    assert agent.mx(agent.BOB) not in homeserver.joined(agent.TEXT)
