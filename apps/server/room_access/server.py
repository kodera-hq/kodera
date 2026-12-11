"""room-access's two listeners.

- **Token** (`POST /token`), behind the tenant's edge: the browser's one call, with the member's
  own Matrix token. CORS answers only the configured Console origins. Bodies are bounded.
- **Webhook** (`POST /livekit/webhook`), on the VM's internal network only: LiveKit's signed
  deliveries, which trigger the guard and an occupancy refresh for that room.

Token issuance is rate limited per identity (`GrantLimiter`): one Matrix user's requests per
rolling minute, and before that one presented credential's, so that neither a member nor a looping
client can drive Synapse and LiveKit at will. Past the limit the answer is `429` with
`Retry-After`, and no upstream is called.

Each listener serves at most a fixed number of connections at once and refuses the next one
outright. A connection that goes silent, or does not deliver its body within the read deadline,
is cut off, so a slow client holds a slot for seconds and cannot exhaust the pool.
"""

import ipaddress
import json
import logging
import threading
from collections.abc import Callable
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any

from service_http import (
    GRANT_KEYS as GRANT_KEYS,
    GRANT_WINDOW_S as GRANT_WINDOW_S,
    GRANTS_PER_MINUTE as GRANTS_PER_MINUTE,
    MAX_HEADER_BYTES as MAX_HEADER_BYTES,
    MAX_HEADER_LINE as MAX_HEADER_LINE,
    MAX_HEADERS as MAX_HEADERS,
    READ_TIMEOUT_S as READ_TIMEOUT_S,
    BoundedHeaderStream as _BoundedHeaderStream,
    BoundedServer as _BoundedServer,
    GrantLimiter as GrantLimiter,
    # Re-exported aliases; patch service_http.bounded to change BoundedServer behaviour.
    client_ip_key as _client_ip_key,  # noqa: F401 - compatibility alias
    is_proxy_peer as _is_proxy_peer,  # noqa: F401 - compatibility alias
    read_bounded_body as _read,
)

from .clients import LiveKit, Matrix, UpstreamError
from .service import RateLimitedError, RefusedError, Service

log = logging.getLogger("room_access.server")
MAX_TOKEN_BODY = 4 * 1024
MAX_WEBHOOK_BODY = 64 * 1024
_REFRESHES = threading.BoundedSemaphore(4)  # a burst of joins queues rather than fanning out
# Connections each listener serves at once; the next one is closed unanswered.
TOKEN_WORKERS = 64
WEBHOOK_WORKERS = 16
ROOM_MEMBER_CHECKS_PER_MINUTE = 120
ROOM_MEMBER_PEER_CHECKS_PER_MINUTE = 600


def _is_internal_peer(address: str) -> bool:
    try:
        ip = ipaddress.ip_address(address)
    except ValueError:
        return False
    if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
        ip = ip.ipv4_mapped
    if ip.is_link_local:
        return False
    return ip.is_loopback or ip.is_private


def _cors_origin(requested: str, origins: frozenset[str]) -> str | None:
    """The *configured* origin equal to the requested one, or `None`.

    What goes back is the string from the configuration, never the bytes the request sent, so
    nothing a caller writes can reach a response header. The CR/LF/NUL check is on the value
    that is actually sent: a configured origin carrying one would split the response.
    """
    for candidate in origins:
        if candidate != requested:
            continue
        if "\r" in candidate or "\n" in candidate or "\x00" in candidate:
            return None
        return candidate
    return None


def make_token_server(
    bind: str,
    port: int,
    service: Service,
    origins: frozenset[str],
    *,
    timeout_s: float = READ_TIMEOUT_S,
    workers: int = TOKEN_WORKERS,
    limiter: GrantLimiter | None = None,
) -> ThreadingHTTPServer:
    # Always limited: a caller that passes no limiter gets the default one, never none.
    grants = limiter if limiter is not None else GrantLimiter()

    def limited(user_id: str) -> None:
        wait = grants.identity(user_id)
        if wait is not None:
            raise RateLimitedError(wait)

    class Handler(BaseHTTPRequestHandler):
        timeout = timeout_s

        def setup(self) -> None:
            super().setup()
            self.rfile = _BoundedHeaderStream(self.rfile, self.connection, timeout_s)  # type: ignore[assignment]

        def _send(
            self,
            status: int,
            body: dict[str, Any] | None = None,
            *,
            retry_after_s: int | None = None,
        ) -> None:
            raw = json.dumps(body).encode() if body is not None else b""
            self.send_response(status)
            # Exact match with a configured origin, or no CORS header at all: never `*`, never
            # the origin that was sent.
            allowed = _cors_origin(self.headers.get("Origin", ""), origins)
            if allowed is not None:
                self.send_header("Access-Control-Allow-Origin", allowed)
                self.send_header("Access-Control-Expose-Headers", "Retry-After")
            # Whatever the origin: the answer depends on it, so no cache may share it.
            self.send_header("Vary", "Origin")
            if retry_after_s is not None:
                self.send_header("Retry-After", str(retry_after_s))
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def do_OPTIONS(self) -> None:  # noqa: N802 - the http.server hook name
            allowed = _cors_origin(self.headers.get("Origin", ""), origins)
            if self.path != "/token" or allowed is None:
                return self._send(403)
            self.send_response(204)
            self.send_header("Access-Control-Allow-Origin", allowed)
            self.send_header("Access-Control-Allow-Methods", "POST")
            self.send_header("Access-Control-Allow-Headers", "Authorization, Content-Type")
            self.send_header("Access-Control-Max-Age", "600")
            self.send_header("Vary", "Origin")
            self.send_header("Content-Length", "0")
            self.end_headers()

        def do_POST(self) -> None:  # noqa: N802
            if self.path != "/token":
                return self._send(404)
            bearer = self.headers.get("Authorization", "")
            if not bearer.startswith("Bearer ") or len(bearer) > 2048:
                return self._send(401, {"error": "unauthenticated"})
            matrix_token = bearer[7:]
            if not matrix_token or any(
                c.isspace() or ord(c) < 0x21 or ord(c) > 0x7E for c in matrix_token
            ):
                return self._send(401, {"error": "unauthenticated"})
            # Before Synapse is asked who this is: one credential's requests per minute.
            wait = grants.credential(matrix_token)
            if wait is not None:
                return self._rate_limited(wait)
            body = _read(self, MAX_TOKEN_BODY, timeout_s)
            if isinstance(body, int):
                return self._send(body)
            try:
                request = json.loads(body)
                grant = service.grant(
                    matrix_token,
                    request.get("room_id") if isinstance(request, dict) else None,
                    admit=limited,
                )
            except ValueError:
                return self._send(400, {"error": "malformed"})
            except RateLimitedError as refused:
                return self._rate_limited(refused.retry_after_s)
            except RefusedError as refused:
                errors = {400: "malformed", 401: "unauthenticated", 403: "forbidden"}
                return self._send(refused.status, {"error": errors[refused.status]})
            except UpstreamError:
                log.warning("token refused: an upstream failed", exc_info=True)
                return self._send(503, {"error": "unavailable"})
            return self._send(
                200,
                {
                    "url": grant.url,
                    "token": grant.token,
                    "listen_only": grant.listen_only,
                    "e2ee_required": grant.e2ee_required,
                },
            )

        def _rate_limited(self, wait: int) -> None:
            return self._send(
                429, {"error": "rate_limited", "retry_after_s": wait}, retry_after_s=wait
            )

        def do_GET(self) -> None:  # noqa: N802
            return self._send(200, {"status": "ok"}) if self.path == "/health" else self._send(404)

        def log_message(self, format: str, *args: object) -> None:  # noqa: A002 - base signature
            return

    return _BoundedServer((bind, port), Handler, workers)


