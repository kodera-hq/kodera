"""Regression and security tests for pre-v12 Matrix room bindings and dispute recovery."""

import fcntl
import io
import json
import os
from pathlib import Path
from typing import Any, cast
from uuid import uuid4

import pytest
import test_tenant_agent_channels as agent_fixtures
from django.core.management import call_command
from django.core.management.base import CommandError
from django.db import transaction
from django.utils import timezone
from test_tenant_agent import ALICE, BOB

from apps.engine_intents import services as engine_services
from apps.engine_intents.models import EngineAgentCredential
from apps.identity.models import Identity, User
from apps.orgs.community import bootstrap_community_workspace
from apps.orgs.models import Membership, Organisation, SlugReservation
from apps.workspaces import channel_sets as ws_channel_sets
from apps.workspaces.management.commands.bind_legacy_matrix_rooms import _build_synapse_client
from apps.workspaces.models import (
    Channel,
    PartnerChannelAgreement,
    ResourcePolicy,
    ResourcePolicyRule,
    Workspace,
)
from tenant_agent import __main__ as daemon
from tenant_agent.agent import Agent
from tenant_agent.channels import CHANNEL_KIND, Channels
from tenant_agent.config import Config
from tenant_agent.guard import RosterGuard
from tenant_agent.handlers import Handlers
from tenant_agent.state import State
from tenant_agent.synapse import POLICY, livekit_room

pytestmark = pytest.mark.django_db(transaction=True)

COMMUNITY_ISSUER = "https://auth.kodera.test/realms/community"
COMMUNITY_SERVER = "community.kodera.io"


def _create_community_and_shared_pme(
    settings: Any, monkeypatch: pytest.MonkeyPatch
) -> tuple[Organisation, Workspace, Organisation, Workspace, EngineAgentCredential]:
    settings.KODERA_DEFAULT_COMMUNITY_ORG_SLUG = "community"
    settings.KODERA_DEFAULT_COMMUNITY_ISSUER = COMMUNITY_ISSUER
    monkeypatch.setattr("apps.orgs.community.is_trusted_issuer", lambda *a, **kw: True)

    owner_user = User.objects.create(email="founder@kodera.test", enabled=True)
    comm_ws_ref = bootstrap_community_workspace(owner_user_id=owner_user.id)
    comm = Organisation.objects.get(id=comm_ws_ref.organisation_id)
    comm_ws = Workspace.objects.get(id=comm_ws_ref.id)

    Identity.objects.create(
        user=owner_user,
        organisation=comm,
        issuer=COMMUNITY_ISSUER,
        realm=comm.realm,
        subject="sub-comm-owner",
        email="founder@kodera.test",
        enabled=True,
    )

    # Add 3 historical channels alongside the 15 canonical Community channels (18 total).
    community_category = comm_ws.category_set.get(template_key="community")
    for offset, extra_name in enumerate(("legacy-roadmap", "legacy-feedback", "legacy-lounge")):
        Channel.objects.create(
            workspace=comm_ws,
            category=community_category,
            name=extra_name,
            kind="audio" if extra_name == "legacy-lounge" else "text",
            position=20 + offset,
            lifecycle=Channel.Lifecycle.ACTIVE,
        )

    pme_slug = f"pme-{uuid4().hex[:8]}"
    with transaction.atomic():
        pme_owner = User.objects.create(email=f"owner@{pme_slug}.test", enabled=True)
        pme_org = Organisation.objects.create(
            slug=pme_slug,
            realm="community",
            issuer=COMMUNITY_ISSUER,
            name="Legacy Shared PME",
            state="active",
            shared_realm=True,
            is_default_community=False,
            plan_tier="freemium_pme",
        )
        SlugReservation.objects.create(
            organisation=pme_org,
            slug=pme_slug,
            state="permanent",
            protected_at=timezone.now(),
        )
        Identity.objects.create(
            user=pme_owner,
            organisation=pme_org,
            issuer=COMMUNITY_ISSUER,
            realm="community",
            subject="sub-pme-owner",
            email=f"owner@{pme_slug}.test",
            enabled=True,
        )
        pme_owner_mem = Membership.objects.create(
            user=pme_owner,
            organisation=pme_org,
            role=Membership.Role.OWNER,
            state=Membership.State.ACTIVE,
            accepted_at=timezone.now(),
        )
        pme_ws = Workspace.objects.create(organisation=pme_org)
        pme_policy = ResourcePolicy.objects.create(
            workspace=pme_ws, visibility=ResourcePolicy.Visibility.RESTRICTED
        )
        ResourcePolicyRule.objects.create(
            policy=pme_policy,
            kind=ResourcePolicyRule.Kind.ALLOW_MEMBER,
            membership=pme_owner_mem,
        )
        pme_ws.default_policy = pme_policy
        pme_ws.save(update_fields=["default_policy"])
        for idx, (ch_name, ch_kind) in enumerate((("general", "text"), ("standup", "audio"))):
            Channel.objects.create(
                workspace=pme_ws,
                name=ch_name,
                kind=ch_kind,
                position=idx,
                lifecycle=Channel.Lifecycle.ACTIVE,
            )

    cred_id, _ = engine_services.issue_credential(organisation_id=comm.id)
    credential = EngineAgentCredential.objects.get(id=cred_id)
    return comm, comm_ws, pme_org, pme_ws, credential


