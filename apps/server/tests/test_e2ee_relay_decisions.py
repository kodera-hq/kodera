"""How Core decides one device's commit or claim: what a key names, what a retry may change, and
what an outcome read or an outsider may wait on."""

import json
import os
import threading
from datetime import timedelta
from uuid import uuid4

import pytest
import time_machine
from customer_http_fixtures import http_signer as http_signer
from django.db import connection, connections, transaction
from django.utils import timezone
from test_access_tokens import frozen_clock as frozen_clock
from test_e2ee_relay import b64, relay as relay
from test_e2ee_relay_operations import (
    claim,
    claim_request,
    commit,
    commit_request,
    http as http,
    publish,
    read,
    refusal,
    refusals,
    revoke,
    send,
    sign,
)
from workspace_safety.test_moderation import world as world

from apps.confidential.models import MlsRoomEpoch, RelayOperation
from apps.confidential.services import record_relay_operation, relay_decision
from apps.e2ee import services
from apps.e2ee.models import Envelope, KeyPackage, Room
from apps.workspaces.models import WorkspaceMemberRestriction

pytestmark = pytest.mark.django_db(transaction=True)

REQUEST_ID = "fixed-request-id-0001"


def mute(relay, index, until=None):
    WorkspaceMemberRestriction.objects.update_or_create(
        workspace=relay[1],
        membership=relay[2][index],
        defaults={"muted_until": until or timezone.now() + timedelta(days=1)},
    )


def unmute(relay, index):
    WorkspaceMemberRestriction.objects.filter(membership=relay[2][index]).update(muted_until=None)


class Held:
    """Locks a writer holds in another connection while the test runs: released on exit."""

    def __init__(self, *statements):
        self.statements = statements
        self.ready, self.release = threading.Event(), threading.Event()
        self.failure = None
        self.thread = threading.Thread(target=self.hold, daemon=True)

    def hold(self):
        try:
            with transaction.atomic(), connection.cursor() as cursor:
                for statement, arguments in self.statements:
                    cursor.execute(statement, arguments)
                self.ready.set()
                self.release.wait(30)
        except Exception as failure:  # surfaced by __enter__/__exit__
            self.failure = failure
            self.ready.set()
        finally:
            connections.close_all()

    def __enter__(self):
        self.thread.start()
        assert self.ready.wait(10) and self.failure is None, self.failure
        return self

    def __exit__(self, *_):
        self.release.set()
        self.thread.join(10)
        assert self.failure is None, self.failure


def lock_timeout(milliseconds):
    with connection.cursor() as cursor:
        cursor.execute(f"SET lock_timeout = '{int(milliseconds)}ms'")


# P1-1: an outcome read waits on no writer.


def test_an_outcome_read_completes_while_a_writer_holds_the_workspace_and_every_fence(relay):
    publish(relay, 2)
    claim(relay, 2)
    request, key = commit_request(relay, [0, 2]), str(uuid4())
    accepted = send(relay, "commit-epoch", 0, request, key)
    org = relay[0].id
    user = relay[2][0].user_id
    held = Held(
        ("SELECT id FROM workspaces_workspace WHERE organisation_id=%s FOR UPDATE", [org]),
        ("SELECT id FROM orgs_organisation WHERE id=%s FOR UPDATE", [org]),
        (
            "SELECT pg_advisory_xact_lock(hashtextextended('privacy_erasure_cutoff:'||%s::text,0))",
            [org],
        ),
        (
            "SELECT pg_advisory_xact_lock(hashtextextended('privacy_account_cutoff:'||%s::text,0))",
            [user],
        ),
    )
    lock_timeout(2000)
    try:
        with held:
            # A write is fenced out (503) by the same locks...
            assert refusal(commit, relay, [0, 2], epoch=1, welcome=False)[0] == 503
            # ...and the read of an outcome is not: it neither waits nor answers 503.
            answer = read(relay, key, "commit-epoch", request)
    finally:
        lock_timeout(0)
    assert answer["outcome"] == "accepted"
    assert answer["commitSequence"] == accepted["commitSequence"]


# P1-2: what an outsider contends on never depends on the room existing.


