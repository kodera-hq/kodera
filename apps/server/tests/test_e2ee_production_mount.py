"""Production customer routing keeps confidential transport opt-in and authority-scoped."""

import os
from uuid import uuid4

import pytest
from customer_http_fixtures import http_signer as http_signer
from django.urls import resolve
from test_access_tokens import frozen_clock as frozen_clock
from test_e2ee_relay import b64, relay as relay
from test_e2ee_relay_http import http as http, path, post, send, writer as writer
from test_intake_writer_role import acting_as
from workspace_safety.test_moderation import world as world

from apps.audit.models import AuditEvent
from apps.confidential.models import MlsRoomEpoch, RelayOperation
from apps.e2ee.api import http as relay_http, urls as relay_urls
from apps.e2ee.models import Device, Envelope, KeyPackage, Participant, Room
from core.idempotency.models import IdempotencyRecord

pytestmark = pytest.mark.django_db(transaction=True)


def snapshot():
    return tuple(
        model.objects.count()
        for model in (
            Device,
            Room,
            Participant,
            KeyPackage,
            Envelope,
            AuditEvent,
            IdempotencyRecord,
            RelayOperation,
            MlsRoomEpoch,
        )
    )


@pytest.fixture
def production_route(settings):
    # Never substitute the relay-only test URLConf: this is the real customer route graph.
    assert settings.ROOT_URLCONF == "config.customer_urls"
    settings.KODERA_E2EE_RELAY_ENABLED = True


@pytest.mark.parametrize(
    ("method", "suffix", "view"),
    [
        ("post", "devices", "devices"),
        ("post", "devices/revoke", "revoke"),
        ("post", "key-packages", "packages"),
        ("post", "rooms", "rooms"),
        ("post", "rooms/{room}/key-packages/claims", "claims"),
        ("post", "rooms/{room}/commits", "commits"),
        ("post", "rooms/{room}/participants/retire", "retire"),
        ("get", "rooms/{room}/envelopes", "envelopes"),
        ("post", "rooms/{room}/envelopes", "envelopes"),
        ("post", "rooms/{room}/operations/{key}", "operations"),
    ],
)
def test_production_gate_refuses_every_operation_before_authentication_or_effects(
    relay, http, settings, monkeypatch, production_route, writer, method, suffix, view
):
    settings.KODERA_E2EE_RELAY_ENABLED = False
    url = path(relay, suffix.format(room=relay[6], key=uuid4()))
    resolved = resolve(url, urlconf=settings.ROOT_URLCONF)
    assert resolved.func.__module__ == "apps.e2ee.api.views"
    assert resolved.func.__name__ == view

    def authentication_must_not_run(*args, **kwargs):
        raise AssertionError("Disabled confidential transport reached token verification")

    monkeypatch.setattr(relay_http, "verify_configured_token", authentication_must_not_run)
    before = snapshot()
    with acting_as(writer):
        # No bearer, replay key or valid operation body: the gate must precede all of them.
        response = getattr(http[0], method)(url, data={}, content_type="application/json")
    assert response.status_code == 503, response.content
    assert response["Retry-After"] == "1"
    assert response["Cache-Control"] == "no-store"
    assert response["Content-Type"] == "application/problem+json"
    assert "Idempotency-Replayed" not in response
    assert snapshot() == before


def test_production_mount_carries_opaque_bytes_and_replays_once_under_real_writer(
    relay, http, production_route, writer
):
    ciphertext = os.urandom(48)
    key = str(uuid4())
    with acting_as(writer):
        created = send(relay, http, key=key, ciphertext=ciphertext)
        replayed = send(relay, http, key=key, ciphertext=ciphertext)
        received = http[0].get(
            path(relay, f"rooms/{relay[6]}/envelopes"),
            {"deviceId": str(relay[5][0])},
            HTTP_AUTHORIZATION="Bearer " + http[1][0],
        )
    assert created.status_code == 201, created.content
    assert replayed.status_code == 201 and replayed.content == created.content
    assert replayed["Idempotency-Replayed"] == "true"
    assert Envelope.objects.count() == 1
    assert bytes(Envelope.objects.get().ciphertext) == ciphertext
    assert received.status_code == 200, received.content
    assert [item["ciphertext"] for item in received.json()["envelopes"]] == [b64(ciphertext)]
    assert received["Cache-Control"] == "no-store"