def _pull_and_apply_all(
    credential: EngineAgentCredential, handlers: Handlers
) -> list[tuple[dict[str, Any], Any]]:
    executed: list[tuple[dict[str, Any], Any]] = []
    while True:
        pulled = engine_services.pull(credential, kinds=None, limit=20)
        if not pulled.commands:
            break
        for cmd in pulled.commands:
            cmd_id = cmd["command_id"]
            engine_services.acknowledge(credential, cmd_id, boot_id="boot-test")
            outcome = handlers.handle(cmd["kind"], cmd["payload"])
            engine_services.report(credential, cmd_id, outcome.as_dict())
            executed.append((cmd, outcome))
    return executed


def test_pre_v12_18_community_and_pme_rooms_upgrade_dispute_and_operator_repair_end_to_end(
    tmp_path: Path,
    settings: Any,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    comm, comm_ws, pme_org, pme_ws, credential = _create_community_and_shared_pme(
        settings, monkeypatch
    )
    comm_channels = list(Channel.objects.filter(workspace=comm_ws).order_by("id"))
    pme_channels = list(Channel.objects.filter(workspace=pme_ws).order_by("id"))
    assert len(comm_channels) == 18
    assert len(pme_channels) == 2

    agent_mxid = f"@kodera-agent:{COMMUNITY_SERVER}"
    monkeypatch.setattr(agent_fixtures, "SERVER", COMMUNITY_SERVER)
    monkeypatch.setattr(agent_fixtures, "AGENT", agent_mxid)
    homeserver = agent_fixtures.FakeHomeserver()
    homeserver.server_name = COMMUNITY_SERVER

    livekit = agent_fixtures.CallLiveKit({})
    state = State(tmp_path)
    guard = RosterGuard(cast(Any, livekit), None, state, homeserver)
    channels_engine = Channels(homeserver, cast(Any, livekit), state)
    handlers = Handlers(None, None, guard, state, homeserver, channels_engine)

    with transaction.atomic():
        engine_services.emit_member_set(organisation_id=comm.id, reason="initial_seed")
        ws_channel_sets.emit_for(
            organisation_id=comm.id, workspace_id=comm_ws.id, reason="community.seed"
        )
        ws_channel_sets.emit_for(
            organisation_id=pme_org.id, workspace_id=pme_ws.id, reason="pme.seed"
        )

    initial_runs = _pull_and_apply_all(credential, handlers)
    assert initial_runs and all(out.status == "succeeded" for _, out in initial_runs)

    comm_room_map = dict(state.channel_rooms(scope_id=None))
    pme_scope = str(pme_org.id)
    pme_room_map = dict(state.channel_rooms(scope_id=pme_scope))
    assert len(comm_room_map) == 18
    assert len(pme_room_map) == 2

    # Downgrade to exact pre-v12 state:
    # - Community rooms lacked both channel_id and organisation_id in io.kodera.room.policy
    # - PME rooms test both variants: one lacking both channel_id & organisation_id, and one
    #   already carrying channel_id while lacking organisation_id!
    Channel.objects.filter(workspace__in=[comm_ws, pme_ws]).update(
        matrix_room_id="", room_state=Channel.RoomState.READY
    )
    for rid in comm_room_map.values():
        room_policy = homeserver.rooms[rid]["state"][(POLICY, "")]
        room_policy.pop("channel_id", None)
        room_policy.pop("organisation_id", None)
    pme_items = sorted(pme_room_map.items())
    homeserver.rooms[pme_items[0][1]]["state"][(POLICY, "")].pop("channel_id", None)
    homeserver.rooms[pme_items[0][1]]["state"][(POLICY, "")].pop("organisation_id", None)
    homeserver.rooms[pme_items[1][1]]["state"][(POLICY, "")].pop("organisation_id", None)

    for scope_key in (None, pme_scope):
        stored = state.channel_set(scope_id=scope_key)
        assert stored is not None
        stripped_channels = [
            {k: v for k, v in ch.items() if k != "matrix_room_id"} for ch in stored["channels"]
        ]
        (state._scope_dir(scope_key) / "channel_set.json").write_text(
            json.dumps({**stored, "channels": stripped_channels})
        )

    pme_audio = next(ch for ch in pme_channels if ch.kind == "audio")
    pme_audio_room = pme_room_map[str(pme_audio.id)]
    livekit.rooms_[livekit_room(pme_audio_room)] = [f"@intruder:{COMMUNITY_SERVER}|D1"]

    cfg = Config(
        core_url="http://core.invalid",
        token="eac1_00000000-0000-4000-8000-000000000000_" + "a" * 43,
        state_dir=tmp_path,
        compose_project="community",
        livekit_url="http://livekit.invalid",
        livekit_key="lk-key",
        livekit_secret="lk-secret",
        apps=frozenset({"matrix"}),
        synapse_url="http://synapse.invalid",
        synapse_token="syn-tok",
        matrix_server_name=COMMUNITY_SERVER,
    )
    monkeypatch.setattr(Config, "from_env", lambda _env: cfg)
    monkeypatch.setattr(
        daemon,
        "build",
        lambda _cfg, **_kw: (Agent(cast(Any, None), handlers, state), guard, cast(Any, None)),
    )

    # Step 1: `reapply` (and `reapply --strict`) fails non-zero with failed_channels=20 and fences all 20 rooms!
    capsys.readouterr()
    assert daemon.main(["tenant_agent", "reapply"]) == 1
    assert "failed_channels=20" in capsys.readouterr().err
    assert daemon.main(["tenant_agent", "reapply", "--strict"]) == 1
    assert "failed_channels=20" in capsys.readouterr().err

    assert state.disputed_rooms(scope_id=None) == set(comm_room_map.values())
    assert set(state.channel_disputes(scope_id=None)) == set(comm_room_map)
    assert state.disputed_rooms(scope_id=pme_scope) == set(pme_room_map.values())
    assert set(state.channel_disputes(scope_id=pme_scope)) == set(pme_room_map)
    assert not guard.enforce().removed

    # Verify runtime invariant: even if Core binds matrix_room_id BEFORE operator runs
    # `repair-legacy-rooms`, rooms missing `channel_id` in Synapse remain strictly refused at runtime,
    # whereas the PME room that ALREADY has `channel_id` recovers automatically from Core's binding!
    monkeypatch.setattr(
        "apps.workspaces.management.commands.bind_legacy_matrix_rooms._build_synapse_client",
        lambda **_kw: homeserver,
    )
    pme_dry_out = io.StringIO()
    call_command(
        "bind_legacy_matrix_rooms",
        "--organisation",
        pme_org.slug,
        "--discover-from-synapse",
        "--dry-run",
        stdout=pme_dry_out,
    )
    assert json.loads(pme_dry_out.getvalue())["bound_count"] == 2
    assert Channel.objects.filter(workspace=pme_ws).exclude(matrix_room_id="").count() == 0

    pme_live_out = io.StringIO()
    call_command(
        "bind_legacy_matrix_rooms",
        "--organisation",
        pme_org.slug,
        "--discover-from-synapse",
        stdout=pme_live_out,
    )
    assert json.loads(pme_live_out.getvalue())["bound_count"] == 2

    partial_runs = _pull_and_apply_all(credential, handlers)
    assert len(partial_runs) == 1
    _, partial_outcome = partial_runs[0]
    # pme_items[0] (missing channel_id) is STILL refused at runtime; pme_items[1] (had channel_id,
    # missing organisation_id) automatically cleared its dispute and stamped organisation_id!
    assert partial_outcome.status == "failed"
    assert partial_outcome.artefacts["failed_channel_ids"] == [pme_items[0][0]]
    assert state.disputed_rooms(scope_id=pme_scope) == {pme_items[0][1]}
    assert homeserver.rooms[pme_items[1][1]]["state"][(POLICY, "")]["organisation_id"] == pme_scope

    # Step 2: Operator runs explicit `python -m tenant_agent repair-legacy-rooms` (--dry-run then live
    # with --export-bindings), stamping missing channel_id/organisation_id and clearing remaining disputes!
    exported_path = tmp_path / "exported_bindings.json"
    capsys.readouterr()
    assert daemon.main(["tenant_agent", "repair-legacy-rooms", "--dry-run"]) == 0
    dry_repair = json.loads(capsys.readouterr().out)
    assert dry_repair["dry_run"] is True
    assert dry_repair["verified_channels"] == 20
    assert dry_repair["repaired_policies"] == 19
    assert dry_repair["cleared_disputes"] == 19
    assert state.disputed_rooms(scope_id=None) == set(comm_room_map.values())

    assert (
        daemon.main(
            [
                "tenant_agent",
                "repair-legacy-rooms",
                "--export-bindings",
                str(exported_path),
            ]
        )
        == 0
    )
    live_repair = json.loads(capsys.readouterr().out)
    assert live_repair["dry_run"] is False
    assert live_repair["repaired_policies"] == 19
    assert live_repair["cleared_disputes"] == 19
    assert exported_path.is_file()

    # Step 3: Operator binds Community channels in Core directly from the exported file!
    comm_out = io.StringIO()
    call_command(
        "bind_legacy_matrix_rooms",
        "--organisation",
        "community",
        "--bindings-file",
        str(exported_path),
        "--verify-synapse",
        "--expected-creator",
        agent_mxid,
        stdout=comm_out,
    )
    comm_summary = json.loads(comm_out.getvalue())
    assert comm_summary["bound_count"] == 18
    assert comm_summary["reconcile_queued"] is True

    # Add a brand-new active member to PME and verify member sync + audio call enforcement resume!
    new_member_user = User.objects.create(email="newcomer@pme.test", enabled=True)
    Identity.objects.create(
        user=new_member_user,
        organisation=pme_org,
        issuer=COMMUNITY_ISSUER,
        realm="community",
        subject="sub-pme-newcomer",
        email="newcomer@pme.test",
        enabled=True,
    )
    new_mem = Membership.objects.create(
        user=new_member_user,
        organisation=pme_org,
        role=Membership.Role.MEMBER,
        state=Membership.State.ACTIVE,
        accepted_at=timezone.now(),
    )
    assert pme_ws.default_policy is not None
    ResourcePolicyRule.objects.create(
        policy=pme_ws.default_policy,
        kind=ResourcePolicyRule.Kind.ALLOW_MEMBER,
        membership=new_mem,
    )
    with transaction.atomic():
        engine_services.emit_member_set(organisation_id=comm.id, reason="newcomer_joined")
        ws_channel_sets.emit_for(
            organisation_id=pme_org.id, workspace_id=pme_ws.id, reason="channel.member_added"
        )

    recovery_runs = _pull_and_apply_all(credential, handlers)
    assert recovery_runs and all(out.status == "succeeded" for _, out in recovery_runs)

    assert state.disputed_rooms(scope_id=None) == set()
    assert state.channel_disputes(scope_id=None) == {}
    assert state.disputed_rooms(scope_id=pme_scope) == set()
    assert state.channel_disputes(scope_id=pme_scope) == {}

    for cid, rid in comm_room_map.items():
        pol = homeserver.rooms[rid]["state"][(POLICY, "")]
        assert pol["channel_id"] == cid
        assert "organisation_id" not in pol

    for cid, rid in pme_room_map.items():
        pol = homeserver.rooms[rid]["state"][(POLICY, "")]
        assert pol["channel_id"] == cid
        assert pol["organisation_id"] == pme_scope

    pme_text = next(ch for ch in pme_channels if ch.kind == "text")
    assert f"@sub-pme-newcomer:{COMMUNITY_SERVER}" in homeserver.joined(str(pme_text.id))
    assert (
        livekit_room(pme_audio_room),
        f"@intruder:{COMMUNITY_SERVER}|D1",
    ) in livekit.removed
    assert livekit.rooms_[livekit_room(pme_audio_room)] == []

    assert (
        Channel.objects.filter(
            workspace__in=[comm_ws, pme_ws], room_state=Channel.RoomState.READY
        ).count()
        == 20
    )

    # Subsequent `reapply` and `reapply --strict` exit 0, and re-running `bind_legacy_matrix_rooms` is idempotent!
    assert daemon.main(["tenant_agent", "reapply"]) == 0
    assert daemon.main(["tenant_agent", "reapply", "--strict"]) == 0

    idem_out = io.StringIO()
    call_command(
        "bind_legacy_matrix_rooms",
        "--organisation",
        "community",
        "--bindings-file",
        str(exported_path),
        stdout=idem_out,
    )
    idem_summary = json.loads(idem_out.getvalue())
    assert idem_summary["bound_count"] == 0
    assert idem_summary["already_bound_count"] == 18
    assert idem_summary["reconcile_queued"] is False


def test_bind_legacy_matrix_rooms_and_repair_cli_refuse_conflicts_and_bad_synapse_state(
    tmp_path: Path, settings: Any, monkeypatch: pytest.MonkeyPatch
) -> None:
    comm, comm_ws, pme_org, pme_ws, _ = _create_community_and_shared_pme(settings, monkeypatch)
    comm_ch = Channel.objects.filter(workspace=comm_ws).order_by("id").first()
    pme_channels = list(Channel.objects.filter(workspace=pme_ws).order_by("id"))
    pme_ch, pme_second = pme_channels[0], pme_channels[1]
    assert comm_ch is not None

    with pytest.raises(CommandError, match="do not belong to organisation"):
        call_command(
            "bind_legacy_matrix_rooms",
            "--organisation",
            "community",
            "--channel",
            f"{pme_ch.id}=!pmeRoomV12Id",
        )

    default_only_scopes = tmp_path / "default_only_scopes.json"
    default_only_scopes.write_text(
        json.dumps({"scopes": {"default": {str(comm_ch.id): "!commRoomV12"}}}),
        encoding="utf-8",
    )
    with pytest.raises(CommandError, match="scopes map does not contain target organisation"):
        call_command(
            "bind_legacy_matrix_rooms",
            "--organisation",
            pme_org.slug,
            "--bindings-file",
            str(default_only_scopes),
        )

    with pytest.raises(CommandError, match="invalid Matrix room ID"):
        call_command(
            "bind_legacy_matrix_rooms",
            "--organisation",
            "community",
            "--channel",
            f"{comm_ch.id}=not-a-room-id",
        )
    with pytest.raises(CommandError, match="cannot be combined with explicit bindings"):
        call_command(
            "bind_legacy_matrix_rooms",
            "--organisation",
            "community",
            "--discover-from-synapse",
            "--channel",
            f"{comm_ch.id}=!validRoomId",
        )

    deleted_ch = Channel.objects.create(
        workspace=pme_ws,
        name="archived-deleted",
        kind="text",
        position=99,
        lifecycle=Channel.Lifecycle.DELETED,
    )
    with pytest.raises(CommandError, match="is deleted"):
        call_command(
            "bind_legacy_matrix_rooms",
            "--organisation",
            pme_org.slug,
            "--channel",
            f"{deleted_ch.id}=!deletedRoomId",
        )

    call_command(
        "bind_legacy_matrix_rooms",
        "--organisation",
        "community",
        "--channel",
        f"{comm_ch.id}=!commOwnedRoom1",
    )
    comm_ch.refresh_from_db()
    assert comm_ch.matrix_room_id == "!commOwnedRoom1"

    with pytest.raises(CommandError, match="conflicting matrix_room_id"):
        call_command(
            "bind_legacy_matrix_rooms",
            "--organisation",
            "community",
            "--channel",
            f"{comm_ch.id}=!differentRoom2",
        )

    with pytest.raises(CommandError, match="already bound to another channel"):
        call_command(
            "bind_legacy_matrix_rooms",
            "--organisation",
            pme_org.slug,
            "--channel",
            f"{pme_ch.id}=!commOwnedRoom1",
        )

    comm_other = Channel.objects.filter(workspace=comm_ws).exclude(pk=comm_ch.id).first()
    assert comm_other is not None
    PartnerChannelAgreement.objects.create(
        organisation_id=comm.id,
        channel_id=comm_other.id,
        partner_organisation_id=pme_org.id,
        partner_channel_id=pme_second.id,
        local_homeserver=COMMUNITY_SERVER,
        partner_homeserver="partner.kodera.test",
        matrix_room_id="!partnerAgreedRoom",
        state="proposed",
        revision=1,
    )
    with pytest.raises(CommandError, match="conflicting partner channel agreement"):
        call_command(
            "bind_legacy_matrix_rooms",
            "--organisation",
            pme_org.slug,
            "--channel",
            f"{pme_second.id}=!wrongPartnerRoom",
        )

    tok_file = tmp_path / "synapse.token"
    tok_file.write_text("syt_test_token\n", encoding="utf-8")
    built_synapse = _build_synapse_client(
        synapse_url="https://matrix.kodera.test",
        server_name=COMMUNITY_SERVER,
        token_file=str(tok_file),
    )
    assert built_synapse.server_name == COMMUNITY_SERVER

    monkeypatch.setattr(agent_fixtures, "SERVER", COMMUNITY_SERVER)
    monkeypatch.setattr(agent_fixtures, "AGENT", f"@kodera-agent:{COMMUNITY_SERVER}")
    homeserver = agent_fixtures.FakeHomeserver()
    homeserver.server_name = COMMUNITY_SERVER
    room_id = homeserver.create(
        str(pme_ch.id),
        pme_ch.name,
        "",
        [{"type": POLICY, "state_key": "", "content": {}}],
        {"users": {}},
    )
    monkeypatch.setattr(
        "apps.workspaces.management.commands.bind_legacy_matrix_rooms._build_synapse_client",
        lambda **_kw: homeserver,
    )
    with pytest.raises(CommandError, match="lacks a valid v1 io.kodera.room.policy"):
        call_command(
            "bind_legacy_matrix_rooms",
            "--organisation",
            pme_org.slug,
            "--channel",
            f"{pme_ch.id}={room_id}",
            "--verify-synapse",
        )
    pme_ch.refresh_from_db()
    assert pme_ch.matrix_room_id == ""


def test_repair_legacy_rooms_refuses_tampered_creator_policy_or_alias_with_zero_writes(
    tmp_path: Path,
) -> None:
    handlers, homeserver, _, state = agent_fixtures.build(tmp_path)
    scope = str(uuid4())
    first_cid = agent_fixtures.TEXT
    second_cid = agent_fixtures.AUDIO
    payload = {
        **agent_fixtures.channel_set(
            1,
            agent_fixtures.channel(first_cid, members=[ALICE, BOB]),
            agent_fixtures.channel(second_cid, kind="audio", members=[ALICE]),
        ),
        "organisation_id": scope,
        "shared_realm": True,
    }
    assert handlers.handle(CHANNEL_KIND, payload).status == "succeeded"
    first_room = state.channel_rooms(scope_id=scope)[first_cid]
    second_room = state.channel_rooms(scope_id=scope)[second_cid]
    for rid in (first_room, second_room):
        homeserver.rooms[rid]["state"][(POLICY, "")].pop("channel_id", None)
        homeserver.rooms[rid]["state"][(POLICY, "")].pop("organisation_id", None)

    # 1) Wrong creator on second_room aborts the entire repair with zero Synapse writes!
    homeserver.creators[second_room] = "@intruder:example.test"
    writes_before = list(homeserver.writes)
    bad_creator = handlers.repair_legacy_rooms()
    assert bad_creator.status == "failed"
    assert "creator" in (bad_creator.detail or "")
    assert homeserver.writes == writes_before
    assert "channel_id" not in homeserver.rooms[first_room]["state"][(POLICY, "")]
    homeserver.creators.pop(second_room)

    # 2) Boolean version: True and policy kind mismatch are rejected with zero writes!
    saved_policy = dict(homeserver.rooms[second_room]["state"][(POLICY, "")])
    homeserver.rooms[second_room]["state"][(POLICY, "")] = {"version": True, "kind": "audio"}
    bad_ver = handlers.repair_legacy_rooms()
    assert bad_ver.status == "failed"
    assert homeserver.writes == writes_before
    homeserver.rooms[second_room]["state"][(POLICY, "")] = {"version": 1, "kind": "text"}
    bad_kind = handlers.repair_legacy_rooms()
    assert bad_kind.status == "failed"
    assert "policy kind" in (bad_kind.detail or "")
    assert homeserver.writes == writes_before
    homeserver.rooms[second_room]["state"][(POLICY, "")] = saved_policy

    # 3) Foreign channel_id in policy is rejected with zero writes!
    homeserver.rooms[second_room]["state"][(POLICY, "")]["channel_id"] = str(uuid4())
    bad_cid = handlers.repair_legacy_rooms()
    assert bad_cid.status == "failed"
    assert homeserver.writes == writes_before
    homeserver.rooms[second_room]["state"][(POLICY, "")].pop("channel_id", None)

    # 4) Alias mismatch and conflicting room dispute are rejected with zero writes!
    homeserver.aliases[f"#kodera-ch-{first_cid}:{agent_fixtures.SERVER}"] = second_room
    bad_alias = handlers.repair_legacy_rooms()
    assert bad_alias.status == "failed"
    assert homeserver.writes == writes_before
    homeserver.aliases[f"#kodera-ch-{first_cid}:{agent_fixtures.SERVER}"] = first_room

    state.hold_channel_dispute(second_cid, {second_room, "!otherDisputedRoom"}, scope_id=scope)
    bad_dispute = handlers.repair_legacy_rooms()
    assert bad_dispute.status == "failed"
    assert "unresolved conflicting room dispute" in (bad_dispute.detail or "")
    assert homeserver.writes == writes_before
    state.resolve_channel_dispute(
        second_cid, resolved_rooms={second_room, "!otherDisputedRoom"}, scope_id=scope
    )

    # 5) Once valid, repair_legacy_rooms stamps both rooms cleanly!
    repaired = handlers.repair_legacy_rooms()
    assert repaired.status == "succeeded"
    assert repaired.artefacts is not None
    assert repaired.artefacts["repaired_policies"] == 2
    assert homeserver.rooms[first_room]["state"][(POLICY, "")]["channel_id"] == first_cid
    assert homeserver.rooms[first_room]["state"][(POLICY, "")]["organisation_id"] == scope
    assert homeserver.rooms[second_room]["state"][(POLICY, "")]["channel_id"] == second_cid
    assert homeserver.rooms[second_room]["state"][(POLICY, "")]["organisation_id"] == scope


def test_repair_legacy_rooms_cli_refuses_when_daemon_holds_state_dir_lock(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    handlers, _, _, state = agent_fixtures.build(tmp_path)
    guard = RosterGuard(cast(Any, agent_fixtures.CallLiveKit({})), None, state, None)
    cfg = Config(
        core_url="http://core.invalid",
        token="eac1_00000000-0000-4000-8000-000000000000_" + "a" * 43,
        state_dir=tmp_path,
        compose_project="community",
        livekit_url="http://livekit.invalid",
        livekit_key="lk-key",
        livekit_secret="lk-secret",
        apps=frozenset({"matrix"}),
        synapse_url="http://synapse.invalid",
        synapse_token="syn-tok",
        matrix_server_name=agent_fixtures.SERVER,
    )
    monkeypatch.setattr(Config, "from_env", lambda _env: cfg)
    monkeypatch.setattr(
        daemon,
        "build",
        lambda _cfg, **_kw: (Agent(cast(Any, None), handlers, state), guard, cast(Any, None)),
    )
    fd = os.open(tmp_path, os.O_RDONLY)
    try:
        fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        capsys.readouterr()
        assert daemon.main(["tenant_agent", "repair-legacy-rooms"]) == 2
        assert "locked by another tenant_agent process" in capsys.readouterr().err
        assert daemon.main(["tenant_agent", "reapply"]) == 2
        assert "locked by another tenant_agent process" in capsys.readouterr().err
        assert (
            daemon.main(
                [
                    "tenant_agent",
                    "repair-legacy-rooms",
                    "--dry-run",
                    "--export-bindings",
                    str(tmp_path / "nope.json"),
                ]
            )
            == 2
        )
        assert "--export-bindings cannot be combined with --dry-run" in capsys.readouterr().err
        assert daemon.main(["tenant_agent", "repair-legacy-rooms", "--dry-run"]) == 0
    finally:
        os.close(fd)
