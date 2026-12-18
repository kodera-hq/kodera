"""Native push provider ports and DEC-3 zero-plaintext adapters (APNs, FCM, UnifiedPush)."""

from __future__ import annotations

import ipaddress
import json
import re
import threading
import time
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Literal, Protocol
from urllib.parse import urlencode, urlsplit

import jwt
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec, rsa

from apps.media import outbound, preview_guard

_DEFAULT_OUTBOUND_ADDRESSES = outbound.addresses
_DEFAULT_OUTBOUND_REQUEST = outbound.request

APP_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,127}\Z")
APNS_TOKEN_RE = re.compile(r"^[0-9a-fA-F]{64,256}\Z")
FCM_TOKEN_RE = re.compile(r"^[!-~]{16,512}\Z")
APNS_ID_RE = re.compile(r"^[A-Z0-9]{10}\Z")
FCM_PROJECT_RE = re.compile(r"^[a-z0-9-]{4,64}\Z")

APNS_PRODUCTION_HOST = "api.push.apple.com"
APNS_SANDBOX_HOST = "api.sandbox.push.apple.com"
APNS_TOKEN_TTL_SECONDS = 45 * 60
APNS_PERMANENT_REASONS = frozenset({"BadDeviceToken", "DeviceTokenNotForTopic", "Unregistered"})

FCM_OAUTH_ENDPOINT = "https://oauth2.googleapis.com/token"
FCM_MESSAGING_SCOPE = "https://www.googleapis.com/auth/firebase.messaging"
FCM_ENDPOINT_TEMPLATE = "https://fcm.googleapis.com/v1/projects/{project_id}/messages:send"
FCM_PERMANENT_ERROR_CODES = frozenset({"UNREGISTERED"})

MAX_PROVIDER_RESPONSE_BYTES = 16 * 1024


class NativeSubscriptionError(ValueError):
    """Raised when native push subscription material fails validation."""

    def __init__(self, message: str = "native push subscription refused") -> None:
        super().__init__(message)


@dataclass(frozen=True, slots=True)
class PushWakeupMetadata:
    """Strict DEC-3 allowlisted wakeup metadata; never carries message plaintext, sender or room name."""

    event_id: str | None = None
    room_id: str | None = None
    unread: int | None = None
    prio: Literal["high", "low"] = "high"


@dataclass(frozen=True, slots=True)
class DeliveryResult:
    """Normalized push provider delivery outcome."""

    outcome: Literal["delivered", "dead", "retry", "refused"]
    retry_after: int = 0
    reason: str = ""


@dataclass(frozen=True, slots=True)
class ProviderHttpResponse:
    """Minimal HTTP response returned by a pluggable provider transport."""

    status: int
    body: bytes = b""
    headers: dict[str, str] | None = None

    def getheader(self, name: str, default: str | None = None) -> str | None:
        if not self.headers:
            return default
        lower = name.lower()
        for key, value in self.headers.items():
            if key.lower() == lower:
                return value
        return default


HttpTransport = Callable[[str, dict[str, str], bytes], ProviderHttpResponse]


class ApnsSender(Protocol):
    def send(
        self,
        *,
        token: str,
        app_id: str,
        environment: str,
        wakeup: PushWakeupMetadata,
    ) -> DeliveryResult: ...


class FcmSender(Protocol):
    def send(
        self,
        *,
        token: str,
        app_id: str,
        wakeup: PushWakeupMetadata,
    ) -> DeliveryResult: ...


class UnifiedPushSender(Protocol):
    def send(
        self,
        *,
        endpoint: str,
        app_id: str,
        wakeup: PushWakeupMetadata,
    ) -> DeliveryResult: ...


def validate_app_id(value: Any) -> str:
    if not isinstance(value, str) or APP_ID_RE.fullmatch(value) is None:
        raise NativeSubscriptionError("invalid appId")
    return value


def validate_apns_token(value: Any) -> str:
    if not isinstance(value, str) or APNS_TOKEN_RE.fullmatch(value) is None:
        raise NativeSubscriptionError("invalid APNs token")
    return value


def validate_apns_environment(value: Any) -> Literal["production", "sandbox"]:
    if value is None:
        return "production"
    if value == "production":
        return "production"
    if value == "sandbox":
        return "sandbox"
    raise NativeSubscriptionError("invalid apnsEnvironment")


def validate_fcm_token(value: Any) -> str:
    if not isinstance(value, str) or FCM_TOKEN_RE.fullmatch(value) is None:
        raise NativeSubscriptionError("invalid FCM token")
    return value


