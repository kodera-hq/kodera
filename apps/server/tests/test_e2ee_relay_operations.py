"""Core's durable commit and claim outcomes, read back by the operation's own key."""

import hashlib
import json
import os
from uuid import UUID, uuid4

import pytest
from customer_http_fixtures import configure, http_signer as http_signer, token, trust_entry
from django.db import IntegrityError, connection, transaction
from django.test import Client
from test_access_tokens import frozen_clock as frozen_clock
from test_core_erasure import operator
from test_e2ee_relay import b64, relay as relay
from test_intake_writer_role import acting_as, refused
from workspace_safety.test_moderation import world as world

from apps.confidential.models import DeviceVerificationBundle, KeyBackupArchive, RelayOperation
from apps.confidential.services import count_residual_confidential_for_user
from apps.e2ee import services
from apps.e2ee.models import Envelope, KeyPackage, Room
from apps.orgs.erasure_services import begin_erasure, database_now, purge_core
from core.db.api_writer_role import grant_statements
from core.idempotency.models import IdempotencyRecord

pytestmark = pytest.mark.django_db(transaction=True)


def call(relay, name, index, body, key=None):
    """One recorded operation, as the HTTP layer calls it with the request's Idempotency-Key."""
    org, _, _, tokens, _, devices, room, signed = relay
    statement = {"claim_package": "claim-key-package", "commit_epoch": "commit-epoch"}[name]
    value = signed(index, statement, {"deviceId": str(devices[index]), **body}, room)
    return getattr(services, name)(
        verified=tokens[index],
        organisation_id=org.id,
        room_id=room,
        body=value,
        request_id=str(uuid4()),
        operation_key=key or "",
    )


def publish(relay, index):
    org, _, _, tokens, _, devices, _, signed = relay
    services.publish_package(
        verified=tokens[index],
        organisation_id=org.id,
        body=signed(
            index,
            "publish-key-package",
            {"deviceId": str(devices[index]), "keyPackage": b64(os.urandom(48))},
        ),
        request_id=str(uuid4()),
    )


def claim(relay, target, *, index=0, key=None, epoch=None):
    body = {"targetDeviceId": str(relay[5][target])}
    if epoch is not None:
        body["epoch"] = epoch
    return call(relay, "claim_package", index, body, key)


def commit(relay, roster, *, index=0, epoch=0, key=None, ciphertext=None, welcome=True):
    body = {
        "epoch": epoch,
        "deviceIds": [str(relay[5][item]) for item in roster],
        "ciphertext": b64(ciphertext or os.urandom(32)),
    }
    if welcome:
        body["welcome"] = b64(os.urandom(32))
    return call(relay, "commit_epoch", index, body, key)


def outcome(relay, operation, epoch, *, index=0, device=None):
    return services.read_operation(
        verified=relay[3][index],
        organisation_id=relay[0].id,
        room_id=relay[6],
        operation_id=UUID(str(operation)),
        device_id=str(device if device is not None else relay[5][index]),
        epoch=epoch,
    )


def refusal(callable_, *args, **kwargs):
    with pytest.raises(services.RefusalError) as failure:
        callable_(*args, **kwargs)
    return failure.value.status, failure.value.kind


def test_accepted_commit_is_answered_again_after_the_room_moved_on(relay):
    publish(relay, 2)
    claim(relay, 2)
    key, ciphertext = str(uuid4()), os.urandom(32)
    body = {
        "epoch": 0,
        "deviceIds": [str(relay[5][0]), str(relay[5][2])],
        "ciphertext": b64(ciphertext),
        "welcome": b64(os.urandom(32)),
    }
    first = call(relay, "commit_epoch", 0, body, key)
    assert first["epoch"] == 1
    # The room advances: a fresh execution of the same body would now be an epoch conflict.
    commit(relay, [0, 2], epoch=1, welcome=False)
    envelopes = Envelope.objects.count()
    again = call(relay, "commit_epoch", 0, body, key)
    assert again["epoch"] == 1 and again["commitSequence"] == first["commitSequence"]
    assert again["commitEnvelopeId"] == first["commitEnvelopeId"]
    assert again["deviceIds"] == first["deviceIds"]
    assert Envelope.objects.count() == envelopes
    answer = outcome(relay, key, 0)
    assert answer == {
        "idempotencyKey": key,
        "roomEpoch": 2,
        "outcome": "accepted",
        "operation": "commit",
        "epoch": 1,
        "commitSequence": first["commitSequence"],
        "commitSha256": hashlib.sha256(ciphertext).hexdigest(),
    }


