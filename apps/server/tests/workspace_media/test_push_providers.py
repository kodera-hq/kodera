"""Unit tests for worker-only APNs, FCM, and UnifiedPush provider adapters and DEC-3 payloads."""

from __future__ import annotations

import base64
import http.client
import json
import os
import subprocess
import sys
from pathlib import Path
from types import SimpleNamespace

import httpx
import jwt
import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec, rsa

from apps.media import outbound
from apps.notifications import providers


def _apns_key() -> ec.EllipticCurvePrivateKey:
    return ec.generate_private_key(ec.SECP256R1())


def _fcm_key() -> rsa.RSAPrivateKey:
    return rsa.generate_private_key(public_exponent=65537, key_size=2048)


def test_apns_sender_alert_vs_background_headers_payload_and_jwt_rotation():
    private = _apns_key()
    now = [1_750_000_000.0]
    calls: list[tuple[str, dict[str, str], bytes]] = []

    def transport(url: str, headers: dict[str, str], body: bytes) -> providers.ProviderHttpResponse:
        calls.append((url, headers, body))
        return providers.ProviderHttpResponse(status=200)

    sender = providers.Http2ApnsSender(
        key_id="KEY1234567",
        team_id="TEAM123456",
        private_key=private,
        transport=transport,
        clock=lambda: now[0],
    )
    token = "a" * 64
    alert_wakeup = providers.PushWakeupMetadata(
        event_id="$ev1",
        room_id="!room1:kodera.test",
        unread=5,
        prio="high",
    )

    first = sender.send(
        token=token, app_id="io.kodera.app", environment="production", wakeup=alert_wakeup
    )
    assert first == providers.DeliveryResult("delivered")
    assert len(calls) == 1
    url, headers, body = calls[0]
    assert url == f"https://api.push.apple.com/3/device/{token}"
    assert headers["apns-topic"] == "io.kodera.app"
    assert headers["apns-push-type"] == "alert"
    assert headers["apns-priority"] == "10"

    jwt_token = headers["authorization"].removeprefix("bearer ")
    unverified_header = jwt.get_unverified_header(jwt_token)
    assert unverified_header["alg"] == "ES256"
    assert unverified_header["kid"] == "KEY1234567"
    claims = jwt.decode(jwt_token, private.public_key(), algorithms=["ES256"])
    assert claims == {"iss": "TEAM123456", "iat": 1_750_000_000}

    payload = json.loads(body.decode("utf-8"))
    assert payload == {
        "aps": {
            "mutable-content": 1,
            "alert": {"loc-key": "push.new_message"},
            "sound": "default",
            "badge": 5,
        },
        "event_id": "$ev1",
        "room_id": "!room1:kodera.test",
    }

    # Background push (no event_id): strictly background + priority 5 + content-available only.
    now[0] += 600
    second = sender.send(
        token=token,
        app_id="io.kodera.app",
        environment="sandbox",
        wakeup=providers.PushWakeupMetadata(prio="high"),
    )
    assert second == providers.DeliveryResult("delivered")
    assert calls[1][0] == f"https://api.sandbox.push.apple.com/3/device/{token}"
    assert calls[1][1]["authorization"] == headers["authorization"]
    assert calls[1][1]["apns-push-type"] == "background"
    assert calls[1][1]["apns-priority"] == "5"
    bg_payload = json.loads(calls[1][2].decode("utf-8"))
    assert bg_payload == {"aps": {"content-available": 1}}
    assert "alert" not in bg_payload["aps"]
    assert "mutable-content" not in bg_payload["aps"]

    # Past 45-minute TTL: rotates ES256 provider JWT.
    now[0] += 3600
    sender.send(token=token, app_id="io.kodera.app", environment="production", wakeup=alert_wakeup)
    assert calls[2][1]["authorization"] != headers["authorization"]


