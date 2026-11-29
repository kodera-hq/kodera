"""Guest bindings, publication fences, startup ordering and fair legacy recovery."""

from copy import deepcopy
from datetime import timedelta
from unittest.mock import Mock
from uuid import uuid4

import pytest
import test_tenant_agent_channels as agent
from django.db import transaction
from django.utils import timezone
from test_h2_3_governance import governed as governed, world as world
from test_intake_writer_role import acting_as
from test_tenant_agent import command, member_set
from test_workspace_lifecycle_and_finops_guard import matrix_scope
from test_workspace_lifecycle_round4 import workspace
from test_workspace_lifecycle_round5 import serialized_own_channel_command
from test_workspace_lifecycle_round8 import deliver, report_http
from test_workspace_lifecycle_round10 import api_writer as api_writer
from test_workspace_lifecycle_round11 import V12_ROOM

from apps.engine_intents.channel_sets import emit_channel_set
from apps.identity.models import Identity, User
from apps.orgs import matrix_erasure
from apps.orgs.lifecycle_models import MatrixErasureRoom
from apps.workspaces import bridges
from apps.workspaces.channel_sets import legacy_deleted_channel_ids
from apps.workspaces.models import Channel, PartnerChannelAgreement, SingleChannelGuestGrant
from tenant_agent import __main__ as daemon, state as disk
from tenant_agent.config import Config

pytestmark = pytest.mark.django_db(transaction=True)


def guest_body(governed, room):
    org = governed[0][0]
    user = User.objects.create(email="binding-guest@example.test")
    identity = Identity.objects.create(
        user=user,
        organisation=org,
        issuer=org.issuer,
        realm=org.realm,
        subject="guest",
        email=user.email,
    )
    return {
        "guestIdentityId": str(identity.id),
        "channelId": str(governed[2][0].id),
        "matrixUserId": "@guest:local.example.org",
        "matrixRoomId": room,
        "expiresAt": (timezone.now() + timedelta(hours=1)).isoformat(),
    }


@pytest.mark.parametrize("bound", ["", V12_ROOM, "!bound:local.example.org"])
@pytest.mark.parametrize("room", ["!unrelated", "!unrelated:local.example.org"])
def test_guest_grant_cannot_rename_bound_channel_or_invent_v12_room(governed, bound, room):
    Channel.objects.filter(pk=governed[2][0].id).update(matrix_room_id=bound)
    body = guest_body(governed, room)
    kwargs = dict(
        verified=governed[0][3][0],
        organisation_id=governed[0][0].id,
        body=body,
        request_id=str(uuid4()),
    )
    if not bound and ":" in room:
        assert bridges.grant_guest(**kwargs)["matrixRoomId"] == room
    else:
        with pytest.raises(bridges.RefusalError):
            bridges.grant_guest(**kwargs)
        assert not SingleChannelGuestGrant.objects.exists()


@pytest.mark.parametrize("action", ["join", "event", "call", "session"])
def test_live_authority_rejects_preexisting_guest_binding_mismatch(governed, action):
    channel = Channel.objects.create(
        workspace=governed[0][1],
        name="Guest audio",
        kind="audio",
        position=11,
        matrix_room_id=V12_ROOM,
    )
    governed[2][0] = channel
    body = guest_body(governed, "!unrelated")
    SingleChannelGuestGrant.objects.create(
        organisation_id=governed[0][0].id,
        single_channel=channel,
        guest_identity_id=body["guestIdentityId"],
        matrix_user_id=body["matrixUserId"],
        matrix_room_id=body["matrixRoomId"],
        expires_at=timezone.now() + timedelta(hours=1),
        allow_calls=True,
    )
    assert not bridges.matrix_authority(
        organisation_id=governed[0][0].id,
        room_id="" if action == "session" else "!unrelated",
        user_id=body["matrixUserId"],
        action=action,
    )["allowed"]


def test_active_partner_agreement_qualifies_unbound_v12_guest_room(governed):
    world, peer, channels = governed
    agreement = PartnerChannelAgreement.objects.create(
        organisation_id=world[0].id,
        partner_organisation=peer,
        channel=channels[0],
        partner_channel=channels[1],
        matrix_room_id=V12_ROOM,
        local_homeserver="local.example.org",
        partner_homeserver="peer.example.org",
    )
    PartnerChannelAgreement.objects.filter(pk=agreement.id).update(state="active", revision=2)
    body = guest_body(governed, V12_ROOM)
    assert (
        bridges.grant_guest(
            verified=governed[0][3][0],
            organisation_id=governed[0][0].id,
            body=body,
            request_id=str(uuid4()),
        )["matrixRoomId"]
        == V12_ROOM
    )
    assert bridges.matrix_authority(
        organisation_id=governed[0][0].id,
        room_id=V12_ROOM,
        user_id=body["matrixUserId"],
        action="join",
    )["allowed"]


