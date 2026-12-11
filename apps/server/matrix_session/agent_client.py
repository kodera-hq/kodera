"""The tenant agent's local socket, seen from the service (ADR-0027 "The tenant agent's local
socket"). One connection per operation: a `!I`-length-prefixed UTF-8 JSON request, then one
answer framed the same way, both at most 8 KiB, all inside one deadline.

`admit`'s answers map to the contract: `ready` to the login; `not-ready` and `signed-out` to `409`;
`ended` to `403`; `replayed` to `401`; `unavailable`, a `ready` whose user ID or assertion is
malformed, and any transport failure or answer outside the agent's vocabulary, to `503`.

`sign_out()` returns `True` only on `done`. On the agent's other sign-out states, `replayed` and
`unavailable`, it returns `False`: the sign-out is unconfirmed and `server.py` answers `503` with
`Retry-After`, which the client retries once with a fresh ID token (ADR-0027). A transport failure
or any other answer raises `503` directly. A sign-out's `401` comes only from the ID-token
verification that runs before the agent is reached. Nothing of the socket path, the request, the
answer or an exception's text reaches a log line or a client.
"""

from __future__ import annotations

import ipaddress
import json
import logging
import math
import re
import socket
import struct
import time
from collections.abc import Callable
from typing import TYPE_CHECKING, Any, NoReturn

from .problems import ProblemError
from .server import Ready

if TYPE_CHECKING:
    from .id_token import VerifiedIdToken

# The agent refuses a frame larger than this, in either direction (`exchange_socket.MAX_PAYLOAD`).
MAX_PAYLOAD = 8192
# The agent reads the request within its own 2 s frame deadline.
CONNECT_TIMEOUT_S = 2.0
# The agent answers a sign-out within 20 s (IC-1); this leaves the answer time to arrive. `admit`
# takes the same bound: its Synapse lookups are the agent's, each under the agent's own timeout.
ANSWER_TIMEOUT_S = 22.0
# The signed-out margin: the agent refuses an ID token whose `iat` is not later than the watermark
# plus 30 s; one more second clears it whatever the fraction of the watermark.
SIGNED_OUT_MARGIN_S = 31
_MAX_TIME = 2**53

_LABEL = r"[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
# A Matrix user ID: a historical-safe localpart, then a server name: a DNS name, an IPv4 literal
# or a bracketed IPv6 literal, with an optional port.
_USER_ID = re.compile(
    rf"@[a-z0-9._=/+-]{{1,200}}:({_LABEL}(?:\.{_LABEL})*|\[([0-9A-Fa-f:.]{{2,45}})\])"
    r"(?::([1-9][0-9]{0,4}))?"
)
_ASSERTION = re.compile(r"[A-Za-z0-9_-]{1,2048}\.[A-Za-z0-9_-]{1,2048}\.[A-Za-z0-9_-]{1,512}")

log = logging.getLogger("matrix_session.agent")


class _AgentUnavailableError(Exception):
    """A fixed cause, never an upstream's text."""