@pytest.mark.parametrize("unread", [0, 4])
def test_apns_background_payload_strictly_omits_badge_and_alert(unread: int):
    calls: list[tuple[str, dict[str, str], bytes]] = []

    def transport(url: str, headers: dict[str, str], body: bytes) -> providers.ProviderHttpResponse:
        calls.append((url, headers, body))
        return providers.ProviderHttpResponse(status=200)

    sender = providers.Http2ApnsSender(
        key_id="KEY1234567",
        team_id="TEAM123456",
        private_key=_apns_key(),
        transport=transport,
    )
    res = sender.send(
        token="b" * 64,
        app_id="io.kodera.app",
        environment="production",
        wakeup=providers.PushWakeupMetadata(
            event_id=None,
            room_id="!r:example",
            unread=unread,
            prio="high",
        ),
    )
    assert res == providers.DeliveryResult("delivered")
    assert len(calls) == 1
    _, headers, raw_body = calls[0]
    assert headers["apns-push-type"] == "background"
    assert headers["apns-priority"] == "5"
    payload = json.loads(raw_body.decode("utf-8"))
    assert payload == {"aps": {"content-available": 1}}
    assert "room_id" not in payload
    assert "badge" not in payload["aps"]
    assert "alert" not in payload["aps"]
    assert "mutable-content" not in payload["aps"]


def test_apns_invalidates_cached_jwt_on_403_expired_provider_token():
    private = _apns_key()
    now = [1_750_000_000.0]
    seen_auth: list[str] = []

    def transport(
        _url: str, headers: dict[str, str], _body: bytes
    ) -> providers.ProviderHttpResponse:
        seen_auth.append(headers["authorization"])
        if len(seen_auth) == 1:
            return providers.ProviderHttpResponse(
                status=403, body=b'{"reason":"ExpiredProviderToken"}'
            )
        return providers.ProviderHttpResponse(status=200)

    sender = providers.Http2ApnsSender(
        key_id="KEY1234567",
        team_id="TEAM123456",
        private_key=private,
        transport=transport,
        clock=lambda: now[0],
    )
    wakeup = providers.PushWakeupMetadata(event_id="$ev_exp")
    first = sender.send(
        token="a" * 64, app_id="io.kodera.app", environment="production", wakeup=wakeup
    )
    assert first == providers.DeliveryResult("retry", 1, "ExpiredProviderToken")

    now[0] += 2
    second = sender.send(
        token="a" * 64, app_id="io.kodera.app", environment="production", wakeup=wakeup
    )
    assert second == providers.DeliveryResult("delivered")
    assert seen_auth[0] != seen_auth[1]


def test_apns_persistent_httpx_client_streams_bounded_response_and_catches_httpx_error():
    private = _apns_key()
    oversized_body = b"x" * (providers.MAX_PROVIDER_RESPONSE_BYTES + 4096)
    call_count = 0

    def handler(request: httpx.Request) -> httpx.Response:
        nonlocal call_count
        call_count += 1
        if call_count == 1:
            return httpx.Response(200, content=oversized_body)
        raise httpx.ConnectTimeout("apns connect timed out")

    client = httpx.Client(transport=httpx.MockTransport(handler))
    try:
        sender = providers.Http2ApnsSender(
            key_id="KEY1234567",
            team_id="TEAM123456",
            private_key=private,
            http_client=client,
        )
        ok = sender.send(
            token="e" * 64,
            app_id="io.kodera.app",
            environment="production",
            wakeup=providers.PushWakeupMetadata(event_id="$ev_stream"),
        )
        assert ok == providers.DeliveryResult("delivered")

        timed_out = sender.send(
            token="e" * 64,
            app_id="io.kodera.app",
            environment="production",
            wakeup=providers.PushWakeupMetadata(event_id="$ev_timeout"),
        )
        assert timed_out == providers.DeliveryResult("retry", 60, "transport-error")
        assert call_count == 2
    finally:
        client.close()


@pytest.mark.parametrize(
    "status,body,expected_outcome",
    [
        (200, b"", "delivered"),
        (410, b'{"reason":"Unregistered"}', "dead"),
        (400, b'{"reason":"BadDeviceToken"}', "dead"),
        (400, b'{"reason":"DeviceTokenNotForTopic"}', "dead"),
        (400, b'{"reason":"PayloadTooLarge"}', "refused"),
        (429, b'{"reason":"TooManyRequests"}', "retry"),
        (503, b'{"reason":"ServiceUnavailable"}', "retry"),
    ],
)
def test_apns_response_classification(status: int, body: bytes, expected_outcome: str):
    sender = providers.Http2ApnsSender(
        key_id="KEY1234567",
        team_id="TEAM123456",
        private_key=_apns_key(),
        transport=lambda _u, _h, _b: providers.ProviderHttpResponse(
            status=status, body=body, headers={"Retry-After": "90"}
        ),
    )
    res = sender.send(
        token="b" * 64,
        app_id="io.kodera.app",
        environment="production",
        wakeup=providers.PushWakeupMetadata(event_id="$ev"),
    )
    assert res.outcome == expected_outcome
    if expected_outcome == "retry":
        assert res.retry_after == 90


