"""The tenant's Synapse, driven through its client-server and admin APIs (ADR-0018).

The agent holds one account on the homeserver: a server administrator that creates every channel's
room, owns its power levels and state, and converges its membership. Nothing else may create rooms
or invite (the Kodera Synapse module refuses it). A Keycloak subject is the Matrix localpart:
Synapse's OIDC mapping uses the realm's stable `sub`.
"""

from __future__ import annotations

import functools
import hashlib
import http.client
import ipaddress
import json
import logging
import re
import socket
import ssl
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from collections.abc import Callable
from contextlib import nullcontext
from typing import TYPE_CHECKING, Any

from . import federation
from .docker_exec import ExecError
from .engines import EngineError

if TYPE_CHECKING:
    from .state import State

log = logging.getLogger("tenant_agent.synapse")
# A Matrix user localpart (the spec's historical grammar, which Keycloak's UUID subjects satisfy).
_LOCALPART = re.compile(r"[a-z0-9._=\-/+]{1,255}")
POLICY = "io.kodera.room.policy"
OCCUPANCY = "io.kodera.room.occupancy"
CONFIDENTIAL = "io.kodera.room.confidential"
CONFIDENTIAL_ALGORITHMS = frozenset({"io.kodera.mls.v1", "m.megolm.v1.aes-sha2"})
_ACCOUNT_RESPONSE_BYTES = 64 * 1024
# A deadline-bound read takes at most this much per receive, so the clock is checked between them.
_READ_CHUNK_BYTES = 8 * 1024
# A name resolution cannot be interrupted: it runs in a helper thread the call stops waiting for at
# its deadline. A stalled resolver keeps that thread until it returns, so they are capped.
_MAX_RESOLUTIONS = 16
_RESOLUTIONS = threading.BoundedSemaphore(_MAX_RESOLUTIONS)
_RESOLUTION_POLL_S = 0.05
_getaddrinfo = socket.getaddrinfo
# Only the agent's own accounts: never an exchanged device's owner (IC-12, A3 defence in depth).
_RESERVED_LOCALPARTS = frozenset({"kodera-agent", "kodera-rooms"})


def livekit_room(room_id: str) -> str:
    """The LiveKit room of an audio channel's Matrix room. Whatever admits members to a channel's
    call must name its LiveKit room by this same rule."""
    return "kodera-" + hashlib.sha256(room_id.encode()).hexdigest()[:32]


class SynapseUnavailableError(EngineError):
    """The homeserver did not answer at all (refused, reset, timed out): a transport failure, not
    an HTTP status. Every later call of the same pass would wait as long, so a pass stops at it."""


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    """A redirect is answered as the error it is: the admin token never follows one."""

    def redirect_request(self, *args: Any, **kwargs: Any) -> None:
        return None


def _decode(raw: bytes, method: str, path: str) -> Any:
    try:
        return json.loads(raw) if raw else {}
    except (ValueError, RecursionError) as exc:
        raise EngineError(f"synapse {method} {path.split('?')[0]}: unreadable answer") from exc


class _Deadline:
    """One call's absolute time limit, and its caller's cancellation. Every blocking step asks it
    how long it may still wait; once either has passed, the step raises `TimeoutError` instead."""

    def __init__(self, seconds: float, cancelled: threading.Event | None) -> None:
        self._at = time.monotonic() + seconds
        self._cancelled = cancelled

    def remaining(self) -> float:
        if self._cancelled is not None and self._cancelled.is_set():
            raise TimeoutError("synapse call cancelled")
        left = self._at - time.monotonic()
        if left <= 0:
            raise TimeoutError("synapse call time limit exceeded")
        return left


class _DeadlineSocket(socket.socket):
    """A TCP socket whose every connect, send and receive waits only for what remains of its
    call: a peer trickling bytes (status line, headers, chunk sizes or body) cannot outlast it."""

    deadline: _Deadline | None = None

    def _bound(self) -> None:
        if self.deadline is not None:
            self.settimeout(self.deadline.remaining())

    def connect(self, address: Any) -> None:
        self._bound()
        super().connect(address)

    def send(self, data: Any, flags: int = 0) -> int:
        self._bound()
        return super().send(data, flags)

    def sendall(self, data: Any, flags: int = 0) -> None:
        self._bound()
        super().sendall(data, flags)

    def recv(self, bufsize: int, flags: int = 0) -> bytes:
        self._bound()
        return super().recv(bufsize, flags)

    def recv_into(self, buffer: Any, nbytes: int = 0, flags: int = 0) -> int:
        self._bound()
        return super().recv_into(buffer, nbytes, flags)


class _DeadlineSSLSocket(ssl.SSLSocket):
    """The TLS counterpart: the handshake, each record sent and each read wait only for what
    remains. Without a deadline (an untimed call) it behaves as `ssl.SSLSocket`."""

    deadline: _Deadline | None = None

    def _bound(self) -> None:
        if self.deadline is not None:
            self.settimeout(self.deadline.remaining())

    def do_handshake(self, block: bool = False) -> None:
        self._bound()
        super().do_handshake(block)

    def send(self, data: Any, flags: int = 0) -> int:
        self._bound()
        return super().send(data, flags)

    def read(self, len: int = 1024, buffer: Any = None) -> Any:  # noqa: A002 - the base's name
        self._bound()
        return super().read(len, buffer)


