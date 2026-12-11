"""The command loop: fetch, ack, apply, record, report (Agent API, "The loop")."""

import contextlib
import logging
import re
from datetime import UTC, datetime
from typing import Any

from .assertion import Signer
from .config import Config
from .core_api import CommandGoneError, CoreApi, ExchangeStatusUnsupportedError
from .exchange import ExchangeSweeps
from .handlers import MEMBER_KIND, Handlers, Outcome
from .state import State, ledger_marker
from .synapse import Synapse

log = logging.getLogger("tenant_agent")
_COMMAND_ID = re.compile(r"[0-9a-fA-F-]{36}")
# A Core that predates C3 answers 404: it will not learn the route in seconds. Monotonic back-off,
# capped, reset by the first accepted report.
UNSUPPORTED_BACKOFF_S = (60.0, 300.0, 900.0)
# A transient failure (Core unreachable, 5xx, refused credential) waits at least this long, so a
# loop whose passes run back to back while commands flow never retries on every tick.
TRANSIENT_RETRY_S = 15.0


def _expired(command: dict[str, Any]) -> bool:
    """Fail closed: a command whose expiry is missing or unreadable is treated as expired."""
    try:
        expires = datetime.fromisoformat(str(command["expires_at"]).replace("Z", "+00:00"))
    except (KeyError, ValueError):
        return True
    if expires.tzinfo is None:
        expires = expires.replace(tzinfo=UTC)
    return expires <= datetime.now(UTC)


def sweep_instant() -> str:
    """`ExchangeStatus.last_sweep_at` on the agent's clock, in UTC with milliseconds."""
    return datetime.now(UTC).isoformat(timespec="milliseconds").replace("+00:00", "Z")


class ExchangeStatusReporter:
    """Sends C3's report once per pass. Every failure is logged once per streak by class only
    (never Core's answer or the request), and none escapes into the loop."""

    def __init__(self, api: CoreApi) -> None:
        self._api = api
        self._not_before: float | None = None
        self._unsupported = 0
        self._failing = False

    @property
    def not_before(self) -> float | None:
        return self._not_before

    def report(
        self, now: float, *, socket_serving: bool, sweep_failing: bool, last_sweep_at: str
    ) -> bool:
        """Returns whether Core accepted the report; `now` is the loop's monotonic clock."""
        if self._not_before is not None and now < self._not_before:
            return False
        try:
            self._api.report_exchange_status(
                socket_serving=socket_serving,
                sweep_failing=sweep_failing,
                last_sweep_at=last_sweep_at,
            )
        except ExchangeStatusUnsupportedError:
            delay = UNSUPPORTED_BACKOFF_S[min(self._unsupported, len(UNSUPPORTED_BACKOFF_S) - 1)]
            if not self._unsupported:
                log.warning("exchange status report unsupported by Core: retried with back-off")
            self._unsupported += 1
            self._not_before = now + delay
            return False
        except Exception as exc:  # noqa: BLE001 - a report must never stall sweeps or polling
            if not self._failing:
                log.warning("exchange status report unavailable (%s): retried", type(exc).__name__)
            self._failing = True
            self._not_before = now + TRANSIENT_RETRY_S
            return False
        if self._unsupported or self._failing:
            log.info("exchange status report accepted")
        self._unsupported, self._failing, self._not_before = 0, False, None
        return True


