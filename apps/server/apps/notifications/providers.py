"""Worker-only native push provider ports and DEC-3 zero-plaintext adapters (APNs, FCM, UnifiedPush).

Excluded from the customer-facing API container image (ADR-0003); imported only by the isolated
`dispatch_push` worker and unit/integration tests.
"""

from __future__ import annotations

import http.client
import json
import os
import re
import threading
import time
from collections.abc import Callable, Mapping
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Literal, Protocol
from urllib.parse import urlencode

import httpx
import jwt
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec, rsa

from apps.media import outbound

from .validation import (
    APNS_TOKEN_RE as APNS_TOKEN_RE,
    APP_ID_RE as APP_ID_RE,
    FCM_TOKEN_RE as FCM_TOKEN_RE,
    NativeSubscriptionError as NativeSubscriptionError,
    PushWakeupMetadata as PushWakeupMetadata,
    validate_apns_environment as validate_apns_environment,
    validate_apns_token as validate_apns_token,
    validate_app_id as validate_app_id,
    validate_fcm_token as validate_fcm_token,
    validate_unifiedpush_endpoint as validate_unifiedpush_endpoint,
)

_DEFAULT_OUTBOUND_REQUEST = outbound.request

APNS_ID_RE = re.compile(r"^[A-Z0-9]{10}\Z")
FCM_PROJECT_RE = re.compile(r"^[a-z0-9-]{4,64}\Z")

APNS_PRODUCTION_HOST = "api.push.apple.com"
APNS_SANDBOX_HOST = "api.sandbox.push.apple.com"
APNS_TOKEN_TTL_SECONDS = 45 * 60
APNS_PERMANENT_REASONS = frozenset({"BadDeviceToken", "DeviceTokenNotForTopic", "Unregistered"})
APNS_ALERT_LOC_KEY = "push.new_message"

FCM_OAUTH_ENDPOINT = "https://oauth2.googleapis.com/token"
FCM_MESSAGING_SCOPE = "https://www.googleapis.com/auth/firebase.messaging"
FCM_ENDPOINT_TEMPLATE = "https://fcm.googleapis.com/v1/projects/{project_id}/messages:send"
FCM_PERMANENT_ERROR_CODES = frozenset({"UNREGISTERED"})

MAX_PROVIDER_RESPONSE_BYTES = 16 * 1024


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


def apns_payload(wakeup: PushWakeupMetadata) -> dict[str, Any]:
    """Build a strict DEC-3 zero-plaintext APNs payload matching Apple's alert/background contract.

    - Alert pushes (`event_id` present): set `mutable-content: 1`, `sound: default`, and a generic
      `loc-key` alert dictionary (plus optional `badge`) so iOS invokes
      `UNNotificationServiceExtension` (`IO4`) while keeping wire payloads strictly free of
      message plaintext, sender names, or channel names.
    - Background pushes (`event_id` absent): set strictly `{"content-available": 1}` (no `alert`,
      no `mutable-content`, no `badge`) paired with `apns-push-type: background` and
      `apns-priority: 5`.
    """
    if wakeup.event_id is not None:
        aps: dict[str, Any] = {
            "mutable-content": 1,
            "alert": {"loc-key": APNS_ALERT_LOC_KEY},
            "sound": "default",
        }
        if wakeup.unread is not None:
            aps["badge"] = wakeup.unread
    else:
        aps = {"content-available": 1}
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


def _stream_bounded_httpx_response(response: httpx.Response) -> ProviderHttpResponse:
    """Read at most MAX_PROVIDER_RESPONSE_BYTES from a streaming httpx response."""
    chunks: list[bytes] = []
    remaining = MAX_PROVIDER_RESPONSE_BYTES
    for chunk in response.iter_bytes():
        if not chunk:
            continue
        if len(chunk) >= remaining:
            chunks.append(chunk[:remaining])
            break
        chunks.append(chunk)
        remaining -= len(chunk)
    resp_headers = {k: v for k, v in response.headers.items()}
    return ProviderHttpResponse(
        status=response.status_code,
        body=b"".join(chunks),
        headers=resp_headers,
    )


