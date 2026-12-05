"""Core's answers about one device's commit or KeyPackage claim, read back by its own request."""

import hashlib
import json
import os
from datetime import timedelta
from uuid import UUID, uuid4

import pytest
import time_machine
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from customer_http_fixtures import configure, http_signer as http_signer, token, trust_entry
from django.db import IntegrityError, connection, transaction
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


def refusals():
    """Core's recorded refusals; a key bound to an accepted request is recorded too."""
    return RelayOperation.objects.filter(refusal_status__isnull=False)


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
    assert not refusals().exists()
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
    row = refusals().get(operation_id=key)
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
    assert not refusals().exists()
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
    assert not refusals().filter(operation_id=key).exists()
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
    assert not refusals().filter(operation_id=muted_key).exists()
    assert not IdempotencyRecord.objects.exists()
    WorkspaceMemberRestriction.objects.filter(membership=member).update(muted_until=None)
    # The room reaches epoch 1 (its epoch-0 refusals go), and the same bytes under the same key
    # are accepted: a client that kept its change staged on 429 loses nothing.
    commit(relay, [0, 2])
    assert not refusals().exists()
    accepted = send(relay, "commit-epoch", 0, early, key)
    assert accepted["epoch"] == 2 and accepted["commitSha256"] == sha(early)
    assert read(relay, key, "commit-epoch", early)["outcome"] == "accepted"


def test_a_future_epoch_refusal_is_kept_until_the_room_passes_that_epoch(relay):
    publish(relay, 2)
    claim(relay, 2)
    # A request for epoch 1 while the room is at 0 is refused, and recorded against epoch 1.
    early, key = commit_request(relay, [0], epoch=1, welcome=False), str(uuid4())
    assert refusal(send, relay, "commit-epoch", 0, early, key) == (409, None)
    assert refusals().get(operation_id=key).base_epoch == 1
    # The room reaches epoch 1: the refusal is still in force, so those bytes, now at the
    # room's epoch, are refused again under their key and under any other.
    commit(relay, [0, 2])
    assert refusals().filter(operation_id=key).exists()
    assert refusal(send, relay, "commit-epoch", 0, early, key) == (409, None)
    assert refusal(send, relay, "commit-epoch", 0, early, str(uuid4())) == (409, None)
    assert Room.objects.get(pk=relay[6]).epoch == 1
    assert read(relay, key, "commit-epoch", early)["reason"] == "refused"
    # Once the room passes epoch 1 the rows go, and the answer stays a refusal.
    commit(relay, [0, 2], epoch=1, welcome=False)
    assert not refusals().filter(operation_id=key).exists()
    assert read(relay, key, "commit-epoch", early)["reason"] == "superseded"
    assert refusal(send, relay, "commit-epoch", 0, early, key)[0] == 409


def test_one_key_names_one_signed_request(relay):
    publish(relay, 2)
    key = str(uuid4())
    # Refused for its own reason (an invalid roster, 422), so a conflict is told apart from it.
    refused_request = commit_request(relay, [3], welcome=False)
    assert refusal(send, relay, "commit-epoch", 0, refused_request, key)[0] == 422
    claim(relay, 2)
    # Other bytes, or a claim, under the refused key are refused (422) and run nothing.
    other = commit_request(relay, [0, 2])
    assert refusal(send, relay, "commit-epoch", 0, other, key) == (422, None)
    assert refusal(claim, relay, 2, key=key) == (422, None)
    assert not Envelope.objects.filter(kind="commit").exists()
    assert RelayOperation.objects.filter(operation_id=key).count() == 1
    # The read agrees with the POST: under that key, other bytes are refused with 422.
    answer = read(relay, key, "commit-epoch", other)
    assert (answer["outcome"], answer["status"]) == ("refused", 422)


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
    assert not refusals().exists()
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
    assert not refusals().exists()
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


