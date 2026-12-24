"""Outbox-backed Matrix Push Gateway, sealed native subscriptions, DEC-3 zero-plaintext, worker isolation, and writer role."""

from __future__ import annotations

import io
import json
import secrets
from datetime import timedelta
from pathlib import Path
from types import SimpleNamespace
from uuid import UUID, uuid4

import jwt
import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec, rsa
from customer_http_fixtures import http_signer as http_signer
from django.core.management import CommandError, call_command
from django.db import DatabaseError, connection
from django.test import RequestFactory, override_settings
from django.utils import timezone
from test_access_tokens import frozen_clock as frozen_clock
from test_intake_writer_role import INSUFFICIENT_PRIVILEGE, acting_as, refused
from test_workspace_onboarding import call
from test_workspace_writer_role import _role
from workspace_safety.test_moderation import world as world
from workspace_safety.test_moderation_http import http as http

from apps.media import outbound
from apps.media.context import RefusalError
from apps.notifications import dispatcher, gateway, providers, push, services as service
from apps.notifications.api import views as notification_views
from apps.notifications.models import PresenceLease, PushOutbox, PushSubscription
from apps.workspaces import moderation
from dev.image_context import image_files
from workspace_media.test_notification_services import configured as configured, notice, register

pytestmark = pytest.mark.django_db

GATEWAY_SECRET = "synthetic-gateway-bearer-token-0123456789abcdef"

FORBIDDEN_PLAINTEXT_SENTINELS = (
    "SUPER_SECRET_MESSAGE_BODY",
    "Alice Confidential Sender",
    "Executive Boardroom",
    "#executive-boardroom:kodera.test",
    "@alice:kodera.test",
)


class _RecordingApns:
    def __init__(self, result: providers.DeliveryResult | None = None, on_send=None) -> None:
        self.calls: list[dict[str, object]] = []
        self.result = result or providers.DeliveryResult("delivered")
        self.on_send = on_send

    def send(
        self,
        *,
        token: str,
        app_id: str,
        environment: str,
        wakeup: providers.PushWakeupMetadata,
    ) -> providers.DeliveryResult:
        wire = json.dumps(providers.apns_payload(wakeup), separators=(",", ":"))
        self.calls.append(
            {
                "token": token,
                "app_id": app_id,
                "environment": environment,
                "wakeup": wakeup,
                "wire": wire,
            }
        )
        if self.on_send is not None:
            return self.on_send(token=token, app_id=app_id, environment=environment, wakeup=wakeup)
        return self.result


class _RecordingFcm:
    def __init__(self, result: providers.DeliveryResult | None = None) -> None:
        self.calls: list[dict[str, object]] = []
        self.result = result or providers.DeliveryResult("delivered")

    def send(
        self,
        *,
        token: str,
        app_id: str,
        wakeup: providers.PushWakeupMetadata,
    ) -> providers.DeliveryResult:
        wire = json.dumps(providers.fcm_payload(token, wakeup), separators=(",", ":"))
        self.calls.append({"token": token, "app_id": app_id, "wakeup": wakeup, "wire": wire})
        return self.result


class _RecordingUnifiedPush:
    def __init__(self, result: providers.DeliveryResult | None = None) -> None:
        self.calls: list[dict[str, object]] = []
        self.result = result or providers.DeliveryResult("delivered")

    def send(
        self,
        *,
        endpoint: str,
        app_id: str,
        wakeup: providers.PushWakeupMetadata,
    ) -> providers.DeliveryResult:
        wire = json.dumps(providers.unifiedpush_payload(wakeup), separators=(",", ":"))
        self.calls.append({"endpoint": endpoint, "app_id": app_id, "wakeup": wakeup, "wire": wire})
        return self.result


def _rich_synapse_payload(
    devices: list[dict[str, object]],
    *,
    event_id: str = "$ev_dec3_001",
    prio: str = "high",
) -> dict[str, object]:
    """Synapse payload deliberately stuffed with plaintext/metadata that DEC-3 MUST strip."""
    return {
        "notification": {
            "event_id": event_id,
            "room_id": "!room_dec3:kodera.test",
            "type": "m.room.message",
            "sender": "@alice:kodera.test",
            "sender_display_name": "Alice Confidential Sender",
            "room_name": "Executive Boardroom",
            "room_alias": "#executive-boardroom:kodera.test",
            "prio": prio,
            "content": {
                "msgtype": "m.text",
                "body": "SUPER_SECRET_MESSAGE_BODY",
            },
            "counts": {
                "unread": 4,
                "missed_calls": 1,
            },
            "devices": devices,
        }
    }


def test_providers_module_stays_excluded_from_api_container_image():
    server_root = Path(__file__).resolve().parents[2]
    packaged = image_files(server_root)
    assert "apps/notifications/gateway.py" in packaged
    assert "apps/notifications/validation.py" in packaged
    assert "apps/notifications/providers.py" not in packaged
    assert "apps/notifications/dispatcher.py" not in packaged