def _resolve_within(host: str, port: int, deadline: _Deadline) -> list[Any]:
    """The homeserver's addresses, found within the call's deadline. An IP literal needs no
    lookup; a name is resolved in a helper thread that the call stops waiting for at its deadline
    or cancellation, so a lookup that answers late never leads to a connection, nor a request."""
    try:
        ipaddress.ip_address(host)
    except ValueError:
        pass
    else:
        return _getaddrinfo(host, port, 0, socket.SOCK_STREAM, 0, socket.AI_NUMERICHOST)
    deadline.remaining()
    if not _RESOLUTIONS.acquire(blocking=False):
        raise TimeoutError("synapse name resolution capacity")
    found: list[Any] = []

    def resolve() -> None:
        try:
            found.append(_getaddrinfo(host, port, 0, socket.SOCK_STREAM))
        except Exception as exc:  # handed to the caller, which may have stopped waiting
            found.append(exc)
        finally:
            _RESOLUTIONS.release()

    resolver = threading.Thread(target=resolve, name="synapse-resolve", daemon=True)
    try:
        resolver.start()
    except RuntimeError as exc:
        _RESOLUTIONS.release()
        raise OSError("synapse name resolution unavailable") from exc
    while resolver.is_alive():
        resolver.join(min(_RESOLUTION_POLL_S, deadline.remaining()))
    deadline.remaining()
    if not found or isinstance(found[0], BaseException):
        raise OSError("synapse name resolution failed") from (found[0] if found else None)
    return list(found[0])


def _open_within(host: str, port: int, deadline: _Deadline) -> _DeadlineSocket:
    failure: OSError | None = None
    for family, kind, proto, _, address in _resolve_within(host, port, deadline):
        deadline.remaining()  # never connect, and so never send, once the call is over
        sock = _DeadlineSocket(family, kind, proto)
        sock.deadline = deadline
        try:
            sock.connect(address)
        except OSError as exc:
            sock.close()
            failure = exc
            continue
        return sock
    raise failure if failure is not None else OSError("synapse address unresolved")


class _DeadlineHTTPConnection(http.client.HTTPConnection):
    def __init__(self, host: str, *, deadline: _Deadline, **kwargs: Any) -> None:
        super().__init__(host, **kwargs)
        self._deadline = deadline
        self._create_connection = self._connect_within

    def _connect_within(self, address: tuple[str, int], *args: Any) -> socket.socket:
        return _open_within(address[0], address[1], self._deadline)


class _DeadlineHTTPSConnection(http.client.HTTPSConnection):
    def __init__(self, host: str, *, deadline: _Deadline, **kwargs: Any) -> None:
        super().__init__(host, **kwargs)
        self._deadline = deadline
        self._create_connection = self._connect_within

    def _connect_within(self, address: tuple[str, int], *args: Any) -> socket.socket:
        return _open_within(address[0], address[1], self._deadline)

    def connect(self) -> None:
        # The deadline-bound TCP connection, and the proxy's `CONNECT` tunnel when there is one.
        http.client.HTTPConnection.connect(self)
        # Through a tunnel the peer is the tunnel's destination, never the proxy (as in
        # `http.client.HTTPSConnection.connect`).
        server_hostname = self._tunnel_host or self.host  # type: ignore[attr-defined]
        sock = self._context.wrap_socket(  # type: ignore[attr-defined]
            self.sock, server_hostname=server_hostname, do_handshake_on_connect=False
        )
        self.sock = sock
        if not isinstance(sock, _DeadlineSSLSocket):
            raise OSError("synapse TLS socket is not deadline-bound")
        sock.deadline = self._deadline
        sock.do_handshake()


class _Request(urllib.request.Request):
    """A request that carries its call's deadline to the connection that sends it."""

    deadline: _Deadline | None = None


class _HTTPHandler(urllib.request.HTTPHandler):
    def http_open(self, req: urllib.request.Request) -> http.client.HTTPResponse:
        deadline = getattr(req, "deadline", None)
        if deadline is None:
            return super().http_open(req)
        return self.do_open(functools.partial(_DeadlineHTTPConnection, deadline=deadline), req)


class _HTTPSHandler(urllib.request.HTTPSHandler):
    def __init__(self) -> None:
        super().__init__()
        self._context: ssl.SSLContext
        self._context.sslsocket_class = _DeadlineSSLSocket

    def https_open(self, req: urllib.request.Request) -> http.client.HTTPResponse:
        deadline = getattr(req, "deadline", None)
        if deadline is None:
            return super().https_open(req)
        return self.do_open(
            functools.partial(_DeadlineHTTPSConnection, deadline=deadline),
            req,
            context=self._context,
        )


def _read_within(stream: Any, max_bytes: int | None, remaining: Callable[[], float]) -> bytes:
    """Read a body in bounded chunks, checking the call's deadline before each one (`remaining`
    raises once it is spent). On a real connection the socket also bounds each receive."""
    chunks: list[bytes] = []
    size = 0
    while True:
        remaining()
        want = (
            _READ_CHUNK_BYTES if max_bytes is None else min(_READ_CHUNK_BYTES, max_bytes + 1 - size)
        )
        chunk = stream.read1(want)
        if not chunk:
            remaining()  # the last receive may itself have run past the deadline
            return b"".join(chunks)
        chunks.append(chunk)
        size += len(chunk)
        if max_bytes is not None and size > max_bytes:
            raise EngineError("synapse response exceeds size limit")


def _absent(status: int, answer: Any, what: str) -> bool:
    """True only for Synapse's `404 M_NOT_FOUND`. Any other 404, an empty one included, is a
    route the listener does not serve (`M_UNRECOGNIZED`) or not Synapse at all: never absence."""
    if status != 404:
        return False
    if isinstance(answer, dict) and answer.get("errcode") == "M_NOT_FOUND":
        return True
    raise EngineError(f"synapse {what} lookup: unrecognised 404")