def _unique(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("duplicate key")
    return result


def _receive(peer: socket.socket, size: int, deadline: float) -> bytes:
    data = bytearray()
    while len(data) < size:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise _AgentUnavailableError("timeout")
        peer.settimeout(remaining)
        chunk = peer.recv(size - len(data))
        if not chunk:
            raise _AgentUnavailableError("truncated answer")
        data.extend(chunk)
    return bytes(data)


class AgentClient:
    """`server.Agent` over the agent's Unix socket."""

    def __init__(
        self,
        path: str,
        *,
        answer_timeout_s: float = ANSWER_TIMEOUT_S,
        connect_timeout_s: float = CONNECT_TIMEOUT_S,
        clock: Callable[[], float] = time.time,
    ) -> None:
        if answer_timeout_s <= 0 or connect_timeout_s <= 0:
            raise ValueError("positive timeouts are required")
        self._path = path
        self._answer_timeout = answer_timeout_s
        self._connect_timeout = connect_timeout_s
        # The VM's clock, shared with the agent that wrote the watermark.
        self._clock = clock

    def admit(self, claims: VerifiedIdToken, device: str, request_id: str) -> Ready:
        answer = self._call(
            {
                "op": "admit",
                "sub": claims.subject,
                "jti": claims.jti,
                "exp": claims.expires_at,
                "iat": claims.issued_at,
                "device_id": device,
            },
            "admit",
            request_id,
        )
        status = answer.get("status")
        keys = set(answer)
        if status == "ready" and keys == {"status", "user_id", "assertion"}:
            user_id, assertion = answer["user_id"], answer["assertion"]
            if (
                isinstance(user_id, str)
                and _matrix_user_id(user_id)
                and isinstance(assertion, str)
                and _ASSERTION.fullmatch(assertion)
            ):
                return Ready(user_id=user_id, assertion=assertion)
        elif status == "signed-out" and keys == {"status", "watermark"}:
            watermark = answer["watermark"]
            # A time on the VM's clock: finite and within the range a float holds exactly.
            if type(watermark) in (int, float) and 0 <= watermark <= _MAX_TIME:
                raise ProblemError(409, retry_after=self._signed_out_wait(watermark, claims))
        elif keys == {"status"}:
            outcome = {"not-ready": 409, "ended": 403, "replayed": 401, "unavailable": 503}
            if isinstance(status, str) and status in outcome:
                raise ProblemError(outcome[status])
        _unavailable("admit", request_id, "unexpected answer")

    def sign_out(self, claims: VerifiedIdToken, devices: tuple[str, ...], request_id: str) -> bool:
        answer = self._call(
            {
                "op": "sign_out",
                "sub": claims.subject,
                "jti": claims.jti,
                "exp": claims.expires_at,
                "device_ids": list(devices),
            },
            "sign_out",
            request_id,
        )
        if set(answer) == {"status"}:
            if answer["status"] == "done":
                return True
            # `replayed` included: the agent did not confirm the devices gone, so the answer is
            # `503` with `Retry-After` and one retry, never a `401` that ends the retry.
            if answer["status"] in ("replayed", "unavailable"):
                return False
        _unavailable("sign_out", request_id, "unexpected answer")

    def _signed_out_wait(self, watermark: float, claims: VerifiedIdToken) -> int:
        """ADR-0027: `max(1, watermark + 31 − min(now, iat))` whole seconds, on the VM's clock
        against the refused token's `iat`, rounded up so the wait is never short."""
        return max(
            1, math.ceil(watermark + SIGNED_OUT_MARGIN_S - min(self._clock(), claims.issued_at))
        )

    def _call(self, request: dict[str, Any], op: str, request_id: str) -> dict[str, Any]:
        try:
            payload = json.dumps(request, separators=(",", ":")).encode()
            if len(payload) > MAX_PAYLOAD:
                raise _AgentUnavailableError("request too large")
            deadline = time.monotonic() + self._answer_timeout
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as peer:
                peer.settimeout(min(self._connect_timeout, self._answer_timeout))
                peer.connect(self._path)
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise _AgentUnavailableError("timeout")
                peer.settimeout(min(self._connect_timeout, remaining))
                peer.sendall(struct.pack("!I", len(payload)) + payload)
                (size,) = struct.unpack("!I", _receive(peer, 4, deadline))
                if not 1 <= size <= MAX_PAYLOAD:
                    raise _AgentUnavailableError("frame size")
                answer = json.loads(
                    _receive(peer, size, deadline).decode("utf-8"), object_pairs_hook=_unique
                )
            if not isinstance(answer, dict):
                raise _AgentUnavailableError("frame shape")
            return answer
        except _AgentUnavailableError as failure:
            _unavailable(op, request_id, str(failure))
        except TimeoutError:
            _unavailable(op, request_id, "timeout")
        except OSError:
            _unavailable(op, request_id, "transport")
        except (ValueError, RecursionError, struct.error):
            _unavailable(op, request_id, "unreadable answer")


def _matrix_user_id(value: str) -> bool:
    match = _USER_ID.fullmatch(value)
    if match is None or len(value) > 255:
        return False
    if match.group(3) is not None and int(match.group(3)) > 65535:
        return False
    if match.group(2) is not None:
        try:
            ipaddress.IPv6Address(match.group(2))
        except ValueError:
            return False
    return True


def _unavailable(op: str, request_id: str, cause: str) -> NoReturn:
    # Fixed causes only: no path, request, answer or exception text, and no exc_info.
    log.warning(
        json.dumps({"event": "agent", "op": op, "request_id": request_id, "failure": cause})
    )
    raise ProblemError(503) from None
