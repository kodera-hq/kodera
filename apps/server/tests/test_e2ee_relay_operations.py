"""Core's answers about one device's commit or KeyPackage claim, read back by its own request."""

import hashlib
import json
import os
import threading
from datetime import timedelta
from uuid import UUID, uuid4

import pytest
import time_machine
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from customer_http_fixtures import configure, http_signer as http_signer, token, trust_entry
from django.db import IntegrityError, OperationalError, connection, transaction
from django.test import Client
from django.utils import timezone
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
from apps.workspaces.models import WorkspaceMemberRestriction
from core.db.api_writer_role import grant_statements
from core.idempotency.models import IdempotencyRecord

pytestmark = pytest.mark.django_db(transaction=True)

NAMES = {"claim-key-package": "claim_package", "commit-epoch": "commit_epoch"}


def sign(relay, statement, index, body):
    """The exact signed request one device sends: re-signing the same body gives the same bytes."""
    return relay[7](index, statement, {"deviceId": str(relay[5][index]), **body}, relay[6])


def send(relay, statement, index, request, key=None):
    """One recorded operation, as the HTTP layer calls it with the request's Idempotency-Key."""
    return getattr(services, NAMES[statement])(
        verified=relay[3][index],
        organisation_id=relay[0].id,
        room_id=relay[6],
        body=request,
        request_id=str(uuid4()),
        operation_key=key,
    )


def read(relay, key, statement, request, *, index=0, room=None):
    return services.read_operation(
        verified=relay[3][index],
        organisation_id=relay[0].id,
        room_id=room or relay[6],
        operation_id=UUID(str(key)),
        body={"operation": statement, "request": request},
    )


def unknown(relay, key, statement, request, **kwargs):
    """Core's uniform answer when it knows nothing about these signed bytes for this device:
    the same 404 a bad proof, a foreign device or a never-seen key gets."""
    return refusal(read, relay, key, statement, request, **kwargs) == (404, None)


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


def claim_request(relay, target, *, index=0, epoch=None):
    body = {"targetDeviceId": str(relay[5][target])}
    if epoch is not None:
        body["epoch"] = epoch
    return sign(relay, "claim-key-package", index, body)


def claim(relay, target, *, index=0, key=None, epoch=None):
    request = claim_request(relay, target, index=index, epoch=epoch)
    return send(relay, "claim-key-package", index, request, str(uuid4()) if key is None else key)


def commit_request(relay, roster, *, index=0, epoch=0, welcome=True):
    body = {
        "epoch": epoch,
        "deviceIds": [str(relay[5][item]) for item in roster],
        "ciphertext": b64(os.urandom(32)),
    }
    if welcome:
        body["welcome"] = b64(os.urandom(32))
    return sign(relay, "commit-epoch", index, body)


def commit(relay, roster, *, index=0, epoch=0, key=None, welcome=True):
    request = commit_request(relay, roster, index=index, epoch=epoch, welcome=welcome)
    return send(relay, "commit-epoch", index, request, str(uuid4()) if key is None else key)


def refusal(callable_, *args, **kwargs):
    with pytest.raises(services.RefusalError) as failure:
        callable_(*args, **kwargs)
    return failure.value.status, failure.value.kind


def sha(request):
    from base64 import b64decode

    return hashlib.sha256(b64decode(request["ciphertext"])).hexdigest()


# Commits: answered by their signed bytes, under any key.


def test_accepted_commit_is_answered_by_its_bytes_under_any_key_after_the_room_moved_on(relay):
    publish(relay, 2)
    claim(relay, 2)
    request = commit_request(relay, [0, 2])
    first_key, second_key = str(uuid4()), str(uuid4())
    first = send(relay, "commit-epoch", 0, request, first_key)
    assert first["epoch"] == 1 and first["commitSha256"] == sha(request)
    # The room advances twice, past any pruning; nothing about the accepted commit is stored
    # outside its envelope.
    commit(relay, [0, 2], epoch=1, welcome=False)
    commit(relay, [0, 2], epoch=2, welcome=False)
    assert not RelayOperation.objects.exists()
    envelopes = Envelope.objects.count()
    # Published again under its key, or under another one, the same bytes get the same answer.
    for key in (first_key, second_key):
        again = send(relay, "commit-epoch", 0, request, key)
        assert {k: again[k] for k in ("epoch", "commitSequence", "commitEnvelopeId")} == {
            k: first[k] for k in ("epoch", "commitSequence", "commitEnvelopeId")
        }
        assert again["deviceIds"] == first["deviceIds"] and again["commitSha256"] == sha(request)
    assert Envelope.objects.count() == envelopes
    # Its first key reads accepted even though another key adopted its envelope (never
    # superseded), and so does any other key.
    for key in (first_key, second_key, str(uuid4())):
        assert read(relay, key, "commit-epoch", request) == {
            "idempotencyKey": key,
            "roomEpoch": 3,
            "operation": "commit",
            "requestEpoch": 0,
            "outcome": "accepted",
            "epoch": 1,
            "commitSequence": first["commitSequence"],
            "commitSha256": sha(request),
        }


def test_an_adopted_commit_answers_with_the_roster_its_signed_request_names(relay):
    publish(relay, 2)
    claim(relay, 2)
    request = commit_request(relay, [2, 0])
    first = send(relay, "commit-epoch", 0, request, str(uuid4()))
    # Device 2 later leaves and joins again: participant history no longer says who was in the
    # roster at epoch 1, but the signed request does.
    services.retire_device(
        verified=relay[3][0],
        organisation_id=relay[0].id,
        room_id=relay[6],
        body=sign(relay, "retire-room-device", 0, {"targetDeviceId": str(relay[5][2])}),
        request_id=str(uuid4()),
    )
    commit(relay, [0], epoch=1, welcome=False)
    again = send(relay, "commit-epoch", 0, request, str(uuid4()))
    assert again["deviceIds"] == first["deviceIds"] == sorted([str(relay[5][0]), str(relay[5][2])])


def test_a_refusal_is_final_for_the_signed_bytes_under_any_key(relay):
    publish(relay, 2)
    request = commit_request(relay, [0, 2])
    key, alias = str(uuid4()), str(uuid4())
    # No claim for the added device: Core refuses, and records that refusal.
    assert refusal(send, relay, "commit-epoch", 0, request, key) == (409, None)
    row = RelayOperation.objects.get(operation_id=key)
    assert (row.kind, row.refusal_status, row.base_epoch) == ("commit", 409, 0)
    # The claim that was missing arrives: the same bytes stay refused, under any key.
    claim(relay, 2)
    assert refusal(send, relay, "commit-epoch", 0, request, key) == (409, None)
    assert refusal(send, relay, "commit-epoch", 0, request, alias) == (409, None)
    assert not Envelope.objects.filter(kind="commit").exists()
    for each in (key, alias, str(uuid4())):
        assert read(relay, each, "commit-epoch", request) == {
            "idempotencyKey": each,
            "roomEpoch": 0,
            "operation": "commit",
            "requestEpoch": 0,
            "outcome": "refused",
            "reason": "refused",
            "status": 409,
        }
    # A new commit, with new bytes, is decided on its own.
    assert commit(relay, [0, 2])["epoch"] == 1
    # Once the room has passed the refused request's epoch it reads superseded: still refused.
    assert read(relay, key, "commit-epoch", request)["reason"] == "superseded"


