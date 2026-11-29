"""Coherent roster fences, recoverable repairs and fresh destructive authority."""

import importlib
import re
from copy import deepcopy
from unittest.mock import Mock
from uuid import uuid4

import pytest
import test_tenant_agent_channels as agent
from django.db import DatabaseError, connection, transaction
from test_h2_3_governance import governed as governed, proposal, world as world
from test_workspace_lifecycle_and_finops_guard import matrix_scope
from test_workspace_lifecycle_round12 import guest_body

from apps.engine_intents import services as intent_services
from apps.orgs import matrix_erasure
from apps.orgs.lifecycle_models import MatrixErasureRoom
from apps.workspaces import bridges
from apps.workspaces.models import Channel, SingleChannelGuestGrant
from tenant_agent import state as disk

pytestmark = pytest.mark.django_db(transaction=True)


def audio_state(tmp_path, scope=None):
    handlers, homeserver, livekit, state = agent.build(tmp_path)
    payload = agent.channel_set(1, agent.channel(kind="audio"))
    if scope:
        payload.update(organisation_id=scope, shared_realm=True)
    assert handlers.handle(agent.CHANNEL_KIND, payload).status == "succeeded"
    room = state.channel_rooms(scope_id=scope)[agent.TEXT]
    livekit.rooms_[agent.livekit_room(room)] = [agent.mx(agent.ALICE)]
    return handlers, homeserver, livekit, state, room


def test_guard_preserves_dispute_fences_without_synapse(tmp_path):
    _, _, livekit, state, room = audio_state(tmp_path)
    state.hold_channel_dispute(agent.TEXT, {room})
    assert not agent.RosterGuard(livekit, None, state).enforce().removed


@pytest.mark.parametrize("scope", [None, "11111111-1111-4111-8111-111111111111"])
def test_guard_keeps_fence_from_roster_read_during_concurrent_repair(tmp_path, monkeypatch, scope):
    _, homeserver, livekit, state, room = audio_state(tmp_path, scope)
    state.hold_channel_dispute(agent.TEXT, {room, "!other"}, scope_id=scope)
    guard = agent.RosterGuard(livekit, None, state, homeserver)
    original = guard._audio_roster

    def repair_after_roster():
        roster = original()
        state.resolve_channel_dispute(agent.TEXT, scope_id=scope)
        return roster

    monkeypatch.setattr(guard, "_audio_roster", repair_after_roster)
    assert not guard.enforce().removed
    assert not state.disputed_rooms(scope_id=scope)
    assert not guard.enforce().removed


@pytest.mark.parametrize("scope", [None, "11111111-1111-4111-8111-111111111111"])
def test_live_mismatch_and_startup_rebuild_preupgrade_fences(tmp_path, scope):
    _, homeserver, livekit, state, room = audio_state(tmp_path, scope)
    state.keep_channel_set(
        2, [agent.channel(kind="audio", members=[], matrix_room_id="!other")], [], scope_id=scope
    )
    # Pre-upgrade interruption: the new snapshot reached disk before its fences.
    state.keep_disputed_rooms(set(), scope_id=scope)
    (state._scope_dir(scope) / "channel_disputes.json").unlink()
    livekit.rooms_[agent.livekit_room("!other")] = [agent.mx(agent.ALICE)]
    assert not agent.RosterGuard(livekit, None, state, homeserver).enforce().removed
    _, _, _, restarted = agent.build(tmp_path, homeserver=homeserver, livekit=livekit)
    assert restarted.disputed_rooms(scope_id=scope) == {room, "!other"}
    assert restarted.channel_disputes(scope_id=scope)[agent.TEXT] == sorted({room, "!other"})


def test_retaining_disputed_channel_without_binding_never_mutates_room(tmp_path):
    handlers, homeserver, _, state, room = audio_state(tmp_path)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            agent.channel_set(2, agent.channel(kind="audio", members=[], matrix_room_id="!other")),
        ).status
        == "failed"
    )
    before = deepcopy(homeserver.rooms)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND, agent.channel_set(3, agent.channel(kind="audio", members=[]))
        ).status
        == "failed"
    )
    assert homeserver.rooms == before
    assert state.disputed_rooms() == {room, "!other"}
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            agent.channel_set(4, agent.channel(kind="audio", matrix_room_id=room)),
        ).status
        == "succeeded"
    )
    assert state.disputed_rooms() == {"!other"}
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            agent.channel_set(5, agent.channel(kind="audio")),
        ).status
        == "succeeded"
    )


@pytest.mark.parametrize("close", [False, True])
def test_old_interrupted_resolution_is_recoverable_on_repair_or_close(tmp_path, close):
    handlers, _, _, state, room = audio_state(tmp_path)
    state.keep_disputed_rooms({room, "!other"})
    # Old write ordering had already removed the channel entry at this point.
    (tmp_path / "channel_disputes.json").write_text("{}")
    payload = (
        agent.channel_set(2)
        if close
        else agent.channel_set(2, agent.channel(kind="audio", matrix_room_id=room))
    )
    assert handlers.handle(agent.CHANNEL_KIND, payload).status == "succeeded"
    assert state.disputed_rooms() == {"!other"}


def test_resolution_crash_keeps_retryable_channel_and_preserves_shared_hold(tmp_path, monkeypatch):
    state = agent.State(tmp_path)
    state.hold_channel_dispute("a", {"!own", "!shared"})
    state.hold_channel_dispute("b", {"!shared"})
    original = disk._write

    def crash(path, value):
        if path.name == "channel_disputes.json":
            raise OSError("simulated interruption")
        original(path, value)

    with monkeypatch.context() as patch:
        patch.setattr(disk, "_write", crash)
        with pytest.raises(OSError, match="simulated interruption"):
            state.resolve_channel_dispute("a", resolved_rooms={"!own"})
    restarted = agent.State(tmp_path)
    assert "a" in restarted.channel_disputes()
    assert restarted.disputed_rooms() == {"!shared"}
    restarted.resolve_channel_dispute("a", resolved_rooms={"!own"})
    assert restarted.channel_disputes() == {"b": ["!shared"]}
    assert restarted.disputed_rooms() == {"!shared"}


def test_cached_fifty_first_ownership_hold_does_not_fail_live_convergence(tmp_path):
    handlers, homeserver, _, state = agent.build(tmp_path)
    scope = str(uuid4())
    deleted = [str(uuid4()) for _ in range(51)]
    base = dict(organisation_id=scope, dedicated_agent=True, shared_realm=True)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {**agent.channel_set(1, *(agent.channel(channel_id=cid) for cid in deleted)), **base},
        ).status
        == "succeeded"
    )
    rooms = state.channel_rooms(scope_id=scope)
    for room in rooms.values():
        homeserver.rooms[room]["state"][(agent.POLICY, "")]["organisation_id"] = str(uuid4())
    before = deepcopy(homeserver.rooms)
    outcome = handlers.handle(
        agent.CHANNEL_KIND,
        {
            **agent.channel_set(2, agent.channel()),
            **base,
            "legacy_deleted_channel_ids": deleted[:50],
        },
    )
    assert outcome.status == "succeeded"
    assert set(outcome.artefacts["checked_deleted_channel_ids"]) == set(deleted[:50])
    assert intent_services._valid_artefacts(outcome.artefacts, intent_services.CHANNELS)
    assert not outcome.artefacts.get("deleted_channel_rooms")
    assert all(homeserver.rooms[room] == before[room] for room in rooms.values())
    assert state.held_deleted_channels(scope_id=scope) == set(deleted)
    assert state.disputed_rooms(scope_id=scope) == set(rooms.values())


def test_guard_single_revision_snapshot_and_linear_scope_reads(tmp_path, monkeypatch):
    handlers, homeserver, livekit, state, room = audio_state(tmp_path)
    guard = agent.RosterGuard(livekit, None, state, homeserver)
    orig_disputed = state.disputed_rooms
    mutated = False

    def interleave_conflict_then_omit(*, scope_id=None):
        nonlocal mutated
        res = orig_disputed(scope_id=scope_id)
        if not mutated and scope_id is None:
            mutated = True
            assert (
                handlers.handle(
                    agent.CHANNEL_KIND,
                    agent.channel_set(
                        2, agent.channel(kind="audio", members=[], matrix_room_id="!other")
                    ),
                ).status
                == "failed"
            )
            assert (
                handlers.handle(
                    agent.CHANNEL_KIND,
                    agent.channel_set(3, agent.channel(kind="audio", members=[]), all_members=[]),
                ).status
                == "failed"
            )
        return res

    with monkeypatch.context() as patch:
        patch.setattr(state, "disputed_rooms", interleave_conflict_then_omit)
        assert not guard.enforce().removed

    # Verify O(N) channel_set reads across host + 100 shared scopes.
    for _ in range(100):
        sid = str(uuid4())
        state.keep_channel_set(1, [], [], scope_id=sid, shared_realm=True)
    reads = 0
    orig_cs = state.channel_set

    def count_cs(*, scope_id=None):
        nonlocal reads
        reads += 1
        return orig_cs(scope_id=scope_id)

    with monkeypatch.context() as patch:
        patch.setattr(state, "channel_set", count_cs)
        guard.enforce()
    assert reads <= 250


def test_readded_held_channel_validates_ownership_before_evicting_or_unfencing(tmp_path):
    handlers, homeserver, livekit, state = agent.build(tmp_path)
    scope = str(uuid4())
    base = dict(organisation_id=scope, dedicated_agent=True, shared_realm=True)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {**agent.channel_set(1, agent.channel(kind="audio")), **base},
        ).status
        == "succeeded"
    )
    room = state.channel_rooms(scope_id=scope)[agent.TEXT]
    livekit.rooms_[agent.livekit_room(room)] = [agent.mx(agent.ALICE)]
    homeserver.rooms[room]["state"][(agent.POLICY, "")]["organisation_id"] = str(uuid4())
    assert (
        handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(2), **base}).status == "succeeded"
    )
    before_members = deepcopy(homeserver.rooms[room]["members"])
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    3, agent.channel(kind="audio", members=[], matrix_room_id=room), all_members=[]
                ),
                **base,
            },
        ).status
        == "failed"
    )
    assert homeserver.rooms[room]["members"] == before_members
    assert state.disputed_rooms(scope_id=scope) == {room}
    assert state.held_deleted_channels(scope_id=scope) == {agent.TEXT}
    assert not agent.RosterGuard(livekit, None, state, homeserver).enforce().removed


def test_ordinary_deleted_creator_check_crash_fence_and_repair_retry(tmp_path, monkeypatch):
    handlers, homeserver, livekit, state = agent.build(tmp_path)
    scope = str(uuid4())
    base = dict(organisation_id=scope, dedicated_agent=True, shared_realm=True)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {**agent.channel_set(1, agent.channel(kind="audio")), **base},
        ).status
        == "succeeded"
    )
    room = state.channel_rooms(scope_id=scope)[agent.TEXT]
    livekit.rooms_[agent.livekit_room(room)] = [agent.mx(agent.ALICE)]
    # Matching scoped policy, but creator belongs to another user.
    homeserver.creators[room] = "@intruder:example.test"
    before = deepcopy(homeserver.rooms[room])
    assert (
        handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(2), **base}).status == "succeeded"
    )
    assert homeserver.rooms[room] == before
    assert state.disputed_rooms(scope_id=scope) == {room}
    assert state.held_deleted_channels(scope_id=scope) == {agent.TEXT}

    # Pre-upgrade interrupted hold where disputed_rooms was lost is rebuilt on startup.
    state.keep_disputed_rooms(set(), scope_id=scope)
    (state._scope_dir(scope) / "channel_disputes.json").unlink()
    restarted_handlers, _, _, restarted = agent.build(
        tmp_path, homeserver=homeserver, livekit=livekit
    )
    assert restarted.disputed_rooms(scope_id=scope) == {room}
    assert not agent.RosterGuard(livekit, None, restarted, homeserver).enforce().removed

    # Repairing remote ownership lets the next ordinary deleted pass close and unfence the room.
    homeserver.creators.pop(room)
    assert (
        restarted_handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(3), **base}).status
        == "succeeded"
    )
    assert agent.TEXT not in restarted.channel_rooms(scope_id=scope)
    assert not restarted.held_deleted_channels(scope_id=scope)
    assert not restarted.disputed_rooms(scope_id=scope)


def test_readded_held_channel_with_matching_binding_clears_hold_and_later_closes(tmp_path):
    handlers, homeserver, _, state = agent.build(tmp_path)
    scope = str(uuid4())
    base = dict(organisation_id=scope, dedicated_agent=True, shared_realm=True)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND, {**agent.channel_set(1, agent.channel()), **base}
        ).status
        == "succeeded"
    )
    room = state.channel_rooms(scope_id=scope)[agent.TEXT]
    homeserver.rooms[room]["state"][(agent.POLICY, "")]["organisation_id"] = str(uuid4())
    assert (
        handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(2), **base}).status == "succeeded"
    )
    assert state.held_deleted_channels(scope_id=scope) == {agent.TEXT}
    assert state.disputed_rooms(scope_id=scope) == {room}

    homeserver.rooms[room]["state"][(agent.POLICY, "")]["organisation_id"] = scope
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {**agent.channel_set(3, agent.channel(matrix_room_id=room)), **base},
        ).status
        == "succeeded"
    )
    assert not state.held_deleted_channels(scope_id=scope)
    assert not state.disputed_rooms(scope_id=scope)
    assert (
        handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(4), **base}).status == "succeeded"
    )
    assert agent.TEXT not in state.channel_rooms(scope_id=scope)


@pytest.mark.parametrize("action", ["grant", "join", "event", "call", "session"])
def test_guest_cannot_claim_another_channels_known_legacy_room(governed, action):
    org, ws, _, _ = governed[0]
    governed[2][0] = Channel.objects.create(
        workspace=ws, name="Claimant", kind="audio", position=11
    )
    room = "!known:local.example.org"
    Channel.objects.create(
        workspace=ws, name="Owner", kind="audio", position=12, matrix_room_id=room
    )
    body = guest_body(governed, room)
    if action == "grant":
        with pytest.raises(bridges.RefusalError):
            bridges.grant_guest(
                verified=governed[0][3][0],
                organisation_id=org.id,
                body=body,
                request_id=str(uuid4()),
            )
        assert not SingleChannelGuestGrant.objects.exists()
    else:
        SingleChannelGuestGrant.objects.create(
            organisation_id=org.id,
            single_channel=governed[2][0],
            guest_identity_id=body["guestIdentityId"],
            matrix_user_id=body["matrixUserId"],
            matrix_room_id=room,
            expires_at=body["expiresAt"],
            allow_calls=True,
        )
        assert not bridges.matrix_authority(
            organisation_id=org.id,
            room_id="" if action == "session" else room,
            user_id=body["matrixUserId"],
            action=action,
        )["allowed"]


@pytest.mark.parametrize("change", ["owner", "alias", "none"])
def test_purge_retry_qualifies_after_delete_status_with_one_fresh_read(world, monkeypatch, change):
    org, channel, scope = matrix_scope(world, matrix_room_id="!owned:example.test")
    MatrixErasureRoom.objects.create(
        erasure_id=scope.request_id,
        channel_id=channel.id,
        server_name="example.test",
        room_id="!owned:example.test",
        local_only_verified=True,
        deletion_id="old-task",
    )
    remote = Mock(server_name="example.test")
    bot = "@agent:example.test"
    events = []
    clock = [0.0]
    changed = False
    deleted = False

    def resolve(*args, **kwargs):
        clock[0] += 1.5
        events.append("alias")
        return "!rebound:example.test" if changed and change == "alias" else "!owned:example.test"

    def request(method, path, *args, **kwargs):
        nonlocal changed, deleted
        events.append((method, path))
        if method == "GET":
            clock[0] += 1.5
        if path.endswith("/whoami"):
            return 200, {"user_id": bot}
        if path.endswith("/delete_status"):
            changed = True
            return 200, {"results": [{"status": "failed"}]}
        if path.endswith("/state"):
            return 200, {
                "state": [
                    {"type": "m.room.create", "sender": bot, "content": {"m.federate": False}},
                    {
                        "type": "io.kodera.room.policy",
                        "sender": bot,
                        "content": {
                            "channel_id": str(channel.id),
                            "organisation_id": str(uuid4())
                            if changed and change == "owner"
                            else str(org.id),
                        },
                    },
                ]
            }
        if method == "DELETE":
            deleted = True
            assert clock[0] <= 9.0
            return 200, {"delete_id": "new-task"}
        return (404 if deleted else 200), {}

    remote.resolve_for_erasure.side_effect = resolve
    remote.erasure_request.side_effect = request
    monkeypatch.setattr(matrix_erasure.time, "monotonic", lambda: clock[0])
    adapter = matrix_erasure.MatrixWorkspaceErasureAdapter(remote, org.issuer)
    with pytest.raises(ValueError):
        adapter.erase_and_verify(scope)
    assert deleted == (change == "none")
    assert events.index("alias") > next(
        i for i, e in enumerate(events) if isinstance(e, tuple) and e[1].endswith("/delete_status")
    )
    assert events.count("alias") == 1


@pytest.mark.parametrize("progress", ["absent", "pending_then_absent"])
def test_phase_two_qualifies_once_before_recording_absence(world, monkeypatch, progress):
    org, channel, scope = matrix_scope(world, matrix_room_id="!owned:example.test")
    MatrixErasureRoom.objects.create(
        erasure_id=scope.request_id,
        channel_id=channel.id,
        server_name="example.test",
        room_id="!owned:example.test",
        local_only_verified=True,
        deletion_id="old-task",
    )
    remote = Mock(server_name="example.test")
    details = 0
    calls = []

    def request(method, path, *args, **kwargs):
        nonlocal details
        calls.append((method, path))
        if path.endswith("/whoami"):
            return 200, {"user_id": "@agent:example.test"}
        if path.endswith("/delete_status"):
            return 200, {"results": [{"status": "purging"}]}
        if path.endswith("/block"):
            return 200, {"block": True}
        if path.endswith("/state"):
            return 404, {}
        details += 1
        return (200 if progress == "pending_then_absent" and details == 1 else 404), {}

    remote.erasure_request.side_effect = request
    remote.resolve_for_erasure.return_value = None
    adapter = matrix_erasure.MatrixWorkspaceErasureAdapter(remote, org.issuer)
    qualify = Mock(wraps=adapter._qualify_room)
    monkeypatch.setattr(adapter, "_qualify_room", qualify)
    adapter.erase_and_verify(scope)
    assert qualify.call_count == 1
    assert not any(method == "DELETE" for method, _ in calls)
    assert MatrixErasureRoom.objects.get(erasure_id=scope.request_id).absent_at is not None


def test_phase_two_404_details_holds_when_room_state_still_exists(world):
    org, channel, scope = matrix_scope(world, matrix_room_id="!owned:example.test")
    MatrixErasureRoom.objects.create(
        erasure_id=scope.request_id,
        channel_id=channel.id,
        server_name="example.test",
        room_id="!owned:example.test",
        local_only_verified=True,
        deletion_id="old-task",
    )
    remote = Mock(server_name="example.test")
    bot = "@agent:example.test"

    def request(method, path, *args, **kwargs):
        if path.endswith("/whoami"):
            return 200, {"user_id": bot}
        if path.endswith("/block"):
            return 200, {"block": True}
        if path.endswith("/state"):
            return 200, {
                "state": [
                    {"type": "m.room.create", "sender": bot, "content": {"m.federate": False}},
                    {
                        "type": "io.kodera.room.policy",
                        "sender": bot,
                        "content": {
                            "channel_id": str(channel.id),
                            "organisation_id": str(org.id),
                        },
                    },
                ]
            }
        return 404, {}

    remote.erasure_request.side_effect = request
    remote.resolve_for_erasure.return_value = None
    adapter = matrix_erasure.MatrixWorkspaceErasureAdapter(remote, org.issuer)
    with pytest.raises(matrix_erasure.MatrixErasureHoldError, match="state remains readable"):
        adapter.erase_and_verify(scope)
    assert MatrixErasureRoom.objects.get(erasure_id=scope.request_id).absent_at is None


def test_guest_cannot_claim_partner_agreement_room_without_channel_agreement(governed):
    proposal(governed)
    org, ws, _, _ = governed[0]
    governed[2][0] = Channel.objects.create(workspace=ws, name="Claimant", kind="text", position=13)
    body = guest_body(governed, "!shared:local.example.org")
    with pytest.raises(bridges.RefusalError):
        bridges.grant_guest(
            verified=governed[0][3][0],
            organisation_id=org.id,
            body=body,
            request_id=str(uuid4()),
        )


def test_readded_held_room_rejects_foreign_creator_and_preserves_fence(tmp_path):
    handlers, homeserver, livekit, state = agent.build(tmp_path)
    scope = str(uuid4())
    base = dict(organisation_id=scope, dedicated_agent=True, shared_realm=True)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND, {**agent.channel_set(1, agent.channel(kind="audio")), **base}
        ).status
        == "succeeded"
    )
    room = state.channel_rooms(scope_id=scope)[agent.TEXT]
    livekit.rooms_[agent.livekit_room(room)] = [agent.mx(agent.ALICE)]
    homeserver.creators[room] = "@intruder:example.test"
    assert (
        handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(2), **base}).status == "succeeded"
    )
    before_members = deepcopy(homeserver.rooms[room]["members"])
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    3, agent.channel(kind="audio", members=[], matrix_room_id=room), all_members=[]
                ),
                **base,
            },
        ).status
        == "failed"
    )
    assert homeserver.rooms[room]["members"] == before_members
    assert state.disputed_rooms(scope_id=scope) == {room}
    assert not agent.RosterGuard(livekit, None, state, homeserver).enforce().removed