def test_dispute_is_durable_at_snapshot_publication_before_channels_apply(tmp_path, monkeypatch):
    handlers, homeserver, livekit, state = agent.build(tmp_path)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND, agent.channel_set(1, agent.channel(kind="audio"))
        ).status
        == "succeeded"
    )
    room = state.channel_rooms()[agent.TEXT]
    livekit.rooms_[agent.livekit_room(room)] = [agent.mx("legitimate")]
    livekit.rooms_[agent.livekit_room("!unrelated")] = [agent.mx("legitimate")]
    original = disk._write
    publications = []

    def write(path, value):
        original(path, value)
        if path.name == "channel_set.json":
            # This is the webhook/restart window before Channels.apply is entered.
            restarted = agent.State(tmp_path)
            assert restarted.disputed_rooms() == {room, "!unrelated"}
            guard = agent.RosterGuard(livekit, None, restarted, homeserver)
            assert not guard.enforce().removed
            assert not guard.enforce(agent.livekit_room(room)).removed
            publications.append(value)

    monkeypatch.setattr(disk, "_write", write)
    state.keep_channel_set(
        2, [agent.channel(kind="audio", members=[], matrix_room_id="!unrelated")], []
    )
    assert publications and not livekit.removed


def test_omitting_disputed_channel_keeps_guard_fenced_when_close_is_refused(tmp_path):
    handlers, homeserver, livekit, state = agent.build(tmp_path)
    scope = str(uuid4())
    base = dict(organisation_id=scope, shared_realm=True)
    payload = {**agent.channel_set(1, agent.channel(kind="audio")), **base}
    assert handlers.handle(agent.CHANNEL_KIND, payload).status == "succeeded"
    room = state.channel_rooms(scope_id=scope)[agent.TEXT]
    policy = homeserver.rooms[room]["state"][(agent.POLICY, "")]
    policy["organisation_id"] = str(uuid4())
    livekit.rooms_[agent.livekit_room(room)] = [agent.mx("legitimate")]
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            {
                **agent.channel_set(
                    2, agent.channel(kind="audio", members=[], matrix_room_id="!unrelated")
                ),
                **base,
            },
        ).status
        == "failed"
    )
    assert handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(3), **base}).status == "failed"
    assert room in agent.State(tmp_path).disputed_rooms(scope_id=scope)
    guard = agent.RosterGuard(livekit, None, state, homeserver)
    assert not guard.enforce().removed
    assert not guard.enforce(agent.livekit_room(room)).removed
    # Only a positively owned, successful close releases the cached-room dispute.
    policy["organisation_id"] = scope
    assert (
        handlers.handle(agent.CHANNEL_KIND, {**agent.channel_set(4), **base}).status == "succeeded"
    )
    assert state.disputed_rooms(scope_id=scope) == {"!unrelated"}