def validate_unifiedpush_endpoint(endpoint: Any, *, resolve: bool = True) -> str:
    if not isinstance(endpoint, str):
        raise NativeSubscriptionError("invalid UnifiedPush endpoint")
    destination = outbound.target(endpoint, https_only=True)
    if urlsplit(endpoint).fragment:
        raise NativeSubscriptionError("UnifiedPush endpoint fragment refused")
    try:
        ipaddress.ip_address(destination.host)
    except ValueError:
        pass
    else:
        outbound.public_address(destination.host)
    if resolve:
        with outbound.request_lane():
            with preview_guard.cluster_lane(preview_guard.PUSH_LOCK):
                if outbound.addresses is _DEFAULT_OUTBOUND_ADDRESSES:
                    outbound.addresses(destination, time.monotonic() + 3, pool="push")
                else:
                    outbound.addresses(destination, time.monotonic() + 3)
    return destination.url


def apns_payload(wakeup: PushWakeupMetadata) -> dict[str, Any]:
    """Build a strict DEC-3 zero-plaintext APNs wakeup payload."""
    aps: dict[str, Any] = {
        "mutable-content": 1,
        "content-available": 1,
    }
    if wakeup.unread is not None:
        aps["badge"] = wakeup.unread
    payload: dict[str, Any] = {"aps": aps}
    if wakeup.event_id is not None:
        payload["event_id"] = wakeup.event_id
    if wakeup.room_id is not None:
        payload["room_id"] = wakeup.room_id
    return payload


def fcm_payload(token: str, wakeup: PushWakeupMetadata) -> dict[str, Any]:
    """Build a strict DEC-3 data-only FCM HTTP v1 wakeup payload (zero notification block)."""
    data: dict[str, str] = {}
    if wakeup.event_id is not None:
        data["event_id"] = wakeup.event_id
    if wakeup.room_id is not None:
        data["room_id"] = wakeup.room_id
    if wakeup.unread is not None:
        data["unread"] = str(wakeup.unread)
    return {
        "message": {
            "token": token,
            "android": {
                "priority": "high" if wakeup.prio == "high" else "normal",
            },
            "data": data,
        }
    }


def unifiedpush_payload(wakeup: PushWakeupMetadata) -> dict[str, Any]:
    """Build a strict DEC-3 zero-plaintext UnifiedPush event_id_only wakeup payload."""
    notification: dict[str, Any] = {}
    if wakeup.event_id is not None:
        notification["event_id"] = wakeup.event_id
    if wakeup.room_id is not None:
        notification["room_id"] = wakeup.room_id
    if wakeup.unread is not None:
        notification["counts"] = {"unread": wakeup.unread}
    return {"notification": notification}


def _retry_after_seconds(response: ProviderHttpResponse, *, default: int = 60) -> int:
    raw = response.getheader("Retry-After", str(default))
    if isinstance(raw, str) and raw.isdigit() and len(raw) <= 6:
        return min(3600, max(1, int(raw)))
    return default


def _outbound_post(
    url: str,
    headers: dict[str, str],
    body: bytes,
    *,
    timeout_seconds: float = 5.0,
) -> ProviderHttpResponse:
    destination = outbound.target(url, https_only=True)
    req_headers = {**headers, "Content-Length": str(len(body))}
    if outbound.request is _DEFAULT_OUTBOUND_REQUEST:
        conn, resp = outbound.request(
            destination,
            method="POST",
            body=body,
            headers=req_headers,
            deadline=time.monotonic() + timeout_seconds,
            pool="push",
        )
    else:
        conn, resp = outbound.request(
            destination,
            method="POST",
            body=body,
            headers=req_headers,
            deadline=time.monotonic() + timeout_seconds,
        )
    try:
        raw_body = resp.read(MAX_PROVIDER_RESPONSE_BYTES + 1)
        resp_headers: dict[str, str] = {}
        retry_after = resp.getheader("Retry-After")
        if retry_after is not None:
            resp_headers["Retry-After"] = retry_after
        return ProviderHttpResponse(
            status=resp.status,
            body=raw_body[:MAX_PROVIDER_RESPONSE_BYTES],
            headers=resp_headers,
        )
    finally:
        resp.close()
        conn.close()


def _http2_post(
    url: str,
    headers: dict[str, str],
    body: bytes,
    *,
    timeout_seconds: float = 5.0,
) -> ProviderHttpResponse:
    """Execute an HTTP/2 POST against a hardcoded Apple APNs host when httpx+h2 are available."""
    try:
        import httpx  # noqa: PLC0415
    except ImportError as exc:
        raise RuntimeError("http2-client-unavailable") from exc
    try:
        with httpx.Client(http2=True, follow_redirects=False, timeout=timeout_seconds) as client:
            resp = client.post(url, headers=headers, content=body)
            resp_headers = {k: v for k, v in resp.headers.items()}
            return ProviderHttpResponse(
                status=resp.status_code,
                body=resp.content[:MAX_PROVIDER_RESPONSE_BYTES],
                headers=resp_headers,
            )
    except ImportError as exc:
        raise RuntimeError("http2-client-unavailable") from exc


