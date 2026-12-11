"""One process-local cache for the exchange's single configured Keycloak issuer."""

import re
import socket
import time
from collections.abc import Callable
from concurrent.futures import Future
from contextlib import closing, suppress
from functools import partial
from http.client import HTTPSConnection
from threading import Lock, Thread
from urllib.parse import SplitResult, urlsplit

import jwt

from services.identity.access_tokens import (
    KID,
    MAX_JWKS,
    MAX_KEYS,
    PublicKey,
    SigningKey,
    TokenVerificationError,
    parse_json_object,
    parse_signing_key,
)

TTL = 600
REFETCH_INTERVAL = 60
MAX_AGE = 24 * 60 * 60
HTTP_TIMEOUT = 3
MAX_METADATA = 64 * 1024
_HOST_LABEL = r"[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
_AUTHORITY = re.compile(rf"{_HOST_LABEL}(?:\.{_HOST_LABEL})*(?::[0-9]{{1,5}})?")

# A timed-out system resolver may still be running for this process's single issuer.
_transport_lock = Lock()


class IssuerUnavailableError(Exception):
    status = 503

    def __init__(self) -> None:
        super().__init__("exchange unavailable")


def _https(url: object) -> SplitResult:
    if (
        not isinstance(url, str)
        or len(url) > 2048
        or not re.fullmatch(r"https://[A-Za-z0-9.:/_~-]+", url)
    ):
        raise ValueError("invalid issuer endpoint")
    parts = urlsplit(url)
    if (
        not _AUTHORITY.fullmatch(parts.netloc)
        or parts.port == 0
        or "//" in parts.path
        or {"..", "."}.intersection(parts.path.split("/"))
    ):
        raise ValueError("invalid issuer endpoint")
    # Bracketed IPv6 is excluded above. inet_aton also recognises abbreviated IPv4 literals.
    try:
        socket.inet_aton(parts.hostname or "")
    except OSError:
        return parts
    raise ValueError("invalid issuer endpoint")


def _fetch(url: str, limit: int, *, deadline: float | None = None) -> bytes:
    if deadline is None:
        deadline = time.monotonic() + HTTP_TIMEOUT
    parts = _https(url)
    conn: HTTPSConnection | None = None
    sock: socket.socket | None = None
    result: Future[bytes] = Future()

    def read() -> bytes:
        nonlocal conn, sock
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise IssuerUnavailableError()
        # Direct, verifying TLS. No redirect handling or environment proxy settings.
        conn = HTTPSConnection(parts.netloc, timeout=remaining)
        with closing(conn):
            conn.connect()
            sock = conn.sock  # getresponse() can detach this socket from the connection.
            if sock is None or time.monotonic() >= deadline:
                raise IssuerUnavailableError()
            conn.request("GET", parts.path or "/", headers={"Accept": "application/json"})
            with conn.getresponse() as response:
                length = response.length
                if response.status != 200 or (length is not None and length > limit):
                    raise IssuerUnavailableError()
                raw = response.read(limit + 1)
                if len(raw) > limit or (length is not None and len(raw) != length):
                    raise IssuerUnavailableError()
                return raw

    def run() -> None:
        try:
            if not _transport_lock.acquire(blocking=False):
                raise IssuerUnavailableError()
            try:
                raw = read()
            finally:
                _transport_lock.release()
        except BaseException as exc:
            result.set_exception(exc)  # Propagate worker exceptions to the calling thread.
        else:
            result.set_result(raw)

    Thread(target=run, daemon=True).start()
    try:
        raw = result.result(timeout=max(0, deadline - time.monotonic()))
    except TimeoutError:
        active = sock
        if active is None and conn is not None:
            active = conn.sock  # connect() may already have published a TCP socket.
        if active is not None:
            with suppress(OSError):
                # Interrupt the descriptor without mutating SSLSocket's active TLS state.
                socket.socket.shutdown(active, socket.SHUT_RDWR)
        raise IssuerUnavailableError() from None
    if time.monotonic() >= deadline:
        raise IssuerUnavailableError()
    return raw