def test_apns_http2_client_disables_ambient_proxy_inheritance(monkeypatch):
    monkeypatch.setenv("HTTPS_PROXY", "http://127.0.0.1:9")
    monkeypatch.setenv("HTTP_PROXY", "http://127.0.0.1:9")
    captured: dict[str, object] = {}

    class _FakeClient:
        def __init__(self, **kwargs):
            captured.update(kwargs)

        def close(self) -> None:
            pass

    monkeypatch.setattr(providers.httpx, "Client", _FakeClient)
    with providers.Http2ApnsSender(
        key_id="KEY1234567",
        team_id="TEAM123456",
        private_key=_apns_key(),
    ) as sender:
        sender._get_client()

    assert captured["http2"] is True
    assert captured["follow_redirects"] is False
    assert captured["trust_env"] is False


def test_fcm_sender_exchanges_cached_rs256_oauth_without_holding_lock():
    private = _fcm_key()
    now = [1_750_000_000.0]
    oauth_calls: list[tuple[str, dict[str, str], bytes]] = []
    fcm_calls: list[tuple[str, dict[str, str], bytes]] = []
    lock_was_free_during_oauth: list[bool] = []
    sender_ref: list[providers.HttpFcmSender] = []

    def token_transport(
        url: str, headers: dict[str, str], body: bytes
    ) -> providers.ProviderHttpResponse:
        oauth_calls.append((url, headers, body))
        acquired = sender_ref[0]._lock.acquire(blocking=False)
        if acquired:
            sender_ref[0]._lock.release()
        lock_was_free_during_oauth.append(acquired)
        return providers.ProviderHttpResponse(
            status=200,
            body=json.dumps(
                {"access_token": f"ya29.tok-{len(oauth_calls)}", "expires_in": 3600}
            ).encode(),
        )

    def send_transport(
        url: str, headers: dict[str, str], body: bytes
    ) -> providers.ProviderHttpResponse:
        fcm_calls.append((url, headers, body))
        return providers.ProviderHttpResponse(status=200, body=b'{"name":"projects/p/messages/1"}')

    sender = providers.HttpFcmSender(
        project_id="kodera-mobile-prod",
        client_email="push@kodera-mobile-prod.iam.gserviceaccount.com",
        private_key=private,
        transport=send_transport,
        token_transport=token_transport,
        clock=lambda: now[0],
    )
    sender_ref.append(sender)
    fcm_token = "fcm_token_" + "x" * 64
    wakeup = providers.PushWakeupMetadata(
        event_id="$ev2",
        room_id="!room2:kodera.test",
        unread=7,
        prio="high",
    )

    first = sender.send(token=fcm_token, app_id="io.kodera.app.android", wakeup=wakeup)
    assert first == providers.DeliveryResult("delivered")
    assert lock_was_free_during_oauth == [True]
    assert len(oauth_calls) == 1
    assert oauth_calls[0][0] == providers.FCM_OAUTH_ENDPOINT

    form_text = oauth_calls[0][2].decode("ascii")
    assertion = form_text.split("assertion=", 1)[1]
    claims = jwt.decode(
        assertion,
        private.public_key(),
        algorithms=["RS256"],
        audience=providers.FCM_OAUTH_ENDPOINT,
        options={"verify_exp": False},
    )
    assert claims["iss"] == "push@kodera-mobile-prod.iam.gserviceaccount.com"
    assert claims["scope"] == providers.FCM_MESSAGING_SCOPE
    assert claims["iat"] == 1_750_000_000
    assert claims["exp"] == 1_750_003_600

    assert (
        fcm_calls[0][0] == "https://fcm.googleapis.com/v1/projects/kodera-mobile-prod/messages:send"
    )
    assert fcm_calls[0][1]["Authorization"] == "Bearer ya29.tok-1"
    body = json.loads(fcm_calls[0][2].decode("utf-8"))
    assert body == {
        "message": {
            "token": fcm_token,
            "android": {"priority": "high"},
            "data": {"event_id": "$ev2", "room_id": "!room2:kodera.test", "unread": "7"},
        }
    }
    assert "notification" not in body["message"]

    # Cached OAuth2 token reused within expiry margin.
    now[0] += 1800
    sender.send(
        token=fcm_token,
        app_id="io.kodera.app.android",
        wakeup=providers.PushWakeupMetadata(prio="low"),
    )
    assert len(oauth_calls) == 1
    assert fcm_calls[1][1]["Authorization"] == "Bearer ya29.tok-1"
    assert json.loads(fcm_calls[1][2])["message"]["android"]["priority"] == "normal"

    # Past expiry margin -> re-exchanges OAuth2 token.
    now[0] += 1800
    sender.send(token=fcm_token, app_id="io.kodera.app.android", wakeup=wakeup)
    assert len(oauth_calls) == 2
    assert fcm_calls[2][1]["Authorization"] == "Bearer ya29.tok-2"


