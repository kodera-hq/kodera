"""One process-local cache for the exchange's single configured Keycloak issuer."""

import re
import socket
import time
from collections.abc import Callable
from contextlib import suppress
from http.client import HTTPException, HTTPSConnection
from threading import Lock, Timer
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
    return parts


def _fetch(url: str, limit: int) -> bytes:
    # A direct TLS connection follows neither redirects nor environment proxy settings.
    parts = _https(url)
    conn = HTTPSConnection(parts.netloc, timeout=HTTP_TIMEOUT)

    # A peer that trickles headers or body bytes can keep a per-read timeout alive.
    # Abort the connected socket at the whole-response deadline as well.
    def interrupt(sock: socket.socket) -> None:
        with suppress(OSError):
            sock.shutdown(socket.SHUT_RDWR)

    deadline = None
    try:
        conn.connect()
        if conn.sock is None:
            raise IssuerUnavailableError()
        ends = time.monotonic() + HTTP_TIMEOUT
        deadline = Timer(HTTP_TIMEOUT, interrupt, args=(conn.sock,))
        deadline.start()
        conn.request("GET", parts.path or "/", headers={"Accept": "application/json"})
        with conn.getresponse() as response:
            length = response.length
            if response.status != 200 or (length is not None and length > limit):
                raise IssuerUnavailableError()
            raw = response.read(limit + 1)
            if (
                len(raw) > limit
                or (length is not None and len(raw) != length)
                or time.monotonic() >= ends
            ):
                raise IssuerUnavailableError()
            return raw
    finally:
        if deadline is not None:
            deadline.cancel()
        conn.close()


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
    return keys


class JwksCache:
    def __init__(
        self,
        issuer: str,
        *,
        fetch: Callable[[str, int], bytes] = _fetch,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        self._endpoint = _https(issuer)
        self._issuer = issuer
        self._fetch = fetch
        self._clock = clock
        self._lock = Lock()
        self._uri = ""
        self._keys: dict[str, SigningKey] = {}
        self._loaded = self._discovered = self._attempt = float("-inf")

    @property
    def issuer(self) -> str:
        return self._issuer

    def _refresh(self, discover: bool) -> None:
        uri = self._uri
        if discover:
            url = self.issuer.rstrip("/") + "/.well-known/openid-configuration"
            metadata = parse_json_object(self._fetch(url, MAX_METADATA))
            uri = metadata.get("jwks_uri", "")
            endpoint = _https(uri)
            if (
                metadata.get("issuer") != self.issuer
                or endpoint.hostname != self._endpoint.hostname
                or (endpoint.port or 443) != (self._endpoint.port or 443)
            ):
                raise IssuerUnavailableError()
        keys = _signing_keys(self._fetch(uri, MAX_JWKS))
        self._keys, self._uri, self._loaded = keys, uri, self._clock()
        if discover:
            self._discovered = self._loaded

    def signing_key(self, kid: str, algorithm: str) -> PublicKey:
        """A missing or ineligible key refuses the token. An unusable cache is unavailable."""
        with self._lock:
            now = self._clock()
            expired = now - self._discovered >= TTL
            if (expired or kid not in self._keys) and now - self._attempt >= REFETCH_INTERVAL:
                try:
                    self._refresh(discover=expired)
                except (
                    IssuerUnavailableError,
                    HTTPException,
                    OSError,
                    ValueError,
                    TokenVerificationError,
                    RecursionError,
                ):
                    pass  # The last successful fetch alone determines the stale horizon.
                self._attempt = self._clock()
            if self._clock() - self._loaded > MAX_AGE:
                raise IssuerUnavailableError()
            key = self._keys.get(kid)
            if key is None or key.algorithm != algorithm:
                raise TokenVerificationError()
            return key.public