class Http2ApnsSender:
    """APNs HTTP/2 provider adapter using persistent HTTP/2 client and cached ES256 provider JWT."""

    def __init__(
        self,
        *,
        key_id: str,
        team_id: str,
        private_key: ec.EllipticCurvePrivateKey,
        transport: HttpTransport | None = None,
        http_client: httpx.Client | None = None,
        clock: Callable[[], float] = time.time,
        timeout_seconds: float = 5.0,
    ) -> None:
        if APNS_ID_RE.fullmatch(key_id) is None or APNS_ID_RE.fullmatch(team_id) is None:
            raise ValueError("APNs key_id and team_id must be 10 uppercase alphanumeric characters")
        if not isinstance(private_key.curve, ec.SECP256R1):
            raise ValueError("APNs signing key must use P-256 (SECP256R1)")
        self._key_id = key_id
        self._team_id = team_id
        self._private_key = private_key
        self._transport = transport
        self._client = http_client
        self._owns_client = http_client is None
        self._timeout_seconds = timeout_seconds
        self._clock = clock
        self._lock = threading.Lock()
        self._cached_jwt: str | None = None
        self._cached_at: float = 0.0

    def close(self) -> None:
        with self._lock:
            client = self._client
            self._client = None
        if client is not None and self._owns_client:
            client.close()

    def __enter__(self) -> Http2ApnsSender:
        return self

    def __exit__(self, *_exc: object) -> None:
        self.close()

    def _get_client(self) -> httpx.Client:
        with self._lock:
            if self._client is None:
                self._client = httpx.Client(
                    http2=True,
                    follow_redirects=False,
                    timeout=self._timeout_seconds,
                )
                self._owns_client = True
            return self._client

    def _post_http2(self, url: str, headers: dict[str, str], body: bytes) -> ProviderHttpResponse:
        client = self._get_client()
        with client.stream("POST", url, headers=headers, content=body) as resp:
            return _stream_bounded_httpx_response(resp)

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

    def _invalidate_jwt(self) -> None:
        with self._lock:
            self._cached_jwt = None
            self._cached_at = 0.0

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
        is_alert = wakeup.event_id is not None
        headers = {
            "authorization": f"bearer {self._provider_jwt()}",
            "apns-topic": validated_app_id,
            "apns-push-type": "alert" if is_alert else "background",
            "apns-priority": ("10" if wakeup.prio == "high" else "5") if is_alert else "5",
            "content-type": "application/json",
        }
        try:
            if self._transport is not None:
                response = self._transport(url, headers, body)
            else:
                response = self._post_http2(url, headers, body)
        except (ImportError, RuntimeError):
            return DeliveryResult("retry", 60, "http2-unavailable")
        except (httpx.HTTPError, outbound.FetchError, http.client.HTTPException, OSError):
            return DeliveryResult("retry", 60, "transport-error")
        result = _classify_apns_response(response)
        if response.status == 403 and result.reason == "ExpiredProviderToken":
            self._invalidate_jwt()
            return DeliveryResult("retry", 1, "ExpiredProviderToken")
        return result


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

        # Perform outbound OAuth2 exchange outside the lock to prevent thread starvation.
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
        with self._lock:
            self._access_token = access_token
            self._access_token_expires_at = now + ttl
        return access_token

    def _invalidate_access_token(self) -> None:
        with self._lock:
            self._access_token = None
            self._access_token_expires_at = 0.0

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
        except (outbound.FetchError, http.client.HTTPException, OSError, ValueError):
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
        except (outbound.FetchError, http.client.HTTPException, OSError):
            return DeliveryResult("retry", 60, "transport-error")
        if response.status == 401:
            self._invalidate_access_token()
            return DeliveryResult("retry", 1, "oauth-token-expired")
        return _classify_fcm_response(response)