def test_native_subscriptions_seal_with_v3_aad_hkdf_digest_and_reject_tampering(
    world, configured, settings
):
    _, _, _, tokens = world
    apns_token = "a1b2c3d4" * 8
    fcm_token = "fcm_reg_token_" + "Q" * 48
    up_endpoint = "https://ntfy.example.org/topic-secret-token"

    apns_dev = uuid4()
    service.put_subscription(
        verified=tokens[3],
        device_id=apns_dev,
        body={
            "transport": "apns",
            "platform": "ios",
            "token": apns_token,
            "appId": "io.kodera.app",
            "apnsEnvironment": "sandbox",
        },
        request_id=str(uuid4()),
    )
    apns_row = PushSubscription.objects.get(device_id=apns_dev)
    assert apns_row.transport == "apns"
    assert apns_row.platform == "ios"
    assert apns_row.app_id == "io.kodera.app"
    assert len(apns_row.pushkey_digest) == 64
    assert apns_row.pushkey_digest == service.pushkey_digest(
        settings.KODERA_NOTIFICATION_SEAL_KEY, apns_token
    )
    assert apns_row.pushkey_digest != apns_row.endpoint_digest
    assert apns_token not in apns_row.pushkey_digest
    assert apns_token not in apns_row.endpoint_digest
    assert apns_token.encode() not in bytes(apns_row.sealed_subscription)
    assert service.native_subscription_data(apns_row) == {
        "token": apns_token,
        "apnsEnvironment": "sandbox",
    }

    # Idempotent re-registration preserves exact version.
    version_before = apns_row.version
    service.put_subscription(
        verified=tokens[3],
        device_id=apns_dev,
        body={
            "transport": "apns",
            "platform": "ios",
            "token": apns_token,
            "appId": "io.kodera.app",
            "apnsEnvironment": "sandbox",
        },
        request_id=str(uuid4()),
    )
    apns_row.refresh_from_db()
    assert apns_row.version == version_before

    # Tampering transport, app_id, or platform fails closed (v3 AAD binding).
    for field, forged in (
        ("transport", "fcm"),
        ("app_id", "io.kodera.other"),
        ("platform", "android"),
    ):
        tampered = PushSubscription.objects.get(pk=apns_row.pk)
        setattr(tampered, field, forged)
        with pytest.raises(RefusalError) as err:
            service.native_subscription_data(tampered)
        assert err.value.status == 503

    with pytest.raises(RefusalError) as err_web:
        service.subscription_data(apns_row)
    assert err_web.value.status == 503

    # FCM and UnifiedPush seal cleanly without raw token/endpoint in DB.
    fcm_dev = uuid4()
    service.put_subscription(
        verified=tokens[3],
        device_id=fcm_dev,
        body={
            "transport": "fcm",
            "platform": "android",
            "token": fcm_token,
            "appId": "io.kodera.app.android",
        },
        request_id=str(uuid4()),
    )
    fcm_row = PushSubscription.objects.get(device_id=fcm_dev)
    assert fcm_token.encode() not in bytes(fcm_row.sealed_subscription)
    assert service.native_subscription_data(fcm_row) == {"token": fcm_token}

    up_dev = uuid4()
    service.put_subscription(
        verified=tokens[3],
        device_id=up_dev,
        body={
            "transport": "unifiedpush",
            "platform": "android",
            "endpoint": up_endpoint,
            "appId": "io.kodera.app.foss",
        },
        request_id=str(uuid4()),
    )
    up_row = PushSubscription.objects.get(device_id=up_dev)
    assert b"topic-secret-token" not in bytes(up_row.sealed_subscription)
    assert service.native_subscription_data(up_row) == {"endpoint": up_endpoint}

    # Invalid transport/platform/SSRF/non-canonical IP forms refused 422.
    for invalid in (
        {"transport": "apns", "platform": "android", "token": apns_token, "appId": "io.kodera.app"},
        {"transport": "fcm", "platform": "ios", "token": fcm_token, "appId": "io.kodera.app"},
        {"transport": "apns", "platform": "ios", "token": "not-hex!", "appId": "io.kodera.app"},
        {"transport": "apns", "platform": "ios", "token": apns_token},
        {
            "transport": "unifiedpush",
            "platform": "android",
            "endpoint": "https://127.0.0.1/up",
            "appId": "io.kodera.app",
        },
        {
            "transport": "unifiedpush",
            "platform": "android",
            "endpoint": "https://127.1/up",
            "appId": "io.kodera.app",
        },
        {
            "transport": "unifiedpush",
            "platform": "android",
            "endpoint": "https://0177.0.0.1/up",
            "appId": "io.kodera.app",
        },
        {
            "transport": "unifiedpush",
            "platform": "android",
            "endpoint": "https://0x7f000001/up",
            "appId": "io.kodera.app",
        },
        {
            "transport": "unifiedpush",
            "platform": "android",
            "endpoint": "https://[::ffff:10.0.0.1]/up",
            "appId": "io.kodera.app",
        },
        {
            "transport": "unifiedpush",
            "platform": "android",
            "endpoint": "http://ntfy.example.org/up",
            "appId": "io.kodera.app",
        },
        {
            "transport": "webpush",
            "platform": "web",
            "endpoint": "https://push.example.org/w",
            "p256dh": push.public_key(ec.generate_private_key(ec.SECP256R1())),
            "auth": push.encode(secrets.token_bytes(16)),
            "appId": "io.kodera.app",
        },
    ):
        with pytest.raises(RefusalError) as bad:
            service.put_subscription(
                verified=tokens[3],
                device_id=uuid4(),
                body=invalid,
                request_id=str(uuid4()),
            )
        assert bad.value.status == 422


@pytest.mark.django_db(transaction=True)
def test_unifiedpush_dns_resolution_runs_in_autocommit(world, configured, monkeypatch):
    _, _, _, tokens = world
    observed = []

    def resolve(*args):
        observed.append(connection.in_atomic_block)
        return []

    monkeypatch.setattr(outbound, "addresses", resolve)
    service.put_subscription(
        verified=tokens[3],
        device_id=uuid4(),
        body={
            "transport": "unifiedpush",
            "platform": "android",
            "endpoint": "https://ntfy.example.org/autocommit",
            "appId": "io.kodera.app.foss",
        },
        request_id=str(uuid4()),
    )
    assert observed == [False]


