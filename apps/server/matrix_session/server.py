"""Bounded HTTP transport for the native Matrix session exchange (ADR-0027)."""

from __future__ import annotations

import json
import re
import socket
from collections.abc import Callable
from contextlib import ExitStack
from dataclasses import dataclass
from http.server import BaseHTTPRequestHandler
from typing import TYPE_CHECKING, Protocol
from uuid import uuid4

from service_http import (
    READ_TIMEOUT_S,
    BoundedHeaderStream,
    BoundedServer,
    HeaderBoundsError,
    read_bounded_body,
)

from . import logging
from .device import DeviceLocks, device_id, installation_id
from .limits import Limits, canonical_ip
from .problems import ProblemError

if TYPE_CHECKING:
    from .id_token import VerifiedIdToken

PATH = "/_kodera/matrix/session"
AUTH_LIMIT = 8192


@dataclass(frozen=True, repr=False)
class Ready:
    user_id: str
    assertion: str


@dataclass(frozen=True, repr=False)
class Session:
    user_id: str
    device_id: str
    access_token: str
    refresh_token: str
    expires_in_ms: int


class Agent(Protocol):
    """admit returns only a ready admission. sign_out returns True only on confirmed done."""

    def admit(self, claims: VerifiedIdToken, device: str, request_id: str) -> Ready: ...
    def sign_out(
        self, claims: VerifiedIdToken, devices: tuple[str, ...], request_id: str
    ) -> bool: ...


def _unique(pairs: list[tuple[str, object]]) -> dict[str, object]:
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("duplicate key")
    return result


def _fields(raw: bytes, sign_out: bool) -> tuple[str, tuple[str, ...], str | None]:
    try:
        body = json.loads(raw.decode("utf-8"), object_pairs_hook=_unique)
        if not isinstance(body, dict):
            raise ValueError
        installation = installation_id(body.get("installation_id"))
        if sign_out and set(body) == {"installation_id"}:
            return installation, ("app", "notifications"), None
        role = body.get("role")
        if (
            sign_out
            or role not in ("app", "notifications")
            or body.keys() - {"installation_id", "role", "initial_device_display_name"}
        ):
            raise ValueError
        name = body.get("initial_device_display_name")
        if "initial_device_display_name" in body and not (
            isinstance(name, str) and 1 <= len(name) <= 64 and name.isprintable()
        ):
            raise ValueError
        return installation, (role,), name
    except (ValueError, RecursionError):
        raise ProblemError(400) from None


class InternalServer(BoundedServer):
    """A bounded listener on one internal IPv4 or IPv6 address, which never prints a traceback."""

    def __init__(
        self, address: tuple[str, int], handler: type[BaseHTTPRequestHandler], workers: int
    ) -> None:
        if ":" in address[0]:
            self.address_family = socket.AF_INET6
        super().__init__(address, handler, workers)

    def handle_error(self, request: object, client_address: object) -> None:
        # The default traceback can include credentials from a chained adapter error.
        pass


