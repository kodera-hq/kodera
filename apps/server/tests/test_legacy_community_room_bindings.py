"""Regression and security tests for pre-v12 Matrix room bindings and dispute recovery."""

import io
import json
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

    # Create a shared-realm PME organisation served by the same Community agent credential.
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


def test_pre_v12_18_community_and_pme_rooms_upgrade_dispute_and_recover_end_to_end(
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

    # Emit initial member and channel sets and provision rooms, then strip durable room metadata
    # to reproduce the exact pre-binding state before upgrade.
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

    # Downgrade PostgreSQL + Synapse + on-disk channel_set.json to exact pre-7241d8766 (204fb852) shape:
    # 1) Core Channel.matrix_room_id == ""
    Channel.objects.filter(workspace__in=[comm_ws, pme_ws]).update(
        matrix_room_id="", room_state=Channel.RoomState.READY
    )
    # 2) Synapse io.kodera.room.policy has neither "channel_id" nor "organisation_id"
    for rid in (*comm_room_map.values(), *pme_room_map.values()):
        room_policy = homeserver.rooms[rid]["state"][(POLICY, "")]
        room_policy.pop("channel_id", None)
        room_policy.pop("organisation_id", None)
    # 3) Stored channel_set.json has no matrix_room_id entries
    for scope_key in (None, pme_scope):
        stored = state.channel_set(scope_id=scope_key)
        assert stored is not None
        stripped_channels = [
            {k: v for k, v in ch.items() if k != "matrix_room_id"} for ch in stored["channels"]
        ]
        (state._scope_dir(scope_key) / "channel_set.json").write_text(
            json.dumps({**stored, "channels": stripped_channels})
        )

    # Seed an active LiveKit participant on an audio room to prove dispute fencing preserves calls.
    pme_audio = next(ch for ch in pme_channels if ch.kind == "audio")
    pme_audio_room = pme_room_map[str(pme_audio.id)]
    livekit.rooms_[livekit_room(pme_audio_room)] = [f"@intruder:{COMMUNITY_SERVER}|D1"]

    # Step 1: Run `python -m tenant_agent reapply --strict` right after upgrading to e91d484a9.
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
        lambda _cfg: (Agent(cast(Any, None), handlers, state), guard, cast(Any, None)),
    )

    capsys.readouterr()
    assert daemon.main(["tenant_agent", "reapply"]) == 1
    first_err = capsys.readouterr().err
    assert "failed_channels=20" in first_err
    assert daemon.main(["tenant_agent", "reapply", "--strict"]) == 1
    captured = capsys.readouterr()
    assert "failed_channels=20" in captured.err

    # All 18 Community rooms and 2 PME rooms are now fenced in disputed_rooms & channel_disputes!
    assert state.disputed_rooms(scope_id=None) == set(comm_room_map.values())
    assert set(state.channel_disputes(scope_id=None)) == set(comm_room_map)
    assert state.disputed_rooms(scope_id=pme_scope) == set(pme_room_map.values())
    assert set(state.channel_disputes(scope_id=pme_scope)) == set(pme_room_map)
    # RosterGuard fences disputed audio rooms rather than evicting blindly during dispute hold.
    assert not guard.enforce().removed

    # Step 2: Operator runs `bind_legacy_matrix_rooms` --dry-run first, then live!
    bindings_file = tmp_path / "community_bindings.json"
    bindings_file.write_text(json.dumps(comm_room_map), encoding="utf-8")

    dry_out = io.StringIO()
    call_command(
        "bind_legacy_matrix_rooms",
        "--organisation",
        "community",
        "--bindings-file",
        str(bindings_file),
        "--dry-run",
        stdout=dry_out,
    )
    dry_summary = json.loads(dry_out.getvalue())
    assert dry_summary["dry_run"] is True
    assert dry_summary["bound_count"] == 18
    assert dry_summary["reconcile_would_queue"] is True
    assert Channel.objects.filter(workspace=comm_ws).exclude(matrix_room_id="").count() == 0

    # Live run with Synapse ownership verification on Community (--bindings-file + --verify-synapse)
    # and automatic alias discovery on the PME workspace (--discover-from-synapse).
    monkeypatch.setattr(
        "apps.workspaces.management.commands.bind_legacy_matrix_rooms._build_synapse_client",
        lambda **_kw: homeserver,
    )
    comm_out = io.StringIO()
    call_command(
        "bind_legacy_matrix_rooms",
        "--organisation",
        "community",
        "--bindings-file",
        str(bindings_file),
        "--verify-synapse",
        "--expected-creator",
        agent_mxid,
        stdout=comm_out,
    )
    comm_summary = json.loads(comm_out.getvalue())
    assert comm_summary["bound_count"] == 18
    assert comm_summary["reconcile_queued"] is True

    pme_out = io.StringIO()
    call_command(
        "bind_legacy_matrix_rooms",
        "--organisation",
        pme_org.slug,
        "--discover-from-synapse",
        stdout=pme_out,
    )
    pme_summary = json.loads(pme_out.getvalue())
    assert pme_summary["bound_count"] == 2
    assert pme_summary["reconcile_queued"] is True

    # Add a brand-new active member to PME to verify member sync resumes right after dispute clears!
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

    # Step 3: Next tenant_agent command poll clears all disputes, stamps channel_id & organisation_id,
    # and resumes member + call enforcement!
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
    ) in guard.enforce().removed

    assert (
        Channel.objects.filter(
            workspace__in=[comm_ws, pme_ws], room_state=Channel.RoomState.READY
        ).count()
        == 20
    )

    # Step 4: Subsequent `reapply --strict` exits 0 with failed_channels=0, and re-running
    # `bind_legacy_matrix_rooms` is a zero-write idempotent no-op!
    assert daemon.main(["tenant_agent", "reapply"]) == 0
    assert daemon.main(["tenant_agent", "reapply", "--strict"]) == 0

    idem_out = io.StringIO()
    call_command(
        "bind_legacy_matrix_rooms",
        "--organisation",
        "community",
        "--bindings-file",
        str(bindings_file),
        stdout=idem_out,
    )
    idem_summary = json.loads(idem_out.getvalue())
    assert idem_summary["bound_count"] == 0
    assert idem_summary["already_bound_count"] == 18
    assert idem_summary["reconcile_queued"] is False