def test_unknown_until_the_room_passes_the_epoch_then_superseded(relay):
    never, key = commit_request(relay, [0], welcome=False), str(uuid4())
    assert unknown(relay, key, "commit-epoch", never)
    publish(relay, 2)
    claim(relay, 2)
    commit(relay, [0, 2])
    assert read(relay, key, "commit-epoch", never)["reason"] == "superseded"
    # Superseded is final: Core refuses the request's stale epoch under the same lock, and
    # nothing needs recording for it.
    assert refusal(send, relay, "commit-epoch", 0, never, key)[0] == 409
    assert not RelayOperation.objects.exists()
    assert read(relay, key, "commit-epoch", never)["reason"] == "superseded"


def test_lost_post_reads_unknown_then_the_same_key_is_decided_by_core(relay):
    publish(relay, 2)
    claim(relay, 2)
    request, key = commit_request(relay, [0, 2]), str(uuid4())
    assert unknown(relay, key, "commit-epoch", request)
    assert send(relay, "commit-epoch", 0, request, key)["epoch"] == 1
    assert read(relay, key, "commit-epoch", request)["outcome"] == "accepted"


def test_a_passed_epoch_whose_commit_is_missing_reads_unknown_never_superseded(relay):
    never, key = commit_request(relay, [0], welcome=False), str(uuid4())
    publish(relay, 2)
    claim(relay, 2)
    commit(relay, [0, 2])
    assert read(relay, key, "commit-epoch", never)["reason"] == "superseded"
    # Superseded rests on the commit that passed the epoch. No path in Core deletes one short
    # of an organisation purge, which takes the room with it; if it is ever missing, Core
    # cannot tell these bytes from it and answers nothing rather than superseded.
    with connection.cursor() as cursor:
        cursor.execute(
            "DELETE FROM e2ee_envelope WHERE room_id=%s AND kind='commit' AND epoch=1", [relay[6]]
        )
    assert Room.objects.get(pk=relay[6]).epoch == 1
    assert unknown(relay, key, "commit-epoch", never)
    never_claimed = claim_request(relay, 3, epoch=0)
    assert unknown(relay, str(uuid4()), "claim-key-package", never_claimed)


def test_a_refusal_past_the_bound_is_not_given_and_the_same_bytes_succeed_later(relay, http):
    publish(relay, 2)
    claim(relay, 2)
    # The device fills its bound with refusals at the room's epoch 0.
    for _ in range(services.MAX_RELAY_REFUSALS):
        assert refusal(commit, relay, [3], welcome=False) == (422, None)
    # Its next change is for epoch 1 while the room is at 0: refused for now, but those bytes
    # can succeed once the room reaches 1. Core cannot record the refusal, so it does not give
    # it: 429, no effect, no record, and the read says nothing.
    early, key = commit_request(relay, [0, 2], epoch=1, welcome=False), str(uuid4())
    assert refusal(send, relay, "commit-epoch", 0, early, key) == (429, "operation-cap")
    assert not RelayOperation.objects.filter(operation_id=key).exists()
    assert unknown(relay, key, "commit-epoch", early)
    assert Room.objects.get(pk=relay[6]).epoch == 0
    # A refusal at admission (a mute) past the bound is not given either, through HTTP: 429
    # with Retry-After, nothing recorded, nothing kept by the replay store.
    member = relay[2][0]
    WorkspaceMemberRestriction.objects.create(
        workspace=relay[1], membership=member, muted_until=timezone.now() + timedelta(days=1)
    )
    muted, muted_key = commit_request(relay, [0, 2], welcome=False), str(uuid4())
    response = post(relay, http, "commits", muted, key=muted_key)
    assert response.status_code == 429, response.content
    assert response.json()["type"].endswith("/operation-cap") and response["Retry-After"] == "1"
    assert not RelayOperation.objects.filter(operation_id=muted_key).exists()
    assert not IdempotencyRecord.objects.exists()
    WorkspaceMemberRestriction.objects.filter(membership=member).update(muted_until=None)
    # The room reaches epoch 1 (its epoch-0 refusals go), and the same bytes under the same key
    # are accepted: a client that kept its change staged on 429 loses nothing.
    commit(relay, [0, 2])
    assert not RelayOperation.objects.exists()
    accepted = send(relay, "commit-epoch", 0, early, key)
    assert accepted["epoch"] == 2 and accepted["commitSha256"] == sha(early)
    assert read(relay, key, "commit-epoch", early)["outcome"] == "accepted"


def test_a_future_epoch_refusal_is_kept_until_the_room_passes_that_epoch(relay):
    publish(relay, 2)
    claim(relay, 2)
    # A request for epoch 1 while the room is at 0 is refused, and recorded against epoch 1.
    early, key = commit_request(relay, [0], epoch=1, welcome=False), str(uuid4())
    assert refusal(send, relay, "commit-epoch", 0, early, key) == (409, None)
    assert RelayOperation.objects.get(operation_id=key).base_epoch == 1
    # The room reaches epoch 1: the refusal is still in force, so those bytes, now at the
    # room's epoch, are refused again under their key and under any other.
    commit(relay, [0, 2])
    assert RelayOperation.objects.filter(operation_id=key).exists()
    assert refusal(send, relay, "commit-epoch", 0, early, key) == (409, None)
    assert refusal(send, relay, "commit-epoch", 0, early, str(uuid4())) == (409, None)
    assert Room.objects.get(pk=relay[6]).epoch == 1
    assert read(relay, key, "commit-epoch", early)["reason"] == "refused"
    # Once the room passes epoch 1 the rows go, and the answer stays a refusal.
    commit(relay, [0, 2], epoch=1, welcome=False)
    assert not RelayOperation.objects.filter(operation_id=key).exists()
    assert read(relay, key, "commit-epoch", early)["reason"] == "superseded"
    assert refusal(send, relay, "commit-epoch", 0, early, key)[0] == 409


def test_one_key_names_one_signed_request(relay):
    publish(relay, 2)
    key = str(uuid4())
    # Refused for its own reason (an invalid roster, 422), so a conflict is told apart from it.
    refused_request = commit_request(relay, [3], welcome=False)
    assert refusal(send, relay, "commit-epoch", 0, refused_request, key)[0] == 422
    claim(relay, 2)
    # Other bytes, or a claim, under the refused key are a conflict and run nothing.
    assert refusal(commit, relay, [0, 2], key=key) == (409, None)
    assert refusal(claim, relay, 2, key=key) == (409, None)
    assert not Envelope.objects.filter(kind="commit").exists()
    # Other bytes are not answered by that key's refusal.
    other = commit_request(relay, [0, 2])
    assert unknown(relay, key, "commit-epoch", other)