def _signing_keys(raw: bytes) -> dict[str, SigningKey]:
    entries = parse_json_object(raw).get("keys")
    if not isinstance(entries, list) or len(entries) > MAX_KEYS:
        raise IssuerUnavailableError()
    keys: dict[str, SigningKey] = {}
    seen: set[str] = set()
    for entry in entries:
        if not isinstance(entry, dict):
            raise IssuerUnavailableError()
        kid = entry.get("kid")
        if not isinstance(kid, str) or not KID.fullmatch(kid):
            continue
        if kid in seen:
            keys.pop(kid, None)
            continue
        seen.add(kid)
        try:
            keys[kid] = parse_signing_key(kid, entry)
        except (
            TokenVerificationError,
            jwt.PyJWTError,
            ValueError,
            TypeError,
            KeyError,
            OverflowError,
            AttributeError,
        ):
            # A published but ineligible key can never satisfy a token, even during rotation.
            continue
    if not keys:
        raise IssuerUnavailableError()
    return keys


class JwksCache:
    def __init__(
        self,
        issuer: str,
        *,
        fetch: Callable[[str, int], bytes] | None = None,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        self._endpoint = _https(issuer)
        self._issuer = issuer
        self._fetch = fetch
        self._clock = clock
        self._lock = Lock()
        self._refresh_lock = Lock()
        self._last_refresh_failed = False
        self._uri = ""
        self._keys: dict[str, SigningKey] = {}
        self._loaded = self._discovered = self._attempt = float("-inf")

    @property
    def issuer(self) -> str:
        return self._issuer

    def _refresh(
        self, uri: str, discover: bool, deadline: float
    ) -> tuple[str, dict[str, SigningKey]]:
        fetch = self._fetch or partial(_fetch, deadline=deadline)
        # Once discovery expires, metadata must validate before the key URI can be reused.
        if discover:
            url = self.issuer.rstrip("/") + "/.well-known/openid-configuration"
            metadata = parse_json_object(fetch(url, MAX_METADATA))
            uri = metadata.get("jwks_uri", "")
            endpoint = _https(uri)
            if (
                metadata.get("issuer") != self.issuer
                or endpoint.hostname != self._endpoint.hostname
                or (endpoint.port or 443) != (self._endpoint.port or 443)
            ):
                raise IssuerUnavailableError()
        return uri, _signing_keys(fetch(uri, MAX_JWKS))

    def _cached_key(self, kid: str, algorithm: str, now: float) -> PublicKey:
        # Called under the state lock.
        key = self._keys.get(kid)
        if now - self._loaded > MAX_AGE or (key is None and self._last_refresh_failed):
            raise IssuerUnavailableError()
        if key is None or key.algorithm != algorithm:
            raise TokenVerificationError()
        return key.public

    def signing_key(self, kid: str, algorithm: str) -> PublicKey:
        deadline = time.monotonic() + HTTP_TIMEOUT
        with self._lock:
            now = self._clock()
            known = kid in self._keys and now - self._loaded <= MAX_AGE
            if known and (now - self._discovered < TTL or now - self._attempt < REFETCH_INTERVAL):
                return self._cached_key(kid, algorithm, now)

        if known:
            if not self._refresh_lock.acquire(blocking=False):
                with self._lock:
                    return self._cached_key(kid, algorithm, self._clock())
        elif not self._refresh_lock.acquire(timeout=max(0, deadline - time.monotonic())):
            raise IssuerUnavailableError()
        try:
            with self._lock:
                now = self._clock()
                discover = now - self._discovered >= TTL
                if now - self._attempt < REFETCH_INTERVAL or (not discover and kid in self._keys):
                    return self._cached_key(kid, algorithm, now)
                uri = self._uri

            keys = None
            try:
                uri, keys = self._refresh(uri, discover, deadline)
            except Exception:  # noqa: S110 - retain the snapshot and record the outage below.
                pass
            finally:
                with self._lock:
                    self._attempt = self._clock()
                    self._last_refresh_failed = keys is None
                    if keys is not None:
                        self._uri, self._keys, self._loaded = uri, keys, self._attempt
                        if discover:
                            self._discovered = self._loaded
            with self._lock:
                return self._cached_key(kid, algorithm, self._clock())
        finally:
            self._refresh_lock.release()