def test_an_expired_claim_is_gone_until_a_self_update_moves_the_room_and_a_late_add_is_refused(
    relay,
):
    start = timezone.now()
    publish(relay, 2)
    request, key = claim_request(relay, 2, epoch=0), str(uuid4())
    first = send(relay, "claim-key-package", 0, request, key)
    # The add the claimer built from that package, delayed past its expiry.
    late_add = commit_request(relay, [0, 2], epoch=0)
    with time_machine.travel(start + timedelta(days=8), tick=False):
        publish(relay, 2)
        assert pool(relay, 2) == 1
        # An expired package nobody claimed, which no directory activity of its device has
        # discarded yet.
        payload = os.urandom(48)
        with time_machine.travel(start + timedelta(days=7), tick=False):
            stale = KeyPackage.objects.create(
                organisation_id=relay[0].id,
                device_id=relay[5][2],
                reference=hashlib.sha256(payload).digest(),
                package=payload,
                expires_at=start + timedelta(days=7, hours=1),
            )
        # The claim still holds its slot at epoch 0, and its package is gone: 410 under its key
        # or any other, nothing recorded, no second package taken, the read still accepted.
        for attempt in (key, str(uuid4())):
            assert refusal(send, relay, "claim-key-package", 0, request, attempt) == (
                410,
                "package-unavailable",
            )
        assert pool(relay, 2) == 1 and not refusals().exists()
        answer = read(relay, key, "claim-key-package", request)
        assert (answer["outcome"], answer["keyPackageId"]) == ("accepted", first["keyPackageId"])
        # The claimer moves the room on with a self-update: the same roster, no Welcome, no
        # claim. Any member may rotate; the room is at epoch 1.
        rotated = commit(relay, [0], epoch=0, welcome=False)
        assert (rotated["epoch"], rotated["deviceIds"]) == (1, [str(relay[5][0])])
        # A fresh claim at epoch 1 takes the fresh package, and the add built from it is accepted.
        again = claim(relay, 2, epoch=1)
        assert again["keyPackageId"] != first["keyPackageId"] and again["epoch"] == 1
        assert pool(relay, 2) == 0
        # The claim that takes a package discards the target's expired, unclaimed bytes too.
        stale.refresh_from_db()
        assert stale.package is None and stale.discarded_at is not None
        added = commit(relay, [0, 2], epoch=1)
        assert added["epoch"] == 2 and added["deviceIds"] == sorted(
            str(relay[5][item]) for item in (0, 2)
        )
        # The delayed add built at epoch 0 from the expired package fails the epoch check under
        # any key, and is answered superseded: it can never authorise a Welcome.
        welcomes = Envelope.objects.filter(kind="welcome").count()
        late_key = str(uuid4())
        assert refusal(send, relay, "commit-epoch", 0, late_add, late_key) == (409, None)
        assert Envelope.objects.filter(kind="welcome").count() == welcomes
        assert read(relay, late_key, "commit-epoch", late_add)["reason"] == "superseded"