# Claims: acceptance outlives the package bytes; a refusal belongs to its key.


def test_accepted_claim_is_never_refused_after_its_bytes_are_gone(relay):
    publish(relay, 2)
    request, key = claim_request(relay, 2), str(uuid4())
    claimed = send(relay, "claim-key-package", 0, request, key)
    assert claimed["epoch"] == 0
    expected = {
        "idempotencyKey": key,
        "operation": "claim",
        "requestEpoch": 0,
        "outcome": "accepted",
        "epoch": 0,
        "targetDeviceId": str(relay[5][2]),
        "keyPackageId": claimed["keyPackageId"],
    }
    assert read(relay, key, "claim-key-package", request) == expected | {"roomEpoch": 0}
    # The room advances twice: the package bytes are discarded with epoch 0.
    commit(relay, [0, 2])
    commit(relay, [0, 2], epoch=1, welcome=False)
    assert KeyPackage.objects.get(pk=claimed["keyPackageId"]).package is None
    # A late copy, under its key or another, is told the bytes are gone, never refused.
    for each in (key, str(uuid4())):
        assert refusal(send, relay, "claim-key-package", 0, request, each) == (
            410,
            "package-unavailable",
        )
    assert not RelayOperation.objects.exists()
    assert read(relay, key, "claim-key-package", request) == expected | {"roomEpoch": 2}


def test_a_claim_whose_bytes_go_at_its_own_epoch_stays_accepted(relay):
    publish(relay, 2)
    request, key = claim_request(relay, 2), str(uuid4())
    claimed = send(relay, "claim-key-package", 0, request, key)
    # The bytes are discarded at the same epoch (the target was revoked, or the package
    # expired): a copy under a new key is told they are gone, and nothing records a refusal.
    KeyPackage.objects.filter(pk=claimed["keyPackageId"]).update(
        package=None, discarded_at=timezone.now()
    )
    assert refusal(send, relay, "claim-key-package", 0, request, str(uuid4())) == (
        410,
        "package-unavailable",
    )
    assert not RelayOperation.objects.exists()
    answer = read(relay, key, "claim-key-package", request)
    assert answer["outcome"] == "accepted" and answer["keyPackageId"] == claimed["keyPackageId"]


def pool(relay, target):
    """The target's packages still claimable: unclaimed, unexpired, bytes held."""
    return KeyPackage.objects.filter(
        device_id=relay[5][target],
        claimed_at__isnull=True,
        package__isnull=False,
        expires_at__gt=timezone.now(),
    ).count()


def test_an_expired_claim_releases_its_slot_once_and_the_same_request_takes_one_package(relay):
    start = timezone.now()
    publish(relay, 2)
    request, key = claim_request(relay, 2, epoch=0), str(uuid4())
    first = send(relay, "claim-key-package", 0, request, key)
    assert read(relay, key, "claim-key-package", request)["keyPackageId"] == first["keyPackageId"]
    with time_machine.travel(start + timedelta(days=4), tick=False):
        publish(relay, 2)
        publish(relay, 2)
    with time_machine.travel(start + timedelta(days=8), tick=False):
        assert pool(relay, 2) == 2
        # Live, the claim holds the slot: the same request under any key answers it again.
        # Expired, its bytes go for a reason no claimer causes, and the slot is released: the
        # same signed request takes exactly one new package.
        again = send(relay, "claim-key-package", 0, request, key)
        assert again["keyPackageId"] != first["keyPackageId"]
        assert pool(relay, 2) == 1
        # Replayed at once, under its key or any other, it answers that package; none is taken.
        for replay_key in (key, str(uuid4()), str(uuid4())):
            assert (
                send(relay, "claim-key-package", 0, request, replay_key)["keyPackageId"]
                == (again["keyPackageId"])
            )
        assert pool(relay, 2) == 1
        # Accepted before and after, and the read names the newest package, never the old one.
        answer = read(relay, str(uuid4()), "claim-key-package", request)
        assert (answer["outcome"], answer["keyPackageId"]) == ("accepted", again["keyPackageId"])
        rows = KeyPackage.objects.filter(device_id=relay[5][2], claimed_at__isnull=False)
        assert rows.count() == 2
        old = rows.get(pk=first["keyPackageId"])
        assert old.package is None and old.discarded_at >= old.expires_at
        assert not RelayOperation.objects.exists()


def test_concurrent_claims_of_a_released_slot_take_one_package(relay):
    start = timezone.now()
    publish(relay, 2)
    request = claim_request(relay, 2, epoch=0)
    first = send(relay, "claim-key-package", 0, request, str(uuid4()))
    with time_machine.travel(start + timedelta(days=4), tick=False):
        for _ in range(3):
            publish(relay, 2)
    with time_machine.travel(start + timedelta(days=8), tick=False):
        barrier, answers = threading.Barrier(2), []

        def claim_once():
            try:
                barrier.wait()
                answers.append(send(relay, "claim-key-package", 0, request, str(uuid4())))
            except Exception as failure:  # noqa: BLE001 - the assertion below names it
                answers.append(failure)
            finally:
                connection.close()

        threads = [threading.Thread(target=claim_once) for _ in range(2)]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join()
        assert all(isinstance(answer, dict) for answer in answers), answers
        assert len({answer["keyPackageId"] for answer in answers}) == 1
        assert answers[0]["keyPackageId"] != first["keyPackageId"]
        assert pool(relay, 2) == 2
        assert (
            KeyPackage.objects.filter(device_id=relay[5][2], claimed_at__isnull=False).count() == 2
        )


