"""Whole-workspace qualification, restart ordering and deleted-room recovery boundaries."""

import json
from uuid import uuid4

import pytest
import test_tenant_agent_channels as agent
from django.db import transaction
from test_h2_3_governance import governed as governed, world as world
from test_intake_writer_role import acting_as
from test_workspace_lifecycle_round4 import workspace
from test_workspace_lifecycle_round5 import serialized_own_channel_command
from test_workspace_lifecycle_round8 import deliver, report_http
from test_workspace_lifecycle_round10 import api_writer as api_writer

from apps.engine_intents import services
from apps.engine_intents.channel_sets import emit_channel_set
from apps.identity.models import Identity, User
from apps.workspaces import bridges
from apps.workspaces.models import Channel, SingleChannelGuestGrant

pytestmark = pytest.mark.django_db(transaction=True)
V12_ROOM = "!Nhcu5BS-UMnFX7hBVfVSoXiD7OgH6iRT-xyIuqDnpYQ"


def test_domainless_guest_grant_reaches_emitter_and_agent(governed, tmp_path):
    from datetime import timedelta

    from django.utils import timezone

    world, _, channels = governed
    org, ws, _, tokens = world
    channel = channels[0]
    channel.matrix_room_id = V12_ROOM
    channel.save(update_fields=["matrix_room_id"])
    user = User.objects.create(email="v12-guest@example.test")
    guest = Identity.objects.create(
        user=user,
        organisation=org,
        issuer=org.issuer,
        realm=org.realm,
        subject="guest",
        email=user.email,
    )
    result = bridges.grant_guest(
        verified=tokens[0],
        organisation_id=org.id,
        body={
            "guestIdentityId": str(guest.id),
            "channelId": str(channel.id),
            "matrixUserId": "@guest:local.example.org",
            "matrixRoomId": V12_ROOM,
            "expiresAt": (timezone.now() + timedelta(hours=1)).isoformat(),
        },
        request_id=str(uuid4()),
    )
    assert SingleChannelGuestGrant.objects.get(pk=result["id"]).matrix_room_id == V12_ROOM
    _, token = services.issue_credential(organisation_id=org.id)
    command = deliver(org, token)
    entry = next(c for c in command["payload"]["channels"] if c["channel_id"] == str(channel.id))
    assert entry["guest_grants"] == [{"user_id": "@guest:local.example.org", "room_id": V12_ROOM}]
    assert agent.parse(command["payload"]) is not None


@pytest.mark.parametrize("bound", [False, True])
def test_domainless_partner_proposal_requires_own_durable_binding(governed, bound):
    world, peer, channels = governed
    if bound:
        Channel.objects.filter(pk=channels[0].id).update(matrix_room_id=V12_ROOM)
    body = {
        "partnerOrganisationId": str(peer.id),
        "channelId": str(channels[0].id),
        "partnerChannelId": str(channels[1].id),
        "localHomeserver": "local.example.org",
        "partnerHomeserver": "peer.example.org",
        "matrixRoomId": V12_ROOM,
        "historyDisclosureAccepted": True,
    }
    if not bound:
        with pytest.raises(bridges.RefusalError):
            bridges.propose(
                verified=world[3][0],
                organisation_id=world[0].id,
                body=body,
                request_id=str(uuid4()),
            )
    else:
        result = bridges.propose(
            verified=world[3][0], organisation_id=world[0].id, body=body, request_id=str(uuid4())
        )
        assert result["matrixRoomId"] == V12_ROOM


def test_restart_reconciles_before_legacy_access_or_roster_enforcement(tmp_path, monkeypatch):
    handlers, homeserver, _, state = agent.build(tmp_path)
    assert (
        handlers.handle(agent.CHANNEL_KIND, agent.channel_set(1, agent.channel())).status
        == "succeeded"
    )
    org_id = str(uuid4())
    scoped = {
        **agent.channel_set(2, agent.channel(members=[agent.ALICE])),
        "organisation_id": org_id,
        "shared_realm": True,
        "dedicated_agent": True,
    }
    destination = tmp_path / "orgs" / org_id / "channel_set.json"
    destination.parent.mkdir(parents=True)
    destination.write_text(json.dumps(scoped))
    observed = []
    original = handlers.apply_channels

    def apply(stored, **kwargs):
        observed.append(stored)
        return original(stored, **kwargs)

    monkeypatch.setattr(handlers, "apply_channels", apply)
    original_apply = handlers.apply

    def members(*args, **kwargs):
        assert state.channel_set() is None, "roster enforcement must follow migration too"
        return original_apply(*args, **kwargs)

    monkeypatch.setattr(handlers, "apply", members)
    handlers.reapply()
    assert [entry["revision"] for entry in observed] == [2]
    assert state.channel_set() is None
    assert agent.mx(agent.BOB) not in homeserver.joined(agent.TEXT)