class Http2ApnsSender:
    """APNs HTTP/2 provider adapter using cached ES256 provider JWT authentication."""

    def __init__(
        self,
        *,
        key_id: str,
        team_id: str,
        private_key: ec.EllipticCurvePrivateKey,
        transport: HttpTransport | None = None,
        clock: Callable[[], float] = time.time,
    ) -> None:
        if APNS_ID_RE.fullmatch(key_id) is None or APNS_ID_RE.fullmatch(team_id) is None:
            raise ValueError("APNs key_id and team_id must be 10 uppercase alphanumeric characters")
        if not isinstance(private_key.curve, ec.SECP256R1):
            raise ValueError("APNs signing key must use P-256 (SECP256R1)")
        self._key_id = key_id
        self._team_id = team_id
        self._private_key = private_key
        self._transport = transport or _http2_post
        self._clock = clock
        self._lock = threading.Lock()
        self._cached_jwt: str | None = None
        self._cached_at: float = 0.0

    def _provider_jwt(self) -> str:
        now = self._clock()
        with self._lock:
            if self._cached_jwt is not None and now - self._cached_at < APNS_TOKEN_TTL_SECONDS:
                return self._cached_jwt
            issued_at = int(now)
            token = jwt.encode(
                {"iss": self._team_id, "iat": issued_at},
                self._private_key,
                algorithm="ES256",
                headers={"kid": self._key_id},
            )
            self._cached_jwt = token
            self._cached_at = now
            return token

    def send(
        self,
        *,
        token: str,
        app_id: str,
        environment: str,
        wakeup: PushWakeupMetadata,
    ) -> DeliveryResult:
        validated_token = validate_apns_token(token)
        validated_app_id = validate_app_id(app_id)
        env = validate_apns_environment(environment)
        host = APNS_SANDBOX_HOST if env == "sandbox" else APNS_PRODUCTION_HOST
        url = f"https://{host}/3/device/{validated_token}"
        body = json.dumps(apns_payload(wakeup), separators=(",", ":")).encode("utf-8")
        headers = {
            "authorization": f"bearer {self._provider_jwt()}",
            "apns-topic": validated_app_id,
            "apns-push-type": "alert" if wakeup.event_id is not None else "background",
            "apns-priority": "10" if wakeup.prio == "high" else "5",
            "content-type": "application/json",
        }
        try:
            response = self._transport(url, headers, body)
        except RuntimeError:
            return DeliveryResult("retry", 60, "http2-unavailable")
        except (outbound.FetchError, OSError):
            return DeliveryResult("retry", 60, "transport-error")
        return _classify_apns_response(response)


def _classify_apns_response(response: ProviderHttpResponse) -> DeliveryResult:
    if response.status == 200:
        return DeliveryResult("delivered")
    reason = ""
    if response.body:
        try:
            parsed = json.loads(response.body.decode("utf-8", errors="replace"))
            if isinstance(parsed, dict) and isinstance(parsed.get("reason"), str):
                reason = parsed["reason"]
        except ValueError:
            pass
    if response.status == 410:
        return DeliveryResult("dead", reason=reason or "Unregistered")
    if response.status == 400 and reason in APNS_PERMANENT_REASONS:
        return DeliveryResult("dead", reason=reason)
    if response.status == 429 or 500 <= response.status < 600:
        return DeliveryResult("retry", _retry_after_seconds(response), reason=reason)
    return DeliveryResult("refused", reason=reason or f"http-{response.status}")