def test_recorded_refusal_is_final_and_fences_a_late_copy(relay):
    publish(relay, 2)
    key = str(uuid4())
    body = {
        "epoch": 0,
        "deviceIds": [str(relay[5][0]), str(relay[5][2])],
        "ciphertext": b64(os.urandom(32)),
        "welcome": b64(os.urandom(32)),
    }
    # No claim for the added device: Core refuses, and records that refusal.
    assert refusal(call, relay, "commit_epoch", 0, body, key) == (409, None)
    row = RelayOperation.objects.get(operation_id=key)
    assert (row.outcome, row.refusal_status, row.base_epoch) == ("refused", 409, 0)
    assert outcome(relay, key, 0) == {
        "idempotencyKey": key,
        "roomEpoch": 0,
        "outcome": "refused",
        "operation": "commit",
        "reason": "refused",
        "status": 409,
    }
    # The claim that was missing arrives: a late copy of the refused operation stays refused.
    claim(relay, 2)
    assert refusal(call, relay, "commit_epoch", 0, body, key) == (409, None)
    assert not Envelope.objects.filter(kind="commit").exists()
    assert Room.objects.get(pk=relay[6]).epoch == 0
    # A new operation, under a new key, is decided on its own.
    assert commit(relay, [0, 2], key=str(uuid4()))["epoch"] == 1


def test_unknown_until_the_room_passes_the_epoch_then_superseded(relay):
    never = str(uuid4())
    assert outcome(relay, never, 0) == {
        "idempotencyKey": never,
        "roomEpoch": 0,
        "outcome": "unknown",
        "operation": None,
    }
    publish(relay, 2)
    claim(relay, 2)
    commit(relay, [0, 2], key=str(uuid4()))
    assert outcome(relay, never, 0)["outcome"] == "refused"
    assert outcome(relay, never, 0)["reason"] == "superseded"
    assert outcome(relay, never, 1)["outcome"] == "unknown"
    # Superseded is final: Core refuses the operation's stale epoch under the same lock.
    assert refusal(commit, relay, [0], epoch=0, key=never, welcome=False)[0] == 409
    assert outcome(relay, never, 0)["reason"] == "refused"


def test_lost_post_reads_unknown_then_the_same_key_is_decided_by_core(relay):
    # The client's first POST never reached Core: nothing is recorded and the room is still at
    # the operation's epoch, so the outcome is unknown. Publishing again under the same key is
    # the recovery, and Core's answer to it is final.
    publish(relay, 2)
    claim(relay, 2)
    key = str(uuid4())
    assert outcome(relay, key, 0)["outcome"] == "unknown"
    assert commit(relay, [0, 2], key=key)["epoch"] == 1
    assert outcome(relay, key, 0)["outcome"] == "accepted"


def test_unrecorded_commit_is_adopted_by_its_signed_body_and_never_called_superseded(relay):
    publish(relay, 2)
    claim(relay, 2)
    body = {
        "epoch": 0,
        "deviceIds": [str(relay[5][0]), str(relay[5][2])],
        "ciphertext": b64(os.urandom(32)),
        "welcome": b64(os.urandom(32)),
    }
    # Accepted before outcomes were recorded: no key reached the service.
    legacy = call(relay, "commit_epoch", 0, body)
    assert not RelayOperation.objects.exists()
    key = str(uuid4())
    # The room passed epoch 0, but this device's own unrecorded commit for epoch 1 exists.
    assert outcome(relay, key, 0)["outcome"] == "unknown"
    adopted = call(relay, "commit_epoch", 0, body, key)
    assert adopted["commitSequence"] == legacy["commitSequence"]
    assert adopted["deviceIds"] == legacy["deviceIds"]
    assert Envelope.objects.filter(kind="commit").count() == 1
    assert outcome(relay, key, 0)["outcome"] == "accepted"
    # Once recorded, another unknown key for that epoch is superseded again.
    assert outcome(relay, uuid4(), 0)["reason"] == "superseded"