def test_a_target_revoked_after_its_claim_gets_a_final_404_over_http(relay, http):
    publish(relay, 2)
    publish(relay, 3)
    request, key = claim_request(relay, 2, epoch=0), str(uuid4())
    taken = post(relay, http, "key-packages/claims", request, key=key)
    assert taken.status_code == 200, taken.content
    # A target never claimed and revoked first: its claim is refused for good (recorded).
    fresh, fresh_key = claim_request(relay, 3, epoch=0), str(uuid4())
    for target in (2, 3):
        revoked = http[0].post(
            f"/api/v1/organisations/{relay[0].id}/confidential/devices/revoke",
            data=json.dumps(
                relay[7](
                    target,
                    "revoke-device",
                    {"deviceId": str(relay[5][target]), "targetDeviceId": str(relay[5][target])},
                )
            ),
            content_type="application/json",
            HTTP_AUTHORIZATION="Bearer " + http[1][target],
            HTTP_IDEMPOTENCY_KEY=str(uuid4()),
        )
        assert revoked.status_code == 200, revoked.content
    # The accepted claim, asked again under its key or another: a final 404 (target not found),
    # the same answer each time, never the old bytes and never a recorded refusal; its read
    # still says accepted, and the client settles the claim and stops.
    answers = [
        post(relay, http, "key-packages/claims", request, key=attempt)
        for attempt in (key, key, str(uuid4()))
    ]
    assert {(item.status_code, item.json()["type"]) for item in answers} == {
        (404, answers[0].json()["type"])
    }
    assert answers[0].json()["type"].endswith("/not-found")
    assert not refusals().exists()
    assert ask(relay, http, key, "claim-key-package", request).json()["outcome"] == "accepted"
    refused = post(relay, http, "key-packages/claims", fresh, key=fresh_key)
    assert refused.status_code == 404
    answer = ask(relay, http, fresh_key, "claim-key-package", fresh).json()
    assert (answer["outcome"], answer["status"]) == ("refused", 404)
    # Claims never enter the replay store (the revocations, ordinary writes, do).
    assert not IdempotencyRecord.objects.filter(path__contains="/key-packages/claims").exists()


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
    assert not refusals().exists()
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
    assert not refusals().exists()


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
    # A discriminator or request of the wrong type is malformed (400); a well-formed name of no
    # recorded operation is a validation error (422).
    for body, status in (
        ({}, 400),
        ({"operation": "send-application", "request": request}, 422),
        ({"operation": "commit-epoch", "request": []}, 400),
    ):
        with pytest.raises(services.RefusalError) as failure:
            services.read_operation(
                verified=relay[3][0],
                organisation_id=relay[0].id,
                room_id=relay[6],
                operation_id=UUID(known),
                body=body,
            )
        assert failure.value.status == status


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
    # Signed for the second room, under a key bound to the first room's request: the key names
    # that request alone, so the read and the POST both refuse it (422) and nothing is recorded.
    answer = read(relay, key, "claim-key-package", elsewhere, room=second)
    assert (answer["outcome"], answer["status"]) == ("refused", 422)
    with pytest.raises(services.RefusalError) as failure:
        services.claim_package(
            verified=tokens[0],
            organisation_id=org.id,
            room_id=second,
            body=elsewhere,
            request_id=str(uuid4()),
            operation_key=key,
        )
    assert failure.value.status == 422
    assert refusals().count() == 1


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
    row = refusals().get(operation_id=key)
    assert (row.refusal_status, row.base_epoch) == (403, 0)
    answer = ask(relay, http, key, "commit-epoch", request).json()
    assert (answer["outcome"], answer["reason"], answer["status"]) == ("refused", "refused", 403)
    # The mute is lifted: those bytes stay refused under any key, so a client that discarded
    # them never sees them accepted; a new change is accepted.
    WorkspaceMemberRestriction.objects.filter(membership=member).update(muted_until=None)
    IdempotencyRecord.objects.all().delete()
    assert post(relay, http, "commits", request, key=key).status_code == 403
    assert post(relay, http, "commits", request, key=str(uuid4())).status_code == 403
    assert refusals().count() == 2
    assert not Envelope.objects.filter(kind="commit").exists()
    fresh = post(relay, http, "commits", commit_request(relay, [0, 2]), key=str(uuid4()))
    assert fresh.status_code == 201, fresh.content
    # The room passed the refused request's epoch: the records go, the answer stays a refusal.
    assert not refusals().exists()
    assert ask(relay, http, key, "commit-epoch", request).json()["reason"] == "superseded"
    # A forged request refused at admission records nothing.
    forged = dict(commit_request(relay, [0, 2], epoch=1, welcome=False), signature=b64(bytes(64)))
    assert post(relay, http, "commits", forged, key=str(uuid4())).status_code == 403
    assert not refusals().exists()