@override_settings(ROOT_URLCONF="apps.notifications.api.urls")
def test_matrix_push_gateway_http_auth_streaming_bounds_and_db_error_503(
    world, http, configured, settings, monkeypatch
):
    client, _ = http

    # 1) Unconfigured gateway token -> 503 fail-closed with no-store.
    settings.KODERA_PUSH_GATEWAY_TOKEN = None
    unconfigured = client.post(
        "/_matrix/push/v1/notify",
        data=json.dumps({"notification": {"devices": []}}),
        content_type="application/json",
        HTTP_AUTHORIZATION=f"Bearer {GATEWAY_SECRET}",
    )
    assert unconfigured.status_code == 503
    assert unconfigured["Cache-Control"] == "no-store"

    # 2) Configured gateway token, missing/wrong bearer -> 401 with no-store.
    settings.KODERA_PUSH_GATEWAY_TOKEN = GATEWAY_SECRET
    for headers in (
        {},
        {"HTTP_AUTHORIZATION": "Bearer wrong-token"},
        {"HTTP_AUTHORIZATION": "Basic dXNlcjpwYXNz"},
        {"HTTP_AUTHORIZATION": "Bearer " + "x" * 600},
    ):
        denied = client.post(
            "/_matrix/push/v1/notify",
            data=json.dumps({"notification": {"devices": []}}),
            content_type="application/json",
            **headers,
        )
        assert denied.status_code == 401
        assert denied["WWW-Authenticate"] == "Bearer"
        assert denied["Cache-Control"] == "no-store"

    # 3) Non-POST -> 405 with Allow: POST and no-store.
    get_resp = client.get(
        "/_matrix/push/v1/notify",
        HTTP_AUTHORIZATION=f"Bearer {GATEWAY_SECRET}",
    )
    assert get_resp.status_code == 405
    assert get_resp["Allow"] == "POST"
    assert get_resp["Cache-Control"] == "no-store"

    # 4) Malformed JSON, duplicate keys, wrong content-type, invalid fields -> 400.
    auth = {"HTTP_AUTHORIZATION": f"Bearer {GATEWAY_SECRET}"}
    bad_ct = client.post(
        "/_matrix/push/v1/notify",
        data='{"notification":{"devices":[]}}',
        content_type="text/plain",
        **auth,
    )
    assert bad_ct.status_code == 400
    assert bad_ct["Cache-Control"] == "no-store"

    dup_keys = client.post(
        "/_matrix/push/v1/notify",
        data='{"notification":{"devices":[]},"notification":{"devices":[]}}',
        content_type="application/json",
        **auth,
    )
    assert dup_keys.status_code == 400

    for bad_payload in (
        {"notification": {"devices": "not-a-list"}},
        {"notification": {"devices": [{"app_id": "io.kodera.app", "pushkey": "k"}] * 101}},
        {"notification": {"devices": [], "counts": {"unread": True}}},
        {"notification": {"devices": [], "counts": {"unread": -1}}},
        {"notification": {"devices": [], "prio": "urgent"}},
        {"notification": {"devices": [{"app_id": "bad app id!", "pushkey": "k"}]}},
        {"notification": {"devices": [{"app_id": "io.kodera.app", "pushkey": "bad\nkey"}]}},
        {
            "notification": {
                "devices": [
                    {"app_id": "io.kodera.app", "pushkey": "k", "data": {"organisation_id": "bad"}}
                ]
            }
        },
    ):
        resp = client.post(
            "/_matrix/push/v1/notify",
            data=json.dumps(bad_payload),
            content_type="application/json",
            **auth,
        )
        assert resp.status_code == 400
        assert resp["Cache-Control"] == "no-store"

    # 5) Oversized body (> 65536 bytes) -> 413 payload-too-large (fast-path AND stream-read).
    huge = json.dumps({"notification": {"devices": [], "padding": "A" * 70_000}})
    oversized = client.post(
        "/_matrix/push/v1/notify",
        data=huge,
        content_type="application/json",
        **auth,
    )
    assert oversized.status_code == 413
    assert oversized["Cache-Control"] == "no-store"

    # Chunked/missing CONTENT_LENGTH (`wsgi.input_terminated=True`) reads at most limit+1 bytes -> 413.
    stream = io.BytesIO(huge.encode("utf-8"))
    chunked_req = RequestFactory().post(
        "/_matrix/push/v1/notify",
        data="{}",
        content_type="application/json",
        HTTP_AUTHORIZATION=f"Bearer {GATEWAY_SECRET}",
    )
    chunked_req.META["CONTENT_LENGTH"] = ""
    chunked_req.environ["wsgi.input_terminated"] = True
    chunked_req.environ["wsgi.input"] = stream
    oversized_chunked = notification_views.matrix_push_notify(chunked_req)
    assert oversized_chunked.status_code == 413
    assert oversized_chunked["Cache-Control"] == "no-store"
    assert stream.tell() == gateway.MAX_GATEWAY_BODY_BYTES + 1

    # 6) DatabaseError propagates as 503 (fail-loud so Synapse retries; never 200 / false rejected).
    def boom(*_args, **_kwargs):
        raise DatabaseError("simulated transient db error")

    monkeypatch.setattr(gateway, "notify_gateway", boom)
    db_err = client.post(
        "/_matrix/push/v1/notify",
        data=json.dumps({"notification": {"devices": []}}),
        content_type="application/json",
        **auth,
    )
    assert db_err.status_code == 503
    assert db_err["Cache-Control"] == "no-store"


@override_settings(ROOT_URLCONF="apps.notifications.api.urls")
def test_gateway_enqueues_outbox_and_worker_delivers_dec3_zero_plaintext(
    world, http, configured, settings
):
    org, _, _, _ = world
    client, credentials = http
    settings.KODERA_PUSH_GATEWAY_TOKEN = GATEWAY_SECRET
    member_auth = {"HTTP_AUTHORIZATION": "Bearer " + credentials[3]}
    gw_auth = {"HTTP_AUTHORIZATION": f"Bearer {GATEWAY_SECRET}"}

    apns_token = "deadbeef" * 8
    fcm_token = "fcm_device_token_" + "M" * 40
    up_endpoint = "https://ntfy.example.org/dec3-channel"

    # Register all three native transports over real HTTP and validate against OpenAPI 0.77.0.
    for body in (
        {
            "transport": "apns",
            "platform": "ios",
            "token": apns_token,
            "appId": "io.kodera.app",
        },
        {
            "transport": "fcm",
            "platform": "android",
            "token": fcm_token,
            "appId": "io.kodera.app.android",
        },
        {
            "transport": "unifiedpush",
            "platform": "android",
            "endpoint": up_endpoint,
            "appId": "io.kodera.app.foss",
        },
    ):
        resp = client.put(
            f"/api/v1/push/subscriptions/{uuid4()}",
            data=json.dumps(body),
            content_type="application/json",
            **member_auth,
        )
        call(resp, "/push/subscriptions/{device_id}", "put")
        assert resp.status_code == 204

    payload = _rich_synapse_payload(
        [
            {
                "app_id": "io.kodera.app",
                "pushkey": apns_token,
                "data": {"organisation_id": str(org.id)},
            },
            {
                "app_id": "io.kodera.app",
                "pushkey": apns_token,
                "data": {"organisation_id": str(org.id)},
            },
            {"app_id": "io.kodera.app.android", "pushkey": fcm_token},
            {"app_id": "io.kodera.app.foss", "pushkey": up_endpoint},
            {"app_id": "io.kodera.app", "pushkey": "unknown-pushkey-0001"},
        ]
    )
    # Gateway admits asynchronously into PushOutbox without performing any provider I/O!
    resp = client.post(
        "/_matrix/push/v1/notify",
        data=json.dumps(payload),
        content_type="application/json",
        **gw_auth,
    )
    assert resp.status_code == 200
    assert resp["Cache-Control"] == "no-store"
    assert resp.json() == {"rejected": ["unknown-pushkey-0001"]}
    assert PushOutbox.objects.filter(state="pending").count() == 3

    # Re-sending the exact same event_id while pending deduplicates (zero extra rows).
    dup_resp = client.post(
        "/_matrix/push/v1/notify",
        data=json.dumps(payload),
        content_type="application/json",
        **gw_auth,
    )
    assert dup_resp.status_code == 200
    assert PushOutbox.objects.filter(state="pending").count() == 3

    # Verify PushOutbox rows hold strictly opaque DEC-3 metadata.
    for row in PushOutbox.objects.all():
        assert row.event_id == "$ev_dec3_001"
        assert row.room_id == "!room_dec3:kodera.test"
        assert row.unread_count == 4
        assert row.priority == "high"

    # Worker drains PushOutbox asynchronously via provider registry.
    apns_spy = _RecordingApns()
    fcm_spy = _RecordingFcm()
    up_spy = _RecordingUnifiedPush()
    registry = providers.PushProviderRegistry(apns=apns_spy, fcm=fcm_spy, unifiedpush=up_spy)

    dispatched = 0
    while dispatcher.dispatch_one(configured, "mailto:operations@example.org", registry=registry):
        dispatched += 1
    assert dispatched == 3
    assert PushOutbox.objects.filter(state="delivered").count() == 3

    assert len(apns_spy.calls) == 1
    assert len(fcm_spy.calls) == 1
    assert len(up_spy.calls) == 1

    # Strict DEC-3 assertion: ZERO plaintext, sender, or channel name in any provider wire payload!
    for wire in (apns_spy.calls[0]["wire"], fcm_spy.calls[0]["wire"], up_spy.calls[0]["wire"]):
        assert isinstance(wire, str)
        for forbidden in FORBIDDEN_PLAINTEXT_SENTINELS:
            assert forbidden not in wire
        assert "$ev_dec3_001" in wire
        assert "!room_dec3:kodera.test" in wire

    assert json.loads(str(apns_spy.calls[0]["wire"])) == {
        "aps": {
            "mutable-content": 1,
            "alert": {"loc-key": "push.new_message"},
            "sound": "default",
            "badge": 4,
        },
        "event_id": "$ev_dec3_001",
        "room_id": "!room_dec3:kodera.test",
    }
    assert json.loads(str(fcm_spy.calls[0]["wire"])) == {
        "message": {
            "token": fcm_token,
            "android": {"priority": "high"},
            "data": {
                "event_id": "$ev_dec3_001",
                "room_id": "!room_dec3:kodera.test",
                "unread": "4",
            },
        }
    }
    assert json.loads(str(up_spy.calls[0]["wire"])) == {
        "notification": {
            "event_id": "$ev_dec3_001",
            "room_id": "!room_dec3:kodera.test",
            "counts": {"unread": 4},
        }
    }


