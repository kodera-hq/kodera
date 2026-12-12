"""The JWT login at the VM's Synapse (ADR-0027 "How it signs in").

`POST /_matrix/client/v3/login` on the internal listener that trusts `X-Forwarded-For`, with the
agent's assertion, `refresh_token: true` and the derived `device_id`. Direct HTTP(S): no
environment proxy and no redirect. One 20 s deadline covers the whole call; past it the answer is
`503` and no token is delivered, whatever Synapse does later; a worker that reaches Synapse only
after the deadline, or after its caller gave up, sends nothing. A Synapse `429` is always passed on
as `429`, with Synapse's wait or, when it gives none the contract can carry, a bounded default.
Every other answer, and any answer outside the contract's fields, is `503`. The base URL names a
destination on the VM only, and the connected peer's address is checked on the VM before a byte is
sent, so the assertion and the client's address never leave it. No Synapse body, header or
exception text reaches a log line or a client.
"""

from __future__ import annotations

import ipaddress
import json
import logging
import re
import socket
import ssl
import threading
import time
from concurrent.futures import Future
from contextlib import closing, suppress
from http.client import HTTPConnection, HTTPSConnection
from typing import Any, NoReturn

from .problems import ProblemError
from .server import Ready, Session

LOGIN_PATH = "/_matrix/client/v3/login"
LOGIN_TIMEOUT_S = 20.0
MAX_RESPONSE = 64 * 1024
# A login worker abandoned at its deadline ends when its socket is shut down; a stalled resolver
# can keep one alive longer. Past this many, a login answers `503` instead of starting another.
MAX_IN_FLIGHT = 64
# A Synapse wait is relayed as given, however long; only a value no client timer can hold (more
# than a signed 32-bit count of seconds) is capped, never dropped.
MAX_RETRY_S = 2**31 - 1
# The wait relayed when Synapse's `429` carries none this service can read: the contract's default
# retry interval, so the client retries instead of taking an outage back-off or a fallback.
DEFAULT_RETRY_S = 15
_LABEL = r"[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
_HOST = rf"{_LABEL}(?:\.{_LABEL})*"
_BASE_URL = re.compile(rf"(https?)://({_HOST})(?::([1-9][0-9]{{0,4}}))?")
# Names that only resolve on the VM's own network: a Compose service name or `localhost` (one
# label), or a reserved internal suffix.
_INTERNAL_SUFFIXES = (".internal", ".local", ".localhost")
# Loopback and the RFC 1918 ranges a VM's Docker or private network uses; nothing else.
_VM_NETWORKS = tuple(
    ipaddress.IPv4Network(network)
    for network in ("127.0.0.0/8", "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")
)
# The IPv6 ranges a VM's own network can use: loopback and unique-local (RFC 4193).
_VM_NETWORKS_V6 = tuple(ipaddress.IPv6Network(network) for network in ("::1/128", "fc00::/7"))
_TOKEN = re.compile(r"[!-~]{1,4096}")

log = logging.getLogger("matrix_session.synapse")


def synapse_base_url(value: object) -> tuple[str, str, int]:
    """`http(s)://host[:port]` on the VM, no user information, path, query or fragment."""
    match = _BASE_URL.fullmatch(value) if isinstance(value, str) else None
    if match is None:
        raise ValueError("invalid Synapse URL")
    scheme, host, port = match.group(1), match.group(2), match.group(3)
    number = int(port) if port is not None else (443 if scheme == "https" else 80)
    if not 1 <= number <= 65535 or not _on_the_vm(host):
        raise ValueError("invalid Synapse URL")
    return scheme, host, number


def _on_the_vm(host: str) -> bool:
    """A loopback or private IP literal, or a name that resolves only on the VM's network."""
    try:
        address = ipaddress.IPv4Address(host)
    except ValueError:
        pass
    else:
        return any(address in network for network in _VM_NETWORKS)
    try:
        # A legacy numeric form (`2130706433`, `0x7f.1`) the resolver would read as an address.
        socket.inet_aton(host)
    except OSError:
        pass
    else:
        return False
    name = host.lower()
    return "." not in name or name.endswith(_INTERNAL_SUFFIXES)


class _LoginUnavailableError(Exception):
    """A fixed cause, never an upstream's text."""