def test_http_read_writes_nothing_and_reads_the_same_after_the_replay_window(relay, http):
    publish(relay, 2)
    claim(relay, 2)
    accepted, accepted_key = commit_request(relay, [0, 2]), str(uuid4())
    refused, refused_key = commit_request(relay, [3], epoch=1, welcome=False), str(uuid4())
    assert post(relay, http, "commits", accepted, key=accepted_key).status_code == 201
    assert post(relay, http, "commits", refused, key=refused_key).status_code == 422
    unseen = commit_request(relay, [0, 2], epoch=1, welcome=False)
    # A participant is no longer active: any observation of the room through the relay would
    # raise its rekey barrier. Reading an outcome is not such an observation.
    revoke(relay, 2)
    assert not Room.objects.get(pk=relay[6]).rekey_required

    def state():
        return (
            refusals().count(),
            IdempotencyRecord.objects.count(),
            Envelope.objects.count(),
            KeyPackage.objects.filter(claimed_at__isnull=False).count(),
            Room.objects.values_list("epoch", "rekey_required", "updated_at", "head_sequence").get(
                pk=relay[6]
            ),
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


def revoke(relay, index):
    """The device's owner revokes it: it stays a participant, no longer active."""
    services.revoke_device(
        verified=relay[3][index],
        organisation_id=relay[0].id,
        body=relay[7](
            index,
            "revoke-device",
            {"deviceId": str(relay[5][index]), "targetDeviceId": str(relay[5][index])},
        ),
        request_id=str(uuid4()),
    )


def test_one_mls_commit_in_two_verified_requests_is_accepted_for_both(relay):
    publish(relay, 2)
    claim(relay, 2)
    body = {
        "epoch": 0,
        "deviceIds": [str(relay[5][0]), str(relay[5][2])],
        "ciphertext": b64(os.urandom(32)),
        "welcome": b64(os.urandom(32)),
    }
    first = sign(relay, "commit-epoch", 0, body)
    # The same MLS commit, its roster listed in another order: another outer signature.
    second = sign(relay, "commit-epoch", 0, dict(body, deviceIds=body["deviceIds"][::-1]))
    assert first["signature"] != second["signature"]
    first_key, second_key = str(uuid4()), str(uuid4())
    accepted = send(relay, "commit-epoch", 0, first, first_key)
    # Acceptance is the sender and the commit's ciphertext at the next epoch: both requests
    # read accepted, and the second, sent, is answered with the first's commit and roster.
    for request, key in ((first, first_key), (second, second_key)):
        answer = read(relay, key, "commit-epoch", request)
        assert (answer["outcome"], answer["epoch"], answer["commitSha256"]) == (
            "accepted",
            1,
            accepted["commitSha256"],
        )
    assert send(relay, "commit-epoch", 0, second, second_key) == accepted
    assert Envelope.objects.filter(kind="commit").count() == 1
    assert not refusals().exists()
    # Another MLS commit from the same device for that epoch is not the accepted one.
    other = sign(relay, "commit-epoch", 0, dict(body, ciphertext=b64(os.urandom(32))))
    assert read(relay, str(uuid4()), "commit-epoch", other)["reason"] == "superseded"
    # Nor is the same ciphertext signed by another device, or named for another epoch.
    peer = sign(relay, "commit-epoch", 2, body)
    assert read(relay, str(uuid4()), "commit-epoch", peer, index=2)["reason"] == "superseded"
    publish(relay, 3)
    claim(relay, 3, epoch=1)
    moved = commit(relay, [0, 2, 3], epoch=1)
    assert moved["epoch"] == 2
    shifted = sign(relay, "commit-epoch", 0, dict(body, epoch=1))
    assert read(relay, str(uuid4()), "commit-epoch", shifted)["reason"] == "superseded"


def test_an_mls_commit_is_answered_with_the_roster_core_recorded_for_it(relay):
    # The relay room is an MLS room: Core records the roster it accepts at each epoch.
    assert Room.objects.get(pk=relay[6]).algorithm == "io.kodera.mls.v1"
    publish(relay, 2)
    claim(relay, 2)
    body = {
        "epoch": 0,
        "deviceIds": [str(relay[5][0]), str(relay[5][2])],
        "ciphertext": b64(os.urandom(32)),
        "welcome": b64(os.urandom(32)),
    }
    accepted = send(relay, "commit-epoch", 0, sign(relay, "commit-epoch", 0, body), str(uuid4()))
    assert accepted["deviceIds"] == sorted(str(relay[5][item]) for item in (0, 2))
    # The same MLS commit presented with another roster is the accepted commit, answered with
    # the roster Core recorded for it, never the one this request names.
    other = sign(relay, "commit-epoch", 0, dict(body, deviceIds=[str(relay[5][0])]))
    again = send(relay, "commit-epoch", 0, other, str(uuid4()))
    assert again == accepted


def test_a_mute_that_lands_after_the_request_arrives_is_recorded_at_the_one_check(
    relay, http, monkeypatch
):
    publish(relay, 2)
    claim(relay, 2)
    member = relay[2][0]
    original = services._key_record

    def mute_then_continue(*args, **kwargs):
        # The mute lands after HTTP admission would once have passed: inside the request, just
        # before the one authority check of its effect.
        WorkspaceMemberRestriction.objects.get_or_create(
            workspace=relay[1],
            membership=member,
            defaults={"muted_until": timezone.now() + timedelta(days=1)},
        )
        return original(*args, **kwargs)

    monkeypatch.setattr(services, "_key_record", mute_then_continue)
    request, key = commit_request(relay, [0, 2]), str(uuid4())
    response = post(relay, http, "commits", request, key=key)
    monkeypatch.undo()
    assert response.status_code == 403, response.content
    assert refusals().get(operation_id=key).refusal_status == 403
    answer = ask(relay, http, key, "commit-epoch", request).json()
    assert (answer["outcome"], answer["status"]) == ("refused", 403)
    # Unmuted, those bytes never execute, under their key or any other.
    WorkspaceMemberRestriction.objects.filter(membership=member).update(muted_until=None)
    for attempt in (key, str(uuid4())):
        assert post(relay, http, "commits", request, key=attempt).status_code == 403
    assert not Envelope.objects.filter(kind="commit").exists()
    assert Room.objects.get(pk=relay[6]).epoch == 0


def test_a_bad_key_or_a_capped_request_commits_nothing_not_even_the_barrier(relay, http):
    member = relay[2][0]
    WorkspaceMemberRestriction.objects.create(
        workspace=relay[1], membership=member, muted_until=timezone.now() + timedelta(days=1)
    )
    request = commit_request(relay, [0], welcome=False)
    # The key is checked before any admission: a bad key under a mute is a 400, not a 403.
    for bad in ("not-a-uuid", str(uuid4()).upper(), "{" + str(uuid4()) + "}"):
        assert post(relay, http, "commits", request, key=bad).status_code == 400
    WorkspaceMemberRestriction.objects.filter(membership=member).update(muted_until=None)
    assert not refusals().exists()
    # Fill the refusal bound, then let a participant become inactive.
    publish(relay, 2)
    claim(relay, 2)
    commit(relay, [0, 2])
    for _ in range(services.MAX_RELAY_REFUSALS):
        assert refusal(commit, relay, [3], epoch=1, welcome=False) == (422, None)
    revoke(relay, 2)

    def room():
        return Room.objects.values_list("epoch", "rekey_required", "updated_at").get(pk=relay[6])

    before = room()
    assert before[1] is False
    # A bad key, and a refusal past the bound (429): no effect, no record, and no rekey barrier
    # either, though both observed the inactive participant.
    assert post(relay, http, "commits", request, key="not-a-uuid").status_code == 400
    capped = post(
        relay,
        http,
        "commits",
        commit_request(relay, [3], epoch=1, welcome=False),
        key=str(uuid4()),
    )
    assert capped.status_code == 429 and capped["Retry-After"] == "1"
    assert room() == before
    assert refusals().count() == services.MAX_RELAY_REFUSALS


def test_a_device_outside_the_room_learns_nothing_about_it(relay, http, monkeypatch):
    # Device 1 belongs to a member of the organisation and takes no part in the room.
    absent = uuid4()

    def attempts(room_id):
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
                **headers,
            )
            problem = response.json()
            results.append(
                (response.status_code, {k: v for k, v in problem.items() if k not in VOLATILE})
            )
        return results

    publish(relay, 2)
    existing = attempts(relay[6])
    assert {status for status, _ in existing} == {404}
    assert existing == attempts(absent)
    # Its channel no longer designated confidential: still the same 404, before designation.
    monkeypatch.setattr(services, "is_designated_confidential_channel", lambda **_: False)
    assert attempts(relay[6]) == attempts(absent)
    monkeypatch.undo()
    # Nothing recorded, so nothing it does fills a bound that would tell the rooms apart.
    for _ in range(services.MAX_RELAY_REFUSALS + 1):
        attempts(relay[6])
    assert not refusals().exists()
    assert attempts(relay[6]) == attempts(absent)