def test_claim_is_answered_again_for_its_device_and_conflicts_for_another(relay):
    # Admin 1 joins the room first, so two admins' devices can claim at epoch 1.
    publish(relay, 1)
    claim(relay, 1)
    commit(relay, [0, 1])
    publish(relay, 2)
    first_key, second_key = str(uuid4()), str(uuid4())
    first = claim(relay, 2, key=first_key)
    # The key was lost: the same device's claim under a new key gets the same KeyPackage.
    second = claim(relay, 2, key=second_key)
    assert second == first
    assert KeyPackage.objects.filter(claimed_at__isnull=False, device_id=relay[5][2]).count() == 1
    for key in (first_key, second_key):
        answer = outcome(relay, key, 1)
        assert answer["outcome"] == "accepted" and answer["operation"] == "claim"
        assert answer["keyPackageId"] == first["keyPackageId"]
        assert answer["targetDeviceId"] == str(relay[5][2]) and answer["epoch"] == 1
    # Another admin's device cannot take over that claim.
    other = str(uuid4())
    assert refusal(claim, relay, 2, index=1, key=other) == (409, None)
    assert outcome(relay, other, 1, index=1)["reason"] == "refused"
    # Admin 0's operation is not admin 1's to read: the same answer as an unknown identifier.
    assert outcome(relay, first_key, 1, index=1) == outcome(relay, uuid4(), 1, index=1) | {
        "idempotencyKey": first_key
    }


def test_refused_commit_leaves_the_accepted_claim_in_force(relay):
    publish(relay, 2)
    claim_key = str(uuid4())
    claimed = claim(relay, 2, key=claim_key)
    # The commit omits the committer itself and is refused for good.
    assert refusal(commit, relay, [2], key=str(uuid4()))[0] == 422
    assert outcome(relay, claim_key, 0)["outcome"] == "accepted"
    assert claim(relay, 2, key=claim_key) == claimed
    assert commit(relay, [0, 2], key=str(uuid4()))["epoch"] == 1


def test_one_key_never_names_two_operations(relay):
    publish(relay, 2)
    key = str(uuid4())
    claim(relay, 2, key=key)
    assert refusal(commit, relay, [0, 2], key=key) == (409, None)
    assert not Envelope.objects.filter(kind="commit").exists()
    assert outcome(relay, key, 0)["operation"] == "claim"


def test_non_uuid_keys_are_executed_but_not_recorded(relay):
    publish(relay, 2)
    claim(relay, 2, key="not-a-uuid")
    commit(relay, [0, 2], key="not-a-uuid")
    assert not RelayOperation.objects.exists()


def test_reads_are_bound_to_the_callers_own_device(relay):
    publish(relay, 2)
    claim(relay, 2)
    key = str(uuid4())
    commit(relay, [0, 2], key=key)
    # Member 2 is a participant: reading another device's operation is the same as unknown.
    foreign = outcome(relay, key, 1, index=2)
    never = outcome(relay, uuid4(), 1, index=2)
    assert foreign == never | {"idempotencyKey": key}
    assert foreign["outcome"] == "unknown"
    # deviceId must be the caller's own device: another member's device and a device that
    # does not exist are refused alike, before anything is looked up.
    assert refusal(outcome, relay, key, 0, index=2, device=relay[5][0]) == (404, None)
    assert refusal(outcome, relay, key, 0, index=2, device=uuid4()) == (404, None)
    # Another device of the same organisation that is not in the room is refused too.
    assert refusal(outcome, relay, key, 0, index=3)[0] in {403, 404}
    # Another organisation's caller cannot reach the room.
    with pytest.raises(services.RefusalError):
        services.read_operation(
            verified=relay[3][0],
            organisation_id=uuid4(),
            room_id=relay[6],
            operation_id=UUID(key),
            device_id=str(relay[5][0]),
            epoch=0,
        )
    assert refusal(outcome, relay, key, -1)[0] == 422