class HttpFcmSender:
    """FCM HTTP v1 provider adapter using cached Google Service Account RS256 OAuth2 tokens."""

    def __init__(
        self,
        *,
        project_id: str,
        client_email: str,
        private_key: rsa.RSAPrivateKey,
        transport: HttpTransport | None = None,
        token_transport: HttpTransport | None = None,
        clock: Callable[[], float] = time.time,
    ) -> None:
        if FCM_PROJECT_RE.fullmatch(project_id) is None:
            raise ValueError("FCM project_id is invalid")
        if not isinstance(client_email, str) or "@" not in client_email or len(client_email) > 256:
            raise ValueError("FCM client_email is invalid")
        if not isinstance(private_key, rsa.RSAPrivateKey):
            raise ValueError("FCM service account key must be RSA")
        self._project_id = project_id
        self._client_email = client_email
        self._private_key = private_key
        self._transport = transport or _outbound_post
        self._token_transport = token_transport or self._transport
        self._clock = clock
        self._lock = threading.Lock()
        self._access_token: str | None = None
        self._access_token_expires_at: float = 0.0

    def _oauth_access_token(self) -> str:
        now = self._clock()
        with self._lock:
            if self._access_token is not None and now < self._access_token_expires_at - 120:
                return self._access_token
            issued_at = int(now)
            assertion = jwt.encode(
                {
                    "iss": self._client_email,
                    "scope": FCM_MESSAGING_SCOPE,
                    "aud": FCM_OAUTH_ENDPOINT,
                    "iat": issued_at,
                    "exp": issued_at + 3600,
                },
                self._private_key,
                algorithm="RS256",
            )
            form = urlencode(
                {
                    "grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer",
                    "assertion": assertion,
                }
            ).encode("ascii")
            resp = self._token_transport(
                FCM_OAUTH_ENDPOINT,
                {"Content-Type": "application/x-www-form-urlencoded"},
                form,
            )
            if resp.status != 200:
                raise OSError(f"oauth-token-http-{resp.status}")
            parsed = json.loads(resp.body.decode("utf-8"))
            access_token = parsed.get("access_token") if isinstance(parsed, dict) else None
            expires_in = parsed.get("expires_in", 3600) if isinstance(parsed, dict) else 3600
            if not isinstance(access_token, str) or not access_token:
                raise OSError("oauth-token-missing")
            ttl = expires_in if isinstance(expires_in, int) and 60 <= expires_in <= 7200 else 3600
            self._access_token = access_token
            self._access_token_expires_at = now + ttl
            return access_token

    def send(
        self,
        *,
        token: str,
        app_id: str,
        wakeup: PushWakeupMetadata,
    ) -> DeliveryResult:
        validated_token = validate_fcm_token(token)
        validate_app_id(app_id)
        try:
            bearer = self._oauth_access_token()
        except (outbound.FetchError, OSError, ValueError):
            return DeliveryResult("retry", 60, "oauth-unavailable")
        url = FCM_ENDPOINT_TEMPLATE.format(project_id=self._project_id)
        body = json.dumps(fcm_payload(validated_token, wakeup), separators=(",", ":")).encode(
            "utf-8"
        )
        headers = {
            "Authorization": f"Bearer {bearer}",
            "Content-Type": "application/json",
        }
        try:
            response = self._transport(url, headers, body)
        except (outbound.FetchError, OSError):
            return DeliveryResult("retry", 60, "transport-error")
        return _classify_fcm_response(response)


def _classify_fcm_response(response: ProviderHttpResponse) -> DeliveryResult:
    if response.status == 200:
        return DeliveryResult("delivered")
    fcm_code = ""
    status_name = ""
    message = ""
    if response.body:
        try:
            parsed = json.loads(response.body.decode("utf-8", errors="replace"))
            err = parsed.get("error") if isinstance(parsed, dict) else None
            if isinstance(err, dict):
                if isinstance(err.get("status"), str):
                    status_name = err["status"]
                if isinstance(err.get("message"), str):
                    message = err["message"]
                details = err.get("details")
                if isinstance(details, list):
                    for item in details:
                        if isinstance(item, dict) and isinstance(item.get("errorCode"), str):
                            fcm_code = item["errorCode"]
                            break
        except ValueError:
            pass
    if (
        response.status == 404
        or fcm_code in FCM_PERMANENT_ERROR_CODES
        or status_name == "NOT_FOUND"
    ):
        return DeliveryResult("dead", reason=fcm_code or status_name or "UNREGISTERED")
    if response.status == 400 and (
        "registration token" in message.lower() or "not a valid fcm" in message.lower()
    ):
        return DeliveryResult("dead", reason="INVALID_TOKEN")
    if response.status == 429 or 500 <= response.status < 600:
        return DeliveryResult(
            "retry", _retry_after_seconds(response), reason=fcm_code or status_name
        )
    return DeliveryResult("refused", reason=fcm_code or status_name or f"http-{response.status}")