class Synapse:
    def __init__(
        self,
        url: str,
        token: str,
        server_name: str,
        room_access_user: str | None = None,
        timeout: float = 10.0,
    ) -> None:
        self._url, self._token, self.server_name = url.rstrip("/"), token, server_name
        self.room_access_user, self._timeout = room_access_user, timeout
        self._me: str | None = None
        self._sso_provider: str | None = None
        # No proxy and no redirect: the token goes to the configured homeserver and nowhere else.
        self._opener = urllib.request.build_opener(
            urllib.request.ProxyHandler({}), _NoRedirect(), _HTTPHandler(), _HTTPSHandler()
        )

    # -- transport ---------------------------------------------------------------------------

    def _call(
        self,
        method: str,
        path: str,
        body: Any = None,
        *,
        ok: tuple[int, ...] = (200,),
        timeout: float | None = None,
        decode_errors: bool = False,
        cancelled: threading.Event | None = None,
    ) -> tuple[int, Any]:
        return self._request(
            method,
            path,
            body,
            ok=ok,
            timeout=timeout,
            max_bytes=None,
            decode_errors=decode_errors,
            cancelled=cancelled,
        )

    def _call_bounded(
        self,
        method: str,
        path: str,
        body: Any = None,
        *,
        ok: tuple[int, ...] = (200,),
        max_bytes: int,
        timeout: float | None = None,
        decode_errors: bool = False,
        cancelled: threading.Event | None = None,
    ) -> tuple[int, Any]:
        if getattr(self._call, "__func__", None) is Synapse._call:
            return self._request(
                method,
                path,
                body,
                ok=ok,
                timeout=timeout,
                max_bytes=max_bytes,
                decode_errors=decode_errors,
                cancelled=cancelled,
            )
        # Preserve transports supplied by subclasses or instance-level test doubles. They answer
        # decoded bodies, so only the cancellation and the status whitelist apply here.
        if cancelled is not None and cancelled.is_set():
            raise SynapseUnavailableError(f"synapse {method}: call cancelled")
        extra: dict[str, Any] = {} if timeout is None else {"timeout": timeout}
        status, answer = self._call(method, path, body, ok=ok, **extra)
        if status not in ok:
            raise EngineError(f"synapse {method} {path.split('?')[0]} answered {status}")
        try:
            encoded = json.dumps(answer).encode()
        except (ValueError, TypeError, RecursionError) as exc:
            raise EngineError("synapse lookup: unreadable answer") from exc
        if len(encoded) > max_bytes:
            raise EngineError("synapse response exceeds size limit")
        return status, answer

    def _request(
        self,
        method: str,
        path: str,
        body: Any = None,
        *,
        ok: tuple[int, ...] = (200,),
        timeout: float | None = None,
        max_bytes: int | None = None,
        decode_errors: bool = False,
        cancelled: threading.Event | None = None,
    ) -> tuple[int, Any]:
        """One call. Any status outside `ok` raises `EngineError`, a 2xx included.

        With an explicit `timeout`, the call has one absolute deadline (`cancelled` ends it
        sooner): the name lookup (waited for in a helper thread), the connection, the TLS
        handshake, sending, the status line and headers, chunk framing and every read of the body
        each wait only for what remains, and nothing connects or sends once it has passed. An
        answer that outlasts it raises `SynapseUnavailableError`. Without a `timeout`, the client's
        timeout bounds each receive and the system resolver bounds a lookup, as before.

        An accepted error status answers an empty body: it is neither waited for nor decoded.
        With `decode_errors`, the body is read, bounded at 64 KiB, and decoded, so that a caller
        can tell a missing resource (`M_NOT_FOUND`) from a route the listener does not serve."""
        request = _Request(  # noqa: S310 - the VM's own homeserver, from config
            self._url + path,
            data=None if body is None else json.dumps(body).encode(),
            headers={"Authorization": f"Bearer {self._token}", "Content-Type": "application/json"},
            method=method,
        )
        effective = self._timeout if timeout is None else min(self._timeout, timeout)
        deadline = None if timeout is None else _Deadline(effective, cancelled)
        request.deadline = deadline
        try:
            # Checked before the opener too, whichever transport it is.
            with self._opener.open(
                request, timeout=effective if deadline is None else deadline.remaining()
            ) as response:
                status = response.status
                if status not in ok:
                    raise EngineError(f"synapse {method} {path.split('?')[0]} answered {status}")
                if deadline is None:
                    raw = response.read(max_bytes + 1) if max_bytes is not None else response.read()
                    if max_bytes is not None and len(raw) > max_bytes:
                        raise EngineError("synapse response exceeds size limit")
                else:
                    raw = _read_within(response, max_bytes, deadline.remaining)
        except urllib.error.HTTPError as exc:  # an answer, redirects included: before URLError
            try:
                if exc.code not in ok:
                    raise EngineError(
                        f"synapse {method} {path.split('?')[0]} answered {exc.code}"
                    ) from exc
                if not decode_errors:
                    return exc.code, {}
                limit = min(max_bytes or _ACCOUNT_RESPONSE_BYTES, _ACCOUNT_RESPONSE_BYTES)
                if deadline is None:
                    raw = exc.read(limit + 1)
                    if len(raw) > limit:
                        raise EngineError("synapse response exceeds size limit")
                else:
                    stream = exc.fp if isinstance(exc.fp, http.client.HTTPResponse) else exc
                    raw = _read_within(stream, limit, deadline.remaining)
            except (OSError, http.client.HTTPException) as error:
                raise SynapseUnavailableError(f"synapse {method}: {error}") from error
            finally:
                exc.close()  # its connection, which the error holds open otherwise
            return exc.code, _decode(raw, method, path)
        except (urllib.error.URLError, OSError, http.client.HTTPException) as exc:
            raise SynapseUnavailableError(f"synapse {method}: {exc}") from exc
        return status, _decode(raw, method, path)

    def erasure_request(
        self,
        method: str,
        path: str,
        body: Any = None,
        *,
        ok: tuple[int, ...] = (200,),
        timeout: float = 2.0,
    ) -> tuple[int, Any]:
        """Bound one operator erasure observation without changing shared client state."""
        if timeout <= 0:
            raise ValueError("erasure deadline exhausted")
        return self._call(method, path, body, ok=ok, timeout=timeout)

    def resolve_for_erasure(self, channel_id: str, *, timeout: float) -> str | None:
        status, answer = self.erasure_request(
            "GET",
            f"/_matrix/client/v3/directory/room/{self._q(self.alias(channel_id))}",
            ok=(200, 404),
            timeout=timeout,
        )
        return answer.get("room_id") if status == 200 else None

    @staticmethod
    def _q(value: str) -> str:
        return urllib.parse.quote(value, safe="")

    # -- names -------------------------------------------------------------------------------

    def me(self) -> str:
        if self._me is None:
            _, answer = self._call("GET", "/_matrix/client/v3/account/whoami")
            self._me = str(answer["user_id"])
        return self._me

    def user_id(self, subject: str) -> str | None:
        """The Matrix user of a realm subject, or None when the subject cannot be a localpart."""
        localpart = subject.lower()
        return f"@{localpart}:{self.server_name}" if _LOCALPART.fullmatch(localpart) else None

    def alias(self, channel_id: str) -> str:
        return f"#kodera-ch-{channel_id}:{self.server_name}"

    # -- rooms -------------------------------------------------------------------------------

    def resolve(self, channel_id: str) -> str | None:
        status, answer = self._call(
            "GET",
            f"/_matrix/client/v3/directory/room/{self._q(self.alias(channel_id))}",
            ok=(200, 404),
        )
        return str(answer["room_id"]) if status == 200 else None

    def create(
        self,
        channel_id: str,
        name: str,
        topic: str,
        initial_state: list[dict[str, Any]],
        power_levels: dict[str, Any],
        *,
        federation_servers: tuple[str, ...] = (),
        confidential: str | bool | None = None,
    ) -> str:
        try:
            federation_servers = federation.servers(federation_servers, empty=True)
        except ValueError:
            raise EngineError("invalid partner homeserver names") from None
        if self.server_name in federation_servers:
            raise EngineError("a partner homeserver must be external")
        if confidential is None or confidential is False:
            algorithm: str | None = None
        elif confidential is True:
            algorithm = "io.kodera.mls.v1"
        elif isinstance(confidential, str) and confidential in CONFIDENTIAL_ALGORITHMS:
            algorithm = confidential
        else:
            raise EngineError("invalid confidential room algorithm")
        if algorithm is not None and federation_servers:
            raise EngineError("confidential rooms cannot enable partner federation")
        expected_acl = federation.acl(self.server_name, federation_servers)
        supplied_acl = [item for item in initial_state if item.get("type") == "m.room.server_acl"]
        if len(supplied_acl) > 1 or any(
            item.get("state_key", "") != "" or item.get("content") != expected_acl
            for item in supplied_acl
        ):
            raise EngineError("initial server ACL must exactly match the room federation mode")
        supplied_enc = [item for item in initial_state if item.get("type") == "m.room.encryption"]
        if algorithm is None and supplied_enc:
            raise EngineError("ordinary rooms cannot enable encryption")
        if algorithm is not None and (
            len(supplied_enc) > 1
            or any(
                item.get("state_key", "") != "" or item.get("content") != {"algorithm": algorithm}
                for item in supplied_enc
            )
        ):
            raise EngineError("initial encryption state must match confidential room algorithm")
        initial_state = [
            item
            for item in initial_state
            if item.get("type") not in ("m.room.server_acl", "m.room.encryption")
        ]
        creation_content: dict[str, Any] = {
            "m.federate": bool(federation_servers),
            federation.MODE: "partner" if federation_servers else "internal",
        }
        if algorithm is not None:
            creation_content[CONFIDENTIAL] = algorithm
            initial_state = [
                *initial_state,
                {
                    "type": "m.room.encryption",
                    "state_key": "",
                    "content": {"algorithm": algorithm},
                },
            ]
        _, answer = self._call(
            "POST",
            "/_matrix/client/v3/createRoom",
            {
                "room_alias_name": f"kodera-ch-{channel_id}",
                "creation_content": creation_content,
                # Pinned: power_levels() relies on version 12's creator rule.
                "room_version": "12",
                "preset": "private_chat",
                "visibility": "private",
                "name": name,
                "topic": topic,
                "initial_state": [
                    *initial_state,
                    {
                        "type": "m.room.server_acl",
                        "state_key": "",
                        "content": expected_acl,
                    },
                    {
                        "type": "m.room.guest_access",
                        "state_key": "",
                        "content": {"guest_access": "forbidden"},
                    },
                    # New members read the channel's history, as a workspace channel should.
                    {
                        "type": "m.room.history_visibility",
                        "state_key": "",
                        "content": {"history_visibility": "shared"},
                    },
                ],
                "power_level_content_override": power_levels,
            },
        )
        return str(answer["room_id"])

    def require_federation_mode(
        self, room_id: str, partners: tuple[str, ...], *, confidential: str | None = None
    ) -> None:
        content = self.state(room_id, "m.room.create")
        expected = "partner" if partners else "internal"
        if (
            not isinstance(content, dict)
            or content.get(federation.MODE) != expected
            or content.get("m.federate") is not bool(partners)
        ):
            raise EngineError(
                "room federation mode differs; explicit replacement/migration is required"
            )
        if confidential is None:
            if CONFIDENTIAL in content:
                raise EngineError(
                    "room confidential mode differs; explicit replacement/migration is required"
                )
        elif content.get(CONFIDENTIAL) != confidential or self.state(
            room_id, "m.room.encryption"
        ) != {"algorithm": confidential}:
            raise EngineError(
                "room confidential mode differs; explicit replacement/migration is required"
            )

    def creator(self, room_id: str) -> str | None:
        """Who created the room (admin API): a room under a channel's alias is the channel's only
        if the agent made it."""
        _, answer = self._call("GET", f"/_synapse/admin/v1/rooms/{self._q(room_id)}")
        creator = answer.get("creator")
        return str(creator) if creator is not None else None

    def state(self, room_id: str, event_type: str) -> dict[str, Any] | None:
        status, answer = self._call(
            "GET",
            f"/_matrix/client/v3/rooms/{self._q(room_id)}/state/{self._q(event_type)}/",
            ok=(200, 404),
        )
        return answer if status == 200 else None

    def put_state(self, room_id: str, event_type: str, content: dict[str, Any]) -> None:
        self._call(
            "PUT",
            f"/_matrix/client/v3/rooms/{self._q(room_id)}/state/{self._q(event_type)}/",
            content,
        )

    def members(self, room_id: str) -> dict[str, str]:
        """user id → membership (join, invite, leave, ban) of everyone the room has known."""
        _, answer = self._call("GET", f"/_matrix/client/v3/rooms/{self._q(room_id)}/members")
        return {
            str(event["state_key"]): str(event["content"].get("membership"))
            for event in answer.get("chunk", [])
            if event.get("type") == "m.room.member"
        }

    def join(self, room_id: str, user_id: str) -> bool:
        """Join a member to the room (admin API). False when the account does not exist."""
        status, _ = self._call(
            "POST",
            f"/_synapse/admin/v1/join/{self._q(room_id)}",
            {"user_id": user_id},
            ok=(200, 404),
        )
        return status == 200

    def invite(self, room_id: str, user_id: str) -> None:
        self._call(
            "POST", f"/_matrix/client/v3/rooms/{self._q(room_id)}/invite", {"user_id": user_id}
        )

    def kick(self, room_id: str, user_id: str) -> None:
        self._call(
            "POST",
            f"/_matrix/client/v3/rooms/{self._q(room_id)}/kick",
            {"user_id": user_id, "reason": "access changed in Kodera"},
        )

    def moderation_bans(self, room_id: str) -> tuple[set[str], set[str]]:
        """All current room bans, then only those this agent may reverse."""
        _, answer = self._call(
            "GET", f"/_matrix/client/v3/rooms/{self._q(room_id)}/members?membership=ban"
        )
        entries = answer.get("chunk")
        if not isinstance(entries, list):
            raise EngineError("the homeserver's banned membership list is invalid")
        everyone, owned = set(), set()
        for entry in entries:
            if not isinstance(entry, dict) or not isinstance(entry.get("content"), dict):
                raise EngineError("the homeserver's banned membership event is invalid")
            if entry["content"].get("membership") != "ban":
                continue
            user = entry.get("state_key")
            if not isinstance(user, str):
                raise EngineError("the homeserver's banned membership target is invalid")
            everyone.add(user)
            if (
                entry.get("sender") == self.me()
                and entry["content"].get("reason") == "workspace moderation in Kodera"
            ):
                owned.add(user)
        return everyone, owned

    def ban(self, room_id: str, user_id: str) -> None:
        self._call(
            "POST",
            f"/_matrix/client/v3/rooms/{self._q(room_id)}/ban",
            {"user_id": user_id, "reason": "workspace moderation in Kodera"},
        )

    def unban(self, room_id: str, user_id: str) -> None:
        self._call(
            "POST", f"/_matrix/client/v3/rooms/{self._q(room_id)}/unban", {"user_id": user_id}
        )

    def notice(self, room_id: str, notice_id: str, body: str) -> None:
        # The transaction id is the notice id: a resend by the same account is deduplicated.
        self._call(
            "PUT",
            f"/_matrix/client/v3/rooms/{self._q(room_id)}/send/m.room.message/{self._q(notice_id)}",
            {"msgtype": "m.notice", "body": body},
        )

    # -- accounts (ADR-0016's member set) ----------------------------------------------------

    def active_users(self) -> set[str]:
        """Every local account that is not deactivated, paged through the admin API."""
        found: set[str] = set()
        page: str | None = "0"
        while page is not None:
            _, answer = self._call(
                "GET",
                f"/_synapse/admin/v2/users?deactivated=false&locked=true&guests=false&limit=500&from={page}",
            )
            found.update(str(user["name"]) for user in answer.get("users", []))
            next_token = answer.get("next_token")
            page = str(next_token) if next_token is not None else None
        return found

    def sso_provider(
        self,
        timeout: float | None = None,
        *,
        cancelled: threading.Event | None = None,
        fresh: bool = False,
    ) -> str | None:
        """The homeserver's one sign-in provider, as Synapse names it in `user_external_ids`
        (`oidc-<idp_id>`), read from the login flows it offers. None unless it offers exactly one,
        with a non-empty ID: an account bound to a guessed provider would not be the one the
        member signs in to.

        `fresh` (sign-out) reads the flows again, ignoring and leaving alone the value cached for
        `admit`: a provider added since the first lookup makes that sign-out ambiguous."""
        if fresh or self._sso_provider is None:
            _, answer = self._call_bounded(
                "GET",
                "/_matrix/client/v3/login",
                max_bytes=_ACCOUNT_RESPONSE_BYTES,
                timeout=timeout,
                cancelled=cancelled,
            )
            flows = [f for f in answer.get("flows", []) if f.get("type") == "m.login.sso"]
            providers = [p.get("id") for f in flows for p in f.get("identity_providers", [])]
            if len(providers) != 1 or not isinstance(providers[0], str) or not providers[0]:
                log.warning("no account is made ahead of sign-in: ambiguous sign-in providers")
                return None
            if fresh:
                return providers[0]
            self._sso_provider = providers[0]
        return self._sso_provider

    def bound_user(self, subject: str) -> str | None:
        """Resolve an existing SSO binding; never create or guess an account."""
        provider = self.sso_provider()
        if provider is None:
            return None
        status, answer = self._call_bounded(
            "GET",
            f"/_synapse/admin/v1/auth_providers/{self._q(provider)}/users/{self._q(subject)}",
            ok=(200, 404),
            max_bytes=_ACCOUNT_RESPONSE_BYTES,
        )
        if status == 404:
            return None
        if not isinstance(answer, dict) or not isinstance(answer.get("user_id"), str):
            raise EngineError("synapse binding lookup: unreadable answer")
        return str(answer["user_id"])

    def bound_user_strict(
        self,
        subject: str,
        provider: str,
        *,
        timeout: float,
        cancelled: threading.Event | None = None,
    ) -> str | None:
        """Sign-out's binding lookup, which fails closed: None only when Synapse confirms that the
        subject has no binding (`404 M_NOT_FOUND`) under `provider`, the one the caller has just
        read with `sso_provider(fresh=True)`. An empty provider, any other 404 (an unserved route
        answers `M_UNRECOGNIZED`) or an unreadable answer raises `EngineError`: an unresolved
        subject never authorises a deletion. `admit` keeps `bound_user`."""
        if not isinstance(provider, str) or not provider:
            raise EngineError("synapse binding lookup: no single sign-in provider")
        status, answer = self._call_bounded(
            "GET",
            f"/_synapse/admin/v1/auth_providers/{self._q(provider)}/users/{self._q(subject)}",
            ok=(200, 404),
            max_bytes=_ACCOUNT_RESPONSE_BYTES,
            timeout=timeout,
            decode_errors=True,
            cancelled=cancelled,
        )
        if _absent(status, answer, "binding"):
            return None
        if not isinstance(answer, dict) or not isinstance(answer.get("user_id"), str):
            raise EngineError("synapse binding lookup: unreadable answer")
        return str(answer["user_id"])

    def account(
        self,
        user_id: str,
        *,
        timeout: float | None = None,
        cancelled: threading.Event | None = None,
    ) -> dict[str, Any] | None:
        """The account as the admin API reads it (`deactivated` among its fields), or None."""
        status, found = self._call_bounded(
            "GET",
            f"/_synapse/admin/v2/users/{self._q(user_id)}",
            ok=(200, 404),
            max_bytes=_ACCOUNT_RESPONSE_BYTES,
            timeout=timeout,
            cancelled=cancelled,
        )
        if status == 200 and not isinstance(found, dict):
            raise EngineError("synapse account lookup: unreadable answer")
        return found if status == 200 else None

    # -- exchanged devices (ADR-0027 sign-out) -----------------------------------------------
    # Each call is bounded in size and time: the caller passes what remains of its deadline, and
    # the event it sets once it has stopped waiting. Each reads a 404's body to tell
    # `M_NOT_FOUND` from an unserved route.

    def managed_accounts(
        self, cursor: int, *, timeout: float, cancelled: threading.Event | None = None
    ) -> tuple[list[str], int | None, list[str], list[str]]:
        """One bounded page, including deactivated accounts. Only local canonical subject
        accounts can have been admitted; service, guest and remote accounts are excluded.
        """
        from .assertion import SigningRefusedError, require_signable

        _, answer = self._call_bounded(
            "GET",
            f"/_synapse/admin/v2/users?deactivated=true&locked=true&guests=false&limit=25&from={cursor}",
            max_bytes=_ACCOUNT_RESPONSE_BYTES,
            timeout=timeout,
            cancelled=cancelled,
        )
        users = answer.get("users") if isinstance(answer, dict) else None
        if not isinstance(users, list) or len(users) > 25:
            raise EngineError("synapse account page: unreadable answer")
        found = []
        for user in users:
            name = user.get("name") if isinstance(user, dict) else None
            if not isinstance(name, str) or not name.startswith("@") or ":" not in name:
                raise EngineError("synapse account page: unreadable account")
            localpart, server = name[1:].split(":", 1)
            try:
                require_signable(localpart, localpart)
            except SigningRefusedError:
                continue
            if server == self.server_name:
                found.append(name)
        next_token = answer.get("next_token")
        if "total" in answer:
            total = answer["total"]
            if (
                type(total) is not int
                or total < 0
                or (users and total < cursor + len(users))
                or (next_token is None and total > cursor + len(users))
            ):
                raise EngineError("synapse account page: incomplete answer")
        names = [row["name"] for row in users]
        if next_token is None:
            return found, None, [], names
        token = str(next_token)
        if not token.isascii() or not token.isdigit() or len(token) > 16 or int(token) <= cursor:
            raise EngineError("synapse account page: invalid cursor")
        # Overlap raw rows, including filtered accounts. Always advance at least one row.
        overlap = min(5, len(users), int(token) - cursor - 1)
        tail = names[len(names) - overlap :]
        return found, int(token) - overlap, tail, names

    def devices(
        self, user_id: str, *, timeout: float, cancelled: threading.Event | None = None
    ) -> list[str]:
        """A bounded complete listing. An oversized or incomplete answer fails closed."""
        status, answer = self._call_bounded(
            "GET",
            f"/_synapse/admin/v2/users/{self._q(self._exchanged_account(user_id))}/devices",
            ok=(200, 404),
            max_bytes=1024 * 1024,
            timeout=timeout,
            decode_errors=True,
            cancelled=cancelled,
        )
        if _absent(status, answer, "device listing"):
            return []
        devices = answer.get("devices") if isinstance(answer, dict) else None
        if not isinstance(devices, list) or not all(
            isinstance(d, dict) and isinstance(d.get("device_id"), str) and d["device_id"]
            for d in devices
        ):
            raise EngineError("synapse device listing: unreadable answer")
        if "total" in answer and (
            type(answer["total"]) is not int or answer["total"] != len(devices)
        ):
            raise EngineError("synapse device listing: incomplete answer")
        return sorted({d["device_id"] for d in devices})

    def delete_resweep_devices(
        self,
        user_id: str,
        devices: tuple[str, ...],
        *,
        timeout: float,
        cancelled: threading.Event | None = None,
    ) -> None:
        """Internal sweep batch. Ordinary expiry validates exchanged IDs before calling.
        Deactivation also revokes SSO devices. Socket operations use `delete_device`.
        """
        if not 1 <= len(devices) <= 16 or not all(isinstance(d, str) and d for d in devices):
            raise ValueError("invalid re-sweep device batch")
        status, answer = self._call_bounded(
            "POST",
            f"/_synapse/admin/v2/users/{self._q(self._exchanged_account(user_id))}/delete_devices",
            {"devices": list(devices)},
            ok=(200, 404),
            max_bytes=_ACCOUNT_RESPONSE_BYTES,
            timeout=timeout,
            decode_errors=True,
            cancelled=cancelled,
        )
        _absent(status, answer, "re-sweep deletion")

    @staticmethod
    def _exchanged_account(user_id: str) -> str:
        # IC-12 (A3 defence in depth): never one of the agent's own accounts.
        if not isinstance(user_id, str) or not user_id.startswith("@"):
            raise ValueError("user_id is not a Matrix user ID")
        if user_id.removeprefix("@").split(":", 1)[0] in _RESERVED_LOCALPARTS:
            raise ValueError("user_id is a reserved account")
        return user_id

    def _device_path(self, user_id: str, device_id: str) -> str:
        from .state import DEVICE_ID  # state imports this module: resolved at call time

        user_id = self._exchanged_account(user_id)
        # IC-12: only an exchanged device is ever named, so no other device can be touched.
        if not isinstance(device_id, str) or DEVICE_ID.fullmatch(device_id) is None:
            raise ValueError("device_id is not an exchanged device ID")
        return f"/_synapse/admin/v2/users/{self._q(user_id)}/devices/{self._q(device_id)}"

    def delete_device(
        self,
        user_id: str,
        device_id: str,
        *,
        timeout: float,
        cancelled: threading.Event | None = None,
    ) -> None:
        """Delete one exchanged device with its tokens and pushers. A missing account answers
        `404 M_NOT_FOUND` and has no device to delete; Synapse answers a missing device of an
        existing account with 200. Any other 404 is an unserved route, never success."""
        status, answer = self._call_bounded(
            "DELETE",
            self._device_path(user_id, device_id),
            ok=(200, 404),
            max_bytes=_ACCOUNT_RESPONSE_BYTES,
            timeout=timeout,
            decode_errors=True,
            cancelled=cancelled,
        )
        _absent(status, answer, "device deletion")

    def device(
        self,
        user_id: str,
        device_id: str,
        *,
        timeout: float,
        cancelled: threading.Event | None = None,
    ) -> dict[str, Any] | None:
        """The exchanged device as the admin API reads it, or None when it or its account is gone
        (`404 M_NOT_FOUND` only). One device per call, so the answer stays bounded whatever the
        account's device count."""
        status, found = self._call_bounded(
            "GET",
            self._device_path(user_id, device_id),
            ok=(200, 404),
            max_bytes=_ACCOUNT_RESPONSE_BYTES,
            timeout=timeout,
            decode_errors=True,
            cancelled=cancelled,
        )
        if _absent(status, found, "device"):
            return None
        if not isinstance(found, dict) or found.get("device_id") != device_id:
            raise EngineError("synapse device lookup: unreadable answer")
        return found

    def pushers(
        self, user_id: str, *, timeout: float, cancelled: threading.Event | None = None
    ) -> list[dict[str, Any]] | None:
        """Every pusher of the account, or None when the account does not exist (`404
        M_NOT_FOUND` only). Each must name its `device_id` (a string, or null for a pusher bound
        to no device): a pusher that does not say which device registered it cannot be confirmed
        absent, so it fails closed. A `total` that contradicts the listing fails closed too."""
        status, answer = self._call_bounded(
            "GET",
            f"/_synapse/admin/v1/users/{self._q(self._exchanged_account(user_id))}/pushers",
            ok=(200, 404),
            max_bytes=_ACCOUNT_RESPONSE_BYTES,
            timeout=timeout,
            decode_errors=True,
            cancelled=cancelled,
        )
        if _absent(status, answer, "pusher"):
            return None
        pushers = answer.get("pushers") if isinstance(answer, dict) else None
        if not isinstance(pushers, list) or not all(
            isinstance(pusher, dict)
            and "device_id" in pusher
            and (pusher["device_id"] is None or isinstance(pusher["device_id"], str))
            for pusher in pushers
        ):
            raise EngineError("synapse pusher lookup: unreadable answer")
        if "total" in answer:
            total = answer["total"]
            if not isinstance(total, int) or isinstance(total, bool) or total != len(pushers):
                raise EngineError("synapse pusher lookup: unreadable answer")
        return pushers

    def create_account(self, user_id: str, subject: str) -> bool:
        """Make a member's account before they first sign in, bound to their realm subject, so
        their first sign-in lands on it: Synapse looks the provider and the subject up before it
        maps a new localpart. No password, so only that sign-in can use it. Called only for an
        account `account` found missing. False when nothing was made."""
        provider = self.sso_provider()
        if provider is None:
            return False
        self._call(
            "PUT",
            f"/_synapse/admin/v2/users/{self._q(user_id)}",
            {"external_ids": [{"auth_provider": provider, "external_id": subject}]},
            ok=(200, 201),
        )
        return True

    def set_deactivated(self, user_id: str, deactivated: bool) -> bool:
        """Deactivate or reactivate an account; False when it does not exist."""
        status, _ = self._call("GET", f"/_synapse/admin/v2/users/{self._q(user_id)}", ok=(200, 404))
        if status == 404:
            return False
        self._call(
            "PUT", f"/_synapse/admin/v2/users/{self._q(user_id)}", {"deactivated": deactivated}
        )
        return True

    def erase(self, user_id: str) -> None:
        """Deactivate with Synapse's erase flag: the account's messages are no longer served to
        anyone who joins a room later. Final; a missing account has nothing to erase."""
        self._call(
            "POST",
            f"/_synapse/admin/v1/deactivate/{self._q(user_id)}",
            {"erase": True},
            ok=(200, 404),
        )

    def _release_devices(self, user: str) -> set[str]:
        devices = set(self.devices(user, timeout=self._timeout))
        pushers = self.pushers(user, timeout=self._timeout) or []
        return devices | {p["device_id"] for p in pushers if p["device_id"]}

    def _still_deactivated(self, user: str, done: State) -> bool:
        account = self.account(user)
        if account is None:
            return False
        if account.get("deactivated") is False:
            with done.member_gate():
                done.cancel_resweep(user)
            return False
        if account.get("deactivated") is not True:
            raise EngineError("release cleanup failed")
        return True

    def _release(self, user: str, active: set[str], done: State) -> bool:
        # The account lock orders this transition with a running re-sweep batch. No HTTP
        # operation needs the tenant-wide member gate.
        work = done.sweep_work()
        targets = [t for t in work["targets"] if (t["kind"], t["user"]) == ("resweep", user)]
        pending = done.pending_resweeps().get(user)
        if targets or pending:
            recorded_at = pending.recorded_at if pending else targets[0]["recorded_at"]

            known = {d for t in targets for d in t["devices"]}
            try:
                if not self._still_deactivated(user, done):
                    return False
            except (EngineError, ExecError):
                done.keep_release_resweep(user, recorded_at, known)
                raise
            # Persist discovery first so a failed listing can be retried before 170 seconds.
            done.keep_release_resweep(user, recorded_at, known)
            devices = self._release_devices(user) | known
            done.keep_release_resweep(user, recorded_at, devices)
            # Bound a release to its initial snapshot. A device arriving during cleanup
            # stays durable for the next attempt.
            scheduled = sorted(devices)
            for start in range(0, len(scheduled), 16):
                batch = tuple(d for d in scheduled[start : start + 16] if d in devices)
                if batch:
                    # resweep_lock serializes tenant_agent's lifecycle operations (ADR-0016).
                    # Synapse v2 has no atomic condition on POST delete_devices to guard
                    # against an out-of-band admin reactivation after GET account.
                    if not self._still_deactivated(user, done):
                        return False
                    self.delete_resweep_devices(user, batch, timeout=self._timeout)
                devices = self._release_devices(user)
                done.keep_release_resweep(user, recorded_at, devices)
                if devices.intersection(batch):
                    raise EngineError("release cleanup failed")
            if not scheduled:
                devices = self._release_devices(user)
                if devices:
                    done.keep_release_resweep(user, recorded_at, devices)
            if devices:
                raise EngineError("release cleanup failed")
        elif user in active:
            with done.member_gate():
                done.cancel_resweep(user)
            return False

        if not self.set_deactivated(user, False):
            return False
        with done.member_gate():
            done.cancel_resweep(user)
        return True

    def converge(
        self,
        inactive: list[str],
        released: list[str],
        *,
        full: bool,
        erased: list[str] | None = None,
        done: State | None = None,
    ) -> dict[str, int]:
        """Deactivate each inactive subject's account, reactivate each released one, then erase each
        erased one once (ADR-0016, ADR-0018 "Leaving and erasure"). Deactivation comes first, so a
        failing erasure never holds one back. Deactivation leaves every room; the next channel set
        or re-application joins a reactivated member back. `done` is the agent's ledger of
        erasures already made, and an erased account is never reactivated: Synapse's reactivation
        could clear its erased flag."""
        if full and done is not None:
            current = {u for sub in [*inactive, *(erased or [])] if (u := self.user_id(sub))}
            with done.member_gate():
                done.prune_completed_resweeps(current)
        already = done.erased_accounts() if done is not None else set()
        try:
            active = self.active_users()
        except (EngineError, ExecError):
            if released:
                raise EngineError("release cleanup failed") from None
            raise
        deactivated = reactivated = 0
        for subject in inactive:
            user = self.user_id(subject)
            if user is None:
                continue
            with done.resweep_lock(user) if done is not None else nullcontext():
                if done is not None:
                    with done.member_gate():
                        if user in active:
                            # Before the first request, including one whose answer is lost.
                            done.record_resweep(user)
                        else:
                            done.ensure_resweep(user)
                if user in active and self.set_deactivated(user, True):
                    active.discard(user)  # a subsequent erase keeps this confirmed stamp
                    deactivated += 1
                    if done is not None:
                        with done.member_gate():
                            done.stamp_resweep(user)
                elif done is not None and (
                    (pending := done.pending_resweeps().get(user)) is not None
                    and pending.deactivated_at is None
                ):
                    account = self.account(user)
                    if account is None or account.get("deactivated") is True:
                        with done.member_gate():
                            done.stamp_resweep(user)
        for subject in released:
            user = self.user_id(subject)
            if user is not None and user in already:
                log.warning("skipping reactivation of an erased account")
                continue
            if user is None:
                continue
            try:
                if done is None:
                    if user not in active and self.set_deactivated(user, False):
                        reactivated += 1
                else:
                    with done.resweep_lock(user):
                        if user in done.erased_accounts():
                            continue
                        if self._release(user, active, done):
                            reactivated += 1
            except (EngineError, ExecError):
                raise EngineError("release cleanup failed") from None
        erased_count = 0
        for subject in erased or []:
            user = self.user_id(subject)
            if user is None or user in already:
                continue
            with done.resweep_lock(user) if done is not None else nullcontext():
                if done is not None and (user in active or user not in done.pending_resweeps()):
                    with done.member_gate():
                        done.record_resweep(user)
                self.erase(user)
                if done is not None:
                    with done.member_gate():
                        done.stamp_resweep(user)
                        done.record_erased(user)
            erased_count += 1
        return {"deactivated": deactivated, "reactivated": reactivated, "erased": erased_count}