def outsider_attempts(relay, http, room_id):
    commit_body = relay[7](
        1,
        "commit-epoch",
        {
            "deviceId": str(relay[5][1]),
            "epoch": 0,
            "deviceIds": [str(relay[5][1])],
            "ciphertext": b64(bytes(32)),
        },
        room_id,
    )
    claim_body = relay[7](
        1,
        "claim-key-package",
        {"deviceId": str(relay[5][1]), "targetDeviceId": str(relay[5][2]), "epoch": 0},
        room_id,
    )
    base = f"/api/v1/organisations/{relay[0].id}/confidential/rooms/{room_id}/"
    key = "6f1f9c2a-0a52-4c39-9d5e-3c0b8f2d1e4a"
    results = []
    for suffix, payload, headers in (
        ("commits", commit_body, {"HTTP_IDEMPOTENCY_KEY": key}),
        ("key-packages/claims", claim_body, {"HTTP_IDEMPOTENCY_KEY": key}),
        (f"operations/{key}", {"operation": "commit-epoch", "request": commit_body}, {}),
        (f"operations/{key}", {"operation": "claim-key-package", "request": claim_body}, {}),
    ):
        response = http[0].post(
            base + suffix,
            data=json.dumps(payload),
            content_type="application/json",
            HTTP_AUTHORIZATION="Bearer " + http[1][1],
            HTTP_X_REQUEST_ID=REQUEST_ID,
            **headers,
        )
        results.append(
            (
                response.status_code,
                response.content,
                # The date, and the caller's own mutation bucket (which counts this caller's
                # requests, whatever the room), are the only headers that may differ.
                sorted(
                    (name, value)
                    for name, value in response.items()
                    if name not in {"Date", "RateLimit-Remaining", "RateLimit-Reset"}
                ),
            )
        )
    return results


def test_an_outsider_gets_the_same_bytes_for_an_existing_and_an_absent_room_under_a_held_fence(
    relay, http
):
    publish(relay, 2)
    absent = uuid4()
    plain = outsider_attempts(relay, http, relay[6])
    assert {status for status, _, _ in plain} == {404}
    assert plain == outsider_attempts(relay, http, absent)
    # A participant's account fence is held by an erasure cutoff (member 0 is the only
    # participant, and the outsider's requests name no device of theirs): the existing room
    # must not answer 503 where the absent one answers 404.
    user = relay[2][0].user_id
    with Held(
        (
            "SELECT pg_advisory_xact_lock(hashtextextended('privacy_account_cutoff:'||%s::text,0))",
            [user],
        ),
    ):
        existing = outsider_attempts(relay, http, relay[6])
        missing = outsider_attempts(relay, http, absent)
    assert existing == missing == plain
    assert not RelayOperation.objects.exists()


# P1-7: Core never asserts a roster it did not admit.


def test_a_retry_without_accepted_roster_evidence_is_answered_without_a_roster(relay):
    publish(relay, 2)
    claim(relay, 2)
    request = commit_request(relay, [0, 2])
    first = send(relay, "commit-epoch", 0, request, str(uuid4()))
    assert first["deviceIds"] == sorted(str(relay[5][item]) for item in (0, 2))
    # The epoch's row carried over from before Core recorded accepted rosters (as 0004 marks
    # every row it found): it is no evidence of the roster Core admitted.
    # (The rows are append only: the guard is lifted for the rewrite, as in test_e2ee_relay.)
    with connection.cursor() as cursor:
        cursor.execute("ALTER TABLE confidential_mlsroomepoch DISABLE TRIGGER USER")
        MlsRoomEpoch.objects.filter(room_id=relay[6], epoch=1).update(accepted=False)
        cursor.execute("ALTER TABLE confidential_mlsroomepoch ENABLE TRIGGER USER")
    # The same commit presented with another roster under a new key: accepted, answered with
    # its envelope and digest, and with no roster rather than the presented one.
    other = sign(
        relay,
        "commit-epoch",
        0,
        {k: v for k, v in request.items() if k not in {"signature", "deviceId"}}
        | {"deviceIds": [str(relay[5][0])]},
    )
    for presented in (request, other):
        again = send(relay, "commit-epoch", 0, presented, str(uuid4()))
        assert "deviceIds" not in again
        assert {k: again[k] for k in ("epoch", "commitEnvelopeId", "commitSha256")} == {
            k: first[k] for k in ("epoch", "commitEnvelopeId", "commitSha256")
        }


# P1-9: a key names one signed request, accepted or refused.