def test_gateway_foreground_suppression_transient_org_and_ic15_rejection(world, configured):
    org, _, members, tokens = world
    apns_token = "01234567" * 8
    fcm_token = "fcm_token_dead_" + "Z" * 40
    apns_dev = uuid4()
    fcm_dev = uuid4()

    service.put_subscription(
        verified=tokens[3],
        device_id=apns_dev,
        body={
            "transport": "apns",
            "platform": "ios",
            "token": apns_token,
            "appId": "io.kodera.app",
        },
        request_id=str(uuid4()),
    )
    service.put_subscription(
        verified=tokens[3],
        device_id=fcm_dev,
        body={
            "transport": "fcm",
            "platform": "android",
            "token": fcm_token,
            "appId": "io.kodera.app.android",
        },
        request_id=str(uuid4()),
    )

    # 1) Active desktop foreground lease suppresses enqueue WITHOUT rejecting or revoking.
    desktop_dev = uuid4()
    service.put_presence(
        verified=tokens[3],
        device_id=desktop_dev,
        body={"platform": "desktop", "ttlSeconds": 60},
        request_id=str(uuid4()),
    )
    suppressed = gateway.notify_gateway(
        json.dumps(
            _rich_synapse_payload(
                [
                    {"app_id": "io.kodera.app", "pushkey": apns_token},
                    {"app_id": "io.kodera.app.android", "pushkey": fcm_token},
                ]
            )
        ).encode()
    )
    assert suppressed == {"rejected": []}
    assert PushOutbox.objects.count() == 0

    # 2) Expire lease -> enqueues both; worker gets UNREGISTERED for FCM -> revokes FCM & rotates version.
    expired = timezone.now() - timedelta(seconds=5)
    PresenceLease.objects.filter(device_id=desktop_dev).update(
        updated_at=expired - timedelta(seconds=60),
        expires_at=expired,
    )
    fcm_version_before = PushSubscription.objects.get(device_id=fcm_dev).version
    enqueued = gateway.notify_gateway(
        json.dumps(
            _rich_synapse_payload(
                [
                    {"app_id": "io.kodera.app", "pushkey": apns_token},
                    {"app_id": "io.kodera.app.android", "pushkey": fcm_token},
                ]
            )
        ).encode()
    )
    assert enqueued == {"rejected": []}
    assert PushOutbox.objects.filter(state="pending").count() == 2

    apns_spy = _RecordingApns()
    fcm_dead = _RecordingFcm(result=providers.DeliveryResult("dead", reason="UNREGISTERED"))
    registry = providers.PushProviderRegistry(apns=apns_spy, fcm=fcm_dead)
    while dispatcher.dispatch_one(configured, "mailto:operations@example.org", registry=registry):
        pass

    assert len(apns_spy.calls) == 1
    assert len(fcm_dead.calls) == 1
    assert PushSubscription.objects.get(device_id=apns_dev).revoked_at is None
    revoked_fcm = PushSubscription.objects.get(device_id=fcm_dev)
    assert revoked_fcm.revoked_at is not None
    assert revoked_fcm.version != fcm_version_before

    # Next Synapse notify for the revoked FCM token immediately returns it in rejected!
    after_revoke = gateway.notify_gateway(
        json.dumps(
            _rich_synapse_payload(
                [{"app_id": "io.kodera.app.android", "pushkey": fcm_token}],
                event_id="$ev_after_revoke",
            )
        ).encode()
    )
    assert after_revoke == {"rejected": [fcm_token]}

    # 3) Transient organisation suspension skips enqueue WITHOUT permanently rejecting pushkey!
    PushOutbox.objects.all().delete()
    org.state = "suspended"
    org.save(update_fields=["state", "updated_at"])
    transient = gateway.notify_gateway(
        json.dumps(
            _rich_synapse_payload(
                [{"app_id": "io.kodera.app", "pushkey": apns_token}],
                event_id="$ev_suspended",
            )
        ).encode()
    )
    assert transient == {"rejected": []}
    assert PushOutbox.objects.count() == 0

    # Restore org active, then ban member -> definitive IC-15 rejection!
    org.state = "active"
    org.save(update_fields=["state", "updated_at"])
    moderation.moderate(
        verified=tokens[2],
        organisation_id=org.id,
        target_id=members[3].id,
        action="ban",
        reason="Access ended",
        expires_at=None,
        request_id=str(uuid4()),
    )
    PushOutbox.objects.all().delete()
    banned = gateway.notify_gateway(
        json.dumps(
            _rich_synapse_payload(
                [{"app_id": "io.kodera.app", "pushkey": apns_token}],
                event_id="$ev_banned",
            )
        ).encode()
    )
    assert banned == {"rejected": [apns_token]}
    assert PushOutbox.objects.count() == 0


