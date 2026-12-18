"""Unit tests for APNs, FCM, and UnifiedPush provider adapters and DEC-3 zero-plaintext payloads."""

from __future__ import annotations

import json
from types import SimpleNamespace

import jwt
import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec, rsa

from apps.media import outbound
from apps.notifications import providers

SECRET_STRINGS = (
    "TOP SECRET BODY",
    "Alice Secret",
    "Boardroom Channel",
    "#boardroom:kodera.test",
    "@alice:kodera.test",
)


def _apns_key() -> ec.EllipticCurvePrivateKey:
    return ec.generate_private_key(ec.SECP256R1())


def _fcm_key() -> rsa.RSAPrivateKey:
    return rsa.generate_private_key(public_exponent=65537, key_size=2048)


def test_apns_sender_mints_cached_es256_jwt_and_strict_dec3_payload():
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
    wakeup = providers.PushWakeupMetadata(
        event_id="$ev1",
        room_id="!room1:kodera.test",
        unread=5,
        prio="high",
    )

    first = sender.send(
        token=token, app_id="io.kodera.app", environment="production", wakeup=wakeup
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
        "aps": {"mutable-content": 1, "content-available": 1, "badge": 5},
        "event_id": "$ev1",
        "room_id": "!room1:kodera.test",
    }
    assert "alert" not in payload["aps"]

    # Within 45-minute cache window: exact same JWT reused; sandbox targets sandbox host.
    now[0] += 600
    second = sender.send(
        token=token,
        app_id="io.kodera.app",
        environment="sandbox",
        wakeup=providers.PushWakeupMetadata(prio="low"),
    )
    assert second == providers.DeliveryResult("delivered")
    assert calls[1][0] == f"https://api.sandbox.push.apple.com/3/device/{token}"
    assert calls[1][1]["authorization"] == headers["authorization"]
    assert calls[1][1]["apns-push-type"] == "background"
    assert calls[1][1]["apns-priority"] == "5"

    # Past 45-minute TTL: rotates ES256 provider JWT.
    now[0] += 3600
    sender.send(token=token, app_id="io.kodera.app", environment="production", wakeup=wakeup)
    assert calls[2][1]["authorization"] != headers["authorization"]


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


def test_fcm_sender_exchanges_cached_rs256_oauth_and_sends_data_only_payload():
    private = _fcm_key()
    now = [1_750_000_000.0]
    oauth_calls: list[tuple[str, dict[str, str], bytes]] = []
    fcm_calls: list[tuple[str, dict[str, str], bytes]] = []

    def token_transport(
        url: str, headers: dict[str, str], body: bytes
    ) -> providers.ProviderHttpResponse:
        oauth_calls.append((url, headers, body))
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
    fcm_token = "fcm_token_" + "x" * 64
    wakeup = providers.PushWakeupMetadata(
        event_id="$ev2",
        room_id="!room2:kodera.test",
        unread=7,
        prio="high",
    )

    first = sender.send(token=fcm_token, app_id="io.kodera.app.android", wakeup=wakeup)
    assert first == providers.DeliveryResult("delivered")
    assert len(oauth_calls) == 1
    assert oauth_calls[0][0] == providers.FCM_OAUTH_ENDPOINT

    # Verify RS256 OAuth2 assertion claims and signature.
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

    assert len(fcm_calls) == 1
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
        (
            400,
            b'{"error":{"status":"INVALID_ARGUMENT","message":"The registration token is not a valid FCM registration token"}}',
            "dead",
        ),
        (400, b'{"error":{"status":"INVALID_ARGUMENT","message":"Other error"}}', "refused"),
        (429, b'{"error":{"status":"RESOURCE_EXHAUSTED"}}', "retry"),
        (503, b'{"error":{"status":"UNAVAILABLE"}}', "retry"),
    ],
)
def test_fcm_response_classification(status: int, body: bytes, expected_outcome: str):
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


@pytest.mark.parametrize(
    "endpoint",
    [
        "http://up.example.org/push/abc",
        "https://up.example.org:8443/push/abc",
        "https://user:pass@up.example.org/push/abc",
        "https://up.example.org/push/abc#frag",
        "https://127.0.0.1/push/abc",
        "https://169.254.169.254/latest/meta-data",
        "https://10.0.0.1/push/abc",
        "https://[::ffff:127.0.0.1]/push/abc",
        "https://100.64.0.1/push/abc",
    ],
)
def test_unifiedpush_refuses_ssrf_and_non_https_endpoints(endpoint: str):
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


def test_file_loaders_build_working_senders(tmp_path):
    apns_pem = _apns_key().private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    )
    apns_file = tmp_path / "apns.p8"
    apns_file.write_bytes(apns_pem)
    apns_sender = providers.load_apns_sender_from_file(
        key_file=apns_file,
        key_id="ABCD123456",
        team_id="TEAM987654",
        transport=lambda _u, _h, _b: providers.ProviderHttpResponse(status=200),
    )
    assert (
        apns_sender.send(
            token="c" * 64,
            app_id="io.kodera.app",
            environment="production",
            wakeup=providers.PushWakeupMetadata(event_id="$e"),
        ).outcome
        == "delivered"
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
                "project_id": "kodera-demo",
                "client_email": "fcm@kodera-demo.iam.gserviceaccount.com",
                "private_key": fcm_pem,
            }
        ),
        encoding="utf-8",
    )
    fcm_sender = providers.load_fcm_sender_from_file(
        service_account_file=fcm_file,
        transport=lambda url, _h, _b: providers.ProviderHttpResponse(
            status=200,
            body=b'{"access_token":"tok","expires_in":3600}'
            if url == providers.FCM_OAUTH_ENDPOINT
            else b'{"name":"ok"}',
        ),
    )
    assert (
        fcm_sender.send(
            token="fcm_token_" + "d" * 40,
            app_id="io.kodera.app.android",
            wakeup=providers.PushWakeupMetadata(event_id="$e"),
        ).outcome
        == "delivered"
    )