@pytest.mark.parametrize("conflict", [False, True])
@pytest.mark.parametrize("mode", ["run", "once"])
def test_daemon_reconciles_disk_before_webhook_and_first_poll(
    tmp_path, monkeypatch, conflict, mode
):
    handlers, homeserver, livekit, state = agent.build(tmp_path)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND, agent.channel_set(1, agent.channel(kind="audio"))
        ).status
        == "succeeded"
    )
    legacy_room = state.channel_rooms()[agent.TEXT]
    scope = str(uuid4())
    state.keep_channel_set(
        2,
        [agent.channel(kind="audio", members=[agent.ALICE], matrix_room_id=legacy_room)],
        [agent.ALICE],
        scope_id=scope,
        shared_realm=True,
        dedicated_agent=True,
    )
    if conflict:
        state.keep_channel_rooms({agent.TEXT: "!conflicting"}, scope_id=scope)
    livekit.rooms_ = {
        agent.livekit_room(legacy_room): [agent.mx(agent.BOB)],
        agent.livekit_room("!conflicting"): [agent.mx(agent.BOB)],
    }
    config = Config(
        core_url="http://core",
        token="test-token",
        state_dir=tmp_path,
        compose_project="test",
        livekit_url="http://livekit",
        livekit_key="test",
        livekit_secret="test-secret",
        apps=frozenset({"matrix"}),
        synapse_url="http://synapse",
        synapse_token="test-token",
        matrix_server_name=agent.SERVER,
    )
    events = []
    built = []
    original_build = daemon.build

    def check_migrated():
        if conflict:
            assert state.channel_set() is not None
            assert state.unreconciled_dedicated_rooms() == {legacy_room, "!conflicting"}
        else:
            assert state.channel_set() is None
            assert state.channel_rooms(scope_id=scope)[agent.TEXT] == legacy_room

    class Api:
        poll_after_s = 1

        def commands(self, kinds, wait_s):
            check_migrated()
            if "poll" in events:
                raise KeyboardInterrupt
            events.append("poll")
            return [command(member_set(3, active=(agent.ALICE,), inactive=()))]

        def ack(self, command_id):
            return {"cancelled": False}

        def result(self, command_id, outcome):
            events.append("member-result")

    def make_server(bind, port, guard, key, secret):
        check_migrated()
        events.append("webhook")
        guard.enforce(agent.livekit_room(legacy_room))
        return Mock(serve_forever=lambda: None)

    def build(cfg):
        answer = original_build(cfg)
        built.append(answer)
        return answer

    def stop(_seconds):
        raise KeyboardInterrupt

    monkeypatch.setattr(daemon.Config, "from_env", lambda _env: config)
    monkeypatch.setattr(daemon, "build", build)
    monkeypatch.setattr(daemon, "Synapse", lambda *args: homeserver)
    monkeypatch.setattr(daemon, "LiveKit", lambda *args: livekit)
    monkeypatch.setattr(daemon, "CoreApi", lambda *args, **kwargs: Api())
    monkeypatch.setattr(daemon, "make_server", make_server)
    monkeypatch.setattr(daemon.time, "sleep", stop)
    # A single loop iteration runs the poll and initial periodic reapplication.
    if mode == "run":
        with pytest.raises(KeyboardInterrupt):
            daemon.main(["tenant_agent", mode])
        assert events[:2] == ["webhook", "poll"]
    else:
        assert daemon.main(["tenant_agent", mode]) == 0
        assert events[0] == "poll"
    assert "member-result" in events
    running, guard, _ = built[0]
    periodic = daemon.Periodic(running, guard, 0)
    periodic.run(0)
    periodic.run(daemon.SWEEP_S)
    guard.enforce(agent.livekit_room("!conflicting"))
    if conflict:
        assert not livekit.removed
        assert running.reapply().status == "failed"
    else:
        assert (agent.livekit_room(legacy_room), agent.mx(agent.BOB)) in livekit.removed


def test_startup_fences_core_binding_conflicting_with_imported_legacy_cache(tmp_path):
    handlers, homeserver, livekit, state = agent.build(tmp_path)
    assert (
        handlers.handle(
            agent.CHANNEL_KIND, agent.channel_set(1, agent.channel(kind="audio"))
        ).status
        == "succeeded"
    )
    room = state.channel_rooms()[agent.TEXT]
    scope = str(uuid4())
    state.keep_channel_set(
        2,
        [agent.channel(kind="audio", members=[], matrix_room_id="!unrelated")],
        [],
        scope_id=scope,
        shared_realm=True,
        dedicated_agent=True,
    )
    livekit.rooms_[agent.livekit_room(room)] = [agent.mx("legitimate")]
    _, _, _, restarted = agent.build(tmp_path, homeserver=homeserver, livekit=livekit)
    assert restarted.channel_set() is None
    assert restarted.channel_rooms(scope_id=scope)[agent.TEXT] == room
    assert restarted.disputed_rooms(scope_id=scope) == {room, "!unrelated"}
    guard = agent.RosterGuard(livekit, None, restarted, homeserver)
    assert not guard.enforce().removed


@pytest.mark.parametrize("qualified", [False, True])
def test_slow_remote_reads_submit_first_delete_within_ten_seconds(world, monkeypatch, qualified):
    org, channel, scope = matrix_scope(world, matrix_room_id="!owned:example.test")
    MatrixErasureRoom.objects.create(
        erasure_id=scope.request_id,
        channel_id=channel.id,
        server_name="example.test",
        room_id="!owned:example.test",
        local_only_verified=qualified,
    )
    clock = [0.0]
    deleted_at = []
    remote = Mock(server_name="example.test")
    bot = "@agent:example.test"

    def resolve(*args, **kwargs):
        clock[0] += 1.5
        return None if deleted_at else "!owned:example.test"

    def request(method, path, *args, **kwargs):
        if method == "GET":
            clock[0] += 1.5
        if path.endswith("/whoami"):
            return 200, {"user_id": bot}
        if path.endswith("/state"):
            if deleted_at:
                return 404, {}
            return 200, {
                "state": [
                    {"type": "m.room.create", "sender": bot, "content": {"m.federate": False}},
                    {
                        "type": "io.kodera.room.policy",
                        "sender": bot,
                        "content": {
                            "organisation_id": str(org.id),
                            "channel_id": str(channel.id),
                        },
                    },
                ]
            }
        if method == "DELETE":
            deleted_at.append(clock[0])
            return 200, {"delete_id": "first-pass"}
        if path.endswith("/block"):
            return 200, {"block": True}
        return (404 if deleted_at else 200), {}

    remote.resolve_for_erasure.side_effect = resolve
    remote.erasure_request.side_effect = request
    monkeypatch.setattr(matrix_erasure.time, "monotonic", lambda: clock[0])
    adapter = matrix_erasure.MatrixWorkspaceErasureAdapter(remote, org.issuer)
    try:
        adapter.erase_and_verify(scope)
    except ValueError:
        pass  # Completion may take another pass; admission must already be durable.
    assert deleted_at and deleted_at[0] <= 9.0
    assert MatrixErasureRoom.objects.get(erasure_id=scope.request_id).deletion_id == "first-pass"