def test_legacy_alias_conflict_is_not_overridden_by_ordinary_deleted_loop(tmp_path):
    handlers, homeserver, _, state = agent.build(tmp_path)
    scope = str(uuid4())
    base = dict(organisation_id=scope, dedicated_agent=True, shared_realm=True)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND, {**agent.channel_set(1, agent.channel()), **base}
        ).status
        == "succeeded"
    )
    room_a = state.channel_rooms(scope_id=scope)[agent.TEXT]
    room_b = "!rebound:acme.kodera.io"
    homeserver.rooms[room_b] = {"state": {}, "members": {}}
    homeserver.creators[room_b] = "@intruder:acme.kodera.io"
    homeserver.aliases[f"#kodera-ch-{agent.TEXT}:{agent.SERVER}"] = room_b
    outcome = handlers.handle(
        agent.CHANNEL_KIND,
        {**agent.channel_set(2), **base, "legacy_deleted_channel_ids": [agent.TEXT]},
    )
    assert outcome.status == "succeeded"
    assert outcome.artefacts["deleted_channel_rooms"] == {agent.TEXT: room_a}
    assert "checked_deleted_channel_ids" not in outcome.artefacts
    assert homeserver.rooms[room_a]["state"][(agent.POLICY, "")]["archived"] is True
    assert state.disputed_rooms(scope_id=scope) == {room_b}
    # Subsequent ordinary pass without legacy_deleted_channel_ids keeps the foreign alias fenced.
    assert (
        handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(3), **base}).status == "succeeded"
    )
    assert state.disputed_rooms(scope_id=scope) == {room_b}


def test_pending_deletion_and_shared_or_default_refusals_keep_room_fenced(tmp_path):
    for scope, shared in [(None, False), (str(uuid4()), True)]:
        sub = tmp_path / (scope or "default")
        handlers, homeserver, livekit, state = agent.build(sub)
        extra = dict(organisation_id=scope, shared_realm=True) if shared else {}
        assert (
            handlers.handle(
                agent.CHANNEL_KIND, {**agent.channel_set(1, agent.channel(kind="audio")), **extra}
            ).status
            == "succeeded"
        )
        room = state.channel_rooms(scope_id=scope)[agent.TEXT]
        livekit.rooms_[agent.livekit_room(room)] = [agent.mx(agent.ALICE)]
        homeserver.creators[room] = "@intruder:example.test"
        state.keep_channel_set(2, [], [], scope_id=scope, shared_realm=shared)
        # Guard running between keep_channel_set and apply_channels must not evict.
        assert not agent.RosterGuard(livekit, None, state, homeserver).enforce().removed
        assert (
            handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(3), **extra}).status
            == "failed"
        )
        assert room in state.disputed_rooms(scope_id=scope)
        assert not agent.RosterGuard(livekit, None, state, homeserver).enforce().removed


def test_fifty_first_held_deleted_channel_rotates_and_closes_after_repair(tmp_path):
    handlers, homeserver, _, state = agent.build(tmp_path)
    scope = str(uuid4())
    deleted = sorted(str(uuid4()) for _ in range(51))
    base = dict(organisation_id=scope, dedicated_agent=True, shared_realm=True)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {**agent.channel_set(1, *(agent.channel(channel_id=cid) for cid in deleted)), **base},
        ).status
        == "succeeded"
    )
    rooms = state.channel_rooms(scope_id=scope)
    for room in rooms.values():
        homeserver.rooms[room]["state"][(agent.POLICY, "")]["organisation_id"] = str(uuid4())
    # Two passes hold all 51 (50 on pass 1 + 1 on pass 2) and rotate the queue.
    assert (
        handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(2), **base}).status == "succeeded"
    )
    assert (
        handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(3), **base}).status == "succeeded"
    )
    assert len(state.held_deleted_channels(scope_id=scope)) == 51
    last_cid = deleted[-1]
    homeserver.rooms[rooms[last_cid]]["state"][(agent.POLICY, "")]["organisation_id"] = scope
    assert (
        handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(4), **base}).status == "succeeded"
    )
    assert (
        handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(5), **base}).status == "succeeded"
    )
    assert last_cid not in state.held_deleted_channels(scope_id=scope)
    assert last_cid not in state.channel_rooms(scope_id=scope)


def test_resolving_one_channel_preserves_interrupted_unrelated_hold(tmp_path):
    handlers, homeserver, _, state = agent.build(tmp_path)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            agent.channel_set(
                1,
                agent.channel(channel_id=agent.TEXT, kind="audio"),
                agent.channel(channel_id=agent.AUDIO, kind="audio"),
            ),
        ).status
        == "succeeded"
    )
    room_a = state.channel_rooms()[agent.TEXT]
    room_b = state.channel_rooms()[agent.AUDIO]
    # Simulate hold_channel_dispute interrupted after disputed_rooms.json write for both a cached
    # resolved room (room_b) and an unrelated uncached alias ("!orphan-hold"), plus un-rebound room_a.
    state.keep_disputed_rooms({room_a, room_b, "!orphan-hold"})
    outcome = handlers.handle(
        agent.CHANNEL_KIND,
        agent.channel_set(
            2,
            agent.channel(channel_id=agent.TEXT, kind="audio"),
            agent.channel(channel_id=agent.AUDIO, kind="audio", matrix_room_id=room_b),
        ),
    )
    assert outcome.status == "failed"
    assert outcome.artefacts["failed_channel_ids"] == [agent.TEXT]
    assert state.disputed_rooms() == {room_a, "!orphan-hold"}
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            agent.channel_set(
                3,
                agent.channel(channel_id=agent.TEXT, kind="audio", matrix_room_id=room_a),
                agent.channel(channel_id=agent.AUDIO, kind="audio", matrix_room_id=room_b),
            ),
        ).status
        == "succeeded"
    )
    assert state.disputed_rooms() == {"!orphan-hold"}


def test_post_delete_readable_state_holds_absence_proof(world):
    org, channel, scope = matrix_scope(world, matrix_room_id="!owned:example.test")
    remote = Mock(server_name="example.test")
    bot = "@agent:example.test"
    deleted = False

    def request(method, path, *args, **kwargs):
        nonlocal deleted
        if path.endswith("/whoami"):
            return 200, {"user_id": bot}
        if method == "DELETE":
            deleted = True
            return 200, {"delete_id": "new-task"}
        if path.endswith("/block"):
            return 200, {"block": True}
        if path.endswith("/state"):
            return 200, {
                "state": [
                    {"type": "m.room.create", "sender": bot, "content": {"m.federate": False}},
                    {
                        "type": "io.kodera.room.policy",
                        "sender": bot,
                        "content": {
                            "channel_id": str(channel.id),
                            "organisation_id": str(org.id),
                        },
                    },
                ]
            }
        return (404 if deleted else 200), {}

    remote.erasure_request.side_effect = request
    remote.resolve_for_erasure.side_effect = lambda *a, **kw: (
        None if deleted else "!owned:example.test"
    )
    adapter = matrix_erasure.MatrixWorkspaceErasureAdapter(remote, org.issuer)
    with pytest.raises(matrix_erasure.MatrixErasureHoldError, match="state remains readable"):
        adapter.erase_and_verify(scope)
    assert MatrixErasureRoom.objects.get(erasure_id=scope.request_id).absent_at is None


def test_scoped_foreign_creator_never_evicts_members_in_phase_one_or_fast_path(tmp_path):
    scope = str(uuid4())
    handlers, homeserver, livekit, state = agent.build(tmp_path)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(1, agent.channel(kind="audio", members=[agent.ALICE])),
                "organisation_id": scope,
                "shared_realm": True,
            },
        ).status
        == "succeeded"
    )
    room = state.channel_rooms(scope_id=scope)[agent.TEXT]
    livekit.rooms_[agent.livekit_room(room)] = [agent.mx(agent.ALICE)]
    homeserver.creators[room] = "@intruder:example.test"
    before_members = deepcopy(homeserver.rooms[room]["members"])
    # Fingerprint fast path: same channel digest, extra room participant present.
    homeserver.rooms[room]["members"][agent.mx(agent.BOB)] = "join"
    fast_members = deepcopy(homeserver.rooms[room]["members"])
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(2, agent.channel(kind="audio", members=[agent.ALICE])),
                "organisation_id": scope,
                "shared_realm": True,
            },
        ).status
        == "failed"
    )
    assert homeserver.rooms[room]["members"] == fast_members
    # Changed roster (empty members): phase 1 _remove must also reject before kicking.
    homeserver.rooms[room]["members"] = deepcopy(before_members)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(3, agent.channel(kind="audio", members=[]), all_members=[]),
                "organisation_id": scope,
                "shared_realm": True,
            },
        ).status
        == "failed"
    )
    assert homeserver.rooms[room]["members"] == before_members
    assert livekit.rooms_[agent.livekit_room(room)] == [agent.mx(agent.ALICE)]


@pytest.mark.parametrize("scope", [None, "22222222-2222-4222-8222-222222222222"])
def test_interrupted_room_fence_without_channel_association_blocks_remove_and_converge(
    tmp_path, scope
):
    handlers, homeserver, livekit, state, room = audio_state(tmp_path, scope)
    homeserver.creators[room] = "@intruder:example.test"
    state.keep_disputed_rooms({room}, scope_id=scope)
    before_room = deepcopy(homeserver.rooms[room])
    extra = {"organisation_id": scope, "shared_realm": True} if scope else {}
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    2,
                    agent.channel(kind="audio", members=[], matrix_room_id=room),
                    all_members=[],
                ),
                **extra,
            },
        ).status
        == "failed"
    )
    assert homeserver.rooms[room] == before_room
    assert livekit.rooms_[agent.livekit_room(room)] == [agent.mx(agent.ALICE)]
    assert state.disputed_rooms(scope_id=scope) == {room}


def test_missing_policy_channel_id_is_rejected_on_converge_and_default_close(tmp_path):
    # Dedicated scope: missing channel_id holds on delete and cannot be re-adopted or evicted.
    scope = str(uuid4())
    base = dict(organisation_id=scope, dedicated_agent=True, shared_realm=True)
    handlers, homeserver, _, state = agent.build(tmp_path / "dedicated")
    assert (
        handlers.handle(
            agent.CHANNEL_KIND, {**agent.channel_set(1, agent.channel(kind="audio")), **base}
        ).status
        == "succeeded"
    )
    room = state.channel_rooms(scope_id=scope)[agent.TEXT]
    del homeserver.rooms[room]["state"][(agent.POLICY, "")]["channel_id"]
    assert (
        handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(2), **base}).status == "succeeded"
    )
    assert state.held_deleted_channels(scope_id=scope) == {agent.TEXT}
    before_members = deepcopy(homeserver.rooms[room]["members"])
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    3, agent.channel(kind="audio", members=[], matrix_room_id=room), all_members=[]
                ),
                **base,
            },
        ).status
        == "failed"
    )
    assert homeserver.rooms[room]["members"] == before_members
    assert state.disputed_rooms(scope_id=scope) == {room}

    # Default scope: deleting a cached room with missing policy must hold, not write archived=True.
    handlers_def, hs_def, _, state_def = agent.build(tmp_path / "default")
    assert (
        handlers_def.handle(agent.CHANNEL_KIND, agent.channel_set(1, agent.channel())).status
        == "succeeded"
    )
    def_room = state_def.channel_rooms()[agent.TEXT]
    del hs_def.rooms[def_room]["state"][(agent.POLICY, "")]
    assert handlers_def.handle(agent.CHANNEL_KIND, agent.channel_set(2)).status == "failed"
    assert (agent.POLICY, "") not in hs_def.rooms[def_room]["state"]
    assert state_def.disputed_rooms() == {def_room}


def test_prefix_matrix_checkpoint_requalifies_readable_state_and_refuses_proof(world):
    org, channel, scope = matrix_scope(world, matrix_room_id="!owned:example.test")
    MatrixErasureRoom.objects.create(
        erasure_id=scope.request_id,
        channel_id=channel.id,
        server_name="example.test",
        room_id="!owned:example.test",
        absent_at=matrix_erasure.database_now(),
        local_only_verified=True,
        state_absent_verified=False,
    )
    remote = Mock(server_name="example.test")
    bot = "@agent:example.test"

    def request(method, path, *args, **kwargs):
        if path.endswith("/whoami"):
            return 200, {"user_id": bot}
        if path.endswith("/state"):
            return 200, {
                "state": [
                    {"type": "m.room.create", "sender": bot, "content": {"m.federate": False}},
                    {
                        "type": "io.kodera.room.policy",
                        "sender": bot,
                        "content": {
                            "channel_id": str(channel.id),
                            "organisation_id": str(org.id),
                        },
                    },
                ]
            }
        return 404, {}

    remote.erasure_request.side_effect = request
    remote.resolve_for_erasure.return_value = None
    adapter = matrix_erasure.MatrixWorkspaceErasureAdapter(remote, org.issuer)
    with pytest.raises(matrix_erasure.MatrixErasureHoldError, match="state remains readable"):
        adapter.erase_and_verify(scope)
    row = MatrixErasureRoom.objects.get(erasure_id=scope.request_id, channel_id=channel.id)
    assert row.absent_at is None
    assert not row.state_absent_verified


def test_guard_snapshot_with_none_member_set_does_not_reread_later_disk_member_set(tmp_path):
    _, homeserver, livekit, state, room = audio_state(tmp_path)
    (tmp_path / "member_set.json").unlink(missing_ok=True)
    guard = agent.RosterGuard(livekit, None, state, homeserver)
    snapshots = state.roster_snapshots()
    assert snapshots[0] is None
    # Concurrent mutation after snapshot: fence the room AND publish a member_set revoking Alice.
    state.hold_channel_dispute(agent.TEXT, {room})
    state.keep(disk.MemberSet(1, frozenset(), frozenset({agent.ALICE}), frozenset()))
    admitted, _, _ = guard._build_audio_roster(*snapshots)
    assert agent.mx(agent.ALICE) in admitted[agent.livekit_room(room)]


def test_fifty_engine_errors_rotate_held_queue_and_stranded_closed_hold_recovers(tmp_path):
    handlers, homeserver, _, state = agent.build(tmp_path)
    scope = str(uuid4())
    deleted = sorted(str(uuid4()) for _ in range(51))
    base = dict(organisation_id=scope, dedicated_agent=True, shared_realm=True)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {**agent.channel_set(1, *(agent.channel(channel_id=cid) for cid in deleted)), **base},
        ).status
        == "succeeded"
    )
    rooms = state.channel_rooms(scope_id=scope)
    for room in rooms.values():
        homeserver.rooms[room]["state"][(agent.POLICY, "")]["organisation_id"] = str(uuid4())
    assert (
        handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(2), **base}).status == "succeeded"
    )
    assert (
        handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(3), **base}).status == "succeeded"
    )
    # Repair ownership on all 51, then make the first 50 fail with EngineError (broken).
    queue_now = state.held_deleted_channel_queue(scope_id=scope)
    for cid in deleted:
        homeserver.rooms[rooms[cid]]["state"][(agent.POLICY, "")]["organisation_id"] = scope
    for cid in queue_now[:50]:
        homeserver.broken.add(rooms[cid])
    healthy = queue_now[50]
    handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(4), **base})
    handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(5), **base})
    assert healthy not in state.held_deleted_channels(scope_id=scope)
    assert healthy not in state.channel_rooms(scope_id=scope)

    # Simulate an older crash that dropped rooms[cid] after _close() before clearing held/dispute.
    homeserver.broken.clear()
    stranded = queue_now[0]
    stranded_room = rooms[stranded]
    homeserver.rooms[stranded_room]["state"][(agent.POLICY, "")]["archived"] = True
    remaining_rooms = state.channel_rooms(scope_id=scope)
    remaining_rooms.pop(stranded, None)
    state.keep_channel_rooms(remaining_rooms, scope_id=scope)
    for cid in list(state.held_deleted_channel_queue(scope_id=scope)):
        if cid != stranded and cid in remaining_rooms:
            homeserver.rooms[remaining_rooms[cid]]["state"][(agent.POLICY, "")]["archived"] = True
    assert handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(6), **base}).status == (
        "succeeded"
    )
    assert not state.held_deleted_channels(scope_id=scope)
    assert not state.disputed_rooms(scope_id=scope)


def test_orphan_recovery_never_unfences_unowned_disputed_room_and_closes_repaired_room(tmp_path):
    scope = str(uuid4())
    base = dict(organisation_id=scope, dedicated_agent=True, shared_realm=True)
    handlers, homeserver, livekit, state = agent.build(tmp_path)
    legacy_cid = str(uuid4())
    foreign_room = "!foreign:example.test"
    homeserver.rooms[foreign_room] = {"state": {}, "members": {agent.mx(agent.ALICE): "join"}}
    homeserver.creators[foreign_room] = "@intruder:example.test"
    homeserver.aliases[f"#kodera-ch-{legacy_cid}:{agent.SERVER}"] = foreign_room
    livekit.rooms_[agent.livekit_room(foreign_room)] = [agent.mx(agent.ALICE)]
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {**agent.channel_set(1), **base, "legacy_deleted_channel_ids": [legacy_cid]},
        ).status
        == "succeeded"
    )
    assert state.disputed_rooms(scope_id=scope) == {foreign_room}
    # Removing the alias must NOT un-fence foreign_room on the next ordinary pass.
    homeserver.aliases.pop(f"#kodera-ch-{legacy_cid}:{agent.SERVER}", None)
    assert (
        handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(2), **base}).status == "succeeded"
    )
    assert state.disputed_rooms(scope_id=scope) == {foreign_room}
    assert not agent.RosterGuard(livekit, None, state, homeserver).enforce().removed

    # Once ownership and policy are repaired on an open uncached legacy room, ordinary pass closes it.
    homeserver.creators.pop(foreign_room, None)
    homeserver.rooms[foreign_room]["state"][(agent.POLICY, "")] = {
        "channel_id": legacy_cid,
        "organisation_id": scope,
        "archived": False,
        "kind": "audio",
    }
    homeserver.aliases[f"#kodera-ch-{legacy_cid}:{agent.SERVER}"] = foreign_room
    assert (
        handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(3), **base}).status == "succeeded"
    )
    assert homeserver.rooms[foreign_room]["state"][(agent.POLICY, "")]["archived"] is True
    assert not state.held_deleted_channels(scope_id=scope)
    assert not state.disputed_rooms(scope_id=scope)


def test_phase_one_and_phase_two_refusals_fence_room_and_block_fast_path_rejoin_or_alias_adopt(
    tmp_path,
):
    scope = str(uuid4())
    handlers, homeserver, livekit, state, room = audio_state(tmp_path, scope)
    homeserver.creators[room] = "@intruder:example.test"
    # Phase-1 refusal must fence room so RosterGuard cannot evict participants from rev 2's empty roster.
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(2, agent.channel(kind="audio", members=[]), all_members=[]),
                "organisation_id": scope,
                "shared_realm": True,
            },
        ).status
        == "failed"
    )
    assert room in state.disputed_rooms(scope_id=scope)
    assert not agent.RosterGuard(livekit, None, state, homeserver).enforce().removed

    # Fingerprint fast path: missing policy channel_id cannot rejoin a departed member.
    handlers2, hs2, _, st2, room2 = audio_state(tmp_path / "fast", scope)
    del hs2.rooms[room2]["state"][(agent.POLICY, "")]["channel_id"]
    hs2.rooms[room2]["members"].pop(agent.mx(agent.ALICE), None)
    assert (
        handlers2.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(2, agent.channel(kind="audio")),
                "organisation_id": scope,
                "shared_realm": True,
            },
        ).status
        == "failed"
    )
    assert agent.mx(agent.ALICE) not in hs2.rooms[room2]["members"]

    # Default scope: foreign creator on cached room refuses name change; alias to disputed room refuses without rebind.
    handlers3, hs3, _, st3, room3 = audio_state(tmp_path / "def", None)
    hs3.creators[room3] = "@intruder:example.test"
    assert (
        handlers3.handle(
            agent.CHANNEL_KIND, agent.channel_set(2, agent.channel(kind="audio", name="Renamed"))
        ).status
        == "failed"
    )
    assert hs3.rooms[room3]["state"][("m.room.name", "")]["name"] != "Renamed"
    st3.keep_channel_rooms({})
    st3.keep_disputed_rooms({room3})
    hs3.creators.pop(room3, None)
    assert (
        handlers3.handle(
            agent.CHANNEL_KIND, agent.channel_set(3, agent.channel(kind="audio", members=[]))
        ).status
        == "failed"
    )


def test_verified_matrix_checkpoint_for_other_homeserver_requires_requalification(world):
    org, channel, scope = matrix_scope(world, matrix_room_id="!owned:other.example.test")
    MatrixErasureRoom.objects.create(
        erasure_id=scope.request_id,
        channel_id=channel.id,
        server_name="other.example.test",
        room_id="!owned:other.example.test",
        absent_at=matrix_erasure.database_now(),
        local_only_verified=True,
        state_absent_verified=True,
    )
    remote = Mock(server_name="example.test")
    remote.erasure_request.return_value = (200, {"user_id": "@agent:example.test"})
    remote.resolve_for_erasure.return_value = "!owned:other.example.test"
    with pytest.raises((ValueError, matrix_erasure.MatrixErasureHoldError)):
        matrix_erasure.MatrixWorkspaceErasureAdapter(remote, org.issuer).erase_and_verify(scope)
    assert remote.erasure_request.called


def test_guest_rejects_competing_explicit_channel_binding_without_agreement(governed):
    org, ws, _, _ = governed[0]
    room = "!dup:local.example.org"
    first = Channel.objects.create(
        workspace=ws, name="First", kind="text", position=21, matrix_room_id=room
    )
    Channel.objects.create(
        workspace=ws, name="Second", kind="text", position=22, matrix_room_id=room
    )
    governed[2][0] = first
    with pytest.raises(bridges.RefusalError):
        bridges.grant_guest(
            verified=governed[0][3][0],
            organisation_id=org.id,
            body=guest_body(governed, room),
            request_id=str(uuid4()),
        )