def make_server(
    address: tuple[str, int],
    *,
    server_name: str,
    trusted_edges: frozenset[str],
    verify: Callable[[str], VerifiedIdToken],
    agent: Agent,
    login: Callable[[Ready, str, str | None, str, str], Session],
    limits: Limits | None = None,
    workers: int = 64,
) -> BoundedServer:
    """One listener per tenant. Only configured edge peers may supply the client IP.

    Adapters may raise ProblemError or the verifier's typed failures. login receives
    the admission, device ID, display name, canonical client address and request ID.
    """
    edges = frozenset(canonical_ip(edge) for edge in trusted_edges)
    budgets = limits if limits is not None else Limits()
    locks = DeviceLocks()

    class Handler(BaseHTTPRequestHandler):
        default_request_version = "HTTP/1.0"
        timeout = READ_TIMEOUT_S
        event = "request"
        claims: VerifiedIdToken | None = None
        devices: tuple[str, ...] = ()

        def setup(self) -> None:
            super().setup()
            self.request_id = str(uuid4())
            self.rfile = BoundedHeaderStream(  # type: ignore[assignment]
                self.rfile,
                self.connection,
                READ_TIMEOUT_S,
                max_line=AUTH_LIMIT + len(b"Authorization: \r\n"),
            )

        def parse_request(self) -> bool:
            try:
                if not super().parse_request():
                    return False
            except HeaderBoundsError:
                pass
            else:
                supplied = self.headers.get_all("X-Request-Id", [])
                if len(supplied) == 1 and re.fullmatch(r"[A-Za-z0-9_-]{8,62}", supplied[0]):
                    self.request_id = f"c-{supplied[0]}"
                return True
            self.send_error(431)
            return False

        def version_string(self) -> str:
            return "kodera"

        def log_message(self, format: str, *args: object) -> None:
            pass  # The default access line contains the untrusted request target.

        def send_error(
            self, code: int, message: str | None = None, explain: str | None = None
        ) -> None:
            self._problem(ProblemError({501: 405, 431: 431}.get(code, 400)))

        def _answer(
            self,
            status: int,
            outcome: str,
            body: dict[str, object] | None,
            retry: int | None = None,
            failure_type: str | None = None,
        ) -> None:
            data = json.dumps(body).encode() if body is not None else b""
            logging.completion(
                self.event,
                self.request_id,
                outcome,
                status,
                self.claims,
                self.devices,
                server_name,
                failure_type=failure_type,
            )
            try:
                self.send_response(status)
                self.send_header("X-Request-Id", self.request_id)
                self.send_header("Cache-Control", "no-store")
                if status == 405:
                    self.send_header("Allow", "POST")
                if status == 401:
                    self.send_header("WWW-Authenticate", "Bearer")
                if retry is not None:
                    self.send_header("Retry-After", str(retry))
                if body is not None:
                    self.send_header(
                        "Content-Type",
                        "application/problem+json" if status >= 400 else "application/json",
                    )
                    self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                if data and self.command != "HEAD":
                    self.wfile.write(data)
            except OSError:
                self.close_connection = True

        def _problem(self, problem: ProblemError, failure_type: str | None = None) -> None:
            self._answer(
                problem.status,
                problem.outcome,
                problem.document(self.request_id),
                problem.retry_after,
                failure_type=failure_type,
            )

        def do_POST(self) -> None:  # noqa: N802
            with ExitStack() as held:
                failure_type = None
                try:
                    session = self._dispatch(held)
                except ProblemError as refused:
                    problem = refused
                except Exception as exc:
                    status = getattr(exc, "status", None)
                    problem = ProblemError(
                        status if type(status) is int and status in (401, 503) else 503
                    )
                    failure_type = type(exc).__name__
                else:
                    if session is None:
                        self._answer(204, "done", None)
                    else:
                        self._answer(
                            200,
                            "ready",
                            {
                                "user_id": session.user_id,
                                "device_id": session.device_id,
                                "access_token": session.access_token,
                                "refresh_token": session.refresh_token,
                                "expires_in_ms": session.expires_in_ms,
                            },
                        )
                    return
                self._problem(problem, failure_type)

        def _dispatch(self, held: ExitStack) -> Session | None:
            target = self.requestline.split()[1]  # The base parser normalizes leading slashes.
            if target not in (PATH, PATH + "/sign-out"):
                raise ProblemError(404)
            sign_out = target.endswith("/sign-out")
            self.event = "sign_out" if sign_out else "admit"
            auth = self.headers.get_all("Authorization", [])
            if any(len(value) > AUTH_LIMIT for value in auth):
                raise ProblemError(431)
            ip = budgets.address(self.client_address[0], edges, self.headers)
            if len(auth) != 1 or not re.fullmatch(r"(?i:Bearer) [!-~]+", auth[0]):
                raise ProblemError(401)
            if (
                len(self.headers.get_all("Content-Type", [])) != 1
                or self.headers.get_content_type() != "application/json"
            ):
                raise ProblemError(415)
            lengths = self.headers.get_all("Content-Length", [])
            if (
                self.headers.get_all("Transfer-Encoding")
                or len(lengths) != 1
                or not re.fullmatch("[0-9]+", lengths[0])
                or not lengths[0].strip("0")
            ):
                raise ProblemError(400)
            raw = read_bounded_body(self, 2048, READ_TIMEOUT_S)
            if isinstance(raw, int):
                raise ProblemError(400 if raw == 411 else raw)
            installation, roles, name = _fields(raw, sign_out)
            claims = self.claims = verify(auth[0][7:])
            budgets.subject(claims.subject)
            self.devices = tuple(
                device_id(server_name, claims.issuer, claims.subject, installation, role)
                for role in roles
            )
            held.enter_context(locks.hold(*self.devices))
            if sign_out:
                if agent.sign_out(claims, self.devices, self.request_id) is not True:
                    raise ProblemError(503)
                return None
            device = self.devices[0]
            admission = agent.admit(claims, device, self.request_id)
            budgets.login(claims.subject)
            session = login(admission, device, name, ip, self.request_id)
            if session.user_id != admission.user_id or session.device_id != device:
                raise ProblemError(503)
            return session

    return InternalServer(address, Handler, workers)