def test_worker_dead_response_cannot_revoke_concurrent_replacement_and_respects_presence(
    world, configured
):
    _, _, _, tokens = world
    old_token = "11112222" * 8
    new_token = "33334444" * 8
    device_id = uuid4()

    service.put_subscription(
        verified=tokens[3],
        device_id=device_id,
        body={
            "transport": "apns",
            "platform": "ios",
            "token": old_token,
            "appId": "io.kodera.app",
        },
        request_id=str(uuid4()),
    )
    old_version = PushSubscription.objects.get(device_id=device_id).version
    gateway.notify_gateway(
        json.dumps(
            _rich_synapse_payload([{"app_id": "io.kodera.app", "pushkey": old_token}])
        ).encode()
    )

    def rotate_during_send(**_kwargs):
        service.put_subscription(
            verified=tokens[3],
            device_id=device_id,
            body={
                "transport": "apns",
                "platform": "ios",
                "token": new_token,
                "appId": "io.kodera.app",
            },
            request_id=str(uuid4()),
        )
        return providers.DeliveryResult("dead", reason="BadDeviceToken")

    spy = _RecordingApns(on_send=rotate_during_send)
    assert dispatcher.dispatch_one(
        configured,
        "mailto:operations@example.org",
        registry=providers.PushProviderRegistry(apns=spy),
    )
    row = PushSubscription.objects.get(device_id=device_id)
    assert row.version != old_version
    assert row.revoked_at is None
    assert service.native_subscription_data(row)["token"] == new_token

    # If foreground presence activates while a native PushOutbox job is queued, worker marks it
    # obsolete without sending or revoking!
    PushOutbox.objects.all().delete()
    gateway.notify_gateway(
        json.dumps(
            _rich_synapse_payload(
                [{"app_id": "io.kodera.app", "pushkey": new_token}], event_id="$ev_pres"
            )
        ).encode()
    )
    service.put_presence(
        verified=tokens[3],
        device_id=uuid4(),
        body={"platform": "web", "ttlSeconds": 60},
        request_id=str(uuid4()),
    )
    spy2 = _RecordingApns()
    assert dispatcher.dispatch_one(
        configured,
        "mailto:operations@example.org",
        registry=providers.PushProviderRegistry(apns=spy2),
    )
    assert spy2.calls == []
    assert PushOutbox.objects.get().state == "obsolete"
    assert PushSubscription.objects.get(device_id=device_id).revoked_at is None


def test_dispatch_push_command_wires_load_provider_registry_from_env(
    world, configured, tmp_path, monkeypatch
):
    _, _, _, tokens = world
    vapid_file = tmp_path / "vapid.pem"
    vapid_file.write_bytes(
        configured.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        )
    )
    up_endpoint = "https://ntfy.example.org/cmd-wired"
    service.put_subscription(
        verified=tokens[3],
        device_id=uuid4(),
        body={
            "transport": "unifiedpush",
            "platform": "android",
            "endpoint": up_endpoint,
            "appId": "io.kodera.app.foss",
        },
        request_id=str(uuid4()),
    )
    gateway.notify_gateway(
        json.dumps(
            _rich_synapse_payload([{"app_id": "io.kodera.app.foss", "pushkey": up_endpoint}])
        ).encode()
    )
    spy_up = _RecordingUnifiedPush()
    monkeypatch.setattr(
        providers,
        "load_provider_registry_from_env",
        lambda _env: providers.PushProviderRegistry(unifiedpush=spy_up),
    )
    call_command(
        "dispatch_push",
        key_file=vapid_file,
        subject="mailto:operations@example.org",
        max_jobs=10,
    )
    assert len(spy_up.calls) == 1
    assert PushOutbox.objects.get().state == "delivered"


def _pem(key, password: bytes | None = None) -> bytes:
    return key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.BestAvailableEncryption(password)
        if password
        else serialization.NoEncryption(),
    )


def _queue_wakeups(world, *transports: str) -> None:
    """Queue one wakeup per listed transport, claimable in the listed order."""
    for transport in transports:
        if transport == "webpush":
            register(world, endpoint=f"https://push.example.org/{uuid4()}")
            continue
        material = {
            "apns": {"platform": "ios", "token": "5a5a5a5a" * 8},
            "fcm": {"platform": "android", "token": "fcm_batch_token_" + "B" * 40},
            "unifiedpush": {"platform": "android", "endpoint": "https://ntfy.example.org/batch"},
        }[transport]
        service.put_subscription(
            verified=world[3][3],
            device_id=uuid4(),
            body={"transport": transport, "appId": "io.kodera.app", **material},
            request_id=str(uuid4()),
        )
    notice(world)
    rows: dict[str, list[PushOutbox]] = {}
    for row in PushOutbox.objects.select_related("subscription"):
        rows.setdefault(row.subscription.transport, []).append(row)
    start = timezone.now() - timedelta(minutes=1)
    for position, transport in enumerate(transports):
        PushOutbox.objects.filter(pk=rows[transport].pop().pk).update(
            available_at=start + timedelta(seconds=position)
        )


@pytest.fixture
def native_spies(monkeypatch):
    apns, fcm, unifiedpush = _RecordingApns(), _RecordingFcm(), _RecordingUnifiedPush()
    monkeypatch.setattr(
        providers,
        "load_provider_registry_from_env",
        lambda _env: providers.PushProviderRegistry(apns=apns, fcm=fcm, unifiedpush=unifiedpush),
    )
    return apns, fcm, unifiedpush


@pytest.fixture
def web_sends(monkeypatch):
    calls = []
    monkeypatch.setattr(push, "send", lambda *args: calls.append(args) or push.Result("delivered"))
    return calls


@pytest.mark.parametrize(
    "defect",
    [
        "unset",
        "absent",
        "empty",
        "garbage",
        "oversized",
        "encrypted",
        "curve",
        "rsa",
        "mismatched",
        "undiscovered",
        "no-subject",
        "mailto:ops",
        "https://localhost",
    ],
)
def test_unusable_vapid_configuration_retries_only_the_web_push_job_of_a_mixed_batch(
    world, configured, settings, tmp_path, native_spies, web_sends, defect
):
    apns, fcm, unifiedpush = native_spies
    key_file = tmp_path / "vapid.pem"
    content = {
        "unset": None,
        "absent": None,
        "empty": b"",
        "garbage": b"not a private key",
        "oversized": _pem(configured) + b"\n" * 16384,
        "encrypted": _pem(configured, b"synthetic-passphrase"),
        "curve": _pem(ec.generate_private_key(ec.SECP384R1())),
        "rsa": _pem(rsa.generate_private_key(public_exponent=65537, key_size=2048)),
        "mismatched": _pem(ec.generate_private_key(ec.SECP256R1())),
    }.get(defect, _pem(configured))
    if content is not None:
        key_file.write_bytes(content)
    options: dict[str, object] = {} if defect == "unset" else {"key_file": key_file}
    if defect.startswith(("mailto:", "https:")):
        options["subject"] = defect
    elif defect != "no-subject":
        options["subject"] = "mailto:operations@example.org"
    # The Web Push job is claimed first, ahead of every native job.
    _queue_wakeups(world, "webpush", "apns", "fcm", "unifiedpush")
    if defect == "undiscovered":
        settings.KODERA_PUSH_VAPID_PUBLIC_KEY = None
    stdout = io.StringIO()
    before = timezone.now()

    with pytest.raises(CommandError) as failure:
        call_command("dispatch_push", stdout=stdout, max_jobs=10, **options)

    # Exact output: no key path, key material or parser message is disclosed.
    assert str(failure.value) == "the worker VAPID key is unavailable"
    assert stdout.getvalue() == "Processed 4 push outbox jobs\n"
    assert web_sends == []
    assert len(apns.calls) == len(fcm.calls) == len(unifiedpush.calls) == 1
    jobs = {row.subscription.transport: row for row in PushOutbox.objects.all()}
    assert {name: (row.state, row.attempts) for name, row in jobs.items()} == {
        "webpush": ("pending", 1),
        "apns": ("delivered", 1),
        "fcm": ("delivered", 1),
        "unifiedpush": ("delivered", 1),
    }
    web = jobs["webpush"]
    assert web.lease_id is None and web.lease_expires_at is None
    assert web.available_at >= before + timedelta(seconds=60)
    assert web.subscription.revoked_at is None

    # Once the configuration is repaired, a later run delivers the retained Web Push job.
    settings.KODERA_PUSH_VAPID_PUBLIC_KEY = push.public_key(configured)
    key_file.write_bytes(_pem(configured))
    PushOutbox.objects.filter(pk=web.pk).update(available_at=before)
    call_command(
        "dispatch_push",
        stdout=io.StringIO(),
        key_file=key_file,
        subject="mailto:operations@example.org",
    )
    web.refresh_from_db()
    assert (web.state, web.attempts) == ("delivered", 2)
    assert len(web_sends) == len(apns.calls) == len(fcm.calls) == len(unifiedpush.calls) == 1