def test_a_key_bound_by_a_success_refuses_other_bytes_with_422_and_no_effect(relay):
    publish(relay, 2)
    claim(relay, 2)
    request, key = commit_request(relay, [0, 2]), str(uuid4())
    first = send(relay, "commit-epoch", 0, request, key)
    bound = RelayOperation.objects.get(operation_id=key)
    assert (bound.refusal_status, bound.kind, bound.base_epoch) == (None, "commit", 0)
    epoch, envelopes = Room.objects.get(pk=relay[6]).epoch, Envelope.objects.count()
    # A different, valid request under the used key: it would succeed under a fresh key.
    other = commit_request(relay, [0, 2], epoch=1, welcome=False)
    assert refusal(send, relay, "commit-epoch", 0, other, key) == (422, None)
    publish(relay, 3)
    assert refusal(claim, relay, 3, key=key, epoch=1) == (422, None)
    assert (Room.objects.get(pk=relay[6]).epoch, Envelope.objects.count()) == (epoch, envelopes)
    assert not KeyPackage.objects.filter(device_id=relay[5][3], claimed_at__isnull=False).exists()
    assert RelayOperation.objects.filter(operation_id=key).count() == 1
    # The original retry and its read still agree, and other bytes under the key read 422.
    again = send(relay, "commit-epoch", 0, request, key)
    assert again["commitEnvelopeId"] == first["commitEnvelopeId"]
    assert read(relay, key, "commit-epoch", request)["outcome"] == "accepted"
    answer = read(relay, key, "commit-epoch", other)
    assert (answer["outcome"], answer["status"]) == ("refused", 422)
    # The other bytes under a fresh key are decided on their own.
    assert send(relay, "commit-epoch", 0, other, str(uuid4()))["epoch"] == 2


def test_a_key_bound_by_a_success_cannot_be_turned_into_a_refusal(relay):
    publish(relay, 2)
    claim(relay, 2)
    request, key = commit_request(relay, [0, 2]), str(uuid4())
    first = send(relay, "commit-epoch", 0, request, key)
    # A request Core would refuse (an unknown device in the roster), under the used key: 422,
    # nothing recorded for it, so the original retry is not answered by a refusal.
    refused = commit_request(relay, [3], epoch=1, welcome=False)
    assert refusal(send, relay, "commit-epoch", 0, refused, key) == (422, None)
    assert not refusals().exists()
    assert send(relay, "commit-epoch", 0, request, key)["commitSequence"] == first["commitSequence"]
    assert read(relay, key, "commit-epoch", request)["outcome"] == "accepted"


def test_a_claim_key_bound_by_its_success_names_no_other_claim(relay):
    publish(relay, 2)
    publish(relay, 3)
    request, key = claim_request(relay, 2), str(uuid4())
    taken = send(relay, "claim-key-package", 0, request, key)
    assert refusal(claim, relay, 3, key=key) == (422, None)
    assert not KeyPackage.objects.filter(device_id=relay[5][3], claimed_at__isnull=False).exists()
    assert send(relay, "claim-key-package", 0, request, key) == taken
    assert read(relay, key, "claim-key-package", request)["outcome"] == "accepted"


def test_accepted_bytes_under_a_new_key_bind_that_key_too(relay):
    publish(relay, 2)
    claim(relay, 2)
    request = commit_request(relay, [0, 2])
    send(relay, "commit-epoch", 0, request, str(uuid4()))
    alias = str(uuid4())
    send(relay, "commit-epoch", 0, request, alias)
    assert RelayOperation.objects.get(operation_id=alias).refusal_status is None
    other = commit_request(relay, [0, 2], epoch=1, welcome=False)
    assert refusal(send, relay, "commit-epoch", 0, other, alias) == (422, None)


# P1-10: a retry is answered under current admission, and runs no maintenance.


def test_an_accepted_commit_retry_applies_current_admission_and_discards_nothing(relay):
    publish(relay, 2)
    claim(relay, 2)
    request, key = commit_request(relay, [0, 2]), str(uuid4())
    send(relay, "commit-epoch", 0, request, key)
    # A package claimed at the room's epoch, whose bytes will have expired by the retry.
    publish(relay, 3)
    held = claim(relay, 3, epoch=1)["keyPackageId"]
    with time_machine.travel(timezone.now() + timedelta(days=8), tick=False):
        mute(relay, 0)
        # The muted signer's retry is refused under current admission; nothing is recorded,
        # and the retry discards nothing. The read stays historical.
        assert refusal(send, relay, "commit-epoch", 0, request, key) == (403, None)
        assert not refusals().exists()
        assert KeyPackage.objects.get(pk=held).package is not None
        assert read(relay, key, "commit-epoch", request)["outcome"] == "accepted"
        unmute(relay, 0)
        assert send(relay, "commit-epoch", 0, request, key)["epoch"] == 1
        assert KeyPackage.objects.get(pk=held).package is not None


def test_an_accepted_claim_at_a_passed_epoch_with_a_revoked_target_gets_the_final_404(relay):
    publish(relay, 2)
    request, key = claim_request(relay, 2, epoch=0), str(uuid4())
    send(relay, "claim-key-package", 0, request, key)
    commit(relay, [0], epoch=0, welcome=False)
    assert refusal(send, relay, "claim-key-package", 0, request, key) == (
        410,
        "package-unavailable",
    )
    revoke(relay, 2)
    for attempt in (key, str(uuid4())):
        assert refusal(send, relay, "claim-key-package", 0, request, attempt) == (404, None)
    assert not refusals().exists()
    assert read(relay, key, "claim-key-package", request)["outcome"] == "accepted"
    # A claimer no longer allowed to write is refused before the target is looked at.
    mute(relay, 0)
    assert refusal(send, relay, "claim-key-package", 0, request, key) == (403, None)