def test_an_operation_belongs_to_its_room(relay):
    """The same device's operation is unknown in another room and cannot be replayed there."""
    org, workspace, _, tokens, _, devices, room, signed = relay
    from apps.workspaces.models import Channel

    channel = Channel.objects.create(
        workspace=workspace,
        kind="text",
        name="Second",
        position=1,
        lifecycle="active",
        room_state="ready",
        is_confidential=True,
    )
    second = UUID(
        services.create_room(
            verified=tokens[0],
            organisation_id=org.id,
            body=signed(
                0,
                "create-room",
                {
                    "deviceId": str(devices[0]),
                    "channelId": str(channel.id),
                    "algorithm": "io.kodera.mls.v1",
                },
            ),
            request_id=str(uuid4()),
        )["roomId"]
    )
    publish(relay, 2)
    key = str(uuid4())
    claim(relay, 2, key=key)
    elsewhere = services.read_operation(
        verified=tokens[0],
        organisation_id=org.id,
        room_id=second,
        operation_id=UUID(key),
        device_id=str(devices[0]),
        epoch=0,
    )
    assert elsewhere["outcome"] == "unknown"
    with pytest.raises(services.RefusalError) as failure:
        services.claim_package(
            verified=tokens[0],
            organisation_id=org.id,
            room_id=second,
            body=signed(
                0,
                "claim-key-package",
                {"deviceId": str(devices[0]), "targetDeviceId": str(devices[2])},
                second,
            ),
            request_id=str(uuid4()),
            operation_key=key,
        )
    assert failure.value.status == 409
    assert RelayOperation.objects.count() == 1


# HTTP, under the real API writer role.


@pytest.fixture
def http(world, http_signer, frozen_clock, settings):
    settings.ROOT_URLCONF = "apps.e2ee.api.urls"
    settings.KODERA_E2EE_RELAY_ENABLED = True
    org, _, _, tokens = world
    configure(settings, [trust_entry(http_signer, org.issuer)])
    settings.KODERA_CONSOLE_CLIENT_ID = "synthetic-console"
    return Client(HTTP_HOST="127.0.0.1"), [
        token(http_signer, org.issuer, subject=item.subject, email_verified=True) for item in tokens
    ]


@pytest.fixture
def writer():
    role = "relay_operation_writer_" + uuid4().hex[:12]
    with connection.cursor() as cursor:
        cursor.execute(f'CREATE ROLE "{role}" NOLOGIN NOINHERIT')
        for statement in grant_statements(role):
            cursor.execute(statement)
    try:
        yield role
    finally:
        with connection.cursor() as cursor:
            cursor.execute("RESET ROLE")
            cursor.execute(f'DROP OWNED BY "{role}"')
            cursor.execute(f'DROP ROLE "{role}"')


def url(relay, suffix):
    return f"/api/v1/organisations/{relay[0].id}/confidential/rooms/{relay[6]}/" + suffix


def post(relay, http, statement, suffix, body, *, index=0, key):
    signed = relay[7](index, statement, {"deviceId": str(relay[5][index]), **body}, relay[6])
    return http[0].post(
        url(relay, suffix),
        data=json.dumps(signed),
        content_type="application/json",
        HTTP_AUTHORIZATION="Bearer " + http[1][index],
        HTTP_IDEMPOTENCY_KEY=key,
    )


def get(relay, http, key, query, *, index=0):
    return http[0].get(
        url(relay, f"operations/{key}"), query, HTTP_AUTHORIZATION="Bearer " + http[1][index]
    )


def test_http_outcome_survives_the_replay_window_under_the_writer_role(relay, http, writer):
    publish(relay, 2)
    owner = str(relay[5][0])
    claim_key, commit_key = str(uuid4()), str(uuid4())
    body = {
        "epoch": 0,
        "deviceIds": [owner, str(relay[5][2])],
        "ciphertext": b64(os.urandom(32)),
        "welcome": b64(os.urandom(32)),
    }
    with acting_as(writer):
        claimed = post(
            relay,
            http,
            "claim-key-package",
            "key-packages/claims",
            {"targetDeviceId": str(relay[5][2]), "epoch": 0},
            key=claim_key,
        )
        assert claimed.status_code == 200, claimed.content
        committed = post(relay, http, "commit-epoch", "commits", body, key=commit_key)
        assert committed.status_code == 201, committed.content
        read = get(relay, http, commit_key, {"deviceId": owner, "epoch": "0"})
        assert read.status_code == 200, read.content
        assert read["Cache-Control"] == "no-store"
        assert read.json()["outcome"] == "accepted"
        assert read.json()["commitSequence"] == committed.json()["commitSequence"]
        refused_key = str(uuid4())
        late = post(relay, http, "commit-epoch", "commits", body | {"epoch": 1}, key=refused_key)
        assert late.status_code == 422
        assert (
            get(relay, http, refused_key, {"deviceId": owner, "epoch": "1"}).json()["reason"]
            == "refused"
        )
    # The 24-hour replay entries expire; Core still answers the accepted commit, not 409.
    IdempotencyRecord.objects.all().delete()
    with acting_as(writer):
        again = post(relay, http, "commit-epoch", "commits", body, key=commit_key)
        assert again.status_code == 201, again.content
        assert "Idempotency-Replayed" not in again
        assert again.json()["commitSequence"] == committed.json()["commitSequence"]
        assert Envelope.objects.filter(kind="commit").count() == 1