def _peer_on_the_vm(peer: object) -> bool:
    """The connected address itself is loopback or private on the VM: a name that passed
    `_on_the_vm` but resolved elsewhere (a misconfigured resolver, a rebinding) is refused."""
    try:
        address = ipaddress.ip_address(peer) if isinstance(peer, str) else None
    except ValueError:
        return False
    if isinstance(address, ipaddress.IPv6Address):
        if address.ipv4_mapped is not None:
            address = address.ipv4_mapped
        else:
            return any(address in network for network in _VM_NETWORKS_V6)
    return address is not None and any(address in network for network in _VM_NETWORKS)


def _require_vm_peer(sock: socket.socket | None) -> None:
    """Checked on the live socket, before a TLS handshake or a request byte is sent."""
    try:
        peer = sock.getpeername()[0] if sock is not None else None
    except OSError:
        peer = None
    if not _peer_on_the_vm(peer):
        raise _LoginUnavailableError("off-vm peer")


class _VMConnection(HTTPConnection):
    def connect(self) -> None:
        super().connect()
        _require_vm_peer(self.sock)


class _VMSConnection(HTTPSConnection, _VMConnection):
    """`HTTPSConnection.connect` opens the socket through `super()`, which this order resolves to
    `_VMConnection.connect`: the peer is checked before the handshake starts."""