# P1-11: a recorded refusal answered again keeps the rekey barrier it observed.


def send_application(relay, index, epoch):
    return services.send_application(
        verified=relay[3][index],
        organisation_id=relay[0].id,
        room_id=relay[6],
        body=sign(
            relay, "send-application", index, {"epoch": epoch, "ciphertext": b64(os.urandom(32))}
        ),
        request_id=str(uuid4()),
    )


def test_replaying_a_recorded_refusal_keeps_the_rekey_barrier_it_observed(relay):
    publish(relay, 2)
    claim(relay, 2)
    commit(relay, [0, 2])
    mute(relay, 0)
    request, key = commit_request(relay, [0, 2], epoch=1, welcome=False), str(uuid4())
    assert refusal(send, relay, "commit-epoch", 0, request, key) == (403, None)
    unmute(relay, 0)
    assert not Room.objects.get(pk=relay[6]).rekey_required
    # Participant 2 is banned: inactive. The recorded refusal answered again observes it.
    WorkspaceMemberRestriction.objects.create(
        workspace=relay[1], membership=relay[2][2], banned=True
    )
    assert refusal(send, relay, "commit-epoch", 0, request, key) == (403, None)
    assert Room.objects.get(pk=relay[6]).rekey_required
    # Reactivated before any other observation: publication at the old epoch stays refused
    # until a commit moves the room on.
    WorkspaceMemberRestriction.objects.filter(membership=relay[2][2]).delete()
    assert refusal(send_application, relay, 0, 1) == (409, None)


# P1-12: only the relay's own decision writes a record.


def test_a_relay_record_is_written_only_inside_its_own_relay_decision(relay):
    room = Room.objects.get(pk=relay[6])
    arguments = {
        "organisation_id": relay[0].id,
        "room_id": room.id,
        "device_id": relay[5][0],
        "operation_id": uuid4(),
        "kind": "commit",
        "base_epoch": 0,
        "request_sha256": "0" * 64,
        "status": 409,
    }
    with pytest.raises(RuntimeError):
        record_relay_operation(**arguments)
    # An unrelated transaction is not the relay's decision.
    with pytest.raises(RuntimeError), transaction.atomic():
        record_relay_operation(**arguments)
    # A decision about another device, or another room, writes nothing for this one.
    with pytest.raises(RuntimeError), transaction.atomic():
        with relay_decision(room_id=room.id, device_id=relay[5][1]):
            record_relay_operation(**arguments)
    with pytest.raises(RuntimeError), transaction.atomic():
        with relay_decision(room_id=uuid4(), device_id=relay[5][0]):
            record_relay_operation(**arguments)
    # Entered outside a transaction, there is no decision at all.
    with pytest.raises(RuntimeError):
        with relay_decision(room_id=room.id, device_id=relay[5][0]):
            pass
    assert not RelayOperation.objects.exists()
    with transaction.atomic(), relay_decision(room_id=room.id, device_id=relay[5][0]):
        record_relay_operation(**arguments)
    assert RelayOperation.objects.count() == 1


# P1-5 (i): an admin who inherits another claimant's expired slot can recover.


def test_another_claimants_expired_slot_is_spent_for_the_next_admin_who_moves_the_room_on(relay):
    publish(relay, 1)
    claim(relay, 1)
    commit(relay, [0, 1])
    start = timezone.now()
    publish(relay, 2)
    # Admin 0's device claims device 2 at epoch 1 and becomes unavailable.
    claim(relay, 2, epoch=1)
    # While that claim is live, admin 1's claim of the same slot is a conflict.
    assert refusal(claim, relay, 2, index=1, epoch=1) == (409, None)
    with time_machine.travel(start + timedelta(days=8), tick=False):
        publish(relay, 2)
        # Expired, the slot is spent for everyone at epoch 1: Core says so with its typed 410.
        request, key = claim_request(relay, 2, index=1, epoch=1), str(uuid4())
        assert refusal(send, relay, "claim-key-package", 1, request, key) == (
            410,
            "package-unavailable",
        )
        answer = read(relay, key, "claim-key-package", request, index=1)
        assert (answer["outcome"], answer["status"]) == ("refused", 410)
        # Admin 1 moves the room on with a self-update, then claims at epoch 2.
        assert commit(relay, [0, 1], index=1, epoch=1, welcome=False)["epoch"] == 2
        again = claim(relay, 2, index=1, epoch=2)
        assert again["epoch"] == 2
        assert commit(relay, [0, 1, 2], index=1, epoch=2)["epoch"] == 3