@pytest.mark.parametrize("defect", ["mismatched", "corrupt"])
def test_vapid_key_repaired_during_a_batch_signs_the_next_web_push_job(
    world, configured, tmp_path, native_spies, web_sends, defect
):
    apns, _, _ = native_spies
    key_file = tmp_path / "vapid.pem"
    key_file.write_bytes(
        _pem(ec.generate_private_key(ec.SECP256R1()))
        if defect == "mismatched"
        else b"not a private key"
    )
    _queue_wakeups(world, "webpush", "apns", "webpush")
    first, _, second = PushOutbox.objects.order_by("available_at")

    def repair(**_kwargs):
        key_file.write_bytes(_pem(configured))
        return providers.DeliveryResult("delivered")

    # The operator replaces the file while the native job between both Web Push jobs is sent.
    apns.on_send = repair

    # The first job was still affected, so the run alerts the operator.
    with pytest.raises(CommandError, match="^the worker VAPID key is unavailable$"):
        call_command(
            "dispatch_push",
            stdout=io.StringIO(),
            key_file=key_file,
            subject="mailto:operations@example.org",
        )

    first.refresh_from_db()
    second.refresh_from_db()
    assert (first.state, first.attempts) == ("pending", 1)
    assert (second.state, second.attempts) == ("delivered", 1)
    assert [push.public_key(signer) for _, signer, _ in web_sends] == [push.public_key(configured)]


@pytest.mark.parametrize(
    "previous_attempts,settled", [(8, ("pending", 9)), (9, ("failed", 10))], ids=["ninth", "tenth"]
)
def test_unusable_vapid_key_fails_a_web_push_job_only_at_its_tenth_attempt(
    world, configured, native_spies, web_sends, previous_attempts, settled
):
    _queue_wakeups(world, "webpush", "apns")
    PushOutbox.objects.update(attempts=previous_attempts)

    with pytest.raises(CommandError, match="^the worker VAPID key is unavailable$"):
        call_command("dispatch_push", stdout=io.StringIO())

    jobs = {row.subscription.transport: row for row in PushOutbox.objects.all()}
    web, native = jobs["webpush"], jobs["apns"]
    assert (web.state, web.attempts) == settled
    assert web.lease_id is None and web.lease_expires_at is None
    assert web.subscription.revoked_at is None
    assert (native.state, native.attempts) == ("delivered", previous_attempts + 1)
    assert web_sends == []


@pytest.mark.parametrize("subject", ["mailto:ops", "https://localhost", "https://[malformed"])
def test_invalid_vapid_subject_is_never_a_permanent_refusal(
    world, configured, monkeypatch, subject
):
    monkeypatch.setattr(outbound, "request", lambda *a, **k: pytest.fail("the wakeup was sent"))
    _queue_wakeups(world, "webpush")

    # An already loaded key bypasses the command's loader and reaches the request builder.
    assert dispatcher.dispatch_one(configured, subject)

    job = PushOutbox.objects.get()
    assert (job.state, job.attempts) == ("pending", 1)


@pytest.mark.parametrize("transports", [("unifiedpush",), ("apns", "fcm", "unifiedpush")])
def test_native_only_batch_needs_no_vapid_configuration(
    world, configured, settings, native_spies, web_sends, transports
):
    settings.KODERA_PUSH_VAPID_PUBLIC_KEY = None
    _queue_wakeups(world, *transports)
    stdout = io.StringIO()

    call_command("dispatch_push", stdout=stdout)

    count = len(transports)
    assert stdout.getvalue() == f"Processed {count} push outbox jobs\n"
    assert [len(spy.calls) for spy in native_spies] == [
        int(name in transports) for name in ("apns", "fcm", "unifiedpush")
    ]
    assert web_sends == []
    assert list(PushOutbox.objects.values_list("state", "attempts")) == [("delivered", 1)] * count


def test_valid_vapid_key_is_loaded_once_and_signs_every_web_push_job(
    world, configured, tmp_path, monkeypatch, native_spies
):
    apns, fcm, _ = native_spies
    key_file = tmp_path / "vapid.pem"
    key_file.write_bytes(_pem(configured))
    _queue_wakeups(world, "webpush", "apns", "webpush", "fcm")
    loads, sent = [], []
    load = serialization.load_pem_private_key

    def record_load(raw, password):
        loads.append(raw)
        return load(raw, password=password)

    def request(destination, **kwargs):
        sent.append((destination, kwargs))
        return SimpleNamespace(close=lambda: None), SimpleNamespace(
            status=201, close=lambda: None, getheader=lambda _name, default=None: default
        )

    monkeypatch.setattr(serialization, "load_pem_private_key", record_load)
    monkeypatch.setattr(outbound, "request", request)

    call_command(
        "dispatch_push",
        stdout=io.StringIO(),
        key_file=key_file,
        subject="mailto:operations@example.org",
    )

    assert len(loads) == 1
    assert len(apns.calls) == len(fcm.calls) == 1
    assert list(PushOutbox.objects.values_list("state", "attempts")) == [("delivered", 1)] * 4
    assert len({destination.url for destination, _ in sent}) == len(sent) == 2
    for _, kwargs in sent:
        assert kwargs["method"] == "POST" and kwargs["body"] == b""
        token, public = kwargs["headers"]["Authorization"].removeprefix("vapid t=").split(", k=")
        claims = jwt.decode(
            token,
            configured.public_key(),
            algorithms=["ES256"],
            audience="https://push.example.org",
        )
        assert claims["sub"] == "mailto:operations@example.org"
        assert public == push.public_key(configured)