def test_bind_legacy_matrix_rooms_refuses_conflicts_foreign_channels_and_bad_synapse_state(
    tmp_path: Path, settings: Any, monkeypatch: pytest.MonkeyPatch
) -> None:
    comm, comm_ws, pme_org, pme_ws, _ = _create_community_and_shared_pme(settings, monkeypatch)
    comm_ch = Channel.objects.filter(workspace=comm_ws).order_by("id").first()
    pme_channels = list(Channel.objects.filter(workspace=pme_ws).order_by("id"))
    pme_ch, pme_second = pme_channels[0], pme_channels[1]
    assert comm_ch is not None

    # 1) Refuses foreign workspace channel_id under --organisation community
    with pytest.raises(CommandError, match="do not belong to organisation"):
        call_command(
            "bind_legacy_matrix_rooms",
            "--organisation",
            "community",
            "--channel",
            f"{pme_ch.id}=!pmeRoomV12Id",
        )

    # 2) Refuses malformed Matrix room ID and --discover-from-synapse + explicit --channel mix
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

    # 3) Refuses deleted channels so engine deleted-room closure is never bypassed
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

    # Bind comm_ch cleanly first
    call_command(
        "bind_legacy_matrix_rooms",
        "--organisation",
        "community",
        "--channel",
        f"{comm_ch.id}=!commOwnedRoom1",
    )
    comm_ch.refresh_from_db()
    assert comm_ch.matrix_room_id == "!commOwnedRoom1"

    # 4) Refuses conflicting non-empty Channel.matrix_room_id on the same channel
    with pytest.raises(CommandError, match="conflicting matrix_room_id"):
        call_command(
            "bind_legacy_matrix_rooms",
            "--organisation",
            "community",
            "--channel",
            f"{comm_ch.id}=!differentRoom2",
        )

    # 5) Refuses cross-workspace duplicate matrix_room_id
    with pytest.raises(CommandError, match="already bound to another channel"):
        call_command(
            "bind_legacy_matrix_rooms",
            "--organisation",
            pme_org.slug,
            "--channel",
            f"{pme_ch.id}=!commOwnedRoom1",
        )

    # 6) Refuses partner-side PartnerChannelAgreement conflict (when target is partner_channel_id)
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

    # 7) Exercises _build_synapse_client token-file construction & refuses redacted Synapse policy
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