def test_http_read_refuses_another_device_like_a_missing_one(relay, http):
    publish(relay, 2)
    claim(relay, 2)
    key = str(uuid4())
    commit(relay, [0, 2], key=key)
    peer = str(relay[5][2])
    foreign = get(relay, http, key, {"deviceId": str(relay[5][0]), "epoch": "1"}, index=2)
    missing = get(relay, http, key, {"deviceId": str(uuid4()), "epoch": "1"}, index=2)
    assert foreign.status_code == missing.status_code == 404
    assert foreign["Content-Type"] == missing["Content-Type"] == "application/problem+json"
    strip = lambda response: {  # noqa: E731
        k: v for k, v in response.json().items() if k not in {"instance", "request_id"}
    }
    assert strip(foreign) == strip(missing)
    other = get(relay, http, key, {"deviceId": peer, "epoch": "1"}, index=2).json()
    never = get(relay, http, uuid4(), {"deviceId": peer, "epoch": "1"}, index=2).json()
    assert other == never | {"idempotencyKey": key}
    for query in (
        {"deviceId": peer},
        {"deviceId": peer, "epoch": "-1"},
        {"deviceId": peer, "epoch": "1", "after": "0"},
        {"deviceId": peer, "epoch": ["1", "2"]},
    ):
        assert get(relay, http, key, query, index=2).status_code == 422, query
    assert (
        http[0]
        .get(
            url(relay, "operations/not-a-uuid"),
            {"deviceId": peer, "epoch": "1"},
            HTTP_AUTHORIZATION="Bearer " + http[1][2],
        )
        .status_code
        == 404
    )
    response = http[0].post(
        url(relay, f"operations/{key}"), HTTP_AUTHORIZATION="Bearer " + http[1][2]
    )
    assert response.status_code == 405 and response["Allow"] == "GET"
    assert get(relay, http, key, {"deviceId": peer, "epoch": "1"}, index=2).status_code == 200
    unauthenticated = http[0].get(url(relay, f"operations/{key}"), {"deviceId": peer, "epoch": "1"})
    assert unauthenticated.status_code == 401


# Storage boundaries.


def test_records_are_immutable_and_scoped_and_erased_with_the_organisation(relay, writer):
    publish(relay, 2)
    claim(relay, 2, key=str(uuid4()))
    commit(relay, [0, 2], key=str(uuid4()))
    assert refusal(commit, relay, [0], epoch=0, key=str(uuid4()), welcome=False)[0] == 409
    assert RelayOperation.objects.count() == 3
    with acting_as(writer):
        assert refused("DELETE FROM confidential_relayoperation") == "42501"
        assert refused("UPDATE confidential_relayoperation SET base_epoch=base_epoch") == "42501"
    for sql in (
        "UPDATE confidential_relayoperation SET base_epoch=base_epoch+1",
        "DELETE FROM confidential_relayoperation",
    ):
        with pytest.raises(IntegrityError), transaction.atomic(), connection.cursor() as cursor:
            cursor.execute(sql)
    row = RelayOperation.objects.get(kind="claim")
    # A claim outcome must name the KeyPackage that device claimed in that room at that epoch.
    with pytest.raises(IntegrityError), transaction.atomic(), connection.cursor() as cursor:
        cursor.execute(
            """INSERT INTO confidential_relayoperation (id,created_at,updated_at,organisation_id,
               room_id,device_id,operation_id,kind,base_epoch,outcome,refusal_kind,result_epoch,
               commit_sha256,key_package_id,target_device_id) VALUES (gen_random_uuid(),now(),
               now(),%s,%s,%s,gen_random_uuid(),'claim',0,'accepted','',0,'',%s,%s)""",
            [row.organisation_id, row.room_id, relay[5][2], row.key_package_id, relay[5][2]],
        )
    request = begin_erasure(
        organisation_id=relay[0].id,
        instruction_ref="DEL-616",
        instruction_sha256="6" * 64,
        purge_not_before=database_now(),
        actor_identity_id=operator().id,
    )
    assert request.inventory["e2ee"]["relay_operations"] == 3
    counts = purge_core(request.id)
    assert counts["relay_operations"] == 3
    assert not RelayOperation.objects.exists()
    assert services.count_residual_e2ee_for_organisation(organisation_id=relay[0].id) == 0