def test_round18_partial_orphan_close_live_dispute_guard_ownership_and_dual_0042(
    tmp_path, monkeypatch
):
    scope = str(uuid4())
    base = dict(organisation_id=scope, dedicated_agent=True, shared_realm=True)
    handlers, homeserver, livekit, state = agent.build(tmp_path)

    # 1. Closing cached room A must preserve unverified foreign room B AND release live peer room C.
    cid_del = str(uuid4())
    cid_live = str(uuid4())
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    1,
                    agent.channel(channel_id=cid_del, kind="audio"),
                    agent.channel(channel_id=cid_live, kind="audio"),
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    room_del = state.channel_rooms(scope_id=scope)[cid_del]
    room_live = state.channel_rooms(scope_id=scope)[cid_live]
    foreign_b = "!foreign-b:example.test"
    homeserver.rooms[foreign_b] = {"state": {}, "members": {agent.mx(agent.ALICE): "join"}}
    homeserver.creators[foreign_b] = "@intruder:example.test"
    homeserver.aliases[f"#kodera-ch-{cid_del}:{agent.SERVER}"] = foreign_b
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {**agent.channel_set(2, agent.channel(channel_id=cid_live, kind="audio")), **base},
        ).status
        == "succeeded"
    )
    assert homeserver.rooms[room_del]["state"][(agent.POLICY, "")]["archived"] is True
    assert foreign_b in state.disputed_rooms(scope_id=scope)
    assert room_del not in state.disputed_rooms(scope_id=scope)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {**agent.channel_set(3, agent.channel(channel_id=cid_live, kind="audio")), **base},
        ).status
        == "succeeded"
    )
    assert foreign_b in state.disputed_rooms(scope_id=scope)
    assert room_del not in state.disputed_rooms(scope_id=scope)
    # Stale cross-binding on live sibling room_live releases without closing room_live.
    cid_stale = str(uuid4())
    state.hold_channel_dispute(cid_stale, {room_live}, scope_id=scope)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    4, agent.channel(channel_id=cid_live, kind="audio", matrix_room_id=room_live)
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    assert room_live not in state.disputed_rooms(scope_id=scope)
    assert homeserver.rooms[room_live]["state"][(agent.POLICY, "")]["archived"] is False

    # 2. Interrupted partial orphan close (archived=True with member still joined) finishes kicking on retry.
    cid_partial = str(uuid4())
    partial_room = "!partial:example.test"
    homeserver.rooms[partial_room] = {
        "state": {
            (agent.POLICY, ""): {
                "channel_id": cid_partial,
                "organisation_id": scope,
                "archived": True,
                "kind": "text",
            },
            (agent.JOIN_RULES, ""): {"join_rule": "public"},
        },
        "members": {agent.AGENT: "join", agent.mx(agent.ALICE): "join"},
    }
    homeserver.aliases[f"#kodera-ch-{cid_partial}:{agent.SERVER}"] = partial_room
    state.hold_channel_dispute(cid_partial, {partial_room}, scope_id=scope)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {**agent.channel_set(5, agent.channel(channel_id=cid_live, kind="audio")), **base},
        ).status
        == "succeeded"
    )
    assert homeserver.rooms[partial_room]["members"].get(agent.mx(agent.ALICE)) != "join"
    assert partial_room not in state.disputed_rooms(scope_id=scope)

    # 3. Same-pass fence blocks later uncached alias adoption without explicit matrix_room_id.
    handlers2, hs2, lk2, st2 = agent.build(tmp_path / "samepass")
    cid_a, cid_b = str(uuid4()), str(uuid4())
    assert (
        handlers2.handle(
            agent.CHANNEL_KIND,
            {**agent.channel_set(1, agent.channel(channel_id=cid_a)), **base},
        ).status
        == "succeeded"
    )
    shared_room = st2.channel_rooms(scope_id=scope)[cid_a]
    hs2.rooms[shared_room]["state"][(agent.POLICY, "")]["channel_id"] = cid_b
    hs2.aliases[f"#kodera-ch-{cid_b}:{agent.SERVER}"] = shared_room
    outcome2 = handlers2.handle(
        agent.CHANNEL_KIND,
        {**agent.channel_set(2, agent.channel(channel_id=cid_b, members=[])), **base},
    )
    assert outcome2.status == "failed"
    assert cid_b not in st2.channel_rooms(scope_id=scope)

    # 4. RosterGuard never evicts from a fresh foreign-creator room OR a room fenced during participants().
    handlers3, hs3, lk3, st3, room3 = audio_state(tmp_path / "guard", scope)
    hs3.creators[room3] = "@intruder:example.test"
    lk3.rooms_[agent.livekit_room(room3)] = [agent.mx("outsider")]
    guard3 = agent.RosterGuard(lk3, None, st3, hs3)
    assert not guard3.enforce().removed
    assert room3 in st3.disputed_rooms(scope_id=scope)

    handlers4, hs4, lk4, st4, room4 = audio_state(tmp_path / "inflight", scope)
    lk4.rooms_[agent.livekit_room(room4)] = [agent.mx("outsider")]
    orig_participants = lk4.participants

    def fence_during_participants(lk_name):
        res = orig_participants(lk_name)
        st4.hold_channel_dispute(agent.TEXT, {room4}, scope_id=scope)
        return res

    with monkeypatch.context() as patch:
        patch.setattr(lk4, "participants", fence_during_participants)
        assert not agent.RosterGuard(lk4, None, st4, hs4).enforce().removed


def test_phase1_server_mismatch_precedes_any_delete_and_v1_receipt_revalidates(world):
    from apps.orgs import erasure_services
    from apps.orgs.models import Organisation
    from apps.orgs.privacy_models import ErasureReceipt

    org, ch1, scope = matrix_scope(world, matrix_room_id="!a:example.test")
    ch2_id = str(uuid4())
    journal = erasure_services.PrivacyErasure.objects.get(pk=scope.request_id)
    inv = dict(journal.inventory)
    inv["matrix_channels"] = sorted([str(ch1.id), ch2_id])
    with connection.cursor() as cur:
        cur.execute("ALTER TABLE orgs_privacyerasure DISABLE TRIGGER USER")
        try:
            journal.inventory = inv
            journal.inventory_sha256 = erasure_services.ErasureScope(
                journal.id, journal.organisation_reference, journal.cutoff_at, inv
            ).inventory_sha256
            journal.save(update_fields=["inventory", "inventory_sha256"])
        finally:
            cur.execute("ALTER TABLE orgs_privacyerasure ENABLE TRIGGER USER")
    scope2 = erasure_services.ErasureScope(
        journal.id, journal.organisation_reference, journal.cutoff_at, inv
    )
    first_cid, second_cid = inv["matrix_channels"]
    MatrixErasureRoom.objects.create(
        erasure_id=scope2.request_id,
        channel_id=first_cid,
        server_name="example.test",
        room_id="!a:example.test",
        local_only_verified=True,
    )
    MatrixErasureRoom.objects.create(
        erasure_id=scope2.request_id,
        channel_id=second_cid,
        server_name="other.example.test",
        room_id="!b:other.example.test",
        absent_at=matrix_erasure.database_now(),
        local_only_verified=True,
        state_absent_verified=True,
    )
    remote = Mock(server_name="example.test")
    remote.erasure_request.return_value = (200, {"user_id": "@agent:example.test"})
    remote.resolve_for_erasure.return_value = None
    with pytest.raises(matrix_erasure.MatrixErasureHoldError, match="server binding changed"):
        matrix_erasure.MatrixWorkspaceErasureAdapter(remote, org.issuer).erase_and_verify(scope2)
    assert not any(c.args[0] == "DELETE" for c in remote.erasure_request.call_args_list)

    # Also verify 0042 SQL ADD COLUMN IF NOT EXISTS is idempotent when column already exists.
    with connection.cursor() as cur:
        cur.execute(
            "ALTER TABLE public.orgs_matrixerasureroom "
            "ADD COLUMN IF NOT EXISTS state_absent_verified boolean NOT NULL DEFAULT false;"
        )
    assert Organisation.objects.filter(pk=org.id).exists()
    assert not ErasureReceipt.objects.filter(erasure_id=scope2.request_id).exists()