def test_no_writer_fills_a_released_slot_while_a_claim_holds_the_room(relay, monkeypatch):
    # The parallel test above shows two claims through Core take one package. This shows why,
    # for any writer: a claim row names its room, so writing one needs a key-share lock on the
    # room row, which Core's claim holds for update until it commits. A writer racing Core for
    # the released slot waits, and after Core commits, the index refuses it a second package.
    start = timezone.now()
    publish(relay, 2)
    request = claim_request(relay, 2, epoch=0)
    first = send(relay, "claim-key-package", 0, request, str(uuid4()))
    with time_machine.travel(start + timedelta(days=4), tick=False):
        publish(relay, 2)
        publish(relay, 2)
    original, rivals = KeyPackage.save, []

    def claim_spare(spare, *, wait):
        with transaction.atomic():
            with connection.cursor() as cursor:
                cursor.execute(f"SET LOCAL lock_timeout = '{wait}'")
            KeyPackage.objects.filter(pk=spare).update(
                claimed_at=timezone.now(),
                claimed_for_id=relay[6],
                claimed_by_id=relay[5][1],
                claimed_epoch=0,
            )

    def rival(spare):
        try:
            claim_spare(spare, wait="300ms")
            rivals.append("written")
        except Exception as failure:  # noqa: BLE001 - asserted below
            rivals.append(failure)
        finally:
            connection.close()

    def save(row, *args, **kwargs):
        if "claimed_at" in kwargs.get("update_fields", ()) and not rivals:
            spare = (
                KeyPackage.objects.filter(device_id=row.device_id, claimed_at__isnull=True)
                .exclude(pk=row.pk)
                .first()
            )
            rivals.append(spare.pk)
            thread = threading.Thread(target=rival, args=(spare.pk,))
            thread.start()
            thread.join()
        return original(row, *args, **kwargs)

    with time_machine.travel(start + timedelta(days=8), tick=False):
        monkeypatch.setattr(KeyPackage, "save", save)
        answer = send(relay, "claim-key-package", 0, request, str(uuid4()))
        monkeypatch.undo()
        spare, blocked = rivals
        assert isinstance(blocked, OperationalError), blocked
        assert blocked.__cause__.sqlstate == "55P03"  # lock_not_available, on the room row
        assert answer["keyPackageId"] not in (first["keyPackageId"], str(spare))
        assert pool(relay, 2) == 1
        # Core committed: the same write now meets the index, never a second package.
        with pytest.raises(IntegrityError) as refused:
            claim_spare(spare, wait="5s")
        assert refused.value.__cause__.diag.constraint_name == "e2ee_package_epoch_claim_unique"
        assert pool(relay, 2) == 1


def test_bytes_gone_before_their_expiry_keep_the_slot_in_core_as_in_the_index(relay):
    # No path Core has today discards a claim's bytes before expiry while its target stays active
    # at that epoch; should one appear, the slot stays held and no second package is taken.
    publish(relay, 2)
    publish(relay, 2)
    request, key = claim_request(relay, 2, epoch=0), str(uuid4())
    first = send(relay, "claim-key-package", 0, request, key)
    now = timezone.now()
    KeyPackage.objects.filter(pk=first["keyPackageId"]).update(
        package=None, discarded_at=now, updated_at=now
    )
    for attempt in (key, str(uuid4())):
        assert refusal(send, relay, "claim-key-package", 0, request, attempt) == (
            410,
            "package-unavailable",
        )
    assert pool(relay, 2) == 1
    assert not RelayOperation.objects.exists()
    answer = read(relay, key, "claim-key-package", request)
    assert (answer["outcome"], answer["keyPackageId"]) == ("accepted", first["keyPackageId"])


def test_a_released_claim_with_nothing_to_take_or_a_revoked_target_is_gone_not_refused(relay):
    start = timezone.now()
    publish(relay, 2)
    request, key = claim_request(relay, 2, epoch=0), str(uuid4())
    first = send(relay, "claim-key-package", 0, request, key)
    with time_machine.travel(start + timedelta(days=8), tick=False):
        # The pool is empty: 410, under any key, never recorded, still accepted.
        for attempt in (key, str(uuid4())):
            assert refusal(send, relay, "claim-key-package", 0, request, attempt) == (
                410,
                "package-unavailable",
            )
        assert not RelayOperation.objects.exists()
        answer = read(relay, key, "claim-key-package", request)
        assert (answer["outcome"], answer["keyPackageId"]) == ("accepted", first["keyPackageId"])
    # A live claim whose target is revoked by its owner keeps blocking, and its request is gone.
    publish(relay, 3)
    other, other_key = claim_request(relay, 3, epoch=0), str(uuid4())
    taken = send(relay, "claim-key-package", 0, other, other_key)
    services.revoke_device(
        verified=relay[3][3],
        organisation_id=relay[0].id,
        body=relay[7](
            3,
            "revoke-device",
            {"deviceId": str(relay[5][3]), "targetDeviceId": str(relay[5][3])},
        ),
        request_id=str(uuid4()),
    )
    row = KeyPackage.objects.get(pk=taken["keyPackageId"])
    assert row.package is None and row.discarded_at < row.expires_at
    for attempt in (other_key, str(uuid4())):
        assert refusal(send, relay, "claim-key-package", 0, other, attempt) == (
            410,
            "package-unavailable",
        )
    assert not RelayOperation.objects.exists()


def test_bytes_taken_by_the_adds_commit_keep_the_slot(relay):
    publish(relay, 2)
    publish(relay, 2)
    taken = claim(relay, 2)
    commit(relay, [0, 2])
    row = KeyPackage.objects.get(pk=taken["keyPackageId"])
    # Discarded by the epoch the claimer's own commit started, before the package's expiry:
    # the slot at epoch 0 stays taken, so the database refuses a second claim there.
    assert row.package is None and row.discarded_at < row.expires_at
    spare = KeyPackage.objects.get(device_id=relay[5][2], claimed_at__isnull=True)
    with pytest.raises(IntegrityError) as failure, transaction.atomic():
        KeyPackage.objects.filter(pk=spare.id).update(
            claimed_at=timezone.now(),
            claimed_for_id=relay[6],
            claimed_by_id=relay[5][0],
            claimed_epoch=0,
        )
    assert failure.value.__cause__.diag.constraint_name == "e2ee_package_epoch_claim_unique"


def test_claim_is_answered_again_for_its_device_and_conflicts_for_another(relay):
    publish(relay, 1)
    claim(relay, 1)
    commit(relay, [0, 1])
    publish(relay, 2)
    request = claim_request(relay, 2)
    first_key, second_key = str(uuid4()), str(uuid4())
    first = send(relay, "claim-key-package", 0, request, first_key)
    # The key was lost: the same device's claim under a new key gets the same KeyPackage, and
    # leaves nothing behind but the claim itself.
    assert send(relay, "claim-key-package", 0, request, second_key) == first
    assert KeyPackage.objects.filter(claimed_at__isnull=False, device_id=relay[5][2]).count() == 1
    assert not RelayOperation.objects.exists()
    for key in (first_key, second_key):
        answer = read(relay, key, "claim-key-package", request)
        assert answer["outcome"] == "accepted" and answer["keyPackageId"] == first["keyPackageId"]
    # Another admin's device cannot take over that claim; its refusal is recorded.
    other, other_request = str(uuid4()), claim_request(relay, 2, index=1)
    assert refusal(send, relay, "claim-key-package", 1, other_request, other) == (409, None)
    assert read(relay, other, "claim-key-package", other_request, index=1)["reason"] == "refused"


def test_a_claim_refusal_belongs_to_its_key(relay):
    # The target has no KeyPackage yet: the claim under this key is refused for good.
    request, key = claim_request(relay, 2), str(uuid4())
    assert refusal(send, relay, "claim-key-package", 0, request, key) == (404, None)
    publish(relay, 2)
    assert refusal(send, relay, "claim-key-package", 0, request, key) == (404, None)
    assert read(relay, key, "claim-key-package", request)["reason"] == "refused"
    # A claim never changes the group: a new attempt, under a new key, claims the package.
    retry = str(uuid4())
    assert send(relay, "claim-key-package", 0, request, retry)["epoch"] == 0
    assert read(relay, retry, "claim-key-package", request)["outcome"] == "accepted"
    assert read(relay, key, "claim-key-package", request)["reason"] == "refused"