VOLATILE = {"instance", "requestId", "request_id", "traceId"}


def test_a_read_with_a_discriminator_of_the_wrong_type_is_malformed(relay, http):
    request = commit_request(relay, [0], welcome=False)
    for operation in (["commit-epoch"], {"commit-epoch": 1}, 1, None):
        answer = http[0].post(
            url(relay, f"operations/{uuid4()}"),
            data=json.dumps({"operation": operation, "request": request}),
            content_type="application/json",
            HTTP_AUTHORIZATION="Bearer " + http[1][0],
        )
        assert answer.status_code == 400, (operation, answer.content)
    assert refusal(read, relay, uuid4(), "publish-key-package", request) == (422, None)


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
        refusals().count(),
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
        refusals().count(),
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
    assert set(refusals().values_list("operation_id", flat=True)) == {UUID(later)}
    kept = RelayOperation.objects.get(operation_id=later)
    with pytest.raises(IntegrityError), transaction.atomic(), connection.cursor() as cursor:
        cursor.execute("DELETE FROM confidential_relayoperation WHERE id=%s", [kept.id])
    # A device refused again and again at one epoch keeps at most the bound in records. Past
    # the bound a refusal cannot be recorded, so it is not given: the request is answered with
    # the retryable 429 `operation-cap`, with no effect and no record, and reads unknown.
    for _ in range(services.MAX_RELAY_REFUSALS - 1):
        assert refusal(commit, relay, [3], epoch=1, welcome=False) == (422, None)
    stored = refusals().filter(device_id=relay[5][0], room_id=relay[6]).count()
    assert stored == services.MAX_RELAY_REFUSALS
    rows = RelayOperation.objects.filter(device_id=relay[5][0]).count()
    for _ in range(3):
        assert refusal(commit, relay, [3], epoch=1, welcome=False) == (429, "operation-cap")
    assert RelayOperation.objects.filter(device_id=relay[5][0]).count() == rows
    past, past_key = commit_request(relay, [3], epoch=1, welcome=False), str(uuid4())
    assert refusal(send, relay, "commit-epoch", 0, past, past_key) == (429, "operation-cap")
    assert not RelayOperation.objects.filter(operation_id=past_key).exists()
    assert unknown(relay, past_key, "commit-epoch", past)
    # Re-answering one claim under fresh keys records no refusal: each key is bound to the
    # accepted claim instead, so it names no other request.
    publish(relay, 3)
    once = claim_request(relay, 3, epoch=1)
    bindings = RelayOperation.objects.filter(kind="claim").count()
    keys = [str(uuid4()) for _ in range(5)]
    for key in keys:
        send(relay, "claim-key-package", 0, once, key)
    assert not refusals().filter(kind="claim").exists()
    assert RelayOperation.objects.filter(kind="claim").count() == bindings + 5
    assert set(
        RelayOperation.objects.filter(operation_id__in=keys).values_list(
            "refusal_status", flat=True
        )
    ) == {None}
    # Other devices are not held back by one device's bound.
    assert refusal(commit, relay, [3], index=2, epoch=1, welcome=False)[0] == 422
    assert refusals().filter(device_id=relay[5][2]).count() == 1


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
    assert list(refusals().values_list("operation_id", flat=True)) == [UUID(late_key)]
    # Member 0's keys are bound to its accepted claims and commit: no row names member 2.
    assert (
        not RelayOperation.objects.filter(device_id=relay[5][2])
        .exclude(operation_id=late_key)
        .exists()
    )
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
    assert not RelayOperation.objects.filter(device_id=relay[5][2]).exists()
    assert services.count_residual_e2ee_for_user(user_id=person) == 0
    # A late copy of the erased person's request is refused before anything is recorded.
    with pytest.raises(services.RefusalError):
        send(relay, "commit-epoch", 2, late, late_key)
    assert not RelayOperation.objects.filter(device_id=relay[5][2]).exists()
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
        # Claimed and committed without operation keys, as before 0005: populated rooms, no
        # relay record yet.
        send(relay, "claim-key-package", 0, claim_request(relay, 2), None)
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
        # The key is now bound to that accepted request, and a binding is never dropped by a
        # rollback; nor is a recorded refusal.
        assert RelayOperation.objects.get(operation_id=key).refusal_status is None
        with pytest.raises(Exception, match="relay operation rollback refuses retained outcomes"):
            MigrationExecutor(connection).migrate([PRIOR])
        assert refusal(commit, relay, [3], epoch=1, welcome=False)[0] == 422
        with pytest.raises(Exception, match="relay operation rollback refuses retained outcomes"):
            MigrationExecutor(connection).migrate([PRIOR])
        assert RECORDED in MigrationExecutor(connection).loader.applied_migrations
        assert (RelayOperation.objects.count(), refusals().count()) == (2, 1)
    finally:
        executor = MigrationExecutor(connection)
        executor.migrate(executor.loader.graph.leaf_nodes())