@pytest.mark.parametrize("cached", [False, True])
@pytest.mark.parametrize("mismatch", ["creator", "policy", "organisation"])
def test_fifty_legacy_ownership_holds_rotate_and_recover_next_channel(
    tmp_path, api_writer, mismatch, cached
):
    org, ws, _, _ = workspace("r12-fairness")
    current = Channel.objects.create(workspace=ws, name="Current", kind="text", position=0)
    deleted = [
        Channel(workspace=ws, name=f"Deleted {i}", kind="text", position=i + 1, lifecycle="deleted")
        for i in range(51)
    ]
    Channel.objects.bulk_create(deleted)
    handlers, homeserver, _, state = agent.build(tmp_path)
    # Provision pre-upgrade rooms, then lose the local cache. Core has no bindings yet.
    assert (
        handlers.handle(
            agent.CHANNEL_KIND,
            agent.channel_set(
                1,
                *(agent.channel(channel_id=str(c.id)) for c in deleted),
            ),
        ).status
        == "succeeded"
    )
    cached_rooms = state.channel_rooms()
    for path in tmp_path.glob("channel*.json"):
        path.unlink()
    if cached:
        state.keep_channel_rooms(cached_rooms, scope_id=str(org.id))
    _, token = serialized_own_channel_command(org, current)
    first = deliver(org, token)
    held = set(first["payload"]["legacy_deleted_channel_ids"])
    assert len(held) == 50
    recoverable = next(str(c.id) for c in deleted if str(c.id) not in held)
    for channel_id in held:
        room = homeserver.resolve(channel_id)
        if mismatch == "creator":
            homeserver.creators[room] = agent.mx("foreign")
        else:
            policy = homeserver.rooms[room]["state"][(agent.POLICY, "")]
            policy["channel_id" if mismatch == "policy" else "organisation_id"] = str(uuid4())
    held_rooms = {homeserver.resolve(channel_id) for channel_id in held}
    before = {room: deepcopy(homeserver.rooms[room]) for room in held_rooms}
    livekit = handlers._guard._livekit
    livekit.rooms_ = {agent.livekit_room(room): [agent.mx("legitimate")] for room in held_rooms}
    outcome = handlers.handle(agent.CHANNEL_KIND, first["payload"])
    assert outcome.status == "succeeded"
    assert set(outcome.artefacts["checked_deleted_channel_ids"]) == held
    assert not outcome.artefacts.get("deleted_channel_rooms")
    assert {room: homeserver.rooms[room] for room in held_rooms} == before
    assert not handlers._guard.enforce().removed
    with acting_as(api_writer):
        report_http(first, token, outcome)
    assert (
        Channel.objects.filter(
            pk__in=held, matrix_room_id="", legacy_room_checked_at__isnull=False
        ).count()
        == 50
    )
    assert legacy_deleted_channel_ids(organisation_id=org.id)[0] == recoverable
    with transaction.atomic():
        emit_channel_set(
            organisation_id=org.id,
            reason="test",
            all_members=[],
            channels=[agent.channel(channel_id=str(current.id), members=[])],
        )
    second = deliver(org, token)
    assert second["payload"]["legacy_deleted_channel_ids"][0] == recoverable
    outcome = handlers.handle(agent.CHANNEL_KIND, second["payload"])
    assert outcome.status == "succeeded"
    assert outcome.artefacts["deleted_channel_rooms"] == {
        recoverable: homeserver.resolve(recoverable)
    }
    with acting_as(api_writer):
        report_http(second, token, outcome)
    current.refresh_from_db()
    assert current.room_state == "ready"
    assert Channel.objects.get(pk=recoverable).matrix_room_id == homeserver.resolve(recoverable)
    assert state.channel_set() is None