# Keys, devices and rooms.


@pytest.mark.parametrize(
    "key",
    [
        "not-a-uuid",
        "01950000-0000-7000-8000-0000000000A1",
        "{01950000-0000-7000-8000-0000000000a1}",
        "",
    ],
)
def test_a_key_that_is_not_a_canonical_uuid_is_refused_before_any_effect(relay, key):
    publish(relay, 2)
    assert refusal(claim, relay, 2, key=key) == (400, None)
    assert refusal(commit, relay, [0], key=key, welcome=False) == (400, None)
    assert not KeyPackage.objects.filter(claimed_at__isnull=False).exists()
    assert not Envelope.objects.filter(kind="commit").exists()
    assert not RelayOperation.objects.exists()


def sibling(relay):
    """A second device of member 0, with its own signing key."""
    org, _, members, tokens, _, _, room, _ = relay
    key = Ed25519PrivateKey.generate()

    def signed(operation, body, resource=None):
        document = dict(body)
        document["signature"] = b64(
            key.sign(
                services.signed_statement(operation, org.id, members[0].id, resource, document)
            )
        )
        return document

    device = services.register_device(
        verified=tokens[0],
        organisation_id=org.id,
        body=signed("register-device", {"signingKey": b64(key.public_key().public_bytes_raw())}),
        request_id=str(uuid4()),
    )["deviceId"]
    return device, signed


def test_reads_are_bound_to_the_device_that_signed_the_request(relay):
    device, signed = sibling(relay)
    services.publish_package(
        verified=relay[3][0],
        organisation_id=relay[0].id,
        body=signed("publish-key-package", {"deviceId": device, "keyPackage": b64(os.urandom(48))}),
        request_id=str(uuid4()),
    )
    send(
        relay,
        "claim-key-package",
        0,
        sign(relay, "claim-key-package", 0, {"targetDeviceId": device}),
    )
    # Two devices of one member, both in the room; device 0 commits under a known key.
    request, known = (
        sign(
            relay,
            "commit-epoch",
            0,
            {
                "epoch": 0,
                "deviceIds": [str(relay[5][0]), device],
                "ciphertext": b64(os.urandom(32)),
                "welcome": b64(os.urandom(32)),
            },
        ),
        str(uuid4()),
    )
    send(relay, "commit-epoch", 0, request, known)
    assert read(relay, known, "commit-epoch", request)["outcome"] == "accepted"
    # The sibling, with the same member's bearer, can only sign as itself: its own request
    # under device 0's key reads exactly like a key never seen.
    own = signed(
        "commit-epoch",
        {
            "deviceId": device,
            "epoch": 1,
            "deviceIds": [str(relay[5][0]), device],
            "ciphertext": b64(os.urandom(32)),
        },
        relay[6],
    )
    assert unknown(relay, known, "commit-epoch", own)
    assert unknown(relay, str(uuid4()), "commit-epoch", own)
    # Another member's genuine signed request cannot be read with this member's bearer.
    foreign = sign(relay, "commit-epoch", 1, {"epoch": 0, "deviceIds": [str(relay[5][1])]})
    assert unknown(relay, str(uuid4()), "commit-epoch", foreign)
    # Naming device 0 with the sibling's signature, other bytes than were signed, no signature,
    # or a request that is not the statement it names: the same answer as a key never seen,
    # given before any lookup.
    assert unknown(relay, known, "commit-epoch", dict(own, deviceId=str(relay[5][0])))
    assert unknown(relay, known, "commit-epoch", dict(request, epoch=1))
    assert unknown(
        relay, known, "commit-epoch", {k: v for k, v in request.items() if k != "signature"}
    )
    assert unknown(relay, known, "claim-key-package", request)
    with pytest.raises(services.RefusalError):
        services.read_operation(
            verified=relay[3][0],
            organisation_id=uuid4(),
            room_id=relay[6],
            operation_id=UUID(known),
            body={"operation": "commit-epoch", "request": request},
        )
    for body in (
        {},
        {"operation": "send-application", "request": request},
        {"operation": "commit-epoch", "request": []},
    ):
        with pytest.raises(services.RefusalError) as failure:
            services.read_operation(
                verified=relay[3][0],
                organisation_id=relay[0].id,
                room_id=relay[6],
                operation_id=UUID(known),
                body=body,
            )
        assert failure.value.status == 422