def test_api_writer_role_runs_native_subscriptions_and_gateway_outbox_enqueue(world, configured):
    _, _, _, tokens = world
    role_gen = _role()
    writer = next(role_gen)
    try:
        with acting_as(writer):
            dev_id = uuid4()
            apns_token = "77778888" * 8
            fcm_token = "fcm_writer_token_" + "W" * 40
            service.put_subscription(
                verified=tokens[3],
                device_id=dev_id,
                body={
                    "transport": "apns",
                    "platform": "ios",
                    "token": apns_token,
                    "appId": "io.kodera.app",
                },
                request_id=str(uuid4()),
            )
            # Rotate same device to FCM under kodera_api writer role.
            service.put_subscription(
                verified=tokens[3],
                device_id=dev_id,
                body={
                    "transport": "fcm",
                    "platform": "android",
                    "token": fcm_token,
                    "appId": "io.kodera.app.android",
                },
                request_id=str(uuid4()),
            )
            # Gateway resolves blinded digest and enqueues PushOutbox under kodera_api writer role.
            res = gateway.notify_gateway(
                json.dumps(
                    _rich_synapse_payload(
                        [
                            {"app_id": "io.kodera.app.android", "pushkey": fcm_token},
                            {"app_id": "io.kodera.app", "pushkey": apns_token},
                        ]
                    )
                ).encode()
            )
            # Old rotated APNs token is no longer active -> rejected; active FCM token -> enqueued.
            assert res == {"rejected": [apns_token]}
            assert PushOutbox.objects.filter(state="pending", event_id="$ev_dec3_001").count() == 1
            assert (
                refused("UPDATE notifications_pushsubscription SET device_id = device_id")
                == INSUFFICIENT_PRIVILEGE
            )
            assert (
                refused("UPDATE notifications_pushoutbox SET state = 'delivered'")
                == INSUFFICIENT_PRIVILEGE
            )
    finally:
        with pytest.raises(StopIteration):
            next(role_gen)


def test_gateway_unifiedpush_canonicalizes_endpoint_across_registration_and_notify(
    world, configured
):
    _, _, _, tokens = world
    raw_endpoint = "https://Push.example.org:443/topic"
    canonical_endpoint = "https://push.example.org/topic"

    service.put_subscription(
        verified=tokens[3],
        device_id=uuid4(),
        body={
            "transport": "unifiedpush",
            "platform": "android",
            "endpoint": raw_endpoint,
            "appId": "io.kodera.app.foss",
        },
        request_id=str(uuid4()),
    )

    first = gateway.notify_gateway(
        json.dumps(
            _rich_synapse_payload(
                [{"app_id": "io.kodera.app.foss", "pushkey": raw_endpoint}],
                event_id="$ev_up_raw",
            )
        ).encode()
    )
    second = gateway.notify_gateway(
        json.dumps(
            _rich_synapse_payload(
                [{"app_id": "io.kodera.app.foss", "pushkey": canonical_endpoint}],
                event_id="$ev_up_canonical",
            )
        ).encode()
    )
    assert first == {"rejected": []}
    assert second == {"rejected": []}
    assert PushOutbox.objects.filter(state="pending").count() == 2


def test_gateway_partial_unique_constraint_and_concurrent_savepoint_dedup(world, configured):
    from django.db import IntegrityError, transaction

    _, _, _, tokens = world
    apns_token = "88889999" * 8
    dev_id = uuid4()
    service.put_subscription(
        verified=tokens[3],
        device_id=dev_id,
        body={
            "transport": "apns",
            "platform": "ios",
            "token": apns_token,
            "appId": "io.kodera.app",
        },
        request_id=str(uuid4()),
    )
    sub = PushSubscription.objects.get(device_id=dev_id)
    wakeup = providers.PushWakeupMetadata(event_id="$ev_unique_race", room_id="!r:kodera.test")

    assert gateway._enqueue_outbox_wakeup(subscription=sub, wakeup=wakeup) is True

    # Direct duplicate active insert is rejected by PostgreSQL partial unique index.
    with pytest.raises(IntegrityError):
        with transaction.atomic():
            PushOutbox.objects.create(
                subscription=sub,
                subscription_version=sub.version,
                available_at=timezone.now(),
                event_id="$ev_unique_race",
                room_id="!r:kodera.test",
                priority="high",
            )

    # Simulate a concurrent race where `.exists()` missed the row right before `create()` hit IntegrityError.
    with transaction.atomic():
        original_filter = PushOutbox.objects.filter
        calls = 0

        def race_filter(*args, **kwargs):
            nonlocal calls
            calls += 1
            if calls == 1:
                return PushOutbox.objects.none()
            return original_filter(*args, **kwargs)

        with pytest.MonkeyPatch.context() as mp:
            mp.setattr(PushOutbox.objects, "filter", race_filter)
            assert gateway._enqueue_outbox_wakeup(subscription=sub, wakeup=wakeup) is False
        # Outer transaction must still be healthy after savepoint recovery.
        assert PushOutbox.objects.filter(event_id="$ev_unique_race").count() == 1

    # Once delivered, the partial unique constraint allows a subsequent retry/redelivery row.
    PushOutbox.objects.filter(event_id="$ev_unique_race").update(state="delivered")
    assert gateway._enqueue_outbox_wakeup(subscription=sub, wakeup=wakeup) is True
    assert PushOutbox.objects.filter(event_id="$ev_unique_race").count() == 2