@pytest.mark.parametrize(
    "status,body,expected_outcome",
    [
        (200, b'{"name":"ok"}', "delivered"),
        (
            404,
            b'{"error":{"status":"NOT_FOUND","details":[{"errorCode":"UNREGISTERED"}]}}',
            "dead",
        ),
        # Bare HTTP 404 or NOT_FOUND / top-level status without details[].errorCode must NOT wipe token!
        (404, b"<html>Not Found</html>", "refused"),
        (404, b'{"error":{"status":"NOT_FOUND","message":"Project not found"}}', "refused"),
        (404, b'{"error":{"status":"UNREGISTERED"}}', "refused"),
        # Brittle 400 message substrings must NOT classify as dead!
        (
            400,
            b'{"error":{"status":"INVALID_ARGUMENT","message":"The registration token is not a valid FCM registration token"}}',
            "refused",
        ),
        (429, b'{"error":{"status":"RESOURCE_EXHAUSTED"}}', "retry"),
        (503, b'{"error":{"status":"UNAVAILABLE"}}', "retry"),
    ],
)
def test_fcm_response_classification_strict_unregistered_only(
    status: int, body: bytes, expected_outcome: str
):
    sender = providers.HttpFcmSender(
        project_id="kodera-test-proj",
        client_email="push@kodera-test-proj.iam.gserviceaccount.com",
        private_key=_fcm_key(),
        token_transport=lambda _u, _h, _b: providers.ProviderHttpResponse(
            status=200, body=b'{"access_token":"tok","expires_in":3600}'
        ),
        transport=lambda _u, _h, _b: providers.ProviderHttpResponse(
            status=status, body=body, headers={"Retry-After": "45"}
        ),
    )
    res = sender.send(
        token="fcm_token_" + "z" * 40,
        app_id="io.kodera.app.android",
        wakeup=providers.PushWakeupMetadata(event_id="$ev3"),
    )
    assert res.outcome == expected_outcome
    if expected_outcome == "retry":
        assert res.retry_after == 45


def test_fcm_invalidates_oauth_on_401_and_catches_http_client_exceptions():
    oauth_calls = 0
    fcm_calls = 0

    def token_transport(_u: str, _h: dict[str, str], _b: bytes) -> providers.ProviderHttpResponse:
        nonlocal oauth_calls
        oauth_calls += 1
        return providers.ProviderHttpResponse(
            status=200,
            body=json.dumps({"access_token": f"tok-{oauth_calls}", "expires_in": 3600}).encode(),
        )

    def fcm_transport(_u: str, _h: dict[str, str], _b: bytes) -> providers.ProviderHttpResponse:
        nonlocal fcm_calls
        fcm_calls += 1
        if fcm_calls == 1:
            return providers.ProviderHttpResponse(
                status=401, body=b'{"error":{"status":"UNAUTHENTICATED"}}'
            )
        if fcm_calls == 2:
            raise http.client.IncompleteRead(b"truncated")
        return providers.ProviderHttpResponse(status=200, body=b'{"name":"ok"}')

    sender = providers.HttpFcmSender(
        project_id="kodera-test-proj",
        client_email="push@kodera-test-proj.iam.gserviceaccount.com",
        private_key=_fcm_key(),
        token_transport=token_transport,
        transport=fcm_transport,
    )
    wakeup = providers.PushWakeupMetadata(event_id="$ev_401")
    token = "fcm_token_" + "q" * 40

    first = sender.send(token=token, app_id="io.kodera.app.android", wakeup=wakeup)
    assert first == providers.DeliveryResult("retry", 1, "oauth-token-expired")
    assert oauth_calls == 1

    # Second send must re-exchange OAuth token (invalidated by 401) and catch IncompleteRead cleanly.
    second = sender.send(token=token, app_id="io.kodera.app.android", wakeup=wakeup)
    assert second == providers.DeliveryResult("retry", 60, "transport-error")
    assert oauth_calls == 2

    third = sender.send(token=token, app_id="io.kodera.app.android", wakeup=wakeup)
    assert third == providers.DeliveryResult("delivered")
    assert oauth_calls == 2

    # UnifiedPush also catches http.client.HTTPException cleanly without aborting worker batches.
    def broken_up(_u: str, _h: dict[str, str], _b: bytes) -> providers.ProviderHttpResponse:
        raise http.client.IncompleteRead(b"half")

    up_sender = providers.HttpUnifiedPushSender(transport=broken_up)
    up_res = up_sender.send(
        endpoint="https://ntfy.example.org/topic-broken",
        app_id="io.kodera.app.foss",
        wakeup=wakeup,
    )
    assert up_res == providers.DeliveryResult("retry", 60, "transport-error")