def test_an_operation_belongs_to_its_room(relay):
    """The same device's request is unknown in another room and cannot be replayed there."""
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
    request, key = claim_request(relay, 2), str(uuid4())
    assert refusal(send, relay, "claim-key-package", 0, request, key)[0] == 404
    # Signed for the first room, the request does not verify in the second: the uniform answer.
    assert unknown(relay, key, "claim-key-package", request, room=second)
    elsewhere = signed(
        0,
        "claim-key-package",
        {"deviceId": str(devices[0]), "targetDeviceId": str(devices[2])},
        second,
    )
    assert unknown(relay, key, "claim-key-package", elsewhere, room=second)
    with pytest.raises(services.RefusalError) as failure:
        services.claim_package(
            verified=tokens[0],
            organisation_id=org.id,
            room_id=second,
            body=elsewhere,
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


def post(relay, http, suffix, request, *, index=0, key):
    return http[0].post(
        url(relay, suffix),
        data=json.dumps(request),
        content_type="application/json",
        HTTP_AUTHORIZATION="Bearer " + http[1][index],
        HTTP_IDEMPOTENCY_KEY=key,
    )


def ask(relay, http, key, statement, request, *, index=0):
    return http[0].post(
        url(relay, f"operations/{key}"),
        data=json.dumps({"operation": statement, "request": request}),
        content_type="application/json",
        HTTP_AUTHORIZATION="Bearer " + http[1][index],
    )


def test_http_outcome_survives_the_replay_window_under_the_writer_role(relay, http, writer):
    publish(relay, 2)
    claim_key, commit_key = str(uuid4()), str(uuid4())
    claimed_request = claim_request(relay, 2, epoch=0)
    request = commit_request(relay, [0, 2])
    with acting_as(writer):
        claimed = post(relay, http, "key-packages/claims", claimed_request, key=claim_key)
        assert claimed.status_code == 200, claimed.content
        committed = post(relay, http, "commits", request, key=commit_key)
        assert committed.status_code == 201, committed.content
        assert committed.json()["commitSha256"] == sha(request)
        answer = ask(relay, http, commit_key, "commit-epoch", request)
        assert answer.status_code == 200, answer.content
        assert answer["Cache-Control"] == "no-store" and "Idempotency-Replayed" not in answer
        assert answer.json()["outcome"] == "accepted"
        assert answer.json()["commitSequence"] == committed.json()["commitSequence"]
        refused_key = str(uuid4())
        late = sign(
            relay,
            "commit-epoch",
            0,
            {"epoch": 1, "deviceIds": [str(relay[5][2])], "ciphertext": b64(os.urandom(32))},
        )
        assert post(relay, http, "commits", late, key=refused_key).status_code == 422
        assert ask(relay, http, refused_key, "commit-epoch", late).json()["reason"] == "refused"
        # A read is never replayed: asked again, it is answered from the room as it is now.
        assert ask(relay, http, refused_key, "commit-epoch", late).json()["roomEpoch"] == 1
    # The 24-hour replay entries expire; Core still answers the accepted commit, not 409.
    IdempotencyRecord.objects.all().delete()
    with acting_as(writer):
        again = post(relay, http, "commits", request, key=commit_key)
        assert again.status_code == 201, again.content
        assert "Idempotency-Replayed" not in again
        assert again.json()["commitSequence"] == committed.json()["commitSequence"]
        assert Envelope.objects.filter(kind="commit").count() == 1
        # The accepted claim's package left with epoch 0: gone, never refused.
        gone = post(relay, http, "key-packages/claims", claimed_request, key=claim_key)
        assert gone.status_code == 410, gone.content
        assert gone.json()["type"].endswith("/package-unavailable")
        assert (
            ask(relay, http, claim_key, "claim-key-package", claimed_request).json()["outcome"]
            == "accepted"
        )


def test_http_admission_refusal_is_recorded_and_the_mute_leaves_it_refused(relay, http):
    publish(relay, 2)
    claim(relay, 2)
    member = relay[2][0]
    WorkspaceMemberRestriction.objects.create(
        workspace=relay[1], membership=member, muted_until=timezone.now() + timedelta(days=1)
    )
    request, key = commit_request(relay, [0, 2]), str(uuid4())
    response = post(relay, http, "commits", request, key=key)
    assert response.status_code == 403, response.content
    # Refused at admission, before the effect ran: Core still records it, so the outcome read
    # decides it instead of answering unknown for as long as the mute lasts.
    row = RelayOperation.objects.get(operation_id=key)
    assert (row.refusal_status, row.base_epoch) == (403, 0)
    answer = ask(relay, http, key, "commit-epoch", request).json()
    assert (answer["outcome"], answer["reason"], answer["status"]) == ("refused", "refused", 403)
    # The mute is lifted: those bytes stay refused under any key, so a client that discarded
    # them never sees them accepted; a new change is accepted.
    WorkspaceMemberRestriction.objects.filter(membership=member).update(muted_until=None)
    IdempotencyRecord.objects.all().delete()
    assert post(relay, http, "commits", request, key=key).status_code == 403
    assert post(relay, http, "commits", request, key=str(uuid4())).status_code == 403
    assert RelayOperation.objects.count() == 2
    assert not Envelope.objects.filter(kind="commit").exists()
    fresh = post(relay, http, "commits", commit_request(relay, [0, 2]), key=str(uuid4()))
    assert fresh.status_code == 201, fresh.content
    # The room passed the refused request's epoch: the records go, the answer stays a refusal.
    assert not RelayOperation.objects.exists()
    assert ask(relay, http, key, "commit-epoch", request).json()["reason"] == "superseded"
    # A forged request refused at admission records nothing.
    forged = dict(commit_request(relay, [0, 2], epoch=1, welcome=False), signature=b64(bytes(64)))
    assert post(relay, http, "commits", forged, key=str(uuid4())).status_code == 403
    assert not RelayOperation.objects.exists()


def test_http_read_writes_nothing_and_reads_the_same_after_the_replay_window(relay, http):
    publish(relay, 2)
    claim(relay, 2)
    accepted, accepted_key = commit_request(relay, [0, 2]), str(uuid4())
    refused, refused_key = commit_request(relay, [3], epoch=1, welcome=False), str(uuid4())
    assert post(relay, http, "commits", accepted, key=accepted_key).status_code == 201
    assert post(relay, http, "commits", refused, key=refused_key).status_code == 422
    unseen = commit_request(relay, [0, 2], epoch=1, welcome=False)

    def state():
        return (
            RelayOperation.objects.count(),
            IdempotencyRecord.objects.count(),
            Envelope.objects.count(),
            KeyPackage.objects.filter(claimed_at__isnull=False).count(),
            Room.objects.get(pk=relay[6]).epoch,
        )

    def answers():
        return [
            (response.status_code, response.content)
            for response in (
                ask(relay, http, accepted_key, "commit-epoch", accepted),
                ask(relay, http, refused_key, "commit-epoch", refused),
                ask(relay, http, str(uuid4()), "commit-epoch", unseen),
            )
        ]

    before = state()
    first = answers()
    assert [status for status, _ in first] == [200, 200, 404]
    assert json.loads(first[1][1])["reason"] == "refused"
    # The same bodies read again: the same answers, and not one row written.
    assert [json.loads(body).get("outcome") for _, body in answers()[:2]] == [
        "accepted",
        "refused",
    ]
    assert state() == before
    # The POST replay window expires: the proof has no freshness window and no nonce, so the
    # same signed bodies still read the same answers, again writing nothing.
    IdempotencyRecord.objects.all().delete()
    before = state()
    again = answers()
    assert [(status, json.loads(body).get("outcome")) for status, body in again[:2]] == [
        (200, "accepted"),
        (200, "refused"),
    ]
    assert again[2][0] == 404
    assert state() == before


def test_a_sibling_device_cannot_read_an_outcome_from_what_the_feed_serves(relay, http):
    device, signed = sibling(relay)
    services.publish_package(
        verified=relay[3][0],
        organisation_id=relay[0].id,
        body=signed("publish-key-package", {"deviceId": device, "keyPackage": b64(os.urandom(48))}),
        request_id=str(uuid4()),
    )
    send(
        relay,
        "claim-key-package",
        0,
        sign(relay, "claim-key-package", 0, {"targetDeviceId": device}),
    )
    roster = [str(relay[5][0]), device]
    joined = sign(
        relay,
        "commit-epoch",
        0,
        {
            "epoch": 0,
            "deviceIds": roster,
            "ciphertext": b64(os.urandom(32)),
            "welcome": b64(os.urandom(32)),
        },
    )
    send(relay, "commit-epoch", 0, joined, str(uuid4()))
    # Device 0 commits again; its sibling sees that commit in its feed.
    request, key = (
        sign(
            relay,
            "commit-epoch",
            0,
            {"epoch": 1, "deviceIds": roster, "ciphertext": b64(os.urandom(32))},
        ),
        str(uuid4()),
    )
    send(relay, "commit-epoch", 0, request, key)
    feed = services.read_envelopes(
        verified=relay[3][0], organisation_id=relay[0].id, room_id=relay[6], device_id=device
    )
    served = json.dumps(feed)
    seen = next(
        item for item in feed["envelopes"] if item["kind"] == "commit" and item["epoch"] == 2
    )
    # The feed never serves a request signature or the signed request itself.
    assert all("signature" not in item for item in feed["envelopes"])
    assert request["signature"] not in served and joined["signature"] not in served
    # The sibling rebuilds device 0's request from the feed. It can sign it only as itself, so
    # naming device 0 reads exactly like a key never seen, through HTTP as through the service.
    rebuilt = {
        "deviceId": str(relay[5][0]),
        "epoch": seen["epoch"] - 1,
        "deviceIds": sorted(entry["deviceId"] for entry in seen["roster"]),
        "ciphertext": seen["ciphertext"],
    }
    as_device_0 = signed("commit-epoch", rebuilt, relay[6])
    zeroed = dict(rebuilt, signature=b64(bytes(64)))
    assert read(relay, key, "commit-epoch", request)["outcome"] == "accepted"
    assert unknown(relay, key, "commit-epoch", as_device_0)
    assert unknown(relay, key, "commit-epoch", zeroed)
    never = ask(relay, http, str(uuid4()), "commit-epoch", as_device_0)
    for body in (as_device_0, zeroed):
        response = ask(relay, http, key, "commit-epoch", body)
        assert response.status_code == never.status_code == 404
        assert {k: v for k, v in response.json().items() if k != "request_id"} == {
            k: v for k, v in never.json().items() if k != "request_id"
        }
    # Signed as itself, the request is the sibling's own: it says nothing of device 0's.
    as_itself = signed("commit-epoch", dict(rebuilt, deviceId=device), relay[6])
    assert read(relay, key, "commit-epoch", as_itself) == read(
        relay, str(uuid4()), "commit-epoch", as_itself
    ) | {"idempotencyKey": key}
    assert read(relay, key, "commit-epoch", as_itself)["outcome"] != "accepted"


def test_a_read_body_and_a_relay_body_cross_routes_without_effect(relay, http):
    publish(relay, 2)
    claim(relay, 2)
    request, key = commit_request(relay, [0, 2]), str(uuid4())
    claimed = claim_request(relay, 2, epoch=0)
    wrapped = {"operation": "commit-epoch", "request": request}
    before = (
        Envelope.objects.count(),
        RelayOperation.objects.count(),
        Room.objects.get(pk=relay[6]).epoch,
    )
    # A read body sent to the relay POSTs is not a relay request.
    assert post(relay, http, "commits", wrapped, key=key).status_code == 422
    assert post(relay, http, "key-packages/claims", wrapped, key=str(uuid4())).status_code == 422
    # A relay request sent to the read route is not a read, and runs nothing.
    for body in (request, claimed):
        response = http[0].post(
            url(relay, f"operations/{key}"),
            data=json.dumps(body),
            content_type="application/json",
            HTTP_AUTHORIZATION="Bearer " + http[1][0],
            HTTP_IDEMPOTENCY_KEY=key,
        )
        assert response.status_code == 422, response.content
    after = (
        Envelope.objects.count(),
        RelayOperation.objects.count(),
        Room.objects.get(pk=relay[6]).epoch,
    )
    assert after == before
    assert unknown(relay, key, "commit-epoch", request)
    # The relay request itself, on its own route, is still decided normally.
    assert post(relay, http, "commits", request, key=str(uuid4())).status_code == 201


def test_http_recorded_operations_need_a_uuid_key(relay, http):
    publish(relay, 2)
    for key in ("not-a-uuid-but-long-enough", "01950000-0000-7000-8000-0000000000A1"):
        response = post(relay, http, "key-packages/claims", claim_request(relay, 2), key=key)
        assert response.status_code == 400, (key, response.content)
        response = post(relay, http, "commits", commit_request(relay, [0], welcome=False), key=key)
        assert response.status_code == 400, (key, response.content)
    assert not KeyPackage.objects.filter(claimed_at__isnull=False).exists()
    assert not Envelope.objects.filter(kind="commit").exists()
    assert not IdempotencyRecord.objects.exists()


def test_http_read_takes_the_signed_request_and_nothing_else(relay, http):
    publish(relay, 2)
    claim(relay, 2)
    request, key = commit_request(relay, [0, 2]), str(uuid4())
    send(relay, "commit-epoch", 0, request, key)
    assert ask(relay, http, key, "commit-epoch", request).status_code == 200
    assert ask(relay, http, key, "commit-epoch", request, index=2).status_code == 404
    forged = dict(request, signature=b64(bytes(64)))
    never = ask(relay, http, str(uuid4()), "commit-epoch", commit_request(relay, [0, 2], epoch=1))
    bad = ask(relay, http, key, "commit-epoch", forged)
    assert bad.status_code == never.status_code == 404
    assert (
        bad.json()["type"] == never.json()["type"] and bad.json()["title"] == never.json()["title"]
    )
    for body in (
        {"operation": "commit-epoch"},
        {"operation": "commit-epoch", "request": request, "deviceId": str(relay[5][0])},
    ):
        response = http[0].post(
            url(relay, f"operations/{key}"),
            data=json.dumps(body),
            content_type="application/json",
            HTTP_AUTHORIZATION="Bearer " + http[1][0],
        )
        assert response.status_code == 422, body
    assert (
        http[0]
        .post(
            url(relay, "operations/not-a-uuid"),
            data=json.dumps({"operation": "commit-epoch", "request": request}),
            content_type="application/json",
            HTTP_AUTHORIZATION="Bearer " + http[1][0],
        )
        .status_code
        == 404
    )
    response = http[0].get(
        url(relay, f"operations/{key}"), HTTP_AUTHORIZATION="Bearer " + http[1][0]
    )
    assert response.status_code == 405 and response["Allow"] == "POST"
    unauthenticated = http[0].post(
        url(relay, f"operations/{key}"),
        data=json.dumps({"operation": "commit-epoch", "request": request}),
        content_type="application/json",
    )
    assert unauthenticated.status_code == 401


# Storage boundaries.


def test_records_are_immutable_and_scoped_and_erased_with_the_organisation(relay, writer):
    publish(relay, 2)
    assert refusal(commit, relay, [0, 2]) == (409, None)
    assert refusal(claim, relay, 3) == (404, None)
    assert RelayOperation.objects.count() == 2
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
    # A record is a refusal: a 4xx status and the request's digest, nothing else.
    for status, digest in ((200, "0" * 64), (404, "not-a-digest")):
        with pytest.raises(IntegrityError), transaction.atomic(), connection.cursor() as cursor:
            cursor.execute(
                """INSERT INTO confidential_relayoperation (id,created_at,updated_at,
                   organisation_id,room_id,device_id,operation_id,kind,base_epoch,refusal_status,
                   refusal_kind,request_sha256) VALUES (gen_random_uuid(),now(),now(),%s,%s,%s,
                   gen_random_uuid(),'claim',0,%s,'',%s)""",
                [row.organisation_id, row.room_id, row.device_id, status, digest],
            )
    request = begin_erasure(
        organisation_id=relay[0].id,
        instruction_ref="DEL-616",
        instruction_sha256="6" * 64,
        purge_not_before=database_now(),
        actor_identity_id=operator().id,
    )
    assert request.inventory["e2ee"]["relay_operations"] == 2
    counts = purge_core(request.id)
    assert counts["relay_operations"] == 2
    assert not RelayOperation.objects.exists()
    assert services.count_residual_e2ee_for_organisation(organisation_id=relay[0].id) == 0


def test_refusals_stay_while_their_request_could_succeed_and_are_bounded(relay):
    publish(relay, 2)
    # Refusals at the room's epoch and at a later one.
    now, later = str(uuid4()), str(uuid4())
    assert refusal(commit, relay, [0, 2], key=now)[0] == 409
    assert refusal(commit, relay, [0], epoch=2, key=later, welcome=False)[0] == 409
    claim(relay, 2)
    commit(relay, [0, 2])
    # The room is at 1: the epoch-0 refusal is gone, the epoch-2 one is kept, and the database
    # refuses to drop a refusal whose request could still succeed, whoever asks.
    assert set(RelayOperation.objects.values_list("operation_id", flat=True)) == {UUID(later)}
    kept = RelayOperation.objects.get(operation_id=later)
    with pytest.raises(IntegrityError), transaction.atomic(), connection.cursor() as cursor:
        cursor.execute("DELETE FROM confidential_relayoperation WHERE id=%s", [kept.id])
    # A device refused again and again at one epoch keeps at most the bound in records. Past
    # the bound a refusal cannot be recorded, so it is not given: the request is answered with
    # the retryable 429 `operation-cap`, with no effect and no record, and reads unknown.
    for _ in range(services.MAX_RELAY_REFUSALS - 1):
        assert refusal(commit, relay, [3], epoch=1, welcome=False) == (422, None)
    stored = RelayOperation.objects.filter(device_id=relay[5][0], room_id=relay[6]).count()
    assert stored == services.MAX_RELAY_REFUSALS
    for _ in range(3):
        assert refusal(commit, relay, [3], epoch=1, welcome=False) == (429, "operation-cap")
    assert RelayOperation.objects.filter(device_id=relay[5][0]).count() == stored
    past, past_key = commit_request(relay, [3], epoch=1, welcome=False), str(uuid4())
    assert refusal(send, relay, "commit-epoch", 0, past, past_key) == (429, "operation-cap")
    assert not RelayOperation.objects.filter(operation_id=past_key).exists()
    assert unknown(relay, past_key, "commit-epoch", past)
    # Re-answering one claim under fresh keys stores nothing at all.
    publish(relay, 3)
    once = claim_request(relay, 3, epoch=1)
    for _ in range(5):
        send(relay, "claim-key-package", 0, once, str(uuid4()))
    assert RelayOperation.objects.filter(kind="claim").count() == 0
    # Other devices are not held back by one device's bound.
    assert refusal(commit, relay, [3], index=2, epoch=1, welcome=False)[0] == 422
    assert RelayOperation.objects.filter(device_id=relay[5][2]).count() == 1


def test_person_erasure_deletes_their_refusals_and_a_late_copy_is_refused(relay):
    from dataclasses import replace

    from test_account_erasure import admit as admit_account

    from apps.orgs.account_erasure_services import purge_account_core

    publish(relay, 2)
    claim(relay, 2)
    commit(relay, [0, 2])
    # Member 2's commit is refused and recorded; member 0's claim naming member 2's device
    # stores no reference to that device at all.
    late, late_key = commit_request(relay, [0, 2, 3], index=2, epoch=1, welcome=False), str(uuid4())
    assert refusal(send, relay, "commit-epoch", 2, late, late_key)[0] == 403
    publish(relay, 3)
    claim(relay, 3, epoch=1)
    assert list(RelayOperation.objects.values_list("operation_id", flat=True)) == [UUID(late_key)]
    request = admit_account(
        relay[:4],
        verified=replace(relay[3][2], auth_time=int(database_now().timestamp())),
    )
    assert request.inventory["e2ee"]["relay_operations"] == 1
    # The person's residual count names the record while it exists, so erasure proves it gone.
    person = relay[2][2].user_id
    others = DeviceVerificationBundle.objects.filter(device__membership__user_id=person).count()
    others += KeyBackupArchive.objects.filter(membership__user_id=person).count()
    assert count_residual_confidential_for_user(user_id=person) == others + 1
    counts = purge_account_core(request.id)
    assert counts["counts"]["relay_operations"] == 1
    assert not RelayOperation.objects.exists()
    assert services.count_residual_e2ee_for_user(user_id=person) == 0
    # A late copy of the erased person's request is refused before anything is recorded.
    with pytest.raises(services.RefusalError):
        send(relay, "commit-epoch", 2, late, late_key)
    assert not RelayOperation.objects.exists()
    # The database refuses a new record naming the erased person's device, whoever writes it.
    room = Room.objects.get(pk=relay[6])
    with pytest.raises(IntegrityError), transaction.atomic():
        RelayOperation.objects.create(
            organisation_id=room.organisation_id,
            room=room,
            device_id=relay[5][2],
            operation_id=uuid4(),
            kind="commit",
            base_epoch=room.epoch,
            refusal_status=403,
            request_sha256="0" * 64,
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
        request = commit_request(relay, [0, 2])
        legacy = send(relay, "commit-epoch", 0, request)
        envelopes = Envelope.objects.count()
        MigrationExecutor(connection).migrate([PRIOR])
        assert bodies() == PREDECESSORS
        with connection.cursor() as cursor:
            cursor.execute("SELECT to_regclass('public.confidential_relayoperation')")
            assert cursor.fetchone()[0] is None
        MigrationExecutor(connection).migrate([RECORDED])
        assert all(bodies()[name] != digest for name, digest in PREDECESSORS.items())
        # The populated rooms, envelopes and claimed packages are untouched, and the commit
        # accepted before the upgrade reads accepted by its bytes, never superseded.
        assert Envelope.objects.count() == envelopes
        assert Room.objects.get(pk=relay[6]).epoch == 1
        assert KeyPackage.objects.filter(claimed_at__isnull=False).count() == 1
        key = str(uuid4())
        assert read(relay, key, "commit-epoch", request)["outcome"] == "accepted"
        assert (
            send(relay, "commit-epoch", 0, request, key)["commitSequence"]
            == (legacy["commitSequence"])
        )
        # A recorded refusal is never dropped by a rollback.
        assert refusal(commit, relay, [3], epoch=1, welcome=False)[0] == 422
        with pytest.raises(Exception, match="relay operation rollback refuses retained outcomes"):
            MigrationExecutor(connection).migrate([PRIOR])
        assert RECORDED in MigrationExecutor(connection).loader.applied_migrations
        assert RelayOperation.objects.count() == 1
    finally:
        executor = MigrationExecutor(connection)
        executor.migrate(executor.loader.graph.leaf_nodes())