def test_phase1_removal_and_cross_alias_refusal_on_pre_v12_policy_without_channel_id(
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
    state.keep_channel_fingerprints({}, scope_id=scope)

    # Without Core matrix_room_id, Phase 1 removal (dropping BOB) refuses to kick or rewrite state!
    unbound_removal = {
        **agent_fixtures.channel_set(
            2,
            agent_fixtures.channel(first_cid, members=[ALICE], archived=True),
            agent_fixtures.channel(second_cid, kind="audio", members=[ALICE]),
        ),
        "organisation_id": scope,
        "shared_realm": True,
    }
    failed = handlers.handle(CHANNEL_KIND, unbound_removal)
    assert failed.status == "failed"
    assert set(failed.artefacts["failed_channel_ids"]) == {first_cid, second_cid}
    assert agent_fixtures.mx(BOB) in homeserver.joined(first_cid)

    # Rebinding first_cid's alias to second_room while Core binds first_cid -> first_room is refused!
    homeserver.aliases[f"#kodera-ch-{first_cid}:{agent_fixtures.SERVER}"] = second_room
    wrong_alias = {
        **agent_fixtures.channel_set(
            3,
            agent_fixtures.channel(
                first_cid,
                members=[ALICE],
                archived=True,
                matrix_room_id=first_room,
            ),
            agent_fixtures.channel(
                second_cid,
                kind="audio",
                members=[ALICE],
                matrix_room_id=second_room,
            ),
        ),
        "organisation_id": scope,
        "shared_realm": True,
    }
    alias_failed = handlers.handle(CHANNEL_KIND, wrong_alias)
    assert alias_failed.status == "failed"
    assert alias_failed.artefacts["failed_channel_ids"] == [first_cid]

    # Restoring canonical alias allows Core binding to repair policy, kick BOB, and clear dispute!
    homeserver.aliases[f"#kodera-ch-{first_cid}:{agent_fixtures.SERVER}"] = first_room
    repaired = handlers.handle(
        CHANNEL_KIND,
        {**wrong_alias, "revision": 4},
    )
    assert repaired.status == "succeeded"
    assert agent_fixtures.mx(BOB) not in homeserver.joined(first_cid)
    assert homeserver.rooms[first_room]["state"][(POLICY, "")]["channel_id"] == first_cid
    assert homeserver.rooms[first_room]["state"][(POLICY, "")]["organisation_id"] == scope
    assert state.disputed_rooms(scope_id=scope) == set()
    assert state.channel_disputes(scope_id=scope) == {}

    # Agent-level refusal holds when policy version is boolean True or policy is redacted ({}),
    # or when an unscoped Community channel's alias differs from its Core binding!
    homeserver.rooms[first_room]["state"][(POLICY, "")] = {"version": True, "kind": "text"}
    state.keep_channel_fingerprints({}, scope_id=scope)
    bool_ver_out = handlers.handle(CHANNEL_KIND, {**wrong_alias, "revision": 5})
    assert bool_ver_out.status == "failed"
    assert bool_ver_out.artefacts["failed_channel_ids"] == [first_cid]

    homeserver.rooms[first_room]["state"][(POLICY, "")] = {}
    state.keep_channel_fingerprints({}, scope_id=scope)
    redacted_out = handlers.handle(CHANNEL_KIND, {**wrong_alias, "revision": 6})
    assert redacted_out.status == "failed"
    assert redacted_out.artefacts["failed_channel_ids"] == [first_cid]

    # Unscoped host channel with Core binding but wrong alias also fails closed
    unscoped_cid = str(uuid4())
    unscoped_init = agent_fixtures.channel_set(
        1, agent_fixtures.channel(unscoped_cid, members=[ALICE])
    )
    assert handlers.handle(CHANNEL_KIND, unscoped_init).status == "succeeded"
    unscoped_room = state.channel_rooms()[unscoped_cid]
    homeserver.rooms[unscoped_room]["state"][(POLICY, "")].pop("channel_id", None)
    state.keep_channel_fingerprints({})
    homeserver.aliases[f"#kodera-ch-{unscoped_cid}:{agent_fixtures.SERVER}"] = second_room
    unscoped_bad_alias = agent_fixtures.channel_set(
        2,
        agent_fixtures.channel(unscoped_cid, members=[ALICE], matrix_room_id=unscoped_room),
    )
    assert handlers.handle(CHANNEL_KIND, unscoped_bad_alias).status == "failed"