def test_round19_mixed_orphan_candidates_uncached_guard_and_same_pass_cached_fence(
    tmp_path, monkeypatch
):
    scope = str(uuid4())
    base = dict(organisation_id=scope, dedicated_agent=True, shared_realm=True)
    handlers, homeserver, livekit, state = agent.build(tmp_path)

    # 1. Mixed orphan candidates: owned room A closes and leaves fence while foreign room B stays held.
    cid_mix = str(uuid4())
    owned_a = "!owned-a:example.test"
    foreign_b = "!foreign-b:example.test"
    homeserver.rooms[owned_a] = {
        "state": {
            (agent.POLICY, ""): {
                "channel_id": cid_mix,
                "organisation_id": scope,
                "archived": True,
                "kind": "text",
            },
            (agent.JOIN_RULES, ""): {"join_rule": "public"},
        },
        "members": {agent.AGENT: "join", agent.mx(agent.ALICE): "join"},
    }
    homeserver.rooms[foreign_b] = {"state": {}, "members": {agent.mx(agent.BOB): "join"}}
    homeserver.creators[foreign_b] = "@intruder:example.test"
    state.hold_channel_dispute(cid_mix, {owned_a, foreign_b}, scope_id=scope)
    assert (
        handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(1), **base}).status == "succeeded"
    )
    assert homeserver.rooms[owned_a]["members"].get(agent.mx(agent.ALICE)) != "join"
    assert state.disputed_rooms(scope_id=scope) == {foreign_b}

    # 2. Uncached explicit matrix_room_id is fenced before _converge() so RosterGuard never evicts.
    _, hs2, lk2, st2 = agent.build(tmp_path / "uncached-guard")
    foreign_explicit = "!explicit-foreign:example.test"
    hs2.rooms[foreign_explicit] = {"state": {}, "members": {agent.mx(agent.ALICE): "join"}}
    hs2.creators[foreign_explicit] = "@intruder:example.test"
    lk2.rooms_[agent.livekit_room(foreign_explicit)] = [agent.mx(agent.ALICE)]
    st2.keep_channel_set(
        1,
        [agent.channel(kind="audio", matrix_room_id=foreign_explicit)],
        [agent.ALICE],
        scope_id=scope,
        shared_realm=True,
    )
    assert not agent.RosterGuard(lk2, None, st2, hs2).enforce().removed

    # 3. Fence published during Synapse policy read in RosterGuard still blocks removal.
    _, hs3, lk3, st3, room3 = audio_state(tmp_path / "synapse-race", scope)
    lk3.rooms_[agent.livekit_room(room3)] = [agent.mx("outsider")]
    orig_state = hs3.state

    def fence_during_state(r_id, ev_type):
        res = orig_state(r_id, ev_type)
        st3.hold_channel_dispute(agent.TEXT, {room3}, scope_id=scope)
        return res

    with monkeypatch.context() as patch:
        patch.setattr(hs3, "state", fence_during_state)
        assert not agent.RosterGuard(lk3, None, st3, hs3).enforce().removed

    # 4. Cached fresh channel Y refuses Phase-2 fast-path rejoin if deleting X fenced Y's room in same pass.
    handlers4, hs4, _, st4 = agent.build(tmp_path / "cached-fence")
    cid_x, cid_y = str(uuid4()), str(uuid4())
    assert (
        handlers4.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    1,
                    agent.channel(channel_id=cid_x),
                    agent.channel(channel_id=cid_y),
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    room_y = st4.channel_rooms(scope_id=scope)[cid_y]
    hs4.aliases[f"#kodera-ch-{cid_x}:{agent.SERVER}"] = room_y
    hs4.rooms[room_y]["members"].pop(agent.mx(agent.ALICE), None)
    out4 = handlers4.handle(
        agent.CHANNEL_KIND,
        {**agent.channel_set(2, agent.channel(channel_id=cid_y)), **base},
    )
    assert out4.status == "failed"
    assert agent.mx(agent.ALICE) not in hs4.rooms[room_y]["members"]
    # Repairing X's hijacked alias lets orphan recovery release room_y AND Y converges without manual rebind.
    hs4.aliases.pop(f"#kodera-ch-{cid_x}:{agent.SERVER}", None)
    assert (
        handlers4.handle(
            agent.CHANNEL_KIND,
            {**agent.channel_set(3, agent.channel(channel_id=cid_y)), **base},
        ).status
        == "succeeded"
    )
    assert agent.mx(agent.ALICE) in hs4.rooms[room_y]["members"]

    # 5. Legacy deletion fencing Y's room in same pass also blocks Phase-1 _remove() kicks on Y.
    handlers5, hs5, _, st5 = agent.build(tmp_path / "legacy-phase1")
    cid_leg, cid_live5 = str(uuid4()), str(uuid4())
    assert (
        handlers5.handle(
            agent.CHANNEL_KIND,
            {**agent.channel_set(1, agent.channel(channel_id=cid_live5)), **base},
        ).status
        == "succeeded"
    )
    room_live5 = st5.channel_rooms(scope_id=scope)[cid_live5]
    hs5.aliases[f"#kodera-ch-{cid_leg}:{agent.SERVER}"] = room_live5
    before_members5 = deepcopy(hs5.rooms[room_live5]["members"])
    out5 = handlers5.handle(
        agent.CHANNEL_KIND,
        {
            **agent.channel_set(2, agent.channel(channel_id=cid_live5, members=[]), all_members=[]),
            **base,
            "legacy_deleted_channel_ids": [cid_leg],
        },
    )
    assert out5.status == "failed"
    assert hs5.rooms[room_live5]["members"] == before_members5


def test_guest_rejects_unbound_shared_realm_foreign_domain_and_cross_channel_grant(governed):
    from apps.identity.models import Identity, User
    from apps.orgs.models import Organisation

    org, ws, _, _ = governed[0]
    unbound = Channel.objects.create(
        workspace=ws, name="Unbound", kind="text", position=31, lifecycle="active"
    )
    governed[2][0] = unbound
    base_body = guest_body(governed, "!room:foreign.example.org")
    # Foreign room domain on dedicated org is rejected even when user MXID is on local.example.org.
    with pytest.raises(bridges.RefusalError) as exc1:
        bridges.grant_guest(
            verified=governed[0][3][0],
            organisation_id=org.id,
            body=base_body,
            request_id=str(uuid4()),
        )
    assert exc1.value.status == 422
    # Shared-realm org rejects unbound !id:domain without explicit Channel.matrix_room_id.
    Organisation.objects.filter(pk=org.id).update(shared_realm=True)
    with pytest.raises(bridges.RefusalError) as exc2:
        bridges.grant_guest(
            verified=governed[0][3][0],
            organisation_id=org.id,
            body={**base_body, "matrixRoomId": "!room:local.example.org"},
            request_id=str(uuid4()),
        )
    assert exc2.value.status == 422
    Organisation.objects.filter(pk=org.id).update(shared_realm=False)
    # Dedicated org admits first unbound grant on its own homeserver, then rejects a second channel claiming the same room.
    claimed_room = "!claimed:local.example.org"
    first_grant = bridges.grant_guest(
        verified=governed[0][3][0],
        organisation_id=org.id,
        body={**base_body, "matrixRoomId": claimed_room},
        request_id=str(uuid4()),
    )
    assert first_grant["matrixRoomId"] == claimed_room
    second_ch = Channel.objects.create(
        workspace=ws, name="SecondUnbound", kind="text", position=32, lifecycle="active"
    )
    second_user = User.objects.create(email="binding-guest-two@example.test")
    second_identity = Identity.objects.create(
        user=second_user,
        organisation=org,
        issuer=org.issuer,
        realm=org.realm,
        subject="guest-two",
        email=second_user.email,
    )
    with pytest.raises(bridges.RefusalError) as exc3:
        bridges.grant_guest(
            verified=governed[0][3][0],
            organisation_id=org.id,
            body={
                **base_body,
                "guestIdentityId": str(second_identity.id),
                "channelId": str(second_ch.id),
                "matrixUserId": "@guest-two:local.example.org",
                "matrixRoomId": claimed_room,
            },
            request_id=str(uuid4()),
        )
    assert exc3.value.status == 422
    # Live authority on an unbound legacy channel requires exact policy.channel_id match.
    assert not bridges.matrix_authority(
        organisation_id=org.id,
        room_id=claimed_room,
        user_id=base_body["matrixUserId"],
        action="join",
        channel_id="",
    )["allowed"]
    assert not bridges.matrix_authority(
        organisation_id=org.id,
        room_id=claimed_room,
        user_id=base_body["matrixUserId"],
        action="join",
        channel_id=str(second_ch.id),
    )["allowed"]
    assert bridges.matrix_authority(
        organisation_id=org.id,
        room_id=claimed_room,
        user_id=base_body["matrixUserId"],
        action="join",
        channel_id=str(unbound.id),
    )["allowed"]
    # Revoking the first grant releases the room so second_ch can claim it cleanly.
    bridges.revoke_guest(
        verified=governed[0][3][0],
        organisation_id=org.id,
        grant_id=first_grant["id"],
        request_id=str(uuid4()),
    )
    reclaimed = bridges.grant_guest(
        verified=governed[0][3][0],
        organisation_id=org.id,
        body={
            **base_body,
            "guestIdentityId": str(second_identity.id),
            "channelId": str(second_ch.id),
            "matrixUserId": "@guest-two:local.example.org",
            "matrixRoomId": claimed_room,
        },
        request_id=str(uuid4()),
    )
    assert reclaimed["matrixRoomId"] == claimed_room


def test_round21_uncached_alias_dispute_and_concurrent_kick_fence(tmp_path, monkeypatch):
    scope = str(uuid4())
    base = dict(organisation_id=scope, dedicated_agent=True, shared_realm=True)
    handlers, hs, _, st = agent.build(tmp_path / "uncached-dispute")
    cid_x, cid_y = str(uuid4()), str(uuid4())
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    1,
                    agent.channel(channel_id=cid_x),
                    agent.channel(channel_id=cid_y),
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    room_y = st.channel_rooms(scope_id=scope)[cid_y]
    # Drop Y from the local room cache so Y resolves its alias during Phase 2 while X's alias hijacks room_y.
    cached_map = st.channel_rooms(scope_id=scope)
    cached_map.pop(cid_y, None)
    st.keep_channel_rooms(cached_map, scope_id=scope)
    st.keep_channel_fingerprints({}, scope_id=scope)
    hs.aliases[f"#kodera-ch-{cid_x}:{agent.SERVER}"] = room_y
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {**agent.channel_set(2, agent.channel(channel_id=cid_y)), **base},
        ).status
        == "failed"
    )
    assert cid_y not in st.channel_disputes(scope_id=scope)
    # Repairing X's alias allows Y to converge immediately without any permanent self-dispute.
    hs.aliases.pop(f"#kodera-ch-{cid_x}:{agent.SERVER}", None)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {**agent.channel_set(3, agent.channel(channel_id=cid_y)), **base},
        ).status
        == "succeeded"
    )

    # Concurrent fence published after the first kick in Phase-1 _clear() halts the second kick.
    handlers2, hs2, _, st2 = agent.build(tmp_path / "concurrent-kick")
    cid_k = str(uuid4())
    assert (
        handlers2.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    1, agent.channel(channel_id=cid_k, members=[agent.ALICE, agent.BOB])
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    room_k = st2.channel_rooms(scope_id=scope)[cid_k]
    orig_kick = handlers2._channels._synapse.kick
    kicked: list[str] = []

    def kick_then_fence(rid, user):
        orig_kick(rid, user)
        kicked.append(user)
        if len(kicked) == 1:
            st2.hold_channel_dispute("concurrent-holder", {rid}, scope_id=scope)

    monkeypatch.setattr(handlers2._channels._synapse, "kick", kick_then_fence)
    out_k = handlers2.handle(
        agent.CHANNEL_KIND,
        {
            **agent.channel_set(2, agent.channel(channel_id=cid_k, members=[]), all_members=[]),
            **base,
        },
    )
    assert out_k.status == "failed"
    assert len(kicked) == 1
    assert len(hs2.rooms[room_k]["members"]) >= 2

    # 3. Phase-2 uncached kick loop and _end_calls also halt on concurrent fence publication.
    handlers3, hs3, lk3, st3 = agent.build(tmp_path / "phase2-kick-and-calls")
    cid_p2 = str(uuid4())
    assert (
        handlers3.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    1,
                    agent.channel(
                        channel_id=cid_p2, kind="audio", members=[agent.ALICE, agent.BOB]
                    ),
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    room_p2 = st3.channel_rooms(scope_id=scope)[cid_p2]
    # Drop from cache so removals run in Phase 2 instead of Phase 1.
    st3.keep_channel_rooms({}, scope_id=scope)
    st3.keep_channel_fingerprints({}, scope_id=scope)
    orig_kick3 = handlers3._channels._synapse.kick
    p2_kicks: list[str] = []

    def p2_kick_then_fence(rid, user):
        orig_kick3(rid, user)
        p2_kicks.append(user)
        if len(p2_kicks) == 1:
            st3.hold_channel_dispute("concurrent-p2", {rid}, scope_id=scope)

    monkeypatch.setattr(handlers3._channels._synapse, "kick", p2_kick_then_fence)
    out_p2 = handlers3.handle(
        agent.CHANNEL_KIND,
        {
            **agent.channel_set(
                2, agent.channel(channel_id=cid_p2, kind="audio", members=[]), all_members=[]
            ),
            **base,
        },
    )
    assert out_p2.status == "failed"
    assert len(p2_kicks) == 1
    st3.resolve_channel_dispute("concurrent-p2", resolved_rooms={room_p2}, scope_id=scope)
    monkeypatch.setattr(handlers3._channels._synapse, "kick", orig_kick3)
    assert (
        handlers3.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    3,
                    agent.channel(
                        channel_id=cid_p2, kind="audio", members=[agent.ALICE, agent.BOB]
                    ),
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    lk_name = agent.livekit_room(room_p2)
    lk3.rooms_[lk_name] = [agent.mx(agent.ALICE), agent.mx(agent.BOB)]
    orig_lk_remove = lk3.remove
    lk_removed: list[str] = []

    def lk_remove_then_fence(name, identity):
        orig_lk_remove(name, identity)
        lk_removed.append(identity)
        if len(lk_removed) == 1:
            st3.hold_channel_dispute("concurrent-lk", {room_p2}, scope_id=scope)

    monkeypatch.setattr(lk3, "remove", lk_remove_then_fence)
    out_lk = handlers3.handle(
        agent.CHANNEL_KIND,
        {
            **agent.channel_set(
                4,
                agent.channel(channel_id=cid_p2, kind="audio", archived=True, members=[]),
                all_members=[],
            ),
            **base,
        },
    )
    assert out_lk.status == "failed"
    assert len(lk_removed) == 1

    # 4. Interrupted legacy mismatch cleanup replays deleted_channel_rooms even after stale alias vanishes.
    handlers4, hs4, _, st4 = agent.build(tmp_path / "legacy-ack-replay")
    cid_leg = str(uuid4())
    assert (
        handlers4.handle(
            agent.CHANNEL_KIND,
            {**agent.channel_set(1, agent.channel(channel_id=cid_leg)), **base},
        ).status
        == "succeeded"
    )
    room_leg = st4.channel_rooms(scope_id=scope)[cid_leg]
    foreign_room = "!foreign:acme.kodera.io"
    hs4.rooms[foreign_room] = {"state": {}, "members": {}}
    hs4.creators[foreign_room] = "@intruder:acme.kodera.io"
    hs4.aliases[f"#kodera-ch-{cid_leg}:{agent.SERVER}"] = foreign_room
    first_leg = handlers4.handle(
        agent.CHANNEL_KIND,
        {**agent.channel_set(2), **base, "legacy_deleted_channel_ids": [cid_leg]},
    )
    assert first_leg.artefacts["deleted_channel_rooms"] == {cid_leg: room_leg}
    # Simulate lost delivery to Core + removal of the stale alias before retry.
    hs4.aliases.pop(f"#kodera-ch-{cid_leg}:{agent.SERVER}", None)
    retry_leg = handlers4.handle(
        agent.CHANNEL_KIND,
        {**agent.channel_set(3), **base, "legacy_deleted_channel_ids": [cid_leg]},
    )
    assert retry_leg.status == "succeeded"
    assert retry_leg.artefacts["deleted_channel_rooms"] == {cid_leg: room_leg}
    assert "checked_deleted_channel_ids" not in retry_leg.artefacts

    # 5. Pre-cache-drop crash replay cleans stale rooms[X], 51st ordinary deleted channel persists ack,
    #    mapped-room concurrent hold halts kick, and migrate_dedicated_channel_scope does not deadlock with RosterGuard.
    st4.keep_channel_rooms({cid_leg: room_leg}, scope_id=scope)
    st4.hold_channel_dispute(cid_leg, {room_leg}, scope_id=scope)
    crash_replay = handlers4.handle(
        agent.CHANNEL_KIND,
        {**agent.channel_set(4), **base, "legacy_deleted_channel_ids": [cid_leg]},
    )
    assert crash_replay.status == "succeeded"
    assert cid_leg not in st4.channel_rooms(scope_id=scope)
    assert room_leg not in st4.disputed_rooms(scope_id=scope)

    # Ordinary deleted closure on dedicated agent records pending_deleted_channel_room for later Core batch.
    handlers51, hs51, _, st51 = agent.build(tmp_path / "batch-51")
    cid_51 = str(uuid4())
    assert (
        handlers51.handle(
            agent.CHANNEL_KIND,
            {**agent.channel_set(1, agent.channel(channel_id=cid_51)), **base},
        ).status
        == "succeeded"
    )
    room_51 = st51.channel_rooms(scope_id=scope)[cid_51]
    assert (
        handlers51.handle(agent.CHANNEL_KIND, {**agent.channel_set(2), **base}).status
        == "succeeded"
    )
    hs51.aliases.pop(f"#kodera-ch-{cid_51}:{agent.SERVER}", None)
    batch_later = handlers51.handle(
        agent.CHANNEL_KIND,
        {**agent.channel_set(3), **base, "legacy_deleted_channel_ids": [cid_51]},
    )
    assert batch_later.artefacts["deleted_channel_rooms"] == {cid_51: room_51}

    # Mapped-room concurrent hold published mid-kick halts the second kick via room_dispute_epoch.
    handlers_m, hs_m, _, st_m = agent.build(tmp_path / "mapped-epoch")
    cid_m = str(uuid4())
    assert (
        handlers_m.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    1, agent.channel(channel_id=cid_m, members=[agent.ALICE, agent.BOB])
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    room_m = st_m.channel_rooms(scope_id=scope)[cid_m]
    orig_kick_m = hs_m.kick
    mapped_kicks: list[str] = []

    def mapped_kick_then_hold(rid, user):
        orig_kick_m(rid, user)
        mapped_kicks.append(user)
        if len(mapped_kicks) == 1:
            st_m.hold_channel_dispute(cid_m, {rid}, scope_id=scope)

    monkeypatch.setattr(hs_m, "kick", mapped_kick_then_hold)
    out_m = handlers_m.handle(
        agent.CHANNEL_KIND,
        {
            **agent.channel_set(
                2,
                agent.channel(channel_id=cid_m, matrix_room_id=room_m, members=[]),
                all_members=[],
            ),
            **base,
        },
    )
    assert out_m.status == "failed"
    assert len(mapped_kicks) == 1

    # Concurrent migrate_dedicated_channel_scope vs RosterGuard.enforce obeys room_lock -> _lock without deadlock.
    import threading

    _, hs_mig, lk_mig, st_mig = agent.build(tmp_path / "mig-lock-order")
    cid_mig = str(uuid4())
    room_mig = "!mig:acme.kodera.io"
    hs_mig.rooms[room_mig] = {
        "state": {(agent.POLICY, ""): {"channel_id": cid_mig}},
        "members": {agent.AGENT: "join"},
    }
    st_mig.keep_channel_set(1, [agent.channel(channel_id=cid_mig, kind="audio", members=[])], [])
    st_mig.keep_channel_rooms({cid_mig: room_mig})
    lk_mig.rooms_[agent.livekit_room(room_mig)] = [agent.mx(agent.ALICE)]
    guard_mig = agent.RosterGuard(lk_mig, None, st_mig, hs_mig)
    barrier = threading.Barrier(2, timeout=5)
    orig_live_fenced = guard_mig._is_live_fenced

    def synced_live_fenced(name):
        barrier.wait()
        return orig_live_fenced(name)

    monkeypatch.setattr(guard_mig, "_is_live_fenced", synced_live_fenced)
    errors: list[BaseException] = []

    def run_migration():
        try:
            barrier.wait()
            st_mig.migrate_dedicated_channel_scope(scope)
        except BaseException as exc:
            errors.append(exc)

    mig_thread = threading.Thread(target=run_migration)
    enf_thread = threading.Thread(target=guard_mig.enforce)
    mig_thread.start()
    enf_thread.start()
    mig_thread.join(timeout=5)
    enf_thread.join(timeout=5)
    assert not mig_thread.is_alive()
    assert not enf_thread.is_alive()
    assert not errors

    # 6. Phase-2 admission halts on concurrent hold (retaining the new dispute), _close halts on
    #    new epoch change, and orphan_held closure records pending_deleted_channel_room.
    handlers_adm, hs_adm, _, st_adm = agent.build(tmp_path / "phase2-admit-epoch")
    cid_adm = str(uuid4())
    assert (
        handlers_adm.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(1, agent.channel(channel_id=cid_adm, members=[])),
                **base,
            },
        ).status
        == "succeeded"
    )
    room_adm = st_adm.channel_rooms(scope_id=scope)[cid_adm]
    orig_join_adm = hs_adm.join
    joined_adm: list[str] = []

    def join_then_hold(rid, user):
        res = orig_join_adm(rid, user)
        joined_adm.append(user)
        if len(joined_adm) == 1:
            st_adm.hold_channel_dispute(cid_adm, {rid}, scope_id=scope)
        return res

    monkeypatch.setattr(hs_adm, "join", join_then_hold)
    out_adm = handlers_adm.handle(
        agent.CHANNEL_KIND,
        {
            **agent.channel_set(
                2,
                agent.channel(
                    channel_id=cid_adm,
                    matrix_room_id=room_adm,
                    members=[agent.ALICE, agent.BOB],
                ),
            ),
            **base,
        },
    )
    assert out_adm.status == "failed"
    assert len(joined_adm) == 1
    assert room_adm in st_adm.disputed_rooms(scope_id=scope)

    # Orphan_held closure persists pending_deleted_channel_room for later Core batch.
    handlers_orph, hs_orph, _, st_orph = agent.build(tmp_path / "orphan-ack")
    cid_orph = str(uuid4())
    assert (
        handlers_orph.handle(
            agent.CHANNEL_KIND,
            {**agent.channel_set(1, agent.channel(channel_id=cid_orph)), **base},
        ).status
        == "succeeded"
    )
    room_orph = st_orph.channel_rooms(scope_id=scope)[cid_orph]
    hs_orph.aliases.pop(f"#kodera-ch-{cid_orph}:{agent.SERVER}", None)
    st_orph.keep_channel_rooms({}, scope_id=scope)
    st_orph.hold_channel_dispute(cid_orph, {room_orph}, scope_id=scope)
    assert (
        handlers_orph.handle(agent.CHANNEL_KIND, {**agent.channel_set(2), **base}).status
        == "succeeded"
    )
    orphan_batch = handlers_orph.handle(
        agent.CHANNEL_KIND,
        {**agent.channel_set(3), **base, "legacy_deleted_channel_ids": [cid_orph]},
    )
    assert orphan_batch.artefacts["deleted_channel_rooms"] == {cid_orph: room_orph}

    # 7. Unverified fresh mapped channel never clears a concurrent hold, _close halts on mid-closure
    #    epoch bump, and legacy_deleted_channel_ids closes a disputed uncached room directly.
    handlers_fr, hs_fr, _, st_fr = agent.build(tmp_path / "fresh-mapped-hold")
    cid_fr, cid_other = str(uuid4()), str(uuid4())
    assert (
        handlers_fr.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    1,
                    agent.channel(channel_id=cid_fr, members=[agent.ALICE]),
                    agent.channel(channel_id=cid_other, members=[agent.ALICE]),
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    room_fr = st_fr.channel_rooms(scope_id=scope)[cid_fr]
    orig_conv = handlers_fr._channels._converge

    def hold_before_fresh_conv(ch, *a, **kw):
        if ch["channel_id"] == cid_fr:
            st_fr.hold_channel_dispute("guard-cross", {room_fr}, scope_id=scope)
        return orig_conv(ch, *a, **kw)

    monkeypatch.setattr(handlers_fr._channels, "_converge", hold_before_fresh_conv)
    out_fr = handlers_fr.handle(
        agent.CHANNEL_KIND,
        {
            **agent.channel_set(
                2,
                agent.channel(channel_id=cid_fr, matrix_room_id=room_fr, members=[agent.ALICE]),
                agent.channel(channel_id=cid_other, topic="changed", members=[agent.ALICE]),
            ),
            **base,
        },
    )
    assert out_fr.status == "failed"
    assert room_fr in st_fr.disputed_rooms(scope_id=scope)

    # _close() halts and preserves dispute if epoch changes mid-closure.
    handlers_cl, hs_cl, _, st_cl = agent.build(tmp_path / "close-epoch-bump")
    cid_cl = str(uuid4())
    assert (
        handlers_cl.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    1, agent.channel(channel_id=cid_cl, members=[agent.ALICE, agent.BOB])
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    room_cl = st_cl.channel_rooms(scope_id=scope)[cid_cl]
    orig_kick_cl = hs_cl.kick
    cl_kicks: list[str] = []

    def close_kick_then_hold(rid, user):
        orig_kick_cl(rid, user)
        cl_kicks.append(user)
        if len(cl_kicks) == 1:
            st_cl.hold_channel_dispute("guard-close", {rid}, scope_id=scope)

    monkeypatch.setattr(hs_cl, "kick", close_kick_then_hold)
    out_cl = handlers_cl.handle(agent.CHANNEL_KIND, {**agent.channel_set(2), **base})
    assert out_cl.status == "failed"
    assert len(cl_kicks) == 1
    assert room_cl not in st_cl.closed_owned_rooms(scope_id=scope)
    assert room_cl in st_cl.disputed_rooms(scope_id=scope)

    # Sole legacy_deleted_channel_ids entry with no cache/alias consults channel_disputes directly.
    handlers_sole, hs_sole, _, st_sole = agent.build(tmp_path / "sole-legacy-disputed")
    cid_sole = str(uuid4())
    assert (
        handlers_sole.handle(
            agent.CHANNEL_KIND,
            {**agent.channel_set(1, agent.channel(channel_id=cid_sole)), **base},
        ).status
        == "succeeded"
    )
    room_sole = st_sole.channel_rooms(scope_id=scope)[cid_sole]
    hs_sole.aliases.pop(f"#kodera-ch-{cid_sole}:{agent.SERVER}", None)
    st_sole.keep_channel_rooms({}, scope_id=scope)
    st_sole.hold_channel_dispute(cid_sole, {room_sole}, scope_id=scope)
    sole_out = handlers_sole.handle(
        agent.CHANNEL_KIND,
        {**agent.channel_set(2), **base, "legacy_deleted_channel_ids": [cid_sole]},
    )
    assert sole_out.status == "succeeded"
    assert sole_out.artefacts["deleted_channel_rooms"] == {cid_sole: room_sole}
    assert "checked_deleted_channel_ids" not in sole_out.artefacts

    # 8. Post-_close() guard hold before _finalize_closed_rooms rejects finalization without saving
    #    pending_deleted_channel_rooms or keeping closed_owned_rooms; and if a pending ack already
    #    existed before a new hold, replay re-verifies ownership instead of erasing the hold.
    handlers_p1, hs_p1, lk_p1, st_p1 = agent.build(tmp_path / "post-close-hold")
    cid_p1 = str(uuid4())
    assert (
        handlers_p1.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    1, agent.channel(channel_id=cid_p1, kind="audio", members=[agent.ALICE])
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    room_p1 = st_p1.channel_rooms(scope_id=scope)[cid_p1]
    hs_p1.aliases.pop(f"#kodera-ch-{cid_p1}:{agent.SERVER}", None)
    orig_close_p1 = handlers_p1._channels._close

    def close_then_guard_hold(rid, *a, **kw):
        ep = orig_close_p1(rid, *a, **kw)
        assert rid in st_p1.closed_owned_rooms(scope_id=scope)
        st_p1.hold_channel_dispute(cid_p1, {rid}, scope_id=scope)
        return ep

    with monkeypatch.context() as patch_p1:
        patch_p1.setattr(handlers_p1._channels, "_close", close_then_guard_hold)
        out_p1 = handlers_p1.handle(
            agent.CHANNEL_KIND,
            {**agent.channel_set(2), **base, "legacy_deleted_channel_ids": [cid_p1]},
        )
    assert out_p1.status == "failed"
    assert st_p1.pending_deleted_channel_rooms(scope_id=scope) == {}
    assert st_p1.channel_rooms(scope_id=scope) == {cid_p1: room_p1}
    assert room_p1 not in st_p1.closed_owned_rooms(scope_id=scope)
    assert room_p1 in st_p1.disputed_rooms(scope_id=scope)

    # Simulate an existing pending ack followed by a foreign-ownership hold before replay:
    st_p1.record_pending_deleted_channel_room(cid_p1, room_p1, scope_id=scope)
    st_p1.hold_channel_dispute(cid_p1, {room_p1}, scope_id=scope)
    hs_p1.rooms[room_p1]["state"][(agent.POLICY, "")]["channel_id"] = str(uuid4())
    lk_p1.rooms_[agent.livekit_room(room_p1)] = [agent.mx(agent.ALICE)]
    replay_foreign = handlers_p1.handle(
        agent.CHANNEL_KIND,
        {**agent.channel_set(3), **base, "legacy_deleted_channel_ids": [cid_p1]},
    )
    assert replay_foreign.status == "succeeded"
    assert "deleted_channel_rooms" not in replay_foreign.artefacts
    assert replay_foreign.artefacts["checked_deleted_channel_ids"] == [cid_p1]
    assert st_p1.pending_deleted_channel_rooms(scope_id=scope) == {}
    assert room_p1 in st_p1.disputed_rooms(scope_id=scope)
    assert room_p1 not in st_p1.closed_owned_rooms(scope_id=scope)
    assert not agent.RosterGuard(lk_p1, None, st_p1, hs_p1).enforce().removed

    # 9. Sole legacy_deleted_channel_ids entry holding a stale cross-binding (or stale local cache)
    #    to a live sibling's room releases the cross-binding, clears any stale pending_deleted_ack
    #    on orphan/legacy release, fences sibling release on room_dispute_epoch, and lets the live
    #    sibling converge in the same pass (while active Synapse alias collisions continue to fence
    #    per test_round19 case #5 until the hijacked alias is removed).
    handlers_sib, _, _, st_sib = agent.build(tmp_path / "legacy-sibling-release")
    cid_live, cid_del, cid_cached_del = str(uuid4()), str(uuid4()), str(uuid4())
    assert (
        handlers_sib.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(1, agent.channel(channel_id=cid_live, members=[agent.ALICE])),
                **base,
            },
        ).status
        == "succeeded"
    )
    room_live = st_sib.channel_rooms(scope_id=scope)[cid_live]
    st_sib.keep_channel_rooms({cid_live: room_live, cid_cached_del: room_live}, scope_id=scope)
    st_sib.record_pending_deleted_channel_room(cid_del, room_live, scope_id=scope)
    st_sib.hold_channel_dispute(cid_del, {room_live}, scope_id=scope)
    st_sib.hold_channel_dispute(cid_cached_del, {room_live}, scope_id=scope)
    sib_out = handlers_sib.handle(
        agent.CHANNEL_KIND,
        {
            **agent.channel_set(2, agent.channel(channel_id=cid_live, members=[agent.ALICE])),
            **base,
            "legacy_deleted_channel_ids": [cid_cached_del],
        },
    )
    assert sib_out.status == "succeeded"
    assert sib_out.artefacts["channel_rooms"] == {cid_live: room_live}
    assert sib_out.artefacts["checked_deleted_channel_ids"] == [cid_cached_del]
    assert st_sib.channel_rooms(scope_id=scope) == {cid_live: room_live}
    assert st_sib.pending_deleted_channel_rooms(scope_id=scope) == {}
    assert st_sib.disputed_rooms(scope_id=scope) == set()
    assert st_sib.channel_disputes(scope_id=scope) == {}
    # Subsequent batch with cid_del cannot replay deleted_channel_rooms onto room_live.
    sib_out2 = handlers_sib.handle(
        agent.CHANNEL_KIND,
        {
            **agent.channel_set(3, agent.channel(channel_id=cid_live, members=[agent.ALICE])),
            **base,
            "legacy_deleted_channel_ids": [cid_del],
        },
    )
    assert sib_out2.status == "succeeded"
    assert "deleted_channel_rooms" not in sib_out2.artefacts
    assert sib_out2.artefacts["checked_deleted_channel_ids"] == [cid_del]
    # Stale cache on sibling room + valid alias to deleted channel's own room releases sibling and closes own room.
    cid_both = str(uuid4())
    assert (
        handlers_sib.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    4,
                    agent.channel(channel_id=cid_live, members=[agent.ALICE]),
                    agent.channel(channel_id=cid_both, members=[agent.ALICE]),
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    room_both = st_sib.channel_rooms(scope_id=scope)[cid_both]
    st_sib.keep_channel_rooms({cid_live: room_live, cid_both: room_live}, scope_id=scope)
    sib_out3 = handlers_sib.handle(
        agent.CHANNEL_KIND,
        {
            **agent.channel_set(5, agent.channel(channel_id=cid_live, members=[agent.ALICE])),
            **base,
            "legacy_deleted_channel_ids": [cid_both],
        },
    )
    assert sib_out3.status == "succeeded"
    assert sib_out3.artefacts["channel_rooms"] == {cid_live: room_live}
    assert sib_out3.artefacts["deleted_channel_rooms"] == {cid_both: room_both}
    assert st_sib.disputed_rooms(scope_id=scope) == set()
    # Ordinary `deleted` loop persists `replace_cached=resolved_alias` across transient EngineError
    # so retrying closes the deleted channel's own room without re-fencing the live sibling.
    handlers_ord, hs_ord, _, st_ord = agent.build(tmp_path / "ordinary-deleted-replace-cached")
    cid_ord_live, cid_ord_del = str(uuid4()), str(uuid4())
    assert (
        handlers_ord.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    1,
                    agent.channel(channel_id=cid_ord_live, members=[agent.ALICE]),
                    agent.channel(channel_id=cid_ord_del, members=[agent.ALICE]),
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    room_ord_live = st_ord.channel_rooms(scope_id=scope)[cid_ord_live]
    room_ord_del = st_ord.channel_rooms(scope_id=scope)[cid_ord_del]
    st_ord.keep_channel_rooms(
        {cid_ord_live: room_ord_live, cid_ord_del: room_ord_live}, scope_id=scope
    )
    orig_close_ord = handlers_ord._channels._close

    def transient_fail_once(rid, *a, **kw):
        if rid == room_ord_del:
            raise agent.EngineError("simulated transient close failure")
        return orig_close_ord(rid, *a, **kw)

    with monkeypatch.context() as patch_ord:
        patch_ord.setattr(handlers_ord._channels, "_close", transient_fail_once)
        ord_fail = handlers_ord.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    2, agent.channel(channel_id=cid_ord_live, members=[agent.ALICE])
                ),
                **base,
            },
        )
    assert ord_fail.status == "failed"
    assert st_ord.channel_rooms(scope_id=scope) == {
        cid_ord_live: room_ord_live,
        cid_ord_del: room_ord_del,
    }
    assert st_ord.disputed_rooms(scope_id=scope) == set()
    ord_retry = handlers_ord.handle(
        agent.CHANNEL_KIND,
        {
            **agent.channel_set(3, agent.channel(channel_id=cid_ord_live, members=[agent.ALICE])),
            **base,
        },
    )
    assert ord_retry.status == "succeeded"
    assert hs_ord.rooms[room_ord_del]["members"].get(agent.mx(agent.ALICE)) != "join"
    assert st_ord.channel_rooms(scope_id=scope) == {cid_ord_live: room_ord_live}
    # Uncached audio sibling's pending owed.rooms LiveKit check survives SynapseUnavailableError
    # during _close(A) and evicts the former LiveKit participant on the healthy retry.
    handlers_ow, hs_ow, lk_ow, st_ow = agent.build(tmp_path / "uncached-sibling-owed-outage")
    cid_ow_live, cid_ow_del = str(uuid4()), str(uuid4())
    assert (
        handlers_ow.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    1,
                    agent.channel(channel_id=cid_ow_live, kind="audio", members=[]),
                    agent.channel(channel_id=cid_ow_del, members=[agent.ALICE]),
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    room_ow_live = st_ow.channel_rooms(scope_id=scope)[cid_ow_live]
    room_ow_del = st_ow.channel_rooms(scope_id=scope)[cid_ow_del]
    # Make cid_ow_del the sole cache entry for room_ow_live while cid_ow_live is uncached (bound+aliased)
    # and owes a LiveKit eviction for BOB (already gone from Matrix).
    st_ow.keep_channel_rooms({cid_ow_del: room_ow_live}, scope_id=scope)
    st_ow.keep_calls_owed({room_ow_live}, scope_id=scope)
    lk_ow.rooms_[agent.livekit_room(room_ow_live)] = [agent.mx(agent.BOB)]
    orig_close_ow = handlers_ow._channels._close

    def outage_on_own_close(rid, *a, **kw):
        if rid == room_ow_del:
            raise agent.SynapseUnavailableError("synapse down during _close(A)")
        return orig_close_ow(rid, *a, **kw)

    payload_ow = {
        **agent.channel_set(
            2,
            agent.channel(
                channel_id=cid_ow_live,
                kind="audio",
                matrix_room_id=room_ow_live,
                members=[],
            ),
        ),
        **base,
    }
    with monkeypatch.context() as patch_ow:
        patch_ow.setattr(handlers_ow._channels, "_close", outage_on_own_close)
        ow_out1 = handlers_ow.handle(agent.CHANNEL_KIND, payload_ow)
        assert ow_out1.status == "failed"
        assert st_ow.calls_owed(scope_id=scope) == {room_ow_live}
        # Even a second outage after rooms[cid_ow_del] already points to room_ow_del preserves owed.rooms!
        ow_out2 = handlers_ow.handle(agent.CHANNEL_KIND, {**payload_ow, "revision": 3})
        assert ow_out2.status == "failed"
        assert st_ow.calls_owed(scope_id=scope) == {room_ow_live}
    ow_ok = handlers_ow.handle(agent.CHANNEL_KIND, {**payload_ow, "revision": 4})
    assert ow_ok.status == "succeeded"
    assert lk_ow.rooms_[agent.livekit_room(room_ow_live)] == []
    assert st_ow.calls_owed(scope_id=scope) == set()
    # 10. In-flight RosterGuard discards a stale pre-dispute roster snapshot if a dispute is
    #     published and repaired before removal executes under room_lock (ABA protection).
    handlers_aba, hs_aba, lk_aba, st_aba = agent.build(tmp_path / "guard-aba-epoch")
    cid_aba = str(uuid4())
    assert (
        handlers_aba.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    1, agent.channel(channel_id=cid_aba, kind="audio", members=[]), all_members=[]
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    room_aba = st_aba.channel_rooms(scope_id=scope)[cid_aba]
    lk_aba.rooms_[agent.livekit_room(room_aba)] = [agent.mx(agent.ALICE)]
    guard_aba = agent.RosterGuard(lk_aba, None, st_aba, hs_aba)
    orig_verify_aba = guard_aba._verify_guard_room_ownership

    def verify_then_dispute_and_repair(lk_name, *a, **kw):
        ok = orig_verify_aba(lk_name, *a, **kw)
        # Publish a binding dispute, then apply a repaired revision admitting ALICE and clearing the fence.
        st_aba.hold_channel_dispute(cid_aba, {room_aba}, scope_id=scope)
        assert (
            handlers_aba.handle(
                agent.CHANNEL_KIND,
                {
                    **agent.channel_set(
                        2,
                        agent.channel(
                            channel_id=cid_aba,
                            kind="audio",
                            matrix_room_id=room_aba,
                            members=[agent.ALICE],
                        ),
                    ),
                    **base,
                },
            ).status
            == "succeeded"
        )
        assert st_aba.disputed_rooms(scope_id=scope) == set()
        return ok

    with monkeypatch.context() as patch_aba:
        patch_aba.setattr(guard_aba, "_verify_guard_room_ownership", verify_then_dispute_and_repair)
        assert not guard_aba.enforce().removed
    assert lk_aba.rooms_[agent.livekit_room(room_aba)] == [agent.mx(agent.ALICE)]
    # Companion case #10b: plain membership-only revision admitting ALICE (with NO dispute involved)
    # while RosterGuard is in flight also discards the stale pre-revision eviction decision.
    handlers_rev, hs_rev, lk_rev, st_rev = agent.build(tmp_path / "guard-plain-revision")
    cid_rev = str(uuid4())
    assert (
        handlers_rev.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    1, agent.channel(channel_id=cid_rev, kind="audio", members=[]), all_members=[]
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    room_rev = st_rev.channel_rooms(scope_id=scope)[cid_rev]
    lk_rev.rooms_[agent.livekit_room(room_rev)] = [agent.mx(agent.ALICE)]
    guard_rev = agent.RosterGuard(lk_rev, None, st_rev, hs_rev)
    orig_verify_rev = guard_rev._verify_guard_room_ownership

    def verify_then_admit_plain_revision(lk_name, *a, **kw):
        ok = orig_verify_rev(lk_name, *a, **kw)
        assert (
            handlers_rev.handle(
                agent.CHANNEL_KIND,
                {
                    **agent.channel_set(
                        2,
                        agent.channel(
                            channel_id=cid_rev,
                            kind="audio",
                            matrix_room_id=room_rev,
                            members=[agent.ALICE],
                        ),
                    ),
                    **base,
                },
            ).status
            == "succeeded"
        )
        return ok

    with monkeypatch.context() as patch_rev:
        patch_rev.setattr(
            guard_rev, "_verify_guard_room_ownership", verify_then_admit_plain_revision
        )
        assert not guard_rev.enforce().removed
    assert lk_rev.rooms_[agent.livekit_room(room_rev)] == [agent.mx(agent.ALICE)]
    # Companion case #10c: member-set reactivation serialized via State.member_gate() and guest
    # grant call_expires_at / allowCalls=false boundary in RosterGuard.
    import time

    st_rev.keep(disk.MemberSet(1, frozenset(), frozenset({agent.ALICE}), frozenset()))
    orig_room_rev_changed = guard_rev._room_revision_changed

    def reactivate_under_gate_contender(lk_name, snap_revs):
        changed = orig_room_rev_changed(lk_name, snap_revs)
        # Same thread holds member_gate (RLock); verify a concurrent thread calling State.keep()
        # blocks on member_gate until removal finishes, while a reactivation before member_gate
        # aborts removal.
        st_rev.keep(disk.MemberSet(2, frozenset({agent.ALICE}), frozenset(), frozenset()))
        return orig_room_rev_changed(lk_name, snap_revs) or changed

    with monkeypatch.context() as patch_mg:
        patch_mg.setattr(guard_rev, "_room_revision_changed", reactivate_under_gate_contender)
        assert not guard_rev.enforce().removed
    assert lk_rev.rooms_[agent.livekit_room(room_rev)] == [agent.mx(agent.ALICE)]

    # Guest grant with allowCalls=false (no call_expires_at) or expired call_expires_at is evicted,
    # whereas an active call_expires_at > now guest remains connected.
    now_epoch = int(time.time())
    guest_no_call = "@guest-nocall:partner.example.org"
    guest_expired = "@guest-exp:partner.example.org"
    guest_active = "@guest-ok:partner.example.org"
    for g in (guest_no_call, guest_expired, guest_active):
        hs_rev.rooms[room_rev]["members"][g] = "join"
    assert (
        handlers_rev.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    3,
                    agent.channel(
                        channel_id=cid_rev,
                        kind="audio",
                        matrix_room_id=room_rev,
                        members=[agent.ALICE],
                        guest_grants=[
                            {"user_id": guest_no_call, "room_id": room_rev},
                            {
                                "user_id": guest_expired,
                                "room_id": room_rev,
                                "call_expires_at": now_epoch - 10,
                            },
                            {
                                "user_id": guest_active,
                                "room_id": room_rev,
                                "call_expires_at": now_epoch + 3600,
                            },
                        ],
                    ),
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    lk_rev.rooms_[agent.livekit_room(room_rev)] = [guest_no_call, guest_expired, guest_active]
    guard_out = guard_rev.enforce()
    assert {u for _, u in guard_out.removed} == {guest_no_call, guest_expired}
    assert lk_rev.rooms_[agent.livekit_room(room_rev)] == [guest_active]

    # Toggling allowCalls true -> false ONLY on guest_active (keeping the other two guests unchanged
    # so zero Matrix kicks occur) evicts immediately during Channels.apply().
    assert (
        handlers_rev.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    4,
                    agent.channel(
                        channel_id=cid_rev,
                        kind="audio",
                        matrix_room_id=room_rev,
                        members=[agent.ALICE],
                        guest_grants=[
                            {"user_id": guest_no_call, "room_id": room_rev},
                            {
                                "user_id": guest_expired,
                                "room_id": room_rev,
                                "call_expires_at": now_epoch - 10,
                            },
                            {"user_id": guest_active, "room_id": room_rev},
                        ],
                    ),
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    assert lk_rev.rooms_[agent.livekit_room(room_rev)] == []

    local_banned_guest = agent.mx("bannedguest")
    hs_rev.rooms[room_rev]["members"][local_banned_guest] = "join"
    lk_rev.rooms_[agent.livekit_room(room_rev)] = [local_banned_guest]
    with monkeypatch.context() as patch_ban:
        patch_ban.setattr(
            hs_rev,
            "ban",
            lambda r, u: hs_rev.rooms[r]["members"].__setitem__(u, "ban"),
        )
        assert (
            handlers_rev.handle(
                agent.CHANNEL_KIND,
                {
                    **agent.channel_set(
                        5,
                        agent.channel(
                            channel_id=cid_rev,
                            kind="audio",
                            matrix_room_id=room_rev,
                            members=[agent.ALICE],
                            guest_grants=[
                                {
                                    "user_id": local_banned_guest,
                                    "room_id": room_rev,
                                    "call_expires_at": now_epoch + 3600,
                                }
                            ],
                        ),
                    ),
                    **base,
                    "banned_subjects": ["bannedguest"],
                    "muted_subjects": [],
                },
            ).status
            == "succeeded"
        )
    assert lk_rev.rooms_[agent.livekit_room(room_rev)] == []

    # True native-public audio room (`community.kodera.io`, `join_rule == "public"`):
    # (a) evicts local guest with allowCalls=false / expired grant,
    # (b) continues excluding the local guest even after Core omits the expired/revoked grant,
    # (c) requires joined Matrix membership even when a guest holds an unexpired call grant,
    # (d) exercises deterministic cross-thread blocking on State.member_gate().
    from tenant_agent.channels import native_public

    comm_server = "community.kodera.io"
    comm_agent = f"@kodera-agent:{comm_server}"

    class CommunitySynapse(agent.FakeHomeserver):
        def __init__(self):
            super().__init__()
            self.server_name = comm_server
            self.room_access_user = f"@kodera-rooms:{comm_server}"
            self._me = comm_agent
            self.accounts = {
                f"@kodera-rooms:{comm_server}": False,
                f"@{agent.ALICE}:{comm_server}": False,
                f"@{agent.BOB}:{comm_server}": False,
            }

        def create(self, cid, *a, **kw):
            rid = super().create(cid, *a, **kw)
            self.aliases.pop(f"#kodera-ch-{cid}:{agent.SERVER}", None)
            self.aliases[f"#kodera-ch-{cid}:{comm_server}"] = rid
            self.rooms[rid]["members"] = {comm_agent: "join"}
            self.creators[rid] = comm_agent
            return rid

    hs_pub = CommunitySynapse()
    lk_pub = agent.CallLiveKit({})
    handlers_pub, _, _, st_pub = agent.build(
        tmp_path / "public-audio-guest-and-gate",
        homeserver=hs_pub,
        livekit=lk_pub,
        active=None,
    )
    cid_pub = str(uuid4())
    pub_ch = {
        **agent.channel(channel_id=cid_pub, kind="audio", members=[], denied=[]),
        "audience": "all",
    }
    assert (
        handlers_pub.handle(
            agent.CHANNEL_KIND, agent.channel_set(1, pub_ch, all_members=(agent.ALICE,))
        ).status
        == "succeeded"
    )
    assert native_public(pub_ch, hs_pub) is True
    room_pub = st_pub.channel_rooms()[cid_pub]
    assert hs_pub.rooms[room_pub]["state"][(agent.JOIN_RULES, "")] == {"join_rule": "public"}

    local_pub_guest = f"@pubguest:{comm_server}"
    banned_room_guest = f"@roombanned:{comm_server}"
    invited_room_guest = f"@roominvited:{comm_server}"
    hs_pub.rooms[room_pub]["members"][local_pub_guest] = "join"
    hs_pub.rooms[room_pub]["members"][banned_room_guest] = "ban"
    hs_pub.rooms[room_pub]["members"][invited_room_guest] = "invite"
    lk_pub.rooms_[agent.livekit_room(room_pub)] = [
        local_pub_guest,
        banned_room_guest,
        invited_room_guest,
    ]
    assert (
        handlers_pub.handle(
            agent.CHANNEL_KIND,
            agent.channel_set(
                2,
                {
                    **pub_ch,
                    "matrix_room_id": room_pub,
                    "guest_grants": [
                        {"user_id": local_pub_guest, "room_id": room_pub},
                        {
                            "user_id": banned_room_guest,
                            "room_id": room_pub,
                            "call_expires_at": now_epoch + 3600,
                        },
                        {
                            "user_id": invited_room_guest,
                            "room_id": room_pub,
                            "call_expires_at": now_epoch + 3600,
                        },
                    ],
                },
                all_members=(agent.ALICE,),
            ),
        ).status
        == "succeeded"
    )
    assert lk_pub.rooms_[agent.livekit_room(room_pub)] == []
    lk_pub.rooms_[agent.livekit_room(room_pub)] = [
        local_pub_guest,
        banned_room_guest,
        invited_room_guest,
    ]
    assert {u for _, u in agent.RosterGuard(lk_pub, None, st_pub, hs_pub).enforce().removed} == {
        local_pub_guest,
        banned_room_guest,
        invited_room_guest,
    }

    # Core subsequently omits the expired/revoked grant (`guest_grants=[]`): even if local_pub_guest
    # were still joined in Matrix before reconciliation, known_guest_users keeps them call-ineligible.
    hs_pub.rooms[room_pub]["members"][local_pub_guest] = "join"
    lk_pub.rooms_[agent.livekit_room(room_pub)] = [local_pub_guest]
    st_pub.keep_channel_set(
        3,
        [{**pub_ch, "matrix_room_id": room_pub}],
        [agent.ALICE],
    )
    entered_remove = threading.Event()
    release_remove = threading.Event()
    orig_lk_remove = lk_pub.remove

    def blocking_lk_remove(rname, ident):
        entered_remove.set()
        assert release_remove.wait(timeout=5)
        orig_lk_remove(rname, ident)

    contender_entered = threading.Event()
    keep_done = threading.Event()

    def contender_keep():
        contender_entered.set()
        st_pub.keep(disk.MemberSet(1, frozenset({agent.ALICE}), frozenset(), frozenset()))
        keep_done.set()

    with monkeypatch.context() as patch_pub:
        patch_pub.setattr(lk_pub, "remove", blocking_lk_remove)
        guard_thread = threading.Thread(
            target=lambda: agent.RosterGuard(lk_pub, None, st_pub, hs_pub).enforce()
        )
        guard_thread.start()
        assert entered_remove.wait(timeout=5)
        keep_thread = threading.Thread(target=contender_keep)
        keep_thread.start()
        assert contender_entered.wait(timeout=5)
        assert not keep_done.wait(timeout=0.05)
        release_remove.set()
        guard_thread.join(timeout=5)
        keep_thread.join(timeout=5)
    assert keep_done.is_set()
    assert lk_pub.rooms_[agent.livekit_room(room_pub)] == []
    # Channels.apply() on revision 3 also kicks the revoked local guest from Matrix and LiveKit.
    lk_pub.rooms_[agent.livekit_room(room_pub)] = [local_pub_guest]
    assert (
        handlers_pub.handle(
            agent.CHANNEL_KIND,
            agent.channel_set(
                3,
                {**pub_ch, "matrix_room_id": room_pub},
                all_members=(agent.ALICE,),
            ),
        ).status
        == "succeeded"
    )
    assert hs_pub.rooms[room_pub]["members"].get(local_pub_guest) != "join"
    assert lk_pub.rooms_[agent.livekit_room(room_pub)] == []

    # Current-fingerprint reapply when a public call guest transitions join -> invite, join -> ban,
    # or join -> leave in Matrix: Phase 1 still schedules _end_calls() and evicts immediately.
    reinvite_guest = f"@reinvited:{comm_server}"
    for non_join_state in ("invite", "ban", "leave"):
        hs_pub.rooms[room_pub]["members"][reinvite_guest] = "join"
        rev4_payload = agent.channel_set(
            4,
            {
                **pub_ch,
                "matrix_room_id": room_pub,
                "guest_grants": [
                    {
                        "user_id": reinvite_guest,
                        "room_id": room_pub,
                        "call_expires_at": now_epoch + 3600,
                    }
                ],
            },
            all_members=(agent.ALICE,),
        )
        assert handlers_pub.handle(agent.CHANNEL_KIND, rev4_payload).status == "succeeded"
        lk_pub.rooms_[agent.livekit_room(room_pub)] = [reinvite_guest]
        hs_pub.rooms[room_pub]["members"][reinvite_guest] = non_join_state
        invite_set = {u for u, m in hs_pub.rooms[room_pub]["members"].items() if m == "invite"}
        assert invite_set == ({reinvite_guest} if non_join_state == "invite" else set())
        assert handlers_pub.handle(agent.CHANNEL_KIND, rev4_payload).status == "succeeded"
        assert lk_pub.rooms_[agent.livekit_room(room_pub)] == []

    # Wall-clock call_expires_at expiry across two passes of the SAME payload:
    # evicts immediately once now >= call_expires_at on both native-public and private audio rooms,
    # and once swept, a subsequent pass does not call LiveKit again.
    hs_pub.rooms[room_pub]["members"][reinvite_guest] = "join"
    exp_deadline = now_epoch + 120
    rev5_pub = agent.channel_set(
        5,
        {
            **pub_ch,
            "matrix_room_id": room_pub,
            "guest_grants": [
                {
                    "user_id": reinvite_guest,
                    "room_id": room_pub,
                    "call_expires_at": exp_deadline,
                }
            ],
        },
        all_members=(agent.ALICE,),
    )
    lk_pub.rooms_[agent.livekit_room(room_pub)] = [reinvite_guest]
    with monkeypatch.context() as patch_clock:
        patch_clock.setattr("tenant_agent.channels.time.time", lambda: float(now_epoch))
        assert handlers_pub.handle(agent.CHANNEL_KIND, rev5_pub).status == "succeeded"
        assert lk_pub.rooms_[agent.livekit_room(room_pub)] == [reinvite_guest]
        patch_clock.setattr("tenant_agent.channels.time.time", lambda: float(exp_deadline + 5))
        assert handlers_pub.handle(agent.CHANNEL_KIND, rev5_pub).status == "succeeded"
        assert lk_pub.rooms_[agent.livekit_room(room_pub)] == []
        # Third pass after public expiry was swept does not touch LiveKit even if LiveKit is down.
        patch_clock.setattr(
            lk_pub,
            "participants",
            lambda _r: (_ for _ in ()).throw(agent.LiveKitUnavailableError("lk down")),
        )
        assert handlers_pub.handle(agent.CHANNEL_KIND, rev5_pub).status == "succeeded"

    priv_exp_guest = "@priv-exp-clock:partner.example.org"
    hs_rev.rooms[room_rev]["members"][priv_exp_guest] = "join"
    rev6_priv = {
        **agent.channel_set(
            6,
            agent.channel(
                channel_id=cid_rev,
                kind="audio",
                matrix_room_id=room_rev,
                members=[agent.ALICE],
                guest_grants=[
                    {
                        "user_id": priv_exp_guest,
                        "room_id": room_rev,
                        "call_expires_at": exp_deadline,
                    }
                ],
            ),
        ),
        **base,
        "banned_subjects": ["bannedguest"],
        "muted_subjects": [],
    }
    lk_rev.rooms_[agent.livekit_room(room_rev)] = [priv_exp_guest]
    with monkeypatch.context() as patch_priv_clock:
        patch_priv_clock.setattr(
            hs_rev, "ban", lambda r, u: hs_rev.rooms[r]["members"].__setitem__(u, "ban")
        )
        patch_priv_clock.setattr("tenant_agent.channels.time.time", lambda: float(now_epoch))
        assert handlers_rev.handle(agent.CHANNEL_KIND, rev6_priv).status == "succeeded"
        assert lk_rev.rooms_[agent.livekit_room(room_rev)] == [priv_exp_guest]
        patch_priv_clock.setattr("tenant_agent.channels.time.time", lambda: float(exp_deadline + 5))
        assert handlers_rev.handle(agent.CHANNEL_KIND, rev6_priv).status == "succeeded"
        assert lk_rev.rooms_[agent.livekit_room(room_rev)] == []
        # Third pass after expiry was swept does not touch LiveKit even if LiveKit is down.
        patch_priv_clock.setattr(
            lk_rev,
            "participants",
            lambda _r: (_ for _ in ()).throw(agent.LiveKitUnavailableError("lk down")),
        )
        assert handlers_rev.handle(agent.CHANNEL_KIND, rev6_priv).status == "succeeded"

    # With LiveKit unavailable, a native-public audio channel B with no guests of its own and no
    # non-service pending invites still applies a Matrix ban for an absent user without calling
    # LiveKit — EVEN WHEN sibling room A in the same scope has prior non-member guest history.
    hs_pub_ban = CommunitySynapse()
    hs_pub_ban.ban = lambda r, u: hs_pub_ban.rooms[r]["members"].__setitem__(u, "ban")
    lk_down = agent.CallLiveKit({})

    def raise_lk_down(_rname):
        raise agent.LiveKitUnavailableError("livekit down")

    handlers_pub_ban, _, _, st_pub_ban = agent.build(
        tmp_path / "public-audio-lk-down-ban",
        homeserver=hs_pub_ban,
        livekit=lk_down,
        active=None,
    )
    cid_sibling_a = str(uuid4())
    cid_pub_ban = str(uuid4())
    sibling_a_ch = agent.channel(channel_id=cid_sibling_a, kind="text", members=[agent.ALICE])
    pub_ban_ch = {
        **agent.channel(channel_id=cid_pub_ban, kind="audio", members=[], denied=[]),
        "audience": "all",
    }
    assert (
        handlers_pub_ban.handle(
            agent.CHANNEL_KIND,
            agent.channel_set(1, sibling_a_ch, pub_ban_ch, all_members=(agent.ALICE,)),
        ).status
        == "succeeded"
    )
    room_sibling_a = st_pub_ban.channel_rooms()[cid_sibling_a]
    room_pub_ban = st_pub_ban.channel_rooms()[cid_pub_ban]
    # Record a non-member guest grant on sibling room A, then omit it while LiveKit goes down.
    sibling_guest = f"@sibguest:{comm_server}"
    hs_pub_ban.accounts[sibling_guest] = False
    assert (
        handlers_pub_ban.handle(
            agent.CHANNEL_KIND,
            agent.channel_set(
                2,
                {
                    **sibling_a_ch,
                    "matrix_room_id": room_sibling_a,
                    "guest_grants": [{"user_id": sibling_guest, "room_id": room_sibling_a}],
                },
                {**pub_ban_ch, "matrix_room_id": room_pub_ban},
                all_members=(agent.ALICE,),
            ),
        ).status
        == "succeeded"
    )
    assert sibling_guest in st_pub_ban.known_guest_users()
    assert st_pub_ban.known_guest_users_for_room(room_pub_ban) == set()
    lk_down.participants = raise_lk_down
    assert (
        handlers_pub_ban.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    3,
                    {**sibling_a_ch, "matrix_room_id": room_sibling_a},
                    {**pub_ban_ch, "matrix_room_id": room_pub_ban, "topic": "stale-fingerprint"},
                    all_members=(agent.ALICE,),
                ),
                "banned_subjects": [agent.BOB],
                "muted_subjects": [],
            },
        ).status
        == "succeeded"
    )
    assert hs_pub_ban.rooms[room_pub_ban]["members"].get(f"@{agent.BOB}:{comm_server}") == "ban"

    # Pre-Round-35 upgrade path: a stored channel_set.json containing a guest grant (with NO
    # known_guest_users.json yet) replaced immediately by an omitting revision still records the
    # outgoing guest before overwriting channel_set.json — including when a newer legacy root
    # snapshot promotes over an older scoped snapshot.
    import json

    upg_dir = tmp_path / "pre-r35-upgrade"
    upg_dir.mkdir()
    upgraded_guest = f"@upgradedguest:{comm_server}"
    (upg_dir / "channel_rooms.json").write_text(json.dumps({cid_pub: room_pub}), encoding="utf-8")
    (upg_dir / "channel_set.json").write_text(
        json.dumps(
            {
                "revision": 1,
                "all_members": [agent.ALICE],
                "channels": [
                    {
                        **pub_ch,
                        "matrix_room_id": room_pub,
                        "guest_grants": [{"user_id": upgraded_guest, "room_id": room_pub}],
                    }
                ],
            }
        ),
        encoding="utf-8",
    )
    assert not (upg_dir / "known_guest_users.json").exists()
    st_upg = disk.State(upg_dir)
    st_upg.keep_channel_set(2, [{**pub_ch, "matrix_room_id": room_pub}], [agent.ALICE])
    assert upgraded_guest in st_upg.known_guest_users()
    hs_pub.rooms[room_pub]["members"][upgraded_guest] = "join"
    lk_pub.rooms_[agent.livekit_room(room_pub)] = [upgraded_guest]
    assert {u for _, u in agent.RosterGuard(lk_pub, None, st_upg, hs_pub).enforce().removed} == {
        upgraded_guest
    }

    upg_ded_dir = tmp_path / "pre-r35-dedicated-upgrade"
    (upg_ded_dir / "orgs" / scope).mkdir(parents=True)
    scoped_only_guest = f"@scopedonly:{agent.SERVER}"
    (upg_ded_dir / "orgs" / scope / "channel_set.json").write_text(
        json.dumps(
            {
                "revision": 1,
                "organisation_id": scope,
                "shared_realm": True,
                "dedicated_agent": True,
                "all_members": [agent.ALICE],
                "channels": [
                    {
                        **pub_ch,
                        "matrix_room_id": room_pub,
                        "guest_grants": [{"user_id": scoped_only_guest, "room_id": room_pub}],
                    }
                ],
            }
        ),
        encoding="utf-8",
    )
    (upg_ded_dir / "channel_set.json").write_text(
        json.dumps(
            {
                "revision": 2,
                "all_members": [agent.ALICE],
                "channels": [{**pub_ch, "matrix_room_id": room_pub}],
            }
        ),
        encoding="utf-8",
    )
    st_ded_upg = disk.State(upg_ded_dir)
    st_ded_upg.keep_channel_set(
        3,
        [{**pub_ch, "matrix_room_id": room_pub}],
        [agent.ALICE],
        scope_id=scope,
        shared_realm=True,
        dedicated_agent=True,
    )
    assert scoped_only_guest in st_ded_upg.known_guest_users(scope_id=scope)

    # 1) Restricted private audio room: former guest promoted to org all_members (while excluded
    #    from the restricted channel's members list and already absent from Matrix) still triggers
    #    LiveKit call eviction when their guest grant is removed.
    handlers_priv_promo, hs_priv_promo, lk_priv_promo, st_priv_promo = agent.build(
        tmp_path / "priv-guest-to-org-member"
    )
    cid_priv_promo = str(uuid4())
    promoted_subject = agent.CAROL
    promoted_mxid = agent.mx(promoted_subject)
    assert (
        handlers_priv_promo.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    1,
                    agent.channel(
                        channel_id=cid_priv_promo,
                        kind="audio",
                        members=[agent.ALICE],
                    ),
                    all_members=[agent.ALICE],
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    room_priv_promo = st_priv_promo.channel_rooms(scope_id=scope)[cid_priv_promo]
    hs_priv_promo.rooms[room_priv_promo]["members"][promoted_mxid] = "join"
    assert (
        handlers_priv_promo.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    2,
                    agent.channel(
                        channel_id=cid_priv_promo,
                        kind="audio",
                        matrix_room_id=room_priv_promo,
                        members=[agent.ALICE],
                        guest_grants=[
                            {
                                "user_id": promoted_mxid,
                                "room_id": room_priv_promo,
                                "call_expires_at": now_epoch + 3600,
                            }
                        ],
                    ),
                    all_members=[agent.ALICE],
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    lk_priv_promo.rooms_[agent.livekit_room(room_priv_promo)] = [promoted_mxid]
    hs_priv_promo.rooms[room_priv_promo]["members"][promoted_mxid] = "leave"
    assert (
        handlers_priv_promo.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    3,
                    agent.channel(
                        channel_id=cid_priv_promo,
                        kind="audio",
                        matrix_room_id=room_priv_promo,
                        members=[agent.ALICE],
                    ),
                    all_members=[agent.ALICE, promoted_subject],
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    assert lk_priv_promo.rooms_[agent.livekit_room(room_priv_promo)] == []

    # 2) Native-public audio room: sole call guest leaves Matrix while remaining in LiveKit, then
    #    their guest grant is removed AND they are promoted to org all_members in the same revision
    #    (while still unjoined in Matrix) -> recheck evaluates against _admitted(..., joined=...)
    #    and evicts immediately.
    pub_promo_sub = "pubpromomember"
    pub_promo_mxid = f"@{pub_promo_sub}:{comm_server}"
    hs_pub.accounts[pub_promo_mxid] = False
    cid_pub_promo = str(uuid4())
    pub_promo_ch = {
        **agent.channel(channel_id=cid_pub_promo, kind="audio", members=[], denied=[]),
        "audience": "all",
    }
    assert (
        handlers_pub.handle(
            agent.CHANNEL_KIND, agent.channel_set(10, pub_promo_ch, all_members=(agent.ALICE,))
        ).status
        == "succeeded"
    )
    room_pub_promo = st_pub.channel_rooms()[cid_pub_promo]
    hs_pub.rooms[room_pub_promo]["members"][pub_promo_mxid] = "join"
    assert (
        handlers_pub.handle(
            agent.CHANNEL_KIND,
            agent.channel_set(
                11,
                {
                    **pub_promo_ch,
                    "matrix_room_id": room_pub_promo,
                    "guest_grants": [
                        {
                            "user_id": pub_promo_mxid,
                            "room_id": room_pub_promo,
                            "call_expires_at": now_epoch + 3600,
                        }
                    ],
                },
                all_members=(agent.ALICE,),
            ),
        ).status
        == "succeeded"
    )
    lk_pub.rooms_[agent.livekit_room(room_pub_promo)] = [pub_promo_mxid]
    hs_pub.rooms[room_pub_promo]["members"][pub_promo_mxid] = "leave"
    assert (
        handlers_pub.handle(
            agent.CHANNEL_KIND,
            agent.channel_set(
                12,
                {**pub_promo_ch, "matrix_room_id": room_pub_promo},
                all_members=(agent.ALICE, pub_promo_sub),
            ),
        ).status
        == "succeeded"
    )
    assert lk_pub.rooms_[agent.livekit_room(room_pub_promo)] == []

    # 3) Pre-Round-40 crash-window upgrade WITH an active sibling-room grant for the SAME guest:
    #    known_guest_users.json holds G, G was revoked from private audio room A (already absent
    #    from Matrix) while STILL holding an active grant in sibling text room B, calls_owed.json
    #    was not written before shutdown, and known_room_guest_users.json does not exist yet ->
    #    upgrade seeds pre-existing rooms before reconstructing B's grant, so stale audio room A
    #    still schedules _end_calls() and evicts G.
    cid_r39_sib = str(uuid4())
    assert (
        handlers_priv_promo.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    4,
                    agent.channel(
                        channel_id=cid_priv_promo,
                        kind="audio",
                        matrix_room_id=room_priv_promo,
                        members=[agent.ALICE],
                    ),
                    agent.channel(channel_id=cid_r39_sib, kind="text", members=[agent.ALICE]),
                    all_members=[agent.ALICE],
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    room_r39_sib = st_priv_promo.channel_rooms(scope_id=scope)[cid_r39_sib]
    r39_dir = tmp_path / "pre-r40-crash-upgrade"
    (r39_dir / "orgs" / scope).mkdir(parents=True)
    r39_guest = "@r39crash:partner.example.org"
    hs_priv_promo.rooms[room_r39_sib]["members"][r39_guest] = "join"
    (r39_dir / "orgs" / scope / "channel_rooms.json").write_text(
        json.dumps({cid_priv_promo: room_priv_promo, cid_r39_sib: room_r39_sib}),
        encoding="utf-8",
    )
    (r39_dir / "orgs" / scope / "known_guest_users.json").write_text(
        json.dumps([r39_guest]), encoding="utf-8"
    )
    grant_free_r39 = {
        **agent.channel_set(
            5,
            agent.channel(
                channel_id=cid_priv_promo,
                kind="audio",
                matrix_room_id=room_priv_promo,
                members=[agent.ALICE],
            ),
            agent.channel(
                channel_id=cid_r39_sib,
                kind="text",
                matrix_room_id=room_r39_sib,
                members=[agent.ALICE],
                guest_grants=[{"user_id": r39_guest, "room_id": room_r39_sib}],
            ),
            all_members=[agent.ALICE],
        ),
        **base,
    }
    (r39_dir / "orgs" / scope / "channel_set.json").write_text(
        json.dumps(grant_free_r39), encoding="utf-8"
    )
    assert not (r39_dir / "orgs" / scope / "known_room_guest_users.json").exists()
    st_r39 = disk.State(r39_dir)
    handlers_r39 = agent.Handlers(
        None,
        None,
        agent.RosterGuard(lk_priv_promo, None, st_r39, hs_priv_promo),
        st_r39,
        hs_priv_promo,
        agent.Channels(hs_priv_promo, lk_priv_promo, st_r39),
    )
    lk_priv_promo.rooms_[agent.livekit_room(room_priv_promo)] = [r39_guest]
    assert handlers_r39.handle(agent.CHANNEL_KIND, grant_free_r39).status == "succeeded"
    assert lk_priv_promo.rooms_[agent.livekit_room(room_priv_promo)] == []

    # 4) Staged Round 42 -> Round 44 upgrade: known_room_guest_users.json already exists with
    #    partial sibling history {room_B: [H]}, known_guest_users.json holds [G, H],
    #    channel_fingerprints.json ALREADY holds a matching fingerprint for room_A, and
    #    guest_history_v2.json is absent -> migration seeds G onto room_A, invalidates room_A's
    #    fingerprint before marking v2 complete, and evicts G on reapply of the same payload.
    r41_dir = tmp_path / "staged-r41-upgrade"
    (r41_dir / "orgs" / scope).mkdir(parents=True)
    staged_g = "@staged-g:partner.example.org"
    staged_h = "@staged-h:partner.example.org"
    hs_priv_promo.rooms[room_r39_sib]["members"][staged_h] = "join"
    staged_payload = {
        **agent.channel_set(
            6,
            agent.channel(
                channel_id=cid_priv_promo,
                kind="audio",
                matrix_room_id=room_priv_promo,
                members=[agent.ALICE],
            ),
            agent.channel(
                channel_id=cid_r39_sib,
                kind="text",
                matrix_room_id=room_r39_sib,
                members=[agent.ALICE],
                guest_grants=[{"user_id": staged_h, "room_id": room_r39_sib}],
            ),
            all_members=[agent.ALICE],
        ),
        **base,
    }
    seed_prints = st_priv_promo.channel_fingerprints(scope_id=scope)
    assert cid_priv_promo in seed_prints
    (r41_dir / "orgs" / scope / "channel_rooms.json").write_text(
        json.dumps({cid_priv_promo: room_priv_promo, cid_r39_sib: room_r39_sib}),
        encoding="utf-8",
    )
    (r41_dir / "orgs" / scope / "channel_fingerprints.json").write_text(
        json.dumps({cid_priv_promo: seed_prints[cid_priv_promo]}),
        encoding="utf-8",
    )
    (r41_dir / "orgs" / scope / "known_guest_users.json").write_text(
        json.dumps([staged_g, staged_h]), encoding="utf-8"
    )
    (r41_dir / "orgs" / scope / "known_room_guest_users.json").write_text(
        json.dumps({room_r39_sib: [staged_h]}), encoding="utf-8"
    )
    (r41_dir / "orgs" / scope / "channel_set.json").write_text(
        json.dumps(staged_payload), encoding="utf-8"
    )
    st_r41 = disk.State(r41_dir)
    handlers_r41 = agent.Handlers(
        None,
        None,
        agent.RosterGuard(lk_priv_promo, None, st_r41, hs_priv_promo),
        st_r41,
        hs_priv_promo,
        agent.Channels(hs_priv_promo, lk_priv_promo, st_r41),
    )
    lk_priv_promo.rooms_[agent.livekit_room(room_priv_promo)] = [staged_g]
    assert handlers_r41.handle(agent.CHANNEL_KIND, staged_payload).status == "succeeded"
    assert lk_priv_promo.rooms_[agent.livekit_room(room_priv_promo)] == []

    # 5) Upgrading a scope that had historical guests and ZERO room IDs on disk never pollutes a
    #    post-upgrade newly created guestless audio room (no "*" wildcard bleed during LiveKit outage).
    empty_upg_dir = tmp_path / "empty-rooms-upgrade"
    (empty_upg_dir / "orgs" / scope).mkdir(parents=True)
    (empty_upg_dir / "orgs" / scope / "known_guest_users.json").write_text(
        json.dumps([staged_g]), encoding="utf-8"
    )
    st_empty_upg = disk.State(empty_upg_dir)
    lk_empty_down = agent.CallLiveKit({})
    handlers_empty_upg = agent.Handlers(
        None,
        None,
        agent.RosterGuard(lk_empty_down, None, st_empty_upg, hs_priv_promo),
        st_empty_upg,
        hs_priv_promo,
        agent.Channels(hs_priv_promo, lk_empty_down, st_empty_upg),
    )
    cid_post_upg = str(uuid4())
    assert (
        handlers_empty_upg.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    1,
                    agent.channel(channel_id=cid_post_upg, kind="audio", members=[agent.ALICE]),
                    all_members=[agent.ALICE],
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    room_post_upg = st_empty_upg.channel_rooms(scope_id=scope)[cid_post_upg]
    lk_empty_down.participants = lambda _r: (_ for _ in ()).throw(
        agent.LiveKitUnavailableError("lk down")
    )
    assert (
        handlers_empty_upg.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    2,
                    agent.channel(
                        channel_id=cid_post_upg,
                        kind="audio",
                        matrix_room_id=room_post_upg,
                        topic="post-upgrade-stale-topic",
                        members=[agent.ALICE],
                    ),
                    all_members=[agent.ALICE],
                ),
                **base,
            },
        ).status
        == "succeeded"
    )

    # 6) Mid-pass grant expiry between _wanted() (exp_deadline - 1) and _admitted() (exp_deadline + 1)
    #    on a stale private audio room still evicts G immediately because _admitted() rechecks time.time().
    midpass_guest = "@midpass-exp:partner.example.org"
    hs_priv_promo.rooms[room_priv_promo]["members"][midpass_guest] = "join"
    lk_priv_promo.rooms_[agent.livekit_room(room_priv_promo)] = [midpass_guest]
    clock_state = {"now": float(exp_deadline - 1)}
    orig_members = hs_priv_promo.members

    def members_advancing_clock(rid):
        res = orig_members(rid)
        clock_state["now"] = float(exp_deadline + 1)
        return res

    with monkeypatch.context() as patch_mid:
        patch_mid.setattr("tenant_agent.channels.time.time", lambda: clock_state["now"])
        patch_mid.setattr(hs_priv_promo, "members", members_advancing_clock)
        assert (
            handlers_priv_promo.handle(
                agent.CHANNEL_KIND,
                {
                    **agent.channel_set(
                        7,
                        agent.channel(
                            channel_id=cid_priv_promo,
                            kind="audio",
                            matrix_room_id=room_priv_promo,
                            topic="midpass-stale",
                            members=[agent.ALICE],
                            guest_grants=[
                                {
                                    "user_id": midpass_guest,
                                    "room_id": room_priv_promo,
                                    "call_expires_at": exp_deadline,
                                }
                            ],
                        ),
                        all_members=[agent.ALICE],
                    ),
                    **base,
                },
            ).status
            == "succeeded"
        )
    assert lk_priv_promo.rooms_[agent.livekit_room(room_priv_promo)] == []

    # 7) Dedicated-scope migration preserves per-pending-channel guest sets instead of cross-
    #    pollinating unrelated guests: root pending channel A holds guest G, scoped pending
    #    channel B holds H (where H is an admitted member of B and G never had access to B).
    #    Resolving B binds only H, so a later stale update on B while LiveKit is down succeeds.
    ded_pending_dir = tmp_path / "ded-pending-channel-guests"
    (ded_pending_dir / "orgs" / scope).mkdir(parents=True)
    cid_pend_a = str(uuid4())
    cid_pend_b = str(uuid4())
    pend_only_g = "@pend-g:partner.example.org"
    pend_member_h = agent.mx(agent.BOB)
    (ded_pending_dir / "guest_history_v2.json").write_text(
        json.dumps({"version": 2, "pending_channel_guests": {cid_pend_a: [pend_only_g]}}),
        encoding="utf-8",
    )
    (ded_pending_dir / "channel_set.json").write_text(
        json.dumps(
            {
                "revision": 1,
                "all_members": [agent.ALICE, agent.BOB],
                "channels": [
                    agent.channel(channel_id=cid_pend_a, kind="text", members=[agent.ALICE])
                ],
            }
        ),
        encoding="utf-8",
    )
    (ded_pending_dir / "orgs" / scope / "guest_history_v2.json").write_text(
        json.dumps({"version": 2, "pending_channel_guests": {cid_pend_b: [pend_member_h]}}),
        encoding="utf-8",
    )
    (ded_pending_dir / "orgs" / scope / "channel_set.json").write_text(
        json.dumps(
            {
                **agent.channel_set(
                    2,
                    agent.channel(
                        channel_id=cid_pend_b, kind="audio", members=[agent.ALICE, agent.BOB]
                    ),
                    all_members=[agent.ALICE, agent.BOB],
                ),
                **base,
            }
        ),
        encoding="utf-8",
    )
    st_ded_pend = disk.State(ded_pending_dir)
    lk_pend_down = agent.CallLiveKit({})
    handlers_ded_pend = agent.Handlers(
        None,
        None,
        agent.RosterGuard(lk_pend_down, None, st_ded_pend, hs_priv_promo),
        st_ded_pend,
        hs_priv_promo,
        agent.Channels(hs_priv_promo, lk_pend_down, st_ded_pend),
    )
    assert (
        handlers_ded_pend.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    2,
                    agent.channel(
                        channel_id=cid_pend_b, kind="audio", members=[agent.ALICE, agent.BOB]
                    ),
                    all_members=[agent.ALICE, agent.BOB],
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    room_pend_b = st_ded_pend.channel_rooms(scope_id=scope)[cid_pend_b]
    assert st_ded_pend.known_guest_users_for_room(room_pend_b, scope_id=scope) == {pend_member_h}
    lk_pend_down.participants = lambda _r: (_ for _ in ()).throw(
        agent.LiveKitUnavailableError("lk down")
    )
    assert (
        handlers_ded_pend.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    3,
                    agent.channel(
                        channel_id=cid_pend_b,
                        kind="audio",
                        matrix_room_id=room_pend_b,
                        topic="pend-b-topic-change",
                        members=[agent.ALICE, agent.BOB],
                    ),
                    all_members=[agent.ALICE, agent.BOB],
                ),
                **base,
            },
        ).status
        == "succeeded"
    )

    # 8a) Dedicated-scope migration invalidates matching fingerprints across ALL three cross-scope
    #     cases (seeded on a fresh handler so exact_ded_fp truly matches the grant-free payload):
    #     (i) pre-R40 root known_guest_users=[G] + root & scoped matching fingerprints;
    #     (ii) root matching fingerprint with NO root guests + scoped {room_seed: [G]} history;
    #     (iii) root pending {cid_seed: [G]} + scoped mapping cid_seed -> room_seed & fingerprint.
    handlers_seed_fp, hs_seed_fp, lk_seed_fp, st_seed_fp = agent.build(
        tmp_path / "seed-exact-ded-fp"
    )
    cid_seed_fp = str(uuid4())
    mig_fp_guest = "@mig-fp-guest:partner.example.org"
    ded_fp_payload = {
        **agent.channel_set(
            2,
            agent.channel(channel_id=cid_seed_fp, kind="audio", members=[agent.ALICE]),
            all_members=[agent.ALICE],
        ),
        **base,
    }
    assert handlers_seed_fp.handle(agent.CHANNEL_KIND, ded_fp_payload).status == "succeeded"
    room_seed_fp = st_seed_fp.channel_rooms(scope_id=scope)[cid_seed_fp]
    ded_fp_mapped_payload = {
        **agent.channel_set(
            2,
            agent.channel(
                channel_id=cid_seed_fp,
                kind="audio",
                matrix_room_id=room_seed_fp,
                members=[agent.ALICE],
            ),
            all_members=[agent.ALICE],
        ),
        **base,
    }
    assert handlers_seed_fp.handle(agent.CHANNEL_KIND, ded_fp_mapped_payload).status == "succeeded"
    exact_ded_fp = st_seed_fp.channel_fingerprints(scope_id=scope)[cid_seed_fp]

    # Case 8a-(i): root known_guest_users=[G] + root & scoped matching fingerprints
    ded_fp_dir = tmp_path / "ded-migration-fp-i"
    (ded_fp_dir / "orgs" / scope).mkdir(parents=True)
    (ded_fp_dir / "channel_rooms.json").write_text(
        json.dumps({cid_seed_fp: room_seed_fp}), encoding="utf-8"
    )
    (ded_fp_dir / "channel_fingerprints.json").write_text(
        json.dumps({cid_seed_fp: exact_ded_fp}), encoding="utf-8"
    )
    (ded_fp_dir / "known_guest_users.json").write_text(json.dumps([mig_fp_guest]), encoding="utf-8")
    (ded_fp_dir / "channel_set.json").write_text(
        json.dumps(
            {
                "revision": 1,
                "all_members": [agent.ALICE],
                "channels": [
                    agent.channel(
                        channel_id=cid_seed_fp,
                        kind="audio",
                        matrix_room_id=room_seed_fp,
                        members=[agent.ALICE],
                    )
                ],
            }
        ),
        encoding="utf-8",
    )
    (ded_fp_dir / "orgs" / scope / "channel_fingerprints.json").write_text(
        json.dumps({cid_seed_fp: exact_ded_fp}), encoding="utf-8"
    )
    st_ded_fp = disk.State(ded_fp_dir)
    handlers_ded_fp = agent.Handlers(
        None,
        None,
        agent.RosterGuard(lk_seed_fp, None, st_ded_fp, hs_seed_fp),
        st_ded_fp,
        hs_seed_fp,
        agent.Channels(hs_seed_fp, lk_seed_fp, st_ded_fp),
    )
    lk_seed_fp.rooms_[agent.livekit_room(room_seed_fp)] = [mig_fp_guest]
    assert handlers_ded_fp.handle(agent.CHANNEL_KIND, ded_fp_mapped_payload).status == "succeeded"
    assert lk_seed_fp.rooms_[agent.livekit_room(room_seed_fp)] == []

    # Case 8a-(ii): root has matching fingerprint & NO guest history; target scope has {room: [G]}
    ded_fp2_dir = tmp_path / "ded-migration-fp-ii"
    (ded_fp2_dir / "orgs" / scope).mkdir(parents=True)
    (ded_fp2_dir / "channel_rooms.json").write_text(
        json.dumps({cid_seed_fp: room_seed_fp}), encoding="utf-8"
    )
    (ded_fp2_dir / "channel_fingerprints.json").write_text(
        json.dumps({cid_seed_fp: exact_ded_fp}), encoding="utf-8"
    )
    (ded_fp2_dir / "channel_set.json").write_text(
        json.dumps(
            {
                "revision": 1,
                "all_members": [agent.ALICE],
                "channels": [
                    agent.channel(
                        channel_id=cid_seed_fp,
                        kind="audio",
                        matrix_room_id=room_seed_fp,
                        members=[agent.ALICE],
                    )
                ],
            }
        ),
        encoding="utf-8",
    )
    (ded_fp2_dir / "orgs" / scope / "known_room_guest_users.json").write_text(
        json.dumps({room_seed_fp: [mig_fp_guest]}), encoding="utf-8"
    )
    (ded_fp2_dir / "orgs" / scope / "guest_history_v2.json").write_text(
        json.dumps({"version": 2, "pending_channel_guests": {}}), encoding="utf-8"
    )
    (ded_fp2_dir / "orgs" / scope / "channel_set.json").write_text(
        json.dumps(ded_fp_mapped_payload), encoding="utf-8"
    )
    st_ded_fp2 = disk.State(ded_fp2_dir)
    handlers_ded_fp2 = agent.Handlers(
        None,
        None,
        agent.RosterGuard(lk_seed_fp, None, st_ded_fp2, hs_seed_fp),
        st_ded_fp2,
        hs_seed_fp,
        agent.Channels(hs_seed_fp, lk_seed_fp, st_ded_fp2),
    )
    assert cid_seed_fp not in st_ded_fp2.channel_fingerprints(scope_id=scope)
    lk_seed_fp.rooms_[agent.livekit_room(room_seed_fp)] = [mig_fp_guest]
    assert handlers_ded_fp2.handle(agent.CHANNEL_KIND, ded_fp_mapped_payload).status == "succeeded"
    assert lk_seed_fp.rooms_[agent.livekit_room(room_seed_fp)] == []

    # Case 8a-(iii): root has pending {cid_seed_fp: [G]} with no room mapping; target scope maps
    # cid_seed_fp -> room_seed_fp with matching fingerprint -> resolves into room history & strips fp
    ded_fp3_dir = tmp_path / "ded-migration-fp-iii"
    (ded_fp3_dir / "orgs" / scope).mkdir(parents=True)
    (ded_fp3_dir / "guest_history_v2.json").write_text(
        json.dumps({"version": 3, "pending_channel_guests": {cid_seed_fp: [mig_fp_guest]}}),
        encoding="utf-8",
    )
    (ded_fp3_dir / "channel_set.json").write_text(
        json.dumps(
            {
                "revision": 1,
                "all_members": [agent.ALICE],
                "channels": [
                    agent.channel(channel_id=cid_seed_fp, kind="audio", members=[agent.ALICE])
                ],
            }
        ),
        encoding="utf-8",
    )
    (ded_fp3_dir / "orgs" / scope / "channel_rooms.json").write_text(
        json.dumps({cid_seed_fp: room_seed_fp}), encoding="utf-8"
    )
    (ded_fp3_dir / "orgs" / scope / "channel_fingerprints.json").write_text(
        json.dumps({cid_seed_fp: exact_ded_fp}), encoding="utf-8"
    )
    (ded_fp3_dir / "orgs" / scope / "channel_set.json").write_text(
        json.dumps(ded_fp_mapped_payload), encoding="utf-8"
    )
    st_ded_fp3 = disk.State(ded_fp3_dir)
    handlers_ded_fp3 = agent.Handlers(
        None,
        None,
        agent.RosterGuard(lk_seed_fp, None, st_ded_fp3, hs_seed_fp),
        st_ded_fp3,
        hs_seed_fp,
        agent.Channels(hs_seed_fp, lk_seed_fp, st_ded_fp3),
    )
    assert st_ded_fp3.known_guest_users_for_room(room_seed_fp, scope_id=scope) == {mig_fp_guest}
    assert cid_seed_fp not in st_ded_fp3.channel_fingerprints(scope_id=scope)
    lk_seed_fp.rooms_[agent.livekit_room(room_seed_fp)] = [mig_fp_guest]
    assert handlers_ded_fp3.handle(agent.CHANNEL_KIND, ded_fp_mapped_payload).status == "succeeded"
    assert lk_seed_fp.rooms_[agent.livekit_room(room_seed_fp)] == []

    # 8b) Round-43/44 v2 -> v3 marker conversion: trims room_A's matching fingerprint, converts
    #     unmapped_channels, AND does NOT smear global known_guest_users onto guest-free room_B!
    cid_guestfree_b = str(uuid4())
    assert (
        handlers_seed_fp.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    3,
                    agent.channel(
                        channel_id=cid_seed_fp,
                        kind="audio",
                        matrix_room_id=room_seed_fp,
                        members=[agent.ALICE],
                    ),
                    agent.channel(channel_id=cid_guestfree_b, kind="audio", members=[agent.ALICE]),
                    all_members=[agent.ALICE],
                ),
                **base,
            },
        ).status
        == "succeeded"
    )
    room_guestfree_b = st_seed_fp.channel_rooms(scope_id=scope)[cid_guestfree_b]
    exact_b_fp = st_seed_fp.channel_fingerprints(scope_id=scope)[cid_guestfree_b]
    r43_conv_dir = tmp_path / "r43-marker-no-smear"
    (r43_conv_dir / "orgs" / scope).mkdir(parents=True)
    cid_r43_unmapped = str(uuid4())
    r43_pending_guest = "@r43-pend:partner.example.org"
    (r43_conv_dir / "orgs" / scope / "channel_rooms.json").write_text(
        json.dumps({cid_seed_fp: room_seed_fp, cid_guestfree_b: room_guestfree_b}),
        encoding="utf-8",
    )
    (r43_conv_dir / "orgs" / scope / "channel_fingerprints.json").write_text(
        json.dumps({cid_seed_fp: exact_ded_fp, cid_guestfree_b: exact_b_fp}),
        encoding="utf-8",
    )
    (r43_conv_dir / "orgs" / scope / "known_guest_users.json").write_text(
        json.dumps([mig_fp_guest]), encoding="utf-8"
    )
    (r43_conv_dir / "orgs" / scope / "known_room_guest_users.json").write_text(
        json.dumps({room_seed_fp: [mig_fp_guest]}), encoding="utf-8"
    )
    (r43_conv_dir / "orgs" / scope / "guest_history_v2.json").write_text(
        json.dumps(
            {
                "version": 2,
                "unmapped_channels": [cid_r43_unmapped],
                "guests": [r43_pending_guest],
            }
        ),
        encoding="utf-8",
    )
    (r43_conv_dir / "orgs" / scope / "channel_set.json").write_text(
        json.dumps(ded_fp_mapped_payload), encoding="utf-8"
    )
    st_r43_conv = disk.State(r43_conv_dir)
    handlers_r43_conv = agent.Handlers(
        None,
        None,
        agent.RosterGuard(lk_seed_fp, None, st_r43_conv, hs_seed_fp),
        st_r43_conv,
        hs_seed_fp,
        agent.Channels(hs_seed_fp, lk_seed_fp, st_r43_conv),
    )
    assert cid_seed_fp not in st_r43_conv.channel_fingerprints(scope_id=scope)
    assert cid_guestfree_b in st_r43_conv.channel_fingerprints(scope_id=scope)
    assert st_r43_conv.known_guest_users_for_room(room_guestfree_b, scope_id=scope) == set()
    lk_seed_fp.rooms_[agent.livekit_room(room_seed_fp)] = [mig_fp_guest]
    assert handlers_r43_conv.handle(agent.CHANNEL_KIND, ded_fp_mapped_payload).status == "succeeded"
    assert lk_seed_fp.rooms_[agent.livekit_room(room_seed_fp)] == []
    r43_apply_payload = {
        **agent.channel_set(
            4,
            agent.channel(
                channel_id=cid_seed_fp,
                kind="audio",
                matrix_room_id=room_seed_fp,
                members=[agent.ALICE],
            ),
            agent.channel(channel_id=cid_r43_unmapped, kind="audio", members=[agent.ALICE]),
            all_members=[agent.ALICE],
        ),
        **base,
    }
    assert handlers_r43_conv.handle(agent.CHANNEL_KIND, r43_apply_payload).status == "succeeded"
    room_r43_unmapped = st_r43_conv.channel_rooms(scope_id=scope)[cid_r43_unmapped]
    assert st_r43_conv.known_guest_users_for_room(room_r43_unmapped, scope_id=scope) == {
        r43_pending_guest
    }

    # 8c) Interrupted upgrade restart with guest_history_v2.json ABSENT (known_room_guest_users.json
    #     already written, channel_fingerprints.json still holding matching fingerprint) -> trims
    #     fingerprint and evicts G on reapply.
    crash_nov2_dir = tmp_path / "interrupted-no-v2-marker"
    (crash_nov2_dir / "orgs" / scope).mkdir(parents=True)
    (crash_nov2_dir / "orgs" / scope / "channel_rooms.json").write_text(
        json.dumps({cid_seed_fp: room_seed_fp}), encoding="utf-8"
    )
    (crash_nov2_dir / "orgs" / scope / "channel_fingerprints.json").write_text(
        json.dumps({cid_seed_fp: exact_ded_fp}), encoding="utf-8"
    )
    (crash_nov2_dir / "orgs" / scope / "known_room_guest_users.json").write_text(
        json.dumps({room_seed_fp: [mig_fp_guest]}), encoding="utf-8"
    )
    (crash_nov2_dir / "orgs" / scope / "channel_set.json").write_text(
        json.dumps(ded_fp_mapped_payload), encoding="utf-8"
    )
    st_crash_nov2 = disk.State(crash_nov2_dir)
    handlers_crash_nov2 = agent.Handlers(
        None,
        None,
        agent.RosterGuard(lk_seed_fp, None, st_crash_nov2, hs_seed_fp),
        st_crash_nov2,
        hs_seed_fp,
        agent.Channels(hs_seed_fp, lk_seed_fp, st_crash_nov2),
    )
    assert cid_seed_fp not in st_crash_nov2.channel_fingerprints(scope_id=scope)
    lk_seed_fp.rooms_[agent.livekit_room(room_seed_fp)] = [mig_fp_guest]
    assert (
        handlers_crash_nov2.handle(agent.CHANNEL_KIND, ded_fp_mapped_payload).status == "succeeded"
    )
    assert lk_seed_fp.rooms_[agent.livekit_room(room_seed_fp)] == []

    # 8d) (1) First incremental apply when v4 pending_channel_guests binds during _wanted() sees
    #         the invalidated fingerprint on THAT SAME pass (prints read after _wanted());
    #     (2) Persisted Round-45 v3 scope with matching fingerprint repairs via v3 -> v4 bump;
    #     (3) Dedicated migration persists merged room history BEFORE trimming fingerprints when
    #         a destination fingerprint is the sole cid -> room mapping.
    first_pass_dir = tmp_path / "first-pass-pending-bind"
    (first_pass_dir / "orgs" / scope).mkdir(parents=True)
    (first_pass_dir / "orgs" / scope / "channel_rooms.json").write_text(
        json.dumps({cid_seed_fp: room_seed_fp}), encoding="utf-8"
    )
    (first_pass_dir / "orgs" / scope / "channel_fingerprints.json").write_text(
        json.dumps({cid_seed_fp: exact_ded_fp}), encoding="utf-8"
    )
    (first_pass_dir / "orgs" / scope / "guest_history_v2.json").write_text(
        json.dumps({"version": 4, "pending_channel_guests": {cid_seed_fp: [mig_fp_guest]}}),
        encoding="utf-8",
    )
    (first_pass_dir / "orgs" / scope / "channel_set.json").write_text(
        json.dumps(ded_fp_mapped_payload), encoding="utf-8"
    )
    st_first_pass = disk.State(first_pass_dir)
    handlers_first_pass = agent.Handlers(
        None,
        None,
        agent.RosterGuard(lk_seed_fp, None, st_first_pass, hs_seed_fp),
        st_first_pass,
        hs_seed_fp,
        agent.Channels(hs_seed_fp, lk_seed_fp, st_first_pass),
    )
    lk_seed_fp.rooms_[agent.livekit_room(room_seed_fp)] = [mig_fp_guest]
    assert (
        handlers_first_pass.handle(agent.CHANNEL_KIND, ded_fp_mapped_payload).status == "succeeded"
    )
    assert lk_seed_fp.rooms_[agent.livekit_room(room_seed_fp)] == []

    r45_repair_dir = tmp_path / "r45-v3-scope-repair"
    (r45_repair_dir / "orgs" / scope).mkdir(parents=True)
    (r45_repair_dir / "orgs" / scope / "channel_rooms.json").write_text(
        json.dumps({cid_seed_fp: room_seed_fp}), encoding="utf-8"
    )
    (r45_repair_dir / "orgs" / scope / "channel_fingerprints.json").write_text(
        json.dumps({cid_seed_fp: exact_ded_fp}), encoding="utf-8"
    )
    (r45_repair_dir / "orgs" / scope / "known_room_guest_users.json").write_text(
        json.dumps({room_seed_fp: [mig_fp_guest]}), encoding="utf-8"
    )
    (r45_repair_dir / "orgs" / scope / "guest_history_v2.json").write_text(
        json.dumps({"version": 3, "pending_channel_guests": {}}), encoding="utf-8"
    )
    (r45_repair_dir / "orgs" / scope / "channel_set.json").write_text(
        json.dumps(ded_fp_mapped_payload), encoding="utf-8"
    )
    st_r45_repair = disk.State(r45_repair_dir)
    handlers_r45_repair = agent.Handlers(
        None,
        None,
        agent.RosterGuard(lk_seed_fp, None, st_r45_repair, hs_seed_fp),
        st_r45_repair,
        hs_seed_fp,
        agent.Channels(hs_seed_fp, lk_seed_fp, st_r45_repair),
    )
    assert cid_seed_fp not in st_r45_repair.channel_fingerprints(scope_id=scope)
    lk_seed_fp.rooms_[agent.livekit_room(room_seed_fp)] = [mig_fp_guest]
    assert (
        handlers_r45_repair.handle(agent.CHANNEL_KIND, ded_fp_mapped_payload).status == "succeeded"
    )
    assert lk_seed_fp.rooms_[agent.livekit_room(room_seed_fp)] == []

    fp_only_mig_dir = tmp_path / "ded-fp-only-mapping-order"
    (fp_only_mig_dir / "orgs" / scope).mkdir(parents=True)
    (fp_only_mig_dir / "guest_history_v2.json").write_text(
        json.dumps({"version": 4, "pending_channel_guests": {cid_seed_fp: [mig_fp_guest]}}),
        encoding="utf-8",
    )
    (fp_only_mig_dir / "channel_set.json").write_text(
        json.dumps(
            {
                "revision": 1,
                "all_members": [agent.ALICE],
                "channels": [
                    agent.channel(channel_id=cid_seed_fp, kind="audio", members=[agent.ALICE])
                ],
            }
        ),
        encoding="utf-8",
    )
    (fp_only_mig_dir / "orgs" / scope / "channel_fingerprints.json").write_text(
        json.dumps({cid_seed_fp: exact_ded_fp}), encoding="utf-8"
    )
    (fp_only_mig_dir / "orgs" / scope / "channel_set.json").write_text(
        json.dumps(ded_fp_payload), encoding="utf-8"
    )
    st_fp_only_mig = disk.State(fp_only_mig_dir)
    orig_keep_fp = st_fp_only_mig.keep_channel_fingerprints
    room_persisted_before_fp_trim = {"calls": 0}

    def interrupt_right_after_fp_trim(prints_arg, *, scope_id=None):
        res = orig_keep_fp(prints_arg, scope_id=scope_id)
        if scope_id == scope:
            assert st_fp_only_mig.known_room_guest_users(scope_id=scope).get(room_seed_fp) == {
                mig_fp_guest
            }
            room_persisted_before_fp_trim["calls"] += 1
            if room_persisted_before_fp_trim["calls"] == 1:
                raise RuntimeError(
                    "simulated interruption immediately after keep_channel_fingerprints"
                )
        return res

    with monkeypatch.context() as patch_mig_order:
        patch_mig_order.setattr(
            st_fp_only_mig, "keep_channel_fingerprints", interrupt_right_after_fp_trim
        )
        with pytest.raises(RuntimeError, match="simulated interruption"):
            st_fp_only_mig.migrate_dedicated_channel_scope(scope)
        # Retry after interruption: resolved_channel_rooms preserved cid -> room_seed_fp, so retry
        # finishes with {room_seed_fp: {mig_fp_guest}} AND cid_seed_fp absent from pending map!
        st_fp_only_mig.migrate_dedicated_channel_scope(scope)
    assert room_persisted_before_fp_trim["calls"] == 2
    assert cid_seed_fp not in st_fp_only_mig.channel_fingerprints(scope_id=scope)
    assert st_fp_only_mig.known_room_guest_users(scope_id=scope).get(room_seed_fp) == {mig_fp_guest}
    assert st_fp_only_mig._guest_history_v2(scope_id=scope)["pending_channel_guests"] == {}

    # 8d-(4) Destination v3 upgrade trims sole fingerprint C -> A because A already has {A: [H]},
    #        while root holds pending {C: [G]} and current channel for A is D (H admitted, G in
    #        LiveKit) -> resolved_channel_rooms preserves C -> A across the v3 upgrade, migration
    #        records {A: [G, H]} with pending_channel_guests == {}, and applying D evicts G!
    v3_dest_trim_dir = tmp_path / "ded-v3-dest-fp-trim-preserves-mapping"
    (v3_dest_trim_dir / "orgs" / scope).mkdir(parents=True)
    cid_hist_c = str(uuid4())
    admitted_h = agent.mx(agent.BOB)
    hs_seed_fp.rooms[room_seed_fp]["members"][admitted_h] = "join"
    (v3_dest_trim_dir / "guest_history_v2.json").write_text(
        json.dumps({"version": 3, "pending_channel_guests": {cid_hist_c: [mig_fp_guest]}}),
        encoding="utf-8",
    )
    (v3_dest_trim_dir / "channel_set.json").write_text(
        json.dumps(
            {
                "revision": 1,
                "all_members": [agent.ALICE, agent.BOB],
                "channels": [
                    agent.channel(channel_id=cid_hist_c, kind="audio", members=[agent.ALICE])
                ],
            }
        ),
        encoding="utf-8",
    )
    (v3_dest_trim_dir / "orgs" / scope / "guest_history_v2.json").write_text(
        json.dumps({"version": 3, "pending_channel_guests": {}}),
        encoding="utf-8",
    )
    (v3_dest_trim_dir / "orgs" / scope / "known_room_guest_users.json").write_text(
        json.dumps({room_seed_fp: [admitted_h]}),
        encoding="utf-8",
    )
    (v3_dest_trim_dir / "orgs" / scope / "channel_fingerprints.json").write_text(
        json.dumps({cid_hist_c: exact_ded_fp}),
        encoding="utf-8",
    )
    current_d_payload = {
        **agent.channel_set(
            2,
            agent.channel(
                channel_id=cid_seed_fp,
                kind="audio",
                matrix_room_id=room_seed_fp,
                members=[agent.ALICE, agent.BOB],
            ),
            all_members=[agent.ALICE, agent.BOB],
        ),
        **base,
    }
    (v3_dest_trim_dir / "orgs" / scope / "channel_set.json").write_text(
        json.dumps(current_d_payload),
        encoding="utf-8",
    )
    st_v3_dest = disk.State(v3_dest_trim_dir)
    handlers_v3_dest = agent.Handlers(
        None,
        None,
        agent.RosterGuard(lk_seed_fp, None, st_v3_dest, hs_seed_fp),
        st_v3_dest,
        hs_seed_fp,
        agent.Channels(hs_seed_fp, lk_seed_fp, st_v3_dest),
    )
    assert st_v3_dest.known_room_guest_users(scope_id=scope).get(room_seed_fp) == {
        mig_fp_guest,
        admitted_h,
    }
    assert st_v3_dest._guest_history_v2(scope_id=scope)["pending_channel_guests"] == {}
    lk_seed_fp.rooms_[agent.livekit_room(room_seed_fp)] = [mig_fp_guest, admitted_h]
    assert handlers_v3_dest.handle(agent.CHANNEL_KIND, current_d_payload).status == "succeeded"
    assert lk_seed_fp.rooms_[agent.livekit_room(room_seed_fp)] == [admitted_h]

    # 8d-(5) Root revision-2 promotion (D -> A, pending {C: [G]} in v4 marker) over dedicated
    #        destination revision-1 channel_set.json (sole evidence for C -> A, with NO guest-history
    #        files, cached bindings, or fingerprints in destination), including interruption right
    #        after _keep_channel_set_locked overwrites destination channel_set.json -> C -> A is
    #        preserved in resolved_channel_rooms before overwriting channel_set.json, migration
    #        resolves {A: [G]} with pending_channel_guests == {}, and applying D evicts G!
    promo_sole_dir = tmp_path / "ded-promo-sole-channel-set-mapping"
    (promo_sole_dir / "orgs" / scope).mkdir(parents=True)
    cid_promo_c = str(uuid4())
    (promo_sole_dir / "guest_history_v2.json").write_text(
        json.dumps({"version": 4, "pending_channel_guests": {cid_promo_c: [mig_fp_guest]}}),
        encoding="utf-8",
    )
    (promo_sole_dir / "channel_set.json").write_text(
        json.dumps(
            {
                "revision": 2,
                "all_members": [agent.ALICE, agent.BOB],
                "channels": [
                    agent.channel(
                        channel_id=cid_seed_fp,
                        kind="audio",
                        matrix_room_id=room_seed_fp,
                        members=[agent.ALICE, agent.BOB],
                    )
                ],
            }
        ),
        encoding="utf-8",
    )
    (promo_sole_dir / "orgs" / scope / "channel_set.json").write_text(
        json.dumps(
            {
                **agent.channel_set(
                    1,
                    agent.channel(
                        channel_id=cid_promo_c,
                        kind="audio",
                        matrix_room_id=room_seed_fp,
                        members=[agent.ALICE],
                    ),
                    all_members=[agent.ALICE],
                ),
                **base,
            }
        ),
        encoding="utf-8",
    )
    st_promo_sole = disk.State(promo_sole_dir)
    orig_keep_cs_locked = st_promo_sole._keep_channel_set_locked
    promo_interrupted = {"calls": 0}

    def interrupt_after_promo_overwrite(*args, **kwargs):
        res = orig_keep_cs_locked(*args, **kwargs)
        promo_interrupted["calls"] += 1
        if promo_interrupted["calls"] == 1:
            assert [
                ch["channel_id"] for ch in st_promo_sole.channel_set(scope_id=scope)["channels"]
            ] == [cid_seed_fp]
            raise RuntimeError("simulated interruption right after _keep_channel_set_locked")
        return res

    with monkeypatch.context() as patch_promo_interrupt:
        patch_promo_interrupt.setattr(
            st_promo_sole, "_keep_channel_set_locked", interrupt_after_promo_overwrite
        )
        with pytest.raises(RuntimeError, match="simulated interruption"):
            st_promo_sole.migrate_dedicated_channel_scope(scope)
        st_promo_sole.migrate_dedicated_channel_scope(scope)
    assert promo_interrupted["calls"] == 2
    assert cid_promo_c not in st_promo_sole.channel_rooms(scope_id=scope)
    assert st_promo_sole.known_room_guest_users(scope_id=scope).get(room_seed_fp) == {mig_fp_guest}
    assert st_promo_sole._guest_history_v2(scope_id=scope)["pending_channel_guests"] == {}
    handlers_promo_sole = agent.Handlers(
        None,
        None,
        agent.RosterGuard(lk_seed_fp, None, st_promo_sole, hs_seed_fp),
        st_promo_sole,
        hs_seed_fp,
        agent.Channels(hs_seed_fp, lk_seed_fp, st_promo_sole),
    )
    lk_seed_fp.rooms_[agent.livekit_room(room_seed_fp)] = [mig_fp_guest, admitted_h]
    assert handlers_promo_sole.handle(agent.CHANNEL_KIND, current_d_payload).status == "succeeded"
    assert lk_seed_fp.rooms_[agent.livekit_room(room_seed_fp)] == [admitted_h]

    # 8d-(6) Internal fingerprint trim when resolving pending D -> A preserves and resolves a
    #        sibling C -> A mapping whose sole evidence was channel_fingerprints.json, across
    #        both single-scope (v5 & v6) and dedicated-scope migration!
    mig_fp_guest_2 = "@r50fp2:partner.example.org"
    for marker_ver in (5, 6):
        trim_sole_dir = tmp_path / f"r50-trim-sole-fp-v{marker_ver}"
        (trim_sole_dir / "orgs" / scope).mkdir(parents=True)
        cid_trim_c = str(uuid4())
        (trim_sole_dir / "orgs" / scope / "guest_history_v2.json").write_text(
            json.dumps(
                {
                    "version": marker_ver,
                    "pending_channel_guests": {
                        cid_trim_c: [mig_fp_guest],
                        cid_seed_fp: [mig_fp_guest_2],
                    },
                    "resolved_channel_rooms": {},
                }
            ),
            encoding="utf-8",
        )
        (trim_sole_dir / "orgs" / scope / "channel_fingerprints.json").write_text(
            json.dumps({cid_trim_c: exact_ded_fp}),
            encoding="utf-8",
        )
        st_trim_sole = disk.State(trim_sole_dir)
        st_trim_sole.keep_channel_rooms({cid_seed_fp: room_seed_fp}, scope_id=scope)
        assert st_trim_sole.channel_fingerprints(scope_id=scope) == {}
        assert st_trim_sole.known_room_guest_users(scope_id=scope).get(room_seed_fp) == {
            mig_fp_guest,
            mig_fp_guest_2,
        }
        v2_trim_sole = st_trim_sole._guest_history_v2(scope_id=scope)
        assert v2_trim_sole["pending_channel_guests"] == {}
        assert v2_trim_sole["resolved_channel_rooms"] == {
            cid_in_order: [room_seed_fp] for cid_in_order in sorted((cid_trim_c, cid_seed_fp))
        }

    mig_v5_trim_dir = tmp_path / "r50-mig-v5-dest-trim-preserves-y"
    (mig_v5_trim_dir / "orgs" / scope).mkdir(parents=True)
    cid_mig_x = str(uuid4())
    cid_mig_y = str(uuid4())
    (mig_v5_trim_dir / "guest_history_v2.json").write_text(
        json.dumps(
            {
                "version": 5,
                "pending_channel_guests": {cid_mig_y: [mig_fp_guest_2]},
                "resolved_channel_rooms": {},
            }
        ),
        encoding="utf-8",
    )
    (mig_v5_trim_dir / "channel_set.json").write_text(
        json.dumps(
            {
                "revision": 2,
                "all_members": [agent.ALICE, agent.BOB],
                "channels": [
                    agent.channel(
                        channel_id=cid_mig_x,
                        kind="audio",
                        matrix_room_id=room_seed_fp,
                        members=[agent.ALICE, agent.BOB],
                    )
                ],
            }
        ),
        encoding="utf-8",
    )
    (mig_v5_trim_dir / "orgs" / scope / "guest_history_v2.json").write_text(
        json.dumps(
            {
                "version": 5,
                "pending_channel_guests": {cid_mig_x: [mig_fp_guest]},
                "resolved_channel_rooms": {},
            }
        ),
        encoding="utf-8",
    )
    (mig_v5_trim_dir / "orgs" / scope / "channel_fingerprints.json").write_text(
        json.dumps({cid_mig_y: exact_ded_fp}),
        encoding="utf-8",
    )
    st_mig_v5_trim = disk.State(mig_v5_trim_dir)
    st_mig_v5_trim.migrate_dedicated_channel_scope(scope)
    assert st_mig_v5_trim.channel_fingerprints(scope_id=scope) == {}
    assert st_mig_v5_trim.known_room_guest_users(scope_id=scope).get(room_seed_fp) == {
        mig_fp_guest,
        mig_fp_guest_2,
    }
    assert st_mig_v5_trim._guest_history_v2(scope_id=scope)["pending_channel_guests"] == {}

    # 8d-(7) One-channel, two-room pending resolution across pre-R40, v5, and v6: pending {C: [G]}
    #        with sole fingerprint evidence C -> A, followed by keep_channel_rooms({C: B}), direct
    #        known_guest_users_for_room(B, channel_id=C), keep_channel_fingerprints({C: B}) (with
    #        v0 crash-fence verification), AND exhaustive per-_write interruption + retry across
    #        dedicated migration -> G is recorded on BOTH A and B!
    room_two_b = "!r51roomB:tenant.example.org"
    exact_two_b_fp = {"room": room_two_b, "state": "digest-b"}
    for marker_ver in (None, 5, 6):
        for mode in ("keep_rooms", "direct_lookup", "keep_fingerprints"):
            two_room_dir = tmp_path / f"r52-one-cid-two-rooms-v{marker_ver}-{mode}"
            (two_room_dir / "orgs" / scope).mkdir(parents=True)
            cid_two = str(uuid4())
            if marker_ver is None:
                (two_room_dir / "orgs" / scope / "known_guest_users.json").write_text(
                    json.dumps([mig_fp_guest]), encoding="utf-8"
                )
                (two_room_dir / "orgs" / scope / "channel_set.json").write_text(
                    json.dumps(
                        {
                            **agent.channel_set(
                                1,
                                agent.channel(
                                    channel_id=cid_two, kind="audio", members=[agent.ALICE]
                                ),
                                all_members=[agent.ALICE],
                            ),
                            **base,
                        }
                    ),
                    encoding="utf-8",
                )
            else:
                (two_room_dir / "orgs" / scope / "guest_history_v2.json").write_text(
                    json.dumps(
                        {
                            "version": marker_ver,
                            "pending_channel_guests": {cid_two: [mig_fp_guest]},
                            "resolved_channel_rooms": {},
                        }
                    ),
                    encoding="utf-8",
                )
            (two_room_dir / "orgs" / scope / "channel_fingerprints.json").write_text(
                json.dumps({cid_two: exact_ded_fp, "other": exact_two_b_fp}),
                encoding="utf-8",
            )
            st_two = disk.State(two_room_dir)
            if mode == "keep_rooms":
                st_two.keep_channel_rooms({cid_two: room_two_b}, scope_id=scope)
            elif mode == "direct_lookup":
                assert st_two.known_guest_users_for_room(
                    room_two_b, channel_id=cid_two, scope_id=scope
                ) == {mig_fp_guest}
            else:
                orig_disk_write = disk._write
                observed_v0_during_fp_write = {"seen": False}

                def spy_fp_write(
                    path,
                    value,
                    *,
                    _dir=two_room_dir,
                    _obs=observed_v0_during_fp_write,
                    _orig=orig_disk_write,
                ):
                    if path.name == "channel_fingerprints.json":
                        v2_on_disk = json.loads(
                            (_dir / "orgs" / scope / "guest_history_v2.json").read_text(
                                encoding="utf-8"
                            )
                        )
                        assert v2_on_disk["version"] == 0
                        _obs["seen"] = True
                    return _orig(path, value)

                with monkeypatch.context() as patch_fp_spy:
                    patch_fp_spy.setattr(disk, "_write", spy_fp_write)
                    st_two.keep_channel_fingerprints({cid_two: exact_two_b_fp}, scope_id=scope)
                assert observed_v0_during_fp_write["seen"] is True
            assert st_two.known_room_guest_users(scope_id=scope).get(room_seed_fp) == {mig_fp_guest}
            assert st_two.known_room_guest_users(scope_id=scope).get(room_two_b) == {mig_fp_guest}
            assert st_two.channel_fingerprints(scope_id=scope) == {}
            assert st_two._guest_history_v2(scope_id=scope)["version"] == 6
            assert st_two._guest_history_v2(scope_id=scope)["pending_channel_guests"] == {}
            assert st_two._guest_history_v2(scope_id=scope)["resolved_channel_rooms"][
                cid_two
            ] == sorted((room_seed_fp, room_two_b))

    def seed_mig_two_room_dir(target_dir, variant):
        (target_dir / "orgs" / scope).mkdir(parents=True)
        cid_mig_two = "11111111-2222-3333-4444-555555555555"
        if variant == "root_v5":
            (target_dir / "guest_history_v2.json").write_text(
                json.dumps(
                    {
                        "version": 5,
                        "pending_channel_guests": {cid_mig_two: [mig_fp_guest]},
                        "resolved_channel_rooms": {},
                    }
                ),
                encoding="utf-8",
            )
        else:
            dest_ver = 5 if variant == "dest_v5" else 6
            (target_dir / "orgs" / scope / "guest_history_v2.json").write_text(
                json.dumps(
                    {
                        "version": dest_ver,
                        "pending_channel_guests": {cid_mig_two: [mig_fp_guest]},
                        "resolved_channel_rooms": {},
                    }
                ),
                encoding="utf-8",
            )
        (target_dir / "channel_fingerprints.json").write_text(
            json.dumps({cid_mig_two: exact_ded_fp}),
            encoding="utf-8",
        )
        (target_dir / "channel_set.json").write_text(
            json.dumps(
                {
                    "revision": 2,
                    "all_members": [agent.ALICE, agent.BOB],
                    "channels": [
                        agent.channel(
                            channel_id=cid_seed_fp,
                            kind="audio",
                            matrix_room_id=room_seed_fp,
                            members=[agent.ALICE, agent.BOB],
                        )
                    ],
                }
            ),
            encoding="utf-8",
        )
        (target_dir / "orgs" / scope / "channel_fingerprints.json").write_text(
            json.dumps({cid_mig_two: exact_two_b_fp}),
            encoding="utf-8",
        )
        return cid_mig_two

    orig_write_for_mig = disk._write
    for mig_variant in ("root_v5", "dest_v5", "dest_v6"):
        baseline_mig_dir = tmp_path / f"r53-mig-two-room-baseline-{mig_variant}"
        cid_mig_two = seed_mig_two_room_dir(baseline_mig_dir, mig_variant)
        write_counter = {"count": 0}

        def count_mig_writes(path, value, *, _ctr=write_counter):
            _ctr["count"] += 1
            return orig_write_for_mig(path, value)

        with monkeypatch.context() as patch_count_writes:
            patch_count_writes.setattr(disk, "_write", count_mig_writes)
            disk.State(baseline_mig_dir).migrate_dedicated_channel_scope(scope)
        total_mig_writes = write_counter["count"]
        assert total_mig_writes >= 4
        st_baseline_mig = disk.State(baseline_mig_dir)
        assert st_baseline_mig.known_room_guest_users(scope_id=scope).get(room_seed_fp) == {
            mig_fp_guest
        }
        assert st_baseline_mig.known_room_guest_users(scope_id=scope).get(room_two_b) == {
            mig_fp_guest
        }

        for stop_at in range(1, total_mig_writes + 1):
            step_dir = tmp_path / f"r53-mig-two-room-{mig_variant}-stop-{stop_at}"
            seed_mig_two_room_dir(step_dir, mig_variant)
            seen_writes = {"n": 0}

            def fail_after_nth_write(path, value, *, limit=stop_at, _seen=seen_writes):
                res = orig_write_for_mig(path, value)
                _seen["n"] += 1
                if _seen["n"] == limit:
                    raise RuntimeError(f"simulated crash right after write #{limit}")
                return res

            with monkeypatch.context() as patch_nth_write:
                patch_nth_write.setattr(disk, "_write", fail_after_nth_write)
                with pytest.raises(RuntimeError, match="simulated crash right after write"):
                    disk.State(step_dir).migrate_dedicated_channel_scope(scope)
            st_retry = disk.State(step_dir)
            st_retry.migrate_dedicated_channel_scope(scope)
            assert st_retry.known_room_guest_users(scope_id=scope).get(room_seed_fp) == {
                mig_fp_guest
            }
            assert st_retry.known_room_guest_users(scope_id=scope).get(room_two_b) == {mig_fp_guest}
            assert st_retry.channel_fingerprints(scope_id=scope) == {}
            assert st_retry._guest_history_v2(scope_id=scope)["pending_channel_guests"] == {}
            assert st_retry._guest_history_v2(scope_id=scope)["resolved_channel_rooms"][
                cid_mig_two
            ] == sorted((room_seed_fp, room_two_b))


MIGRATION_GUARDS = [
    ("0038_workspace_lifecycle_and_finops_guard", "FORWARD", 0),
    ("0038_workspace_lifecycle_and_finops_guard", "FORWARD", 1),
    ("0038_workspace_lifecycle_and_finops_guard", "REVERSE", 0),
    ("0040_workspace_replay_purge_scope", "FORWARD", 0),
    ("0040_workspace_replay_purge_scope", "FORWARD", 1),
    ("0040_workspace_replay_purge_scope", "REVERSE", 0),
    ("0040_workspace_replay_purge_scope", "REVERSE", 1),
    ("0041_object_progress_and_destination_cooldown", "FORWARD", 0),
    ("0041_object_progress_and_destination_cooldown", "REVERSE", 0),
    ("0043_matrix_erasure_v1_completion_guard", "FORWARD", 0),
    ("0043_matrix_erasure_v1_completion_guard", "REVERSE", 0),
]


@pytest.mark.parametrize(("migration", "direction", "index"), MIGRATION_GUARDS)
def test_static_sql_refuses_extra_predecessor_statement(migration, direction, index):
    module = importlib.import_module("apps.orgs.migrations." + migration)
    if hasattr(module, direction):
        sql = getattr(module, direction)
    else:
        operation = next(
            op for op in module.Migration.operations if "$expected$" in str(getattr(op, "sql", ""))
        )
        sql = operation.sql if direction == "FORWARD" else operation.reverse_sql
    guard = re.search(r"DO (\$\w+\$).*?END \1;", sql, re.S)[0]
    bindings = re.findall(
        r"p.oid='([^']+)'::regprocedure.*?btrim\(\$expected\$(.*?)\$expected\$", guard, re.S
    )
    assert bindings
    # Transaction rollback restores all installed definitions, even on assertion failure.
    with transaction.atomic():
        with connection.cursor() as cursor:
            definitions = []
            for signature, expected in bindings:
                cursor.execute(
                    "SELECT pg_get_functiondef(%s::regprocedure), prosrc FROM pg_proc WHERE oid=%s::regprocedure",
                    [signature, signature],
                )
                definition, installed = cursor.fetchone()
                definition = definition.replace(installed, expected)
                cursor.execute(definition)
                definitions.append((definition, expected))
            cursor.execute(guard)  # Exact historical predecessor is accepted.
            definition, expected = definitions[index]
            mutated = expected.replace("\nBEGIN", "\nBEGIN\n PERFORM 1;", 1)
            assert mutated != expected
            cursor.execute(definition.replace(expected, mutated))
            with pytest.raises(DatabaseError, match="unexpected"):
                with transaction.atomic():
                    cursor.execute(guard)
        transaction.set_rollback(True)