class HttpUnifiedPushSender:
    """SSRF-guarded UnifiedPush HTTPS wakeup sender using the pinned public-address transport."""

    def __init__(self, *, transport: HttpTransport | None = None) -> None:
        self._transport = transport or _outbound_post

    def send(
        self,
        *,
        endpoint: str,
        app_id: str,
        wakeup: PushWakeupMetadata,
    ) -> DeliveryResult:
        validate_app_id(app_id)
        try:
            validated_url = validate_unifiedpush_endpoint(endpoint, resolve=False)
        except (NativeSubscriptionError, outbound.BlockedTargetError):
            return DeliveryResult("refused", reason="blocked-target")
        body = json.dumps(unifiedpush_payload(wakeup), separators=(",", ":")).encode("utf-8")
        headers = {
            "Content-Type": "application/json",
            "TTL": "60",
            "Urgency": "high" if wakeup.prio == "high" else "normal",
        }
        try:
            response = self._transport(validated_url, headers, body)
        except outbound.BlockedTargetError:
            return DeliveryResult("refused", reason="blocked-target")
        except (outbound.FetchError, OSError):
            return DeliveryResult("retry", 60, "transport-error")
        if response.status in {200, 201, 202, 204}:
            return DeliveryResult("delivered")
        if response.status in {404, 410}:
            return DeliveryResult("dead", reason=f"http-{response.status}")
        if response.status == 429 or 500 <= response.status < 600:
            return DeliveryResult(
                "retry", _retry_after_seconds(response), reason=f"http-{response.status}"
            )
        # Redirects (3xx) and other 4xx are never followed or retried.
        return DeliveryResult("refused", reason=f"http-{response.status}")


@dataclass(frozen=True, slots=True)
class PushProviderRegistry:
    """Configured native push provider adapters."""

    apns: ApnsSender | None = None
    fcm: FcmSender | None = None
    unifiedpush: UnifiedPushSender | None = None

    def dispatch(
        self,
        *,
        transport: str,
        material: dict[str, Any],
        app_id: str,
        wakeup: PushWakeupMetadata,
    ) -> DeliveryResult:
        if transport == "apns":
            if self.apns is None:
                return DeliveryResult("retry", 60, "apns-unconfigured")
            return self.apns.send(
                token=str(material["token"]),
                app_id=app_id,
                environment=str(material.get("apnsEnvironment", "production")),
                wakeup=wakeup,
            )
        if transport == "fcm":
            if self.fcm is None:
                return DeliveryResult("retry", 60, "fcm-unconfigured")
            return self.fcm.send(
                token=str(material["token"]),
                app_id=app_id,
                wakeup=wakeup,
            )
        if transport == "unifiedpush":
            sender = self.unifiedpush or HttpUnifiedPushSender()
            return sender.send(
                endpoint=str(material["endpoint"]),
                app_id=app_id,
                wakeup=wakeup,
            )
        return DeliveryResult("refused", reason="unsupported-transport")


_DEFAULT_REGISTRY = PushProviderRegistry(unifiedpush=HttpUnifiedPushSender())


def default_registry() -> PushProviderRegistry:
    return _DEFAULT_REGISTRY


def load_apns_sender_from_file(
    *,
    key_file: Path,
    key_id: str,
    team_id: str,
    transport: HttpTransport | None = None,
) -> Http2ApnsSender:
    """Construct an APNs sender from an operator-mounted .p8 private key file (worker/relay only)."""
    raw = key_file.read_bytes()[:16385]
    if len(raw) > 16384:
        raise ValueError("APNs private key file exceeds size bound")
    key = serialization.load_pem_private_key(raw, password=None)
    if not isinstance(key, ec.EllipticCurvePrivateKey):
        raise ValueError("APNs private key must be EC P-256")
    return Http2ApnsSender(key_id=key_id, team_id=team_id, private_key=key, transport=transport)


def load_fcm_sender_from_file(
    *,
    service_account_file: Path,
    transport: HttpTransport | None = None,
) -> HttpFcmSender:
    """Construct an FCM HTTP v1 sender from an operator-mounted service account JSON file."""
    raw = service_account_file.read_bytes()[:32769]
    if len(raw) > 32768:
        raise ValueError("FCM service account file exceeds size bound")
    doc = json.loads(raw.decode("utf-8"))
    if not isinstance(doc, dict):
        raise ValueError("FCM service account must be a JSON object")
    project_id = doc.get("project_id")
    client_email = doc.get("client_email")
    pem = doc.get("private_key")
    if (
        not isinstance(project_id, str)
        or not isinstance(client_email, str)
        or not isinstance(pem, str)
    ):
        raise ValueError("FCM service account missing required fields")
    key = serialization.load_pem_private_key(pem.encode("utf-8"), password=None)
    if not isinstance(key, rsa.RSAPrivateKey):
        raise ValueError("FCM service account private_key must be RSA")
    return HttpFcmSender(
        project_id=project_id,
        client_email=client_email,
        private_key=key,
        transport=transport,
    )
