"""The agent's side of the Agent API's command loop (`contracts/agent-api.openapi.yaml`)."""

import http.client
import json
import re
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import UTC, datetime
from typing import Any

from . import AGENT_VERSION
from .synapse import _Deadline, _HTTPHandler, _HTTPSHandler, _NoRedirect, _Request


class CoreUnavailableError(Exception):
    pass


class CommandGoneError(Exception):
    """Core answered 409 on a command's ack or result: the command is terminal, cancelled or
    expired. Do not execute. On any other route a 409 is `CoreUnavailableError`."""


class ExchangeStatusUnsupportedError(Exception):
    """Core answered 404 on the exchange-status report: it predates C3 (ADR-0027). Unlike
    `CoreUnavailableError`, retrying soon cannot help, so the caller backs off for minutes."""


EXCHANGE_STATUS_PATH = "/agent/v1/exchange-status"
# A report is small and Core answers at once: never let it hold a pass for the poll timeout.
EXCHANGE_STATUS_TIMEOUT_S = 10.0
# `ExchangeStatus.last_sweep_at`: an RFC 3339 instant, always in UTC on the agent's side.
_UTC_INSTANT = re.compile(
    r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:[.][0-9]{1,9})?Z"
)


def utc_instant_valid(value: object) -> bool:
    """Whether `value` meets the outgoing `last_sweep_at` contract: an RFC 3339 UTC instant
    that is also a real calendar instant (no February 31)."""
    if not isinstance(value, str) or not _UTC_INSTANT.fullmatch(value):
        return False
    try:
        datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return False
    return True


def now() -> str:
    return datetime.now(UTC).isoformat().replace("+00:00", "Z")


class CoreApi:
    def __init__(self, base_url: str, token: str, boot_id: str, timeout: float = 70.0) -> None:
        self._base, self._token, self._boot_id, self._timeout = base_url, token, boot_id, timeout
        self.poll_after_s = 30  # Core's hint for the next poll; it does not hold connections
        # No redirect: the bearer goes to Core's configured origin and nowhere else. Every call
        # is bounded as a whole (connect, send, status line, headers and body), not per receive.
        self._opener = urllib.request.build_opener(_NoRedirect(), _HTTPHandler(), _HTTPSHandler())

    def _call(
        self,
        method: str,
        path: str,
        body: dict[str, Any] | None = None,
        *,
        timeout: float | None = None,
        not_found: type[Exception] | None = None,
        gone: bool = False,
        read: bool = True,
    ) -> tuple[int, Any]:
        """One request: its status and, when `read`, its decoded body. With `read=False` the
        response is closed unread, whatever its size. Never longer than its time limit. Only a
        call made with `gone` (a command's ack or result) reads `409` as `CommandGoneError`."""
        limit = self._timeout if timeout is None else timeout
        request = _Request(  # Core's own URL, from config
            self._base + path,
            data=None if body is None else json.dumps(body).encode(),
            headers={"Authorization": f"Bearer {self._token}", "Content-Type": "application/json"},
            method=method,
        )
        request.deadline = _Deadline(limit, None)
        started = time.monotonic()
        try:
            with self._opener.open(request, timeout=limit) as response:
                status = int(response.status)
                answer = None
                if read:
                    raw = response.read()
                    answer = json.loads(raw) if raw else None
        except urllib.error.HTTPError as exc:
            if exc.code == 404 and not_found is not None:
                raise not_found(f"{method} {path} answered 404") from exc
            if exc.code == 409 and gone:
                raise CommandGoneError(path) from exc
            # A 3xx lands here too: `_NoRedirect` answers it as the error it is.
            raise CoreUnavailableError(f"{method} {path} answered {exc.code}") from exc
        except (urllib.error.URLError, OSError, http.client.HTTPException) as exc:
            raise CoreUnavailableError(f"{method} {path}: {type(exc).__name__}") from exc
        except (ValueError, RecursionError) as exc:
            raise CoreUnavailableError(f"{method} {path}: unreadable answer") from exc
        if time.monotonic() - started > limit:
            raise CoreUnavailableError(f"{method} {path}: exceeded its time limit")
        return status, answer

    def _request(
        self,
        method: str,
        path: str,
        body: dict[str, Any] | None = None,
        *,
        timeout: float | None = None,
        not_found: type[Exception] | None = None,
        gone: bool = False,
    ) -> Any:
        return self._call(method, path, body, timeout=timeout, not_found=not_found, gone=gone)[1]

    def commands(self, kinds: tuple[str, ...], wait_s: int) -> list[dict[str, Any]]:
        """Strict: only `200` with `{"commands": [<object>, ...]}` is a page. Anything else
        raises, never reads as an empty page (which could refresh the admission pull)."""
        query = urllib.parse.urlencode({"kinds": ",".join(kinds), "wait_s": wait_s, "max": 20})
        status, answer = self._call("GET", f"/agent/v1/commands?{query}")
        commands = answer.get("commands") if isinstance(answer, dict) else None
        if (
            status != 200
            or not isinstance(commands, list)
            or not all(isinstance(command, dict) for command in commands)
        ):
            raise CoreUnavailableError("GET /agent/v1/commands: answer outside the contract")
        poll_after = answer.get("poll_after_s")
        self.poll_after_s = (
            poll_after if isinstance(poll_after, int) and 1 <= poll_after <= 300 else 30
        )
        return commands

    def ack(self, command_id: str) -> dict[str, Any]:
        answer: dict[str, Any] = self._request(
            "POST",
            f"/agent/v1/commands/{command_id}/ack",
            {"accepted_at": now(), "agent_version": AGENT_VERSION, "boot_id": self._boot_id},
            gone=True,
        )
        return answer

    def result(self, command_id: str, outcome: dict[str, Any]) -> None:
        body: dict[str, Any] = {
            "command_id": command_id,
            "status": outcome["status"],
            "reported_at": now(),
        }
        if outcome["status"] == "failed":
            body["error_code"] = outcome["error_code"]
        if outcome.get("detail"):
            body["error_detail"] = outcome["detail"]
        if outcome.get("artefacts") is not None:
            body["artefacts"] = outcome["artefacts"]
        self._request("POST", f"/agent/v1/commands/{command_id}/result", body, gone=True)

    def report_exchange_status(
        self, *, socket_serving: bool, sweep_failing: bool, last_sweep_at: str
    ) -> None:
        """`POST /agent/v1/exchange-status` (`ExchangeStatus`): the IC-13 failure report and
        the IC-2 stop signal. Only an exact `204` is acceptance; any other answer, a redirect,
        or a call that outlasts `EXCHANGE_STATUS_TIMEOUT_S` raises `CoreUnavailableError`.
        Raises `ExchangeStatusUnsupportedError` on a pre-C3 Core (`404`)."""
        if type(socket_serving) is not bool or type(sweep_failing) is not bool:
            raise TypeError("exchange status flags must be booleans")
        if not utc_instant_valid(last_sweep_at):
            raise ValueError("last_sweep_at must be an RFC 3339 UTC instant")
        status, _ = self._call(
            "POST",
            EXCHANGE_STATUS_PATH,
            {
                "socket_serving": socket_serving,
                "sweep_failing": sweep_failing,
                "last_sweep_at": last_sweep_at,
            },
            timeout=EXCHANGE_STATUS_TIMEOUT_S,
            not_found=ExchangeStatusUnsupportedError,
            read=False,  # the contract's answer is `204`: no body is ever read
        )
        if status != 204:
            raise CoreUnavailableError(f"POST {EXCHANGE_STATUS_PATH} answered {status}")