def make_webhook_server(
    bind: str,
    port: int,
    livekit: LiveKit,
    on_event: Callable[[dict[str, Any]], None],
    *,
    matrix: Matrix | None = None,
    agent_user: str = "",
    timeout_s: float = READ_TIMEOUT_S,
    workers: int = WEBHOOK_WORKERS,
    member_limiter: GrantLimiter | None = None,
) -> ThreadingHTTPServer:
    peer_limiter = GrantLimiter(ROOM_MEMBER_PEER_CHECKS_PER_MINUTE)
    subject_limiter = (
        member_limiter
        if member_limiter is not None
        else GrantLimiter(ROOM_MEMBER_CHECKS_PER_MINUTE)
    )

    class Handler(BaseHTTPRequestHandler):
        timeout = timeout_s

        def setup(self) -> None:
            super().setup()
            self.rfile = _BoundedHeaderStream(self.rfile, self.connection, timeout_s)  # type: ignore[assignment]

        def _answer(
            self,
            status: int,
            payload: dict[str, Any] | None = None,
            *,
            retry_after_s: int | None = None,
        ) -> None:
            raw = b"" if payload is None else json.dumps(payload, separators=(",", ":")).encode()
            self.send_response(status)
            if retry_after_s is not None:
                self.send_header("Retry-After", str(retry_after_s))
            if payload is not None:
                self.send_header("Content-Type", "application/json")
                self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            if raw:
                self.wfile.write(raw)

        def do_POST(self) -> None:  # noqa: N802
            if self.path == "/internal/room-member":
                peer_ip = str(self.client_address[0]) if self.client_address else ""
                if not _is_internal_peer(peer_ip):
                    return self._answer(403, {"error": "forbidden"})
                peer_wait = peer_limiter.wait("peer:" + peer_ip)
                if peer_wait is not None:
                    return self._answer(
                        429,
                        {"error": "rate_limited", "retry_after_s": peer_wait},
                        retry_after_s=peer_wait,
                    )
                body = _read(self, MAX_TOKEN_BODY, timeout_s)
                if isinstance(body, int):
                    return self._answer(body)
                if matrix is None or not agent_user:
                    return self._answer(503, {"error": "unavailable"})
                try:
                    query = json.loads(body)
                except ValueError:
                    return self._answer(400, {"error": "malformed"})
                if (
                    not isinstance(query, dict)
                    or set(query) != {"room_id", "subject"}
                    or not isinstance(query["room_id"], str)
                    or not isinstance(query["subject"], str)
                ):
                    return self._answer(400, {"error": "malformed"})
                subj_wait = subject_limiter.wait("subject:" + query["subject"].lower())
                if subj_wait is not None:
                    return self._answer(
                        429,
                        {"error": "rate_limited", "retry_after_s": subj_wait},
                        retry_after_s=subj_wait,
                    )
                try:
                    allowed = matrix.dm_member_joined(
                        query["room_id"], query["subject"], agent_user
                    )
                except UpstreamError:
                    log.warning("dm room membership check refused: upstream failed", exc_info=True)
                    return self._answer(503, {"error": "unavailable"})
                return self._answer(200, {"allowed": bool(allowed)})

            body = _read(self, MAX_WEBHOOK_BODY, timeout_s)
            if isinstance(body, int):
                return self._answer(body)
            if not livekit.verify_webhook(body, self.headers.get("Authorization", "")):
                return self._answer(401)
            try:
                event = json.loads(body)
            except ValueError:
                return self._answer(400)
            if isinstance(event, dict):
                with _REFRESHES:
                    on_event(event)
            return self._answer(200)

        def log_message(self, format: str, *args: object) -> None:  # noqa: A002
            return

    return _BoundedServer((bind, port), Handler, workers)