@pytest.mark.parametrize(
    "endpoint",
    [
        "http://up.example.org/push/abc",
        "https://up.example.org:8443/push/abc",
        "https://user:pass@up.example.org/push/abc",
        "https://up.example.org/push/abc#frag",
        "https://127.0.0.1/push/abc",
        "https://1.1.1.1/push/abc",
        "https://169.254.169.254/latest/meta-data",
        "https://10.0.0.1/push/abc",
        "https://[::ffff:127.0.0.1]/push/abc",
        "https://[::ffff:10.0.0.1]/push/abc",
        "https://100.64.0.1/push/abc",
        "https://0x7f000001/push/abc",
        "https://0177.0.0.1/push/abc",
        "https://127.1/push/abc",
        "https://2130706433/push/abc",
        "https://127.0.0.01/push/abc",
    ],
)
def test_unifiedpush_refuses_ssrf_and_all_ip_literal_forms(endpoint: str):
    with pytest.raises((providers.NativeSubscriptionError, outbound.BlockedTargetError)):
        providers.validate_unifiedpush_endpoint(endpoint)

    sender = providers.HttpUnifiedPushSender()
    result = sender.send(
        endpoint=endpoint,
        app_id="io.kodera.app.android",
        wakeup=providers.PushWakeupMetadata(event_id="$ev"),
    )
    assert result.outcome == "refused"


@pytest.mark.parametrize(
    "status,outcome",
    [
        (201, "delivered"),
        (204, "delivered"),
        (404, "dead"),
        (410, "dead"),
        (429, "retry"),
        (502, "retry"),
        (302, "refused"),
    ],
)
def test_unifiedpush_pinned_outbound_transport_and_zero_plaintext(
    monkeypatch, status: int, outcome: str
):
    calls = []
    closed = []

    def fake_request(destination, **kwargs):
        calls.append((destination, kwargs))
        return (
            SimpleNamespace(close=lambda: closed.append("conn")),
            SimpleNamespace(
                status=status,
                read=lambda _n=-1: b"",
                getheader=lambda name, default=None: "75" if name == "Retry-After" else default,
                close=lambda: closed.append("resp"),
            ),
        )

    monkeypatch.setattr(outbound, "request", fake_request)
    sender = providers.HttpUnifiedPushSender()
    result = sender.send(
        endpoint="https://ntfy.example.org/up1234567890",
        app_id="io.kodera.app.android",
        wakeup=providers.PushWakeupMetadata(
            event_id="$ev4", room_id="!r4:kodera.test", unread=2, prio="high"
        ),
    )
    assert result.outcome == outcome
    assert closed == ["resp", "conn"]
    assert len(calls) == 1
    _, sent = calls[0]
    assert sent["method"] == "POST"
    body = json.loads(sent["body"].decode("utf-8"))
    assert body == {
        "notification": {
            "event_id": "$ev4",
            "room_id": "!r4:kodera.test",
            "counts": {"unread": 2},
        }
    }
    if outcome == "retry":
        assert result.retry_after == 75