# Retention and person erasure.


def test_outcomes_two_epochs_behind_the_room_are_pruned_and_answers_stay_sound(relay):
    publish(relay, 2)
    claim_key, commit_key, refused_key, next_key = (str(uuid4()) for _ in range(4))
    claim(relay, 2, key=claim_key)
    body = {
        "epoch": 0,
        "deviceIds": [str(relay[5][0]), str(relay[5][2])],
        "ciphertext": b64(os.urandom(32)),
        "welcome": b64(os.urandom(32)),
    }
    first = call(relay, "commit_epoch", 0, body, commit_key)
    assert refusal(commit, relay, [0], epoch=0, key=refused_key, welcome=False)[0] == 409
    assert RelayOperation.objects.count() == 3
    commit(relay, [0, 2], epoch=1, key=next_key, welcome=False)
    # The room is at epoch 2: what was decided at epoch 0 is gone, epoch 1 is kept.
    assert set(RelayOperation.objects.values_list("operation_id", flat=True)) == {
        UUID(refused_key),
        UUID(next_key),
    }
    # The pruned accepted commit is not called superseded while its envelope is unrecorded,
    # and published again it is recognised by its signed envelope.
    assert outcome(relay, commit_key, 0)["outcome"] == "unknown"
    again = call(relay, "commit_epoch", 0, body, commit_key)
    assert again["commitSequence"] == first["commitSequence"] and again["epoch"] == 1
    assert outcome(relay, commit_key, 0)["outcome"] == "accepted"
    # Anything else for epoch 0 is superseded, and the refusal at epoch 1 is still Core's answer.
    assert outcome(relay, claim_key, 0)["reason"] == "superseded"
    assert outcome(relay, refused_key, 1)["reason"] == "refused"
    # Rows are deleted only two epochs behind their room, whoever asks.
    kept = RelayOperation.objects.get(operation_id=next_key)
    with pytest.raises(IntegrityError), transaction.atomic(), connection.cursor() as cursor:
        cursor.execute("DELETE FROM confidential_relayoperation WHERE id=%s", [kept.id])


def test_person_erasure_deletes_their_outcomes_and_a_late_copy_is_refused(relay):
    from dataclasses import replace

    from test_account_erasure import admit as admit_account

    from apps.orgs.account_erasure_services import purge_account_core

    publish(relay, 2)
    claim_key = str(uuid4())
    claim(relay, 2, key=claim_key)
    commit(relay, [0, 2])
    # Member 2 rekeys the room under a recorded key.
    late_key = str(uuid4())
    late_body = {
        "epoch": 1,
        "deviceIds": [str(relay[5][0]), str(relay[5][2])],
        "ciphertext": b64(os.urandom(32)),
    }
    call(relay, "commit_epoch", 2, late_body, late_key)
    # The claim at epoch 0 was pruned when the room reached epoch 2.
    assert list(RelayOperation.objects.values_list("operation_id", flat=True)) == [UUID(late_key)]
    request = admit_account(
        relay[:4],
        verified=replace(relay[3][2], auth_time=int(database_now().timestamp())),
    )
    assert request.inventory["e2ee"]["relay_operations"] == 1
    # The person's residual count names the outcome while it exists, so erasure proves it gone.
    person = relay[2][2].user_id
    others = DeviceVerificationBundle.objects.filter(device__membership__user_id=person).count()
    others += KeyBackupArchive.objects.filter(membership__user_id=person).count()
    assert count_residual_confidential_for_user(user_id=person) == others + 1
    counts = purge_account_core(request.id)
    assert counts["counts"]["relay_operations"] == 1
    assert not RelayOperation.objects.exists()
    assert services.count_residual_e2ee_for_user(user_id=relay[2][2].user_id) == 0
    # A late copy of the erased person's commit is refused before anything is recorded.
    with pytest.raises(services.RefusalError):
        call(relay, "commit_epoch", 2, late_body, late_key)
    assert not RelayOperation.objects.exists()
    # The database refuses a new outcome naming the erased person's device, whoever writes it.
    room = Room.objects.get(pk=relay[6])
    with pytest.raises(IntegrityError), transaction.atomic():
        RelayOperation.objects.create(
            organisation_id=room.organisation_id,
            room=room,
            device_id=relay[5][2],
            operation_id=uuid4(),
            kind="commit",
            base_epoch=room.epoch,
            outcome="refused",
            refusal_status=403,
        )