def test_gateway_truncated_candidate_cap_never_rejects_pushkey(world, configured):
    from apps.identity.models import Identity, User
    from apps.orgs.models import Membership, Organisation, SlugReservation
    from apps.workspaces.models import Workspace, WorkspaceMemberRestriction

    apns_token = "abcd1234" * 8
    key = service.seal_key()
    digest = service.pushkey_digest(key, apns_token)

    # Create 17 active PushSubscription rows sharing the same (pushkey_digest, app_id):
    # first 16 belong to banned members (ineligible), 17th belongs to an active member beyond cap.
    for idx in range(17):
        slug = f"cap-{idx}-{uuid4().hex[:8]}"
        org = Organisation.objects.create(
            slug=slug,
            realm=slug,
            name=f"Cap Org {idx}",
            issuer=f"https://identity.example.org/realms/{slug}",
            state="active",
        )
        SlugReservation.objects.create(
            organisation=org,
            slug=slug,
            namespace="organisation",
            state="permanent",
            protected_at=timezone.now(),
        )
        workspace = Workspace.objects.create(organisation=org)
        user = User.objects.create(email=f"cap-{slug}@example.org", enabled=True)
        Identity.objects.create(
            user=user,
            organisation=org,
            issuer=org.issuer,
            realm=slug,
            subject=f"cap-sub-{slug}",
            email=user.email,
            enabled=True,
        )
        member = Membership.objects.create(
            organisation=org,
            user=user,
            role="org_owner",
            state="active",
            accepted_at=timezone.now(),
        )
        if idx < 16:
            WorkspaceMemberRestriction.objects.create(
                workspace=workspace,
                membership=member,
                banned=True,
                kicked=False,
            )
        # Deterministic ordered UUIDs ensure rows 0..15 (banned) sort strictly before row 16 (active)
        # under `.order_by("id")` so row 16 always falls beyond the 16-row candidate cap.
        sub_id = UUID(f"00000000-0000-4000-8000-{idx + 1:012x}")
        version = uuid4()
        device_id = uuid4()
        aad = service.associated_v3(
            SimpleNamespace(
                id=sub_id,
                organisation_id=org.id,
                membership_id=member.id,
                device_id=device_id,
                version=version,
                platform="ios",
                transport="apns",
                app_id="io.kodera.app",
            )
        )
        from core import sealing

        sealed = sealing.seal(
            key,
            aad,
            json.dumps({"token": apns_token, "apnsEnvironment": "production"}).encode("utf-8"),
        )
        PushSubscription.objects.create(
            id=sub_id,
            organisation=org,
            membership=member,
            device_id=device_id,
            platform="ios",
            transport="apns",
            app_id="io.kodera.app",
            version=version,
            endpoint_digest=service.native_endpoint_digest(
                key, transport="apns", app_id="io.kodera.app", pushkey=apns_token
            ),
            pushkey_digest=digest,
            sealed_subscription=sealed,
        )

    res = gateway.notify_gateway(
        json.dumps(
            _rich_synapse_payload(
                [{"app_id": "io.kodera.app", "pushkey": apns_token}],
                event_id="$ev_truncated_17",
            )
        ).encode()
    )
    # Candidate scan hit the 16-row truncation cap -> treated as transient, NEVER rejected,
    # and the 17th row beyond the cap is not enqueued.
    assert res == {"rejected": []}
    assert PushOutbox.objects.count() == 0


def test_gateway_aggregates_per_pushkey_across_mixed_organisations(world, configured):
    from apps.identity.models import Identity, User
    from apps.orgs.models import Membership, Organisation, SlugReservation
    from apps.workspaces.models import Workspace
    from core import sealing

    org_a, _, members_a, tokens_a = world
    apns_token = "fedcba98" * 8
    dev_a = uuid4()
    service.put_subscription(
        verified=tokens_a[3],
        device_id=dev_a,
        body={
            "transport": "apns",
            "platform": "ios",
            "token": apns_token,
            "appId": "io.kodera.app",
        },
        request_id=str(uuid4()),
    )
    # Ban the member in org_a so org_a's scoped entry is definitively rejected.
    moderation.moderate(
        verified=tokens_a[2],
        organisation_id=org_a.id,
        target_id=members_a[3].id,
        action="ban",
        reason="Removed from org A",
        expires_at=None,
        request_id=str(uuid4()),
    )
    PushOutbox.objects.all().delete()

    # Same pushkey registered in active org_b.
    slug_b = f"orgb-{uuid4().hex[:8]}"
    org_b = Organisation.objects.create(
        slug=slug_b,
        realm=slug_b,
        name="Active Org B",
        issuer=f"https://identity.example.org/realms/{slug_b}",
        state="active",
    )
    SlugReservation.objects.create(
        organisation=org_b,
        slug=slug_b,
        namespace="organisation",
        state="permanent",
        protected_at=timezone.now(),
    )
    Workspace.objects.create(organisation=org_b)
    user_b = User.objects.create(email=f"mixed-{slug_b}@example.org", enabled=True)
    Identity.objects.create(
        user=user_b,
        organisation=org_b,
        issuer=org_b.issuer,
        realm=slug_b,
        subject=f"mixed-sub-{slug_b}",
        email=user_b.email,
        enabled=True,
    )
    member_b = Membership.objects.create(
        organisation=org_b,
        user=user_b,
        role="org_owner",
        state="active",
        accepted_at=timezone.now(),
    )
    key = service.seal_key()
    sub_b_id = uuid4()
    ver_b = uuid4()
    dev_b = uuid4()
    aad_b = service.associated_v3(
        SimpleNamespace(
            id=sub_b_id,
            organisation_id=org_b.id,
            membership_id=member_b.id,
            device_id=dev_b,
            version=ver_b,
            platform="ios",
            transport="apns",
            app_id="io.kodera.app",
        )
    )
    PushSubscription.objects.create(
        id=sub_b_id,
        organisation=org_b,
        membership=member_b,
        device_id=dev_b,
        platform="ios",
        transport="apns",
        app_id="io.kodera.app",
        version=ver_b,
        endpoint_digest=service.native_endpoint_digest(
            key, transport="apns", app_id="io.kodera.app", pushkey=apns_token
        ),
        pushkey_digest=service.pushkey_digest(key, apns_token),
        sealed_subscription=sealing.seal(
            key,
            aad_b,
            json.dumps({"token": apns_token, "apnsEnvironment": "production"}).encode("utf-8"),
        ),
    )

    # Order 1: rejected org_a first, active org_b second -> pushkey MUST NOT be rejected.
    res_ab = gateway.notify_gateway(
        json.dumps(
            _rich_synapse_payload(
                [
                    {
                        "app_id": "io.kodera.app",
                        "pushkey": apns_token,
                        "data": {"organisation_id": str(org_a.id)},
                    },
                    {
                        "app_id": "io.kodera.app",
                        "pushkey": apns_token,
                        "data": {"organisation_id": str(org_b.id)},
                    },
                ],
                event_id="$ev_mixed_ab",
            )
        ).encode()
    )
    assert res_ab == {"rejected": []}
    assert PushOutbox.objects.filter(event_id="$ev_mixed_ab", subscription_id=sub_b_id).count() == 1

    # Order 2: active org_b first, rejected org_a second -> pushkey MUST NOT be rejected.
    res_ba = gateway.notify_gateway(
        json.dumps(
            _rich_synapse_payload(
                [
                    {
                        "app_id": "io.kodera.app",
                        "pushkey": apns_token,
                        "data": {"organisation_id": str(org_b.id)},
                    },
                    {
                        "app_id": "io.kodera.app",
                        "pushkey": apns_token,
                        "data": {"organisation_id": str(org_a.id)},
                    },
                ],
                event_id="$ev_mixed_ba",
            )
        ).encode()
    )
    assert res_ba == {"rejected": []}
    assert PushOutbox.objects.filter(event_id="$ev_mixed_ba", subscription_id=sub_b_id).count() == 1