class Agent:
    def __init__(
        self, api: CoreApi, handlers: Handlers, state: State, config: Config | None = None
    ) -> None:
        self._api, self._handlers, self._state = api, handlers, state
        self.exchange_config = config
        self._pending_commands: set[str] = set()
        self._unapplied_member_sync = False
        self._warned_unapplied = False
        self.exchange_synapse: Synapse | None = None

    def sweep_exchange(self) -> bool:
        """Cleanup runs with the flag on or off; no listener is started here."""
        config, synapse = self.exchange_config, self.exchange_synapse
        if config is None or synapse is None:
            return True
        marker = fingerprint = None
        key_unavailable = False
        try:
            try:
                # A later marker delivery must still trigger ledger recovery.
                marker = (
                    ledger_marker(config.exchange_ledger_marker)
                    if config.exchange_ledger_marker is not None
                    else "exchange-unconfigured"
                )
                if marker is None:
                    raise ValueError("exchange marker is absent")
                if config.exchange_signing_key is not None:
                    fingerprint = Signer.load(
                        config.exchange_signing_key, config.matrix_server_name
                    ).fingerprint
            except Exception:
                key_unavailable = True
                with contextlib.suppress(OSError):
                    self._state.hold_sweep()
                log.warning("exchange sweep unavailable: configuration failure")
            return ExchangeSweeps(
                self._state, synapse, marker, fingerprint, key_unavailable=key_unavailable
            ).run()
        except Exception:
            # hold_sweep sets the in-memory latch before attempting storage.
            with contextlib.suppress(Exception):
                self._state.hold_sweep()
            log.warning("exchange sweep unavailable: durable state failure")
            return False

    @property
    def exchange_state(self) -> State:
        return self._state

    def exchange_sweep_failing(self, swept: bool) -> bool:
        """IC-13: failing while this pass's sweep failed, or any hold still closes admission.
        A state that cannot be read is failing."""
        if not swept:
            return True
        try:
            return self._state.sweep_blocked()
        except Exception:  # noqa: BLE001 - unreadable state reports as failing, never raises
            return True

    def forget_pull(self) -> None:
        self._state.forget_pull()

    def _exchange_active(self) -> bool:
        return self.exchange_config is not None and self.exchange_config.exchange_socket_configured

    def reapply(self) -> Outcome | None:
        outcome = self._handlers.reapply()
        if outcome is not None:
            failed_channels = (outcome.artefacts or {}).get("failed_channels", 0)
            log.info(
                "re-applied sets in force: %s (failed_channels=%s)",
                outcome.status,
                failed_channels,
            )
        return outcome

    def repair_legacy_rooms(self, *, dry_run: bool = False) -> Outcome:
        outcome = self._handlers.repair_legacy_rooms(dry_run=dry_run)
        log.info("legacy room repair (dry_run=%s): %s", dry_run, outcome.status)
        return outcome

    @property
    def waiting(self) -> bool:
        return self._handlers.waiting

    def join_waiting(self) -> bool:
        return self._handlers.join_waiting()

    def poll_once(self, wait_s: int = 0) -> int:
        """Process every command Core returns now. Returns how many were reported."""
        reported = 0
        commands = self._api.commands(self._handlers.kinds, wait_s)
        # A non-empty page may be truncated. Wait for an empty page before declaring
        # membership current, and retain failures across turns while Core hides dispatches.
        self._pending_commands.update(
            str(command["command_id"])
            for command in commands
            if _COMMAND_ID.fullmatch(str(command.get("command_id", "")))
        )
        for command in commands:
            command_id = str(command.get("command_id", ""))
            if not _COMMAND_ID.fullmatch(command_id):
                if self._exchange_active():
                    try:
                        members = self._state.member_set()
                        self._state.hold_member_sync(
                            (members.revision + 1) if members is not None else 1
                        )
                    except (OSError, ValueError, KeyError, TypeError):
                        self._unapplied_member_sync = True
                log.warning("ignored a command without a well-formed command_id")
                continue
            stored = self._state.result(command_id)
            if stored is not None:
                # Delivered again: replay the stored result, never act twice.
                if (
                    self._exchange_active()
                    and command.get("kind") == MEMBER_KIND
                    and stored.get("status") == "failed"
                    and stored.get("error_code") in ("expired", "invalid_payload", "internal_error")
                ):
                    try:
                        payload = command.get("payload")
                        target_rev = payload.get("revision") if isinstance(payload, dict) else None
                        members = self._state.member_set()
                        if (
                            members is None
                            or not isinstance(target_rev, int)
                            or members.revision < target_rev
                        ):
                            self._state.hold_member_sync(
                                target_rev
                                if isinstance(target_rev, int) and target_rev >= 1
                                else ((members.revision + 1) if members is not None else 1)
                            )
                    except (OSError, ValueError, KeyError, TypeError):
                        self._unapplied_member_sync = True
                self._pending_commands.discard(command_id)
                try:
                    self._api.result(command_id, stored)
                except CommandGoneError:
                    log.info("command %s already has a terminal result", command_id)
                reported += 1
                continue
            try:
                ack = self._api.ack(command_id)
            except CommandGoneError:
                log.info("command %s is already terminal, cancelled or expired", command_id)
                self._pending_commands.discard(command_id)
                continue
            if ack.get("cancelled"):
                self._pending_commands.discard(command_id)
                continue
            payload = command.get("payload")
            if _expired(command):
                outcome = Outcome("failed", "expired", "expired before it started")
            elif not isinstance(payload, dict):
                outcome = Outcome("failed", "invalid_payload", "the payload is not an object")
            else:
                outcome = self._handlers.handle(str(command.get("kind", "")), payload)
            if self._exchange_active() and command.get("kind") == MEMBER_KIND:
                try:
                    target_rev = payload.get("revision") if isinstance(payload, dict) else None
                    members = self._state.member_set()
                    if (
                        outcome.error_code in ("expired", "invalid_payload", "internal_error")
                        or members is None
                        or not isinstance(target_rev, int)
                        or members.revision < target_rev
                    ):
                        self._state.hold_member_sync(
                            target_rev
                            if isinstance(target_rev, int) and target_rev >= 1
                            else ((members.revision + 1) if members is not None else 1)
                        )
                    else:
                        held = self._state.member_sync_hold()
                        if held is None or members.revision >= held:
                            self._state.clear_member_sync_hold()
                            self._unapplied_member_sync = False
                except (OSError, ValueError, KeyError, TypeError):
                    self._unapplied_member_sync = True
            result = outcome.as_dict()
            # Recorded before it is reported: a crash between the two replays the same result.
            self._state.record(command_id, result)
            self._pending_commands.discard(command_id)
            try:
                self._api.result(command_id, result)
            except CommandGoneError:
                log.info("command %s already has a terminal result", command_id)
            log.info("command %s %s: %s", command_id, command.get("kind"), outcome.status)
            reported += 1
        if self._exchange_active():
            try:
                hold_active = self._state.member_sync_hold() is not None
            except (OSError, ValueError, KeyError, TypeError):
                hold_active = True
                self._unapplied_member_sync = True
            blocked = bool(self._pending_commands) or self._unapplied_member_sync or hold_active
            if not commands:
                if blocked:
                    if not self._warned_unapplied:
                        log.warning("exchange bookkeeping unavailable: commands remain unapplied")
                        self._warned_unapplied = True
                else:
                    try:
                        self._state.record_pull()
                        self._warned_unapplied = False
                    except OSError:
                        log.warning("exchange bookkeeping unavailable: pull recording failed")
        return reported