def test_unprovisioned_deleted_channels_do_not_fail_and_paginate(tmp_path, api_writer):
    from apps.workspaces.channel_sets import legacy_deleted_channel_ids

    org, ws, _, _ = workspace("r11-recovery")
    current = Channel.objects.create(workspace=ws, name="Current", kind="text", position=0)
    deleted = [
        Channel(workspace=ws, name=f"Deleted {i}", kind="text", position=i + 1, lifecycle="deleted")
        for i in range(51)
    ]
    Channel.objects.bulk_create(deleted)
    _, token = serialized_own_channel_command(org, current)
    command = deliver(org, token)
    first = set(command["payload"]["legacy_deleted_channel_ids"])
    assert len(first) == 50
    handlers, _, _, _ = agent.build(tmp_path)
    outcome = handlers.handle(agent.CHANNEL_KIND, command["payload"])
    assert outcome.status == "succeeded"
    assert set(outcome.artefacts["checked_deleted_channel_ids"]) == first
    with acting_as(api_writer):
        report_http(command, token, outcome)
    remaining = legacy_deleted_channel_ids(organisation_id=org.id)
    assert len(remaining) == 50
    unchecked = set(str(c.id) for c in deleted) - first
    assert remaining[0] in unchecked
    with transaction.atomic():
        emit_channel_set(
            organisation_id=org.id,
            reason="test",
            all_members=[],
            channels=[agent.channel(channel_id=str(current.id), members=[])],
        )
    command = deliver(org, token)
    assert command["payload"]["legacy_deleted_channel_ids"] == remaining
    with acting_as(api_writer):
        report_http(command, token, handlers.handle(agent.CHANNEL_KIND, command["payload"]))
    assert not Channel.objects.filter(
        pk__in=[c.id for c in deleted], legacy_room_checked_at__isnull=True
    ).exists()
    # Missing aliases stay eligible for later recovery, behind less recently checked rows.
    assert legacy_deleted_channel_ids(organisation_id=org.id)[0] in first - set(remaining)
    current.refresh_from_db()
    assert current.room_state == "ready"


def test_deleted_binding_conflict_rejected_under_workspace_lock(monkeypatch):
    from apps.workspaces import channel_sets

    org, ws, _, _ = workspace("r11-conflict")
    removed = Channel.objects.create(
        workspace=ws, name="Deleted", kind="text", position=0, lifecycle="deleted"
    )
    original = channel_sets.lock_workspace
    locks = []

    def lock(organisation_id):
        result = original(organisation_id)
        locks.append(result)
        Channel.objects.filter(pk=removed.id).update(matrix_room_id="!winner:example.test")
        return result

    monkeypatch.setattr(channel_sets, "lock_workspace", lock)
    with pytest.raises(ValueError), transaction.atomic():
        channel_sets.apply_result(
            organisation_id=org.id,
            revision=1,
            ready={},
            failed=[],
            notices_posted=[],
            deleted_channel_rooms={str(removed.id): "!loser:example.test"},
        )
    assert locks == [ws.id]


@pytest.mark.parametrize(
    "artefacts",
    [
        {"deleted_channel_rooms": {agent.TEXT: V12_ROOM}},
        {"checked_deleted_channel_ids": [agent.TEXT]},
    ],
)
def test_recovery_requires_an_existing_locked_workspace(monkeypatch, artefacts):
    from apps.workspaces import channel_sets

    monkeypatch.setattr(channel_sets, "lock_workspace", lambda organisation_id: None)
    with pytest.raises(ValueError, match="workspace"), transaction.atomic():
        channel_sets.apply_result(
            organisation_id=uuid4(),
            revision=1,
            ready={},
            failed=[],
            notices_posted=[],
            **artefacts,
        )