# Migration over populated rooms.

PRIOR = ("confidential", "0004_mlsroomepoch_accepted")
RECORDED = ("confidential", "0005_relay_operation")
# The bodies `0003_key_backup_archive` installed; the reverse must restore them byte for byte.
PREDECESSORS = {
    "e2ee_purge_organisation": "650bfbe6dcabe71f1257845d1c7b34be884f6fe8ee871b04d7b9ab7cc1315993",
    "e2ee_organisation_inventory": "6787198a8696ba2d09bd04f28443bf7d581c6e5d84784597675813becd7f8ccc",
    "e2ee_purge_account": "b473db8148a737a26c03df1c1603103b5bbf0ee15bee217dbac085a5bb0013cc",
    "e2ee_account_inventory": "161622edde8df476c33f4070b6b7a333b38c81bd0c03017046f86b21bb7e44db",
}


def bodies():
    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT proname,encode(sha256(convert_to(prosrc,'UTF8')),'hex') FROM pg_proc "
            "WHERE pronamespace='public'::regnamespace AND proname = ANY(%s)",
            [list(PREDECESSORS)],
        )
        return dict(cursor.fetchall())


def test_upgrade_over_populated_rooms_and_downgrade_refused_with_outcomes(relay):
    from django.db.migrations.executor import MigrationExecutor

    try:
        publish(relay, 2)
        claim(relay, 2)
        body = {
            "epoch": 0,
            "deviceIds": [str(relay[5][0]), str(relay[5][2])],
            "ciphertext": b64(os.urandom(32)),
            "welcome": b64(os.urandom(32)),
        }
        legacy = call(relay, "commit_epoch", 0, body)
        envelopes = Envelope.objects.count()
        MigrationExecutor(connection).migrate([PRIOR])
        assert bodies() == PREDECESSORS
        with connection.cursor() as cursor:
            cursor.execute("SELECT to_regclass('public.confidential_relayoperation')")
            assert cursor.fetchone()[0] is None
        MigrationExecutor(connection).migrate([RECORDED])
        assert all(bodies()[name] != digest for name, digest in PREDECESSORS.items())
        # The populated rooms, envelopes and claimed packages are untouched, and the commit
        # accepted before the upgrade is recognised, never called superseded.
        assert Envelope.objects.count() == envelopes
        assert Room.objects.get(pk=relay[6]).epoch == 1
        assert KeyPackage.objects.filter(claimed_at__isnull=False).count() == 1
        key = str(uuid4())
        assert outcome(relay, key, 0)["outcome"] == "unknown"
        assert (
            call(relay, "commit_epoch", 0, body, key)["commitSequence"] == legacy["commitSequence"]
        )
        # A recorded outcome is never dropped by a rollback.
        with pytest.raises(Exception, match="relay operation rollback refuses retained outcomes"):
            MigrationExecutor(connection).migrate([PRIOR])
        assert RECORDED in MigrationExecutor(connection).loader.applied_migrations
        assert RelayOperation.objects.count() == 1
    finally:
        executor = MigrationExecutor(connection)
        executor.migrate(executor.loader.graph.leaf_nodes())
