"""Sygnal-compatible Matrix Push Gateway, sealed native subscriptions, DEC-3 zero-plaintext, and writer role."""

from __future__ import annotations

import json
import secrets
from datetime import timedelta
from uuid import uuid4

import pytest
from cryptography.hazmat.primitives.asymmetric import ec
from customer_http_fixtures import http_signer as http_signer
from django.db import connection, transaction
from django.test import override_settings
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
from apps.notifications.models import PresenceLease, PushOutbox, PushSubscription
from apps.workspaces import moderation
from workspace_media.test_notification_services import configured as configured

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
    devices: list[dict[str, object]], *, prio: str = "high"
) -> dict[str, object]:
    """Synapse payload deliberately stuffed with plaintext/metadata that DEC-3 MUST strip."""
    return {
        "notification": {
            "event_id": "$ev_dec3_001",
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


def test_native_subscriptions_seal_with_v3_aad_blinded_digest_and_reject_tampering(
    world, configured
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
    assert apns_row.pushkey_digest is not None and len(apns_row.pushkey_digest) == 64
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

    # WebPush unseal refuses native rows.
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
    assert fcm_row.transport == "fcm"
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
    assert up_row.transport == "unifiedpush"
    assert b"topic-secret-token" not in bytes(up_row.sealed_subscription)
    assert service.native_subscription_data(up_row) == {"endpoint": up_endpoint}

    # Invalid transport/platform/fields combinations refused 422.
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
def test_matrix_push_gateway_http_auth_fail_closed_and_validation(
    world, http, configured, settings
):
    client, _ = http

    # 1) Unconfigured gateway token -> 503 fail-closed.
    settings.KODERA_PUSH_GATEWAY_TOKEN = None
    unconfigured = client.post(
        "/_matrix/push/v1/notify",
        data=json.dumps({"notification": {"devices": []}}),
        content_type="application/json",
        HTTP_AUTHORIZATION=f"Bearer {GATEWAY_SECRET}",
    )
    assert unconfigured.status_code == 503
    assert unconfigured["Cache-Control"] == "no-store"

    # 2) Configured gateway token, but missing/wrong bearer -> 401.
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

    # 3) Non-POST -> 405 with Allow: POST.
    get_resp = client.get(
        "/_matrix/push/v1/notify",
        HTTP_AUTHORIZATION=f"Bearer {GATEWAY_SECRET}",
    )
    assert get_resp.status_code == 405
    assert get_resp["Allow"] == "POST"

    # 4) Malformed JSON, duplicate keys, wrong content-type, invalid fields -> 400.
    auth = {"HTTP_AUTHORIZATION": f"Bearer {GATEWAY_SECRET}"}
    bad_ct = client.post(
        "/_matrix/push/v1/notify",
        data='{"notification":{"devices":[]}}',
        content_type="text/plain",
        **auth,
    )
    assert bad_ct.status_code == 400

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
    ):
        resp = client.post(
            "/_matrix/push/v1/notify",
            data=json.dumps(bad_payload),
            content_type="application/json",
            **auth,
        )
        assert resp.status_code == 400

    # 5) Oversized body (> 65536 bytes) -> 400.
    huge = json.dumps({"notification": {"devices": [], "padding": "A" * 70_000}})
    oversized = client.post(
        "/_matrix/push/v1/notify",
        data=huge,
        content_type="application/json",
        **auth,
    )
    assert oversized.status_code == 400

    # 6) Valid empty devices -> 200 {"rejected":[]}.
    ok = client.post(
        "/_matrix/push/v1/notify",
        data=json.dumps({"notification": {"devices": []}}),
        content_type="application/json",
        **auth,
    )
    assert ok.status_code == 200
    assert ok.json() == {"rejected": []}
    assert ok["Cache-Control"] == "no-store"


@override_settings(ROOT_URLCONF="apps.notifications.api.urls")
def test_gateway_enforces_dec3_zero_plaintext_across_apns_fcm_and_unifiedpush(
    world, http, configured, settings, monkeypatch
):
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

    apns_spy = _RecordingApns()
    fcm_spy = _RecordingFcm()
    up_spy = _RecordingUnifiedPush()
    registry = providers.PushProviderRegistry(apns=apns_spy, fcm=fcm_spy, unifiedpush=up_spy)
    monkeypatch.setattr(providers, "default_registry", lambda: registry)

    payload = _rich_synapse_payload(
        [
            {"app_id": "io.kodera.app", "pushkey": apns_token},
            {"app_id": "io.kodera.app", "pushkey": apns_token},  # duplicate deduplicated
            {"app_id": "io.kodera.app.android", "pushkey": fcm_token},
            {"app_id": "io.kodera.app.foss", "pushkey": up_endpoint},
            {"app_id": "io.kodera.app", "pushkey": "unknown-pushkey-0001"},
        ]
    )
    resp = client.post(
        "/_matrix/push/v1/notify",
        data=json.dumps(payload),
        content_type="application/json",
        **gw_auth,
    )
    assert resp.status_code == 200
    assert resp.json() == {"rejected": ["unknown-pushkey-0001"]}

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
        "aps": {"mutable-content": 1, "content-available": 1, "badge": 4},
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


def test_gateway_foreground_suppression_ic15_rejection_and_dead_token_revocation(world, configured):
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

    # 1) Active desktop foreground lease suppresses mobile push WITHOUT rejecting or revoking.
    desktop_dev = uuid4()
    service.put_presence(
        verified=tokens[3],
        device_id=desktop_dev,
        body={"platform": "desktop", "ttlSeconds": 60},
        request_id=str(uuid4()),
    )
    apns_spy = _RecordingApns()
    fcm_spy = _RecordingFcm(result=providers.DeliveryResult("dead", reason="UNREGISTERED"))
    registry = providers.PushProviderRegistry(apns=apns_spy, fcm=fcm_spy)

    suppressed = gateway.notify_gateway(
        json.dumps(
            _rich_synapse_payload(
                [
                    {"app_id": "io.kodera.app", "pushkey": apns_token},
                    {"app_id": "io.kodera.app.android", "pushkey": fcm_token},
                ]
            )
        ).encode(),
        registry=registry,
    )
    assert suppressed == {"rejected": []}
    assert apns_spy.calls == []
    assert fcm_spy.calls == []
    assert PushSubscription.objects.get(device_id=apns_dev).revoked_at is None
    assert PushSubscription.objects.get(device_id=fcm_dev).revoked_at is None

    # 2) Expire lease -> APNs delivers, FCM reports UNREGISTERED (dead) -> durably revokes FCM only.
    expired = timezone.now() - timedelta(seconds=5)
    PresenceLease.objects.filter(device_id=desktop_dev).update(
        updated_at=expired - timedelta(seconds=60),
        expires_at=expired,
    )
    resumed = gateway.notify_gateway(
        json.dumps(
            _rich_synapse_payload(
                [
                    {"app_id": "io.kodera.app", "pushkey": apns_token},
                    {"app_id": "io.kodera.app.android", "pushkey": fcm_token},
                ]
            )
        ).encode(),
        registry=registry,
    )
    assert resumed == {"rejected": [fcm_token]}
    assert len(apns_spy.calls) == 1
    assert len(fcm_spy.calls) == 1
    assert PushSubscription.objects.get(device_id=apns_dev).revoked_at is None
    assert PushSubscription.objects.get(device_id=fcm_dev).revoked_at is not None

    # 3) Transient retry or unconfigured provider does NOT reject or revoke APNs.
    retry_registry = providers.PushProviderRegistry(
        apns=_RecordingApns(result=providers.DeliveryResult("retry", retry_after=30))
    )
    transient = gateway.notify_gateway(
        json.dumps(
            _rich_synapse_payload([{"app_id": "io.kodera.app", "pushkey": apns_token}])
        ).encode(),
        registry=retry_registry,
    )
    assert transient == {"rejected": []}
    assert PushSubscription.objects.get(device_id=apns_dev).revoked_at is None

    unconfigured_res = gateway.notify_gateway(
        json.dumps(
            _rich_synapse_payload([{"app_id": "io.kodera.app", "pushkey": apns_token}])
        ).encode(),
        registry=providers.PushProviderRegistry(),
    )
    assert unconfigured_res == {"rejected": []}

    # 4) IC-15: Banning member immediately rejects pushkey without calling APNs!
    moderation.moderate(
        verified=tokens[2],
        organisation_id=org.id,
        target_id=members[3].id,
        action="ban",
        reason="Access ended",
        expires_at=None,
        request_id=str(uuid4()),
    )
    apns_after_ban = _RecordingApns()
    banned_res = gateway.notify_gateway(
        json.dumps(
            _rich_synapse_payload([{"app_id": "io.kodera.app", "pushkey": apns_token}])
        ).encode(),
        registry=providers.PushProviderRegistry(apns=apns_after_ban),
    )
    assert banned_res == {"rejected": [apns_token]}
    assert apns_after_ban.calls == []


def test_gateway_dead_response_cannot_revoke_concurrent_replacement_subscription(world, configured):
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
    res = gateway.notify_gateway(
        json.dumps(
            _rich_synapse_payload([{"app_id": "io.kodera.app", "pushkey": old_token}])
        ).encode(),
        registry=providers.PushProviderRegistry(apns=spy),
    )
    assert res == {"rejected": [old_token]}
    row = PushSubscription.objects.get(device_id=device_id)
    assert row.version != old_version
    assert row.revoked_at is None
    assert service.native_subscription_data(row)["token"] == new_token


def test_outbox_dispatcher_handles_native_subscriptions_with_empty_wakeup(world, configured):
    org, _, members, tokens = world
    apns_token = "55556666" * 8
    apns_dev = uuid4()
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
    with transaction.atomic():
        service.record(
            organisation_id=org.id,
            membership_id=members[3].id,
            kind="moderation",
            resource_id=members[3].id,
        )

    spy = _RecordingApns()
    registry = providers.PushProviderRegistry(apns=spy)
    assert dispatcher.dispatch_one(configured, "mailto:operations@example.org", registry=registry)
    assert len(spy.calls) == 1
    assert spy.calls[0]["wakeup"] == providers.PushWakeupMetadata()
    assert PushOutbox.objects.get().state == "delivered"


def test_api_writer_role_runs_native_subscriptions_and_gateway_dead_revocation(world, configured):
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
            # Gateway permanent rejection revokes under kodera_api writer role.
            dead_fcm = _RecordingFcm(result=providers.DeliveryResult("dead", reason="UNREGISTERED"))
            res = gateway.notify_gateway(
                json.dumps(
                    _rich_synapse_payload(
                        [{"app_id": "io.kodera.app.android", "pushkey": fcm_token}]
                    )
                ).encode(),
                registry=providers.PushProviderRegistry(fcm=dead_fcm),
            )
            assert res == {"rejected": [fcm_token]}
            assert (
                refused("UPDATE notifications_pushsubscription SET device_id = device_id")
                == INSUFFICIENT_PRIVILEGE
            )
    finally:
        with pytest.raises(StopIteration):
            next(role_gen)