def test_production_mount_refuses_foreign_organisation_before_replay_or_writes(
    relay, http, production_route, writer
):
    document = relay[7](
        0,
        "send-application",
        {"deviceId": str(relay[5][0]), "epoch": 0, "ciphertext": b64(os.urandom(32))},
        relay[6],
    )
    before = snapshot()
    with acting_as(writer):
        import json

        response = http[0].post(
            f"/api/v1/organisations/{uuid4()}/confidential/rooms/{relay[6]}/envelopes",
            data=json.dumps(document),
            content_type="application/json",
            HTTP_AUTHORIZATION="Bearer " + http[1][0],
            HTTP_IDEMPOTENCY_KEY=str(uuid4()),
        )
    assert response.status_code == 404, response.content
    assert snapshot() == before


def test_production_mount_refuses_another_members_device_without_replay_or_writes(
    relay, http, production_route, writer
):
    before = snapshot()
    with acting_as(writer):
        response = post(
            relay,
            http,
            "send-application",
            f"rooms/{relay[6]}/envelopes",
            {"deviceId": str(relay[5][0]), "epoch": 0, "ciphertext": b64(os.urandom(32))},
            index=2,
            room=True,
        )
    assert response.status_code == 404, response.content
    assert snapshot() == before


def test_the_gate_covers_every_relay_route():
    """Every route the relay mounts is among those the disabled gate is proven to refuse."""
    gated = {
        "devices",
        "devices/revoke",
        "key-packages",
        "rooms",
        "rooms/{room}/key-packages/claims",
        "rooms/{room}/commits",
        "rooms/{room}/participants/retire",
        "rooms/{room}/envelopes",
        "rooms/{room}/operations/{key}",
    }
    mounted = {
        str(pattern.pattern)
        .removeprefix(relay_urls.ROOT)
        .replace("rooms/<uuid:room_id>/", "rooms/{room}/")
        .replace("<uuid:operation_id>", "{key}")
        for pattern in relay_urls.urlpatterns
    }
    assert mounted == gated


def test_a_well_formed_commit_claim_or_read_is_refused_before_any_effect_when_disabled(
    relay, http, settings, production_route, writer
):
    """Signed, keyed requests that would each take effect with the relay on: 503, nothing kept."""
    settings.KODERA_E2EE_RELAY_ENABLED = True
    from test_e2ee_relay_operations import claim_request, commit_request, publish

    publish(relay, 2)
    claimed = claim_request(relay, 2, epoch=0)
    committed = commit_request(relay, [0], welcome=False)
    settings.KODERA_E2EE_RELAY_ENABLED = False
    key = str(uuid4())
    before = snapshot()
    with acting_as(writer):
        import json

        for suffix, payload, headers in (
            ("key-packages/claims", claimed, {"HTTP_IDEMPOTENCY_KEY": key}),
            ("commits", committed, {"HTTP_IDEMPOTENCY_KEY": key}),
            (f"operations/{key}", {"operation": "commit-epoch", "request": committed}, {}),
            (f"operations/{key}", {"operation": "claim-key-package", "request": claimed}, {}),
        ):
            response = http[0].post(
                path(relay, f"rooms/{relay[6]}/" + suffix),
                data=json.dumps(payload),
                content_type="application/json",
                HTTP_AUTHORIZATION="Bearer " + http[1][0],
                **headers,
            )
            assert response.status_code == 503, (suffix, response.content)
            assert response.json()["type"].endswith("/service-unavailable")
    assert snapshot() == before
    assert not KeyPackage.objects.filter(claimed_at__isnull=False).exists()
    assert Room.objects.get(pk=relay[6]).epoch == 0