def test_load_provider_registry_from_env_wires_apns_fcm_and_unifiedpush(tmp_path):
    apns_pem = _apns_key().private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    )
    apns_file = tmp_path / "apns.p8"
    apns_file.write_bytes(apns_pem)

    fcm_pem = (
        _fcm_key()
        .private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        )
        .decode("ascii")
    )
    fcm_file = tmp_path / "fcm.json"
    fcm_file.write_text(
        json.dumps(
            {
                "project_id": "kodera-demo",
                "client_email": "fcm@kodera-demo.iam.gserviceaccount.com",
                "private_key": fcm_pem,
            }
        ),
        encoding="utf-8",
    )

    # Empty env -> unifiedpush only, zero APNs/FCM senders.
    minimal = providers.load_provider_registry_from_env({})
    assert minimal.apns is None and minimal.fcm is None and minimal.unifiedpush is not None

    # Partial APNs env -> refuses startup loudly.
    with pytest.raises(ValueError, match="APNs configuration requires"):
        providers.load_provider_registry_from_env({"KODERA_APNS_KEY_ID": "ABCD123456"})

    # Oversized key file -> refuses without reading unbounded bytes.
    huge_file = tmp_path / "huge.p8"
    huge_file.write_bytes(b"A" * 20_000)
    with pytest.raises(ValueError, match="exceeds size bound"):
        providers.load_apns_sender_from_file(
            key_file=huge_file, key_id="ABCD123456", team_id="TEAM987654"
        )

    # Full worker env -> wires APNs + FCM + UnifiedPush cleanly.
    registry = providers.load_provider_registry_from_env(
        {
            "KODERA_APNS_KEY_FILE": str(apns_file),
            "KODERA_APNS_KEY_ID": "ABCD123456",
            "KODERA_APNS_TEAM_ID": "TEAM987654",
            "KODERA_FCM_SERVICE_ACCOUNT_FILE": str(fcm_file),
        },
        apns_transport=lambda _u, _h, _b: providers.ProviderHttpResponse(status=200),
        fcm_transport=lambda url, _h, _b: providers.ProviderHttpResponse(
            status=200,
            body=b'{"access_token":"tok","expires_in":3600}'
            if url == providers.FCM_OAUTH_ENDPOINT
            else b'{"name":"ok"}',
        ),
        unifiedpush_transport=lambda _u, _h, _b: providers.ProviderHttpResponse(status=201),
    )
    try:
        assert (
            registry.dispatch(
                transport="apns",
                material={"token": "c" * 64, "apnsEnvironment": "production"},
                app_id="io.kodera.app",
                wakeup=providers.PushWakeupMetadata(event_id="$e1"),
            ).outcome
            == "delivered"
        )
        assert (
            registry.dispatch(
                transport="fcm",
                material={"token": "fcm_token_" + "d" * 40},
                app_id="io.kodera.app.android",
                wakeup=providers.PushWakeupMetadata(event_id="$e2"),
            ).outcome
            == "delivered"
        )
        assert (
            registry.dispatch(
                transport="unifiedpush",
                material={"endpoint": "https://ntfy.example.org/topic1"},
                app_id="io.kodera.app.foss",
                wakeup=providers.PushWakeupMetadata(event_id="$e3"),
            ).outcome
            == "delivered"
        )
    finally:
        registry.close()


