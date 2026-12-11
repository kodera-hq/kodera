"""The command loop: fetch, ack, apply, record, report (Agent API, "The loop")."""

import logging
import re
from datetime import UTC, datetime
from typing import Any

from .config import Config
from .core_api import CommandGoneError, CoreApi
from .handlers import MEMBER_KIND, Handlers, Outcome
from .state import State

log = logging.getLogger("tenant_agent")
_COMMAND_ID = re.compile(r"[0-9a-fA-F-]{36}")


def _expired(command: dict[str, Any]) -> bool:
    """Fail closed: a command whose expiry is missing or unreadable is treated as expired."""
    try:
        expires = datetime.fromisoformat(str(command["expires_at"]).replace("Z", "+00:00"))
    except (KeyError, ValueError):
        return True
    if expires.tzinfo is None:
        expires = expires.replace(tzinfo=UTC)
    return expires <= datetime.now(UTC)


class Agent:
    def __init__(
        self, api: CoreApi, handlers: Handlers, state: State, config: Config | None = None
    ) -> None:
        self._api, self._handlers, self._state = api, handlers, state
        self.exchange_config = config
        self._pending_commands: set[str] = set()
        self._unapplied_member_sync = False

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
                self._unapplied_member_sync = True
                log.warning("ignored a command without a well-formed command_id")
                continue
            stored = self._state.result(command_id)
            if stored is not None:
                # Delivered again: replay the stored result, never act twice.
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
            if command.get("kind") == MEMBER_KIND:
                target_rev = payload.get("revision") if isinstance(payload, dict) else None
                members = self._state.member_set()
                # Durable results do not prove that the local membership was applied.
                # Process in delivery order so only a later applied set can recover a failure.
                self._unapplied_member_sync = (
                    outcome.status == "failed"
                    or outcome.error_code in ("expired", "invalid_payload", "internal_error")
                    or members is None
                    or (isinstance(target_rev, int) and members.revision < target_rev)
                )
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
        if not commands and (self._pending_commands or self._unapplied_member_sync):
            log.warning("exchange bookkeeping unavailable: commands remain unapplied")
        if (
            not commands
            and not self._pending_commands
            and not self._unapplied_member_sync
            and self.exchange_config is not None
            and self.exchange_config.exchange_socket_configured
        ):
            try:
                self._state.record_pull()
            except OSError:
                log.warning("exchange bookkeeping unavailable: pull recording failed")
        return reported