def _unique(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("duplicate key")
    return result


class SynapseLogin:
    """The `login` callable of `server.make_server`."""

    def __init__(
        self,
        base_url: str,
        *,
        timeout_s: float = LOGIN_TIMEOUT_S,
        max_in_flight: int = MAX_IN_FLIGHT,
        tls: ssl.SSLContext | None = None,
    ) -> None:
        if timeout_s <= 0 or max_in_flight < 1:
            raise ValueError("a positive deadline and capacity are required")
        self._scheme, self._host, self._port = synapse_base_url(base_url)
        self._timeout = timeout_s
        self._slots = threading.BoundedSemaphore(max_in_flight)
        self._tls = tls if tls is not None else ssl.create_default_context()

    def __call__(
        self,
        admission: Ready,
        device: str,
        display_name: str | None,
        client_ip: str,
        request_id: str,
    ) -> Session:
        try:
            # The canonical address the edge set; anything else would be a header injection.
            if str(ipaddress.ip_address(client_ip)) != client_ip:
                raise ValueError
        except ValueError:
            _unavailable(request_id, "client address", None)
        body: dict[str, object] = {
            "type": "org.matrix.login.jwt",
            "token": admission.assertion,
            "device_id": device,
            "refresh_token": True,
        }
        if display_name is not None:
            body["initial_device_display_name"] = display_name
        payload = json.dumps(body, separators=(",", ":")).encode()
        status, retry_after, raw = self._post(payload, client_ip, request_id)
        if status == 200:
            return self._session(raw, admission, device, request_id)
        if status == 429:
            # Always `429`: a `503` would send the client into outage back-off and the fallback.
            log.warning(
                json.dumps(
                    {"event": "synapse_login", "request_id": request_id, "upstream_status": 429}
                )
            )
            raise ProblemError(429, retry_after=_rate_limit_wait(raw, retry_after))
        _unavailable(request_id, "refused", status)

    def _session(self, raw: bytes, admission: Ready, device: str, request_id: str) -> Session:
        try:
            answer = json.loads(raw.decode("utf-8"), object_pairs_hook=_unique)
        except (ValueError, RecursionError):
            _unavailable(request_id, "unreadable answer", 200)
        if isinstance(answer, dict):
            access, refresh = answer.get("access_token"), answer.get("refresh_token")
            expires = answer.get("expires_in_ms")
            if (
                answer.get("user_id") == admission.user_id
                and answer.get("device_id") == device
                and isinstance(access, str)
                and _TOKEN.fullmatch(access)
                and isinstance(refresh, str)
                and _TOKEN.fullmatch(refresh)
                and type(expires) is int
                and expires >= 1
            ):
                return Session(admission.user_id, device, access, refresh, expires)
        _unavailable(request_id, "unexpected answer", 200)

    def _connection(self, timeout: float) -> HTTPConnection:
        if self._scheme == "https":
            return _VMSConnection(self._host, self._port, timeout=timeout, context=self._tls)
        return _VMConnection(self._host, self._port, timeout=timeout)

    def _post(
        self, payload: bytes, client_ip: str, request_id: str
    ) -> tuple[int, str | None, bytes]:
        deadline = time.monotonic() + self._timeout
        if not self._slots.acquire(blocking=False):
            _unavailable(request_id, "capacity", None)
        result: Future[tuple[int, str | None, bytes]] = Future()
        live: list[socket.socket] = []
        # Set by the caller when it stops waiting: the worker then never sends the login.
        abandoned = threading.Event()

        def remaining() -> float:
            left = deadline - time.monotonic()
            if left <= 0 or abandoned.is_set():
                raise _LoginUnavailableError("timeout")
            return left

        def run() -> None:
            try:
                # http.client neither follows a redirect nor reads proxy settings.
                conn = self._connection(remaining())
                with closing(conn):
                    conn.connect()
                    if conn.sock is not None:
                        live.append(conn.sock)
                    # A resolver or handshake can outlast the deadline: check before sending.
                    left = remaining()
                    if conn.sock is not None:
                        conn.sock.settimeout(left)
                    conn.putrequest("POST", LOGIN_PATH, skip_accept_encoding=True)
                    conn.putheader("Content-Type", "application/json")
                    conn.putheader("Accept", "application/json")
                    conn.putheader("X-Forwarded-For", client_ip)
                    conn.putheader("Content-Length", str(len(payload)))
                    conn.endheaders(payload)
                    with conn.getresponse() as response:
                        length = response.length
                        if length is not None and length > MAX_RESPONSE:
                            raise _LoginUnavailableError("answer too large")
                        raw = response.read(MAX_RESPONSE + 1)
                        if len(raw) > MAX_RESPONSE or (length is not None and len(raw) != length):
                            raise _LoginUnavailableError("answer too large")
                        waits = response.headers.get_all("Retry-After", [])
                        retry_after = waits[0] if len(waits) == 1 else None
                        result.set_result((response.status, retry_after, raw))
            except BaseException as exc:  # noqa: BLE001 - handed to the waiting thread
                result.set_exception(exc)
            finally:
                self._slots.release()

        try:
            threading.Thread(target=run, name="synapse-login", daemon=True).start()
        except RuntimeError:
            self._slots.release()
            _unavailable(request_id, "capacity", None)
        try:
            answer = result.result(timeout=max(0.0, deadline - time.monotonic()))
        except TimeoutError:
            abandoned.set()
            for active in live:
                with suppress(OSError):
                    # Interrupt the descriptor without touching an SSLSocket's TLS state.
                    socket.socket.shutdown(active, socket.SHUT_RDWR)
            _unavailable(request_id, "timeout", None)
        except _LoginUnavailableError as failure:
            _unavailable(request_id, str(failure), None)
        except Exception:  # noqa: BLE001 - any transport failure is an unknown outcome
            _unavailable(request_id, "transport", None)
        if time.monotonic() > deadline:
            _unavailable(request_id, "timeout", None)
        return answer


def _rate_limit_wait(raw: bytes, retry_after: str | None) -> int:
    """Synapse's `retry_after_ms` rounded up to whole seconds, else its `Retry-After` in seconds,
    at least 1 and at most `MAX_RETRY_S`; `DEFAULT_RETRY_S` when Synapse gives neither in a readable form."""
    try:
        answer = json.loads(raw.decode("utf-8"), object_pairs_hook=_unique)
    except (ValueError, RecursionError):
        answer = None
    if isinstance(answer, dict):
        waited = answer.get("retry_after_ms")
        if type(waited) is int and waited >= 0:
            return min(MAX_RETRY_S, max(1, -(-waited // 1000)))
    # Optional whitespace around a field value is not part of it (RFC 9110 §5.5).
    wait = retry_after.strip(" \t") if retry_after is not None else None
    if wait is not None and re.fullmatch(r"[0-9]{1,32}", wait):
        return min(MAX_RETRY_S, max(1, int(wait)))
    return DEFAULT_RETRY_S


def _unavailable(request_id: str, cause: str, status: int | None) -> NoReturn:
    # Fixed causes and Synapse's status code only: no body, header, token or exception text.
    record: dict[str, object] = {"event": "synapse_login", "request_id": request_id}
    record["failure"] = cause
    if status is not None:
        record["upstream_status"] = status
    log.warning(json.dumps(record))
    raise ProblemError(503) from None