def _classify_fcm_response(response: ProviderHttpResponse) -> DeliveryResult:
    """Classify FCM HTTP v1 responses strictly via structured `errorCode == 'UNREGISTERED'`.

    A bare HTTP 404 or generic 400 error never revokes a subscriber token so misconfigured
    project paths or transient proxy errors cannot wipe valid device registrations.
    """
    if response.status == 200:
        return DeliveryResult("delivered")
    fcm_code = ""
    status_name = ""
    if response.body:
        try:
            parsed = json.loads(response.body.decode("utf-8", errors="replace"))
            err = parsed.get("error") if isinstance(parsed, dict) else None
            if isinstance(err, dict):
                if isinstance(err.get("status"), str):
                    status_name = err["status"]
                details = err.get("details")
                if isinstance(details, list):
                    for item in details:
                        if isinstance(item, dict) and isinstance(item.get("errorCode"), str):
                            fcm_code = item["errorCode"]
                            break
        except ValueError:
            pass
    if fcm_code in FCM_PERMANENT_ERROR_CODES:
        return DeliveryResult("dead", reason=fcm_code)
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
        except (outbound.FetchError, http.client.HTTPException, OSError):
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
    """Configured native push provider adapters for the isolated push worker."""

    apns: ApnsSender | None = None
    fcm: FcmSender | None = None
    unifiedpush: UnifiedPushSender | None = None

    def close(self) -> None:
        if isinstance(self.apns, Http2ApnsSender):
            self.apns.close()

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


def _read_bounded_file(path: Path, *, limit: int, label: str) -> bytes:
    with path.open("rb") as source:
        raw = source.read(limit + 1)
    if len(raw) > limit:
        raise ValueError(f"{label} file exceeds size bound")
    return raw


def load_apns_sender_from_file(
    *,
    key_file: Path,
    key_id: str,
    team_id: str,
    transport: HttpTransport | None = None,
) -> Http2ApnsSender:
    """Construct an APNs sender from an operator-mounted .p8 private key file (worker only)."""
    raw = _read_bounded_file(key_file, limit=16384, label="APNs private key")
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
    raw = _read_bounded_file(service_account_file, limit=32768, label="FCM service account")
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


def load_provider_registry_from_env(
    environment: Mapping[str, str] | None = None,
    *,
    apns_transport: HttpTransport | None = None,
    fcm_transport: HttpTransport | None = None,
    unifiedpush_transport: HttpTransport | None = None,
) -> PushProviderRegistry:
    """Build a worker PushProviderRegistry from mounted key file paths in the worker environment.

    Optional env vars (worker-only, never set on the API container):
    - `KODERA_APNS_KEY_FILE`, `KODERA_APNS_KEY_ID`, `KODERA_APNS_TEAM_ID` (all-or-none)
    - `KODERA_FCM_SERVICE_ACCOUNT_FILE`
    """
    env = os.environ if environment is None else environment

    apns_file = env.get("KODERA_APNS_KEY_FILE", "").strip()
    apns_key_id = env.get("KODERA_APNS_KEY_ID", "").strip()
    apns_team_id = env.get("KODERA_APNS_TEAM_ID", "").strip()
    apns_fields = (apns_file, apns_key_id, apns_team_id)
    apns_sender: ApnsSender | None = None
    if any(apns_fields):
        if not all(apns_fields):
            raise ValueError(
                "APNs configuration requires KODERA_APNS_KEY_FILE, KODERA_APNS_KEY_ID, and KODERA_APNS_TEAM_ID together"
            )
        apns_sender = load_apns_sender_from_file(
            key_file=Path(apns_file),
            key_id=apns_key_id,
            team_id=apns_team_id,
            transport=apns_transport,
        )

    fcm_file = env.get("KODERA_FCM_SERVICE_ACCOUNT_FILE", "").strip()
    fcm_sender: FcmSender | None = None
    if fcm_file:
        fcm_sender = load_fcm_sender_from_file(
            service_account_file=Path(fcm_file),
            transport=fcm_transport,
        )

    return PushProviderRegistry(
        apns=apns_sender,
        fcm=fcm_sender,
        unifiedpush=HttpUnifiedPushSender(transport=unifiedpush_transport),
    )