def test_deploy_push_worker_profile_admits_apns_fcm_while_deploy_api_refuses(tmp_path: Path):
    server_root = Path(__file__).resolve().parents[2]
    apns_file = tmp_path / "apns.p8"
    apns_file.write_bytes(
        _apns_key().private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        )
    )
    fcm_pem = (
        _fcm_key()
        .private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        )
        .decode("ascii")
    )
    fcm_file = tmp_path / "fcm.json"
    fcm_file.write_text(
        json.dumps(
            {
                "project_id": "kodera-worker-test",
                "client_email": "push@kodera-worker-test.iam.gserviceaccount.com",
                "private_key": fcm_pem,
            }
        ),
        encoding="utf-8",
    )

    worker_script = (
        "import django, json, os; django.setup(); "
        "from apps.notifications import providers; "
        "from apps.notifications.management.commands import dispatch_push; "
        "cmd = dispatch_push.Command(); "
        "cmd.check(databases=[]); "
        "reg = providers.load_provider_registry_from_env(os.environ); "
        "print(json.dumps({'cmd': cmd.__class__.__name__, 'apns': reg.apns is not None, 'fcm': reg.fcm is not None, 'up': reg.unifiedpush is not None})); "
        "reg.close()"
    )
    worker_env = {
        "PATH": os.environ.get("PATH", os.defpath),
        "PYTHONPATH": str(server_root),
        "PYTHONDONTWRITEBYTECODE": "1",
        "DJANGO_SETTINGS_MODULE": "config.settings.deploy_push_worker",
        "DATABASE_URL": "postgresql://synthetic:synthetic-pass@private-db.test/core",
        "KODERA_NOTIFICATION_SEAL_KEY": base64.urlsafe_b64encode(b"a" * 32).decode("ascii"),
        "KODERA_APNS_KEY_FILE": str(apns_file),
        "KODERA_APNS_KEY_ID": "ABCD123456",
        "KODERA_APNS_TEAM_ID": "TEAM987654",
        "KODERA_APNS_BUNDLE_ID": "io.kodera.app",
        "KODERA_FCM_PROJECT_ID": "kodera-worker-test",
        "KODERA_FCM_SERVICE_ACCOUNT_FILE": str(fcm_file),
    }
    worker_proc = subprocess.run(  # noqa: S603 - fixed interpreter and inline script
        [sys.executable, "-B", "-c", worker_script],
        cwd=server_root,
        env=worker_env,
        capture_output=True,
        text=True,
        timeout=60,
        check=False,
    )
    assert worker_proc.returncode == 0, worker_proc.stderr[-2000:]
    assert json.loads(worker_proc.stdout.strip().splitlines()[-1]) == {
        "cmd": "Command",
        "apns": True,
        "fcm": True,
        "up": True,
    }

    # Prove `manage.py dispatch_push --help` actually loads under the deployed push-worker profile.
    help_proc = subprocess.run(  # noqa: S603 - fixed interpreter and manage.py command
        [sys.executable, "-B", "manage.py", "dispatch_push", "--help"],
        cwd=server_root,
        env=worker_env,
        capture_output=True,
        text=True,
        timeout=60,
        check=False,
    )
    assert help_proc.returncode == 0, help_proc.stderr[-2000:]
    assert "--key-file" in help_proc.stdout
    assert "--max-jobs" in help_proc.stdout

    # The push worker still enforces ADR-0003 banned/unlisted credential refusals.
    for forbidden_name in ("SCW_SECRET_KEY", "VAULT_TOKEN"):
        refused_worker = subprocess.run(  # noqa: S603
            [sys.executable, "-B", "-c", "import django; django.setup()"],
            cwd=server_root,
            env={**worker_env, forbidden_name: "synthetic-secret"},
            capture_output=True,
            text=True,
            timeout=60,
            check=False,
        )
        assert refused_worker.returncode != 0
        assert (
            refused_worker.stderr.strip().splitlines()[-1]
            == "django.core.exceptions.ImproperlyConfigured: Deployment configuration refused"
        )

    # The customer-facing API profile (`config.settings.deploy`) MUST still refuse APNs/FCM selectors.
    api_base_env = {
        "PATH": os.environ.get("PATH", os.defpath),
        "PYTHONPATH": str(server_root),
        "PYTHONDONTWRITEBYTECODE": "1",
        "DJANGO_SETTINGS_MODULE": "config.settings.deploy",
        "DJANGO_SECRET_KEY": "synthetic-deployment-only-" + "abc0123456789" * 5,
        "DJANGO_ALLOWED_HOSTS": "api.synthetic.test",
        "DATABASE_URL": "postgresql://synthetic:synthetic-pass@private-db.test/core",
    }
    for worker_only_var, worker_only_val in (
        ("KODERA_APNS_KEY_FILE", str(apns_file)),
        ("KODERA_APNS_KEY_ID", "ABCD123456"),
        ("KODERA_FCM_SERVICE_ACCOUNT_FILE", str(fcm_file)),
    ):
        refused_api = subprocess.run(  # noqa: S603
            [sys.executable, "-B", "-c", "import django; django.setup()"],
            cwd=server_root,
            env={**api_base_env, worker_only_var: worker_only_val},
            capture_output=True,
            text=True,
            timeout=60,
            check=False,
        )
        assert refused_api.returncode != 0, f"deploy API unexpectedly booted with {worker_only_var}"
        assert (
            refused_api.stderr.strip().splitlines()[-1]
            == "django.core.exceptions.ImproperlyConfigured: Deployment configuration refused"
        )