def test_forward_upgrade_from_recorded_legacy_constraint_and_0024_roundtrip(governed, tmp_path):
    from django.db import DatabaseError, connection
    from django.db.migrations.executor import MigrationExecutor

    target_0024 = ("workspaces", "0024_matrix_v12_room_id_guards")
    previous = ("workspaces", "0023_channel_matrix_room_binding")
    leaf_targets = list(MigrationExecutor(connection).loader.graph.leaf_nodes())
    channel = governed[2][0]
    try:
        MigrationExecutor(connection).migrate([previous])
        # Emulate a database where the earlier 0023 was already recorded as applied.
        with transaction.atomic(), connection.cursor() as cursor:
            cursor.execute("SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s'")
            cursor.execute(
                "ALTER TABLE workspaces_channel DROP CONSTRAINT channel_matrix_room_id_valid"
            )
            cursor.execute(
                "ALTER TABLE workspaces_channel ADD CONSTRAINT channel_matrix_room_id_valid CHECK (matrix_room_id='' OR matrix_room_id ~ '^![^[:space:]:]+:[a-z0-9.-]+$')"
            )
        with pytest.raises(DatabaseError), transaction.atomic():
            Channel.objects.filter(pk=channel.id).update(matrix_room_id=V12_ROOM)
        MigrationExecutor(connection).migrate([target_0024])
        MigrationExecutor(connection).migrate(leaf_targets)
        test_domainless_guest_grant_reaches_emitter_and_agent(governed, tmp_path)
        MigrationExecutor(connection).migrate(
            [("workspaces", "0022_custom_emojis_scheduled_messages_and_labs")]
        )
        MigrationExecutor(connection).migrate([target_0024])
        Channel.objects.filter(pk=channel.id).update(matrix_room_id=V12_ROOM)
    finally:
        MigrationExecutor(connection).migrate(leaf_targets)


@pytest.mark.parametrize("identical", [False, True])
def test_concurrent_deleted_room_reports_require_identical_winner(identical):
    from concurrent.futures import ThreadPoolExecutor
    from threading import Barrier

    from django.db import connections

    from apps.engine_intents.models import EngineCommand

    org, ws, _, _ = workspace("r11-concurrent")
    channel = Channel.objects.create(workspace=ws, name="Live", kind="text", position=0)
    removed = Channel.objects.create(
        workspace=ws, name="Deleted", kind="text", position=1, lifecycle="deleted"
    )
    _, token = serialized_own_channel_command(org, channel)
    first = deliver(org, token)
    with transaction.atomic():
        emit_channel_set(
            organisation_id=org.id,
            reason="test",
            all_members=[],
            channels=[agent.channel(channel_id=str(channel.id), members=[])],
        )
    second = deliver(org, token)
    EngineCommand.objects.filter(pk=first["command_id"]).update(state="dispatched")
    barrier = Barrier(2)

    def report(command, room):
        try:
            credential = services.authenticate(token)
            barrier.wait(timeout=10)
            try:
                services.report(
                    credential,
                    command["command_id"],
                    {
                        "status": "succeeded",
                        "artefacts": {
                            "deleted_channel_rooms": {str(removed.id): room},
                        },
                    },
                )
                return room
            except services.InvalidResultError:
                return None
        finally:
            connections.close_all()

    rooms = ["!first:example.test", "!first:example.test" if identical else "!second:example.test"]
    with ThreadPoolExecutor(max_workers=2) as pool:
        futures = [
            pool.submit(report, command, room)
            for command, room in zip((first, second), rooms, strict=True)
        ]
        results = [future.result(timeout=20) for future in futures]
    accepted = [room for room in results if room]
    assert len(accepted) == (2 if identical else 1)
    removed.refresh_from_db()
    assert set(accepted) == {removed.matrix_room_id}
    assert EngineCommand.objects.filter(
        pk__in=[first["command_id"], second["command_id"]], state="succeeded"
    ).count() == len(accepted)
