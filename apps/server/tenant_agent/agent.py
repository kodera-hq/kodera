"""The command loop: fetch, ack, apply, record, report (Agent API, "The loop")."""

import contextlib
import logging
import re
import time
from collections.abc import Callable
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
# Core's `VISIBILITY_TIMEOUT_S`: a command delivered to a pull whose answer never arrived stays
# hidden this long. Until it has passed, an empty page does not prove that nothing is pending.
VISIBILITY_TIMEOUT_S = 300.0


def wall_clock() -> float:
    """Wall-clock seconds: the one clock a later process (a restart, the next `once`) shares."""
    return time.time()


def monotonic_clock() -> float:
    """Elapsed seconds within this process: no step of the wall clock moves it."""
    return time.monotonic()


def _expired(command: dict[str, Any]) -> bool:
    """Fail closed: a command whose expiry is missing or unreadable is treated as expired."""
    try:
        expires = datetime.fromisoformat(str(command["expires_at"]).replace("Z", "+00:00"))
    except (KeyError, ValueError):
        return True
    if expires.tzinfo is None:
        expires = expires.replace(tzinfo=UTC)
    return expires <= datetime.now(UTC)


def _proven_revision(stored: dict[str, Any]) -> int | None:
    """The member-set revision a stored `succeeded` result proves applied, or `None`."""
    if stored.get("status") != "succeeded":
        return None
    artefacts = stored.get("artefacts")
    revision = artefacts.get("revision_applied") if isinstance(artefacts, dict) else None
    return revision if type(revision) is int and revision >= 1 else None


def sweep_instant() -> str:
    """`ExchangeStatus.last_sweep_at` ("Last sweep on the agent's clock"): the instant the
    pass's sweep attempt ended, successful or not, in UTC with milliseconds. It is always sent
    with that same attempt's `sweep_failing`; a latched unreported failure keeps the instant of
    the failing attempt (`ExchangeStatusReporter`)."""
    return datetime.now(UTC).isoformat(timespec="milliseconds").replace("+00:00", "Z")


class ExchangeStatusReporter:
    """Sends C3's report once per pass. Every failure is logged once per streak by class only
    (never Core's answer or the request), and none escapes into the loop.

    With a `State`, what must outlive the process is durable in the state directory: the retry
    schedule (wall-clock `not_before`, the `404` step, the failure streak), so that `once`
    invocations and restarts keep the spacing; and an unreported failing sweep, latched with its
    `last_sweep_at` until Core answers `204`. While latched, every attempt sends
    `sweep_failing=True` with the latched instant and the live `socket_serving`; recovery is
    reported by the pass after the latch clears. Retry deadlines are computed from the clock
    read after the failed attempt has returned, never from the start of the pass."""

    def __init__(
        self,
        api: CoreApi,
        state: State | None = None,
        *,
        clock: Callable[[], float] = wall_clock,
    ) -> None:
        self._api, self._state, self._clock = api, state, clock
        self._not_before: float | None = None
        self._unsupported = 0
        self._failing = False
        self._latched: str | None = None
        self._latch_unreadable = False
        self._loaded = False
        self._warned_storage = False

    @property
    def not_before(self) -> float | None:
        self._load()
        return self._not_before

    def _storage_failed(self) -> None:
        if not self._warned_storage:
            log.warning("exchange status bookkeeping unavailable: kept in memory")
        self._warned_storage = True

    def _load(self) -> None:
        if self._loaded:
            return
        self._loaded = True
        if self._state is None:
            return
        try:
            doc = self._state.status_report()
        except Exception:  # noqa: BLE001 - an unreadable schedule only costs an early retry
            doc = None
            self._storage_failed()
        if doc is not None:
            not_before = doc["not_before"]
            self._not_before = None if not_before is None else float(not_before)
            self._unsupported, self._failing = doc["unsupported"], doc["failing"]
        try:
            self._latched = self._state.sweep_failure_latch()
        except Exception:  # noqa: BLE001 - unreadable: report failing until Core accepts
            self._latch_unreadable = True
            self._storage_failed()

    def _keep_schedule(self) -> None:
        if self._state is None:
            return
        try:
            self._state.keep_status_report(
                {
                    "not_before": self._not_before,
                    "unsupported": self._unsupported,
                    "failing": self._failing,
                }
            )
        except Exception:  # noqa: BLE001 - the in-memory schedule still holds this process
            self._storage_failed()

    def report(self, *, socket_serving: bool, sweep_failing: bool, last_sweep_at: str) -> bool:
        """Returns whether Core accepted the report (`204`)."""
        self._load()
        if sweep_failing:
            self._latched, self._latch_unreadable = last_sweep_at, False
            if self._state is not None:
                try:
                    self._state.latch_sweep_failure(last_sweep_at)
                except Exception:  # noqa: BLE001 - latched in memory for this process
                    self._storage_failed()
        now = self._clock()
        if self._not_before is not None:
            # A clock set back must not stretch a wait beyond the longest step. The shortened
            # deadline is stored before returning, so the next `once` or restart keeps it
            # instead of starting another full wait from its own clock.
            ceiling = now + UNSUPPORTED_BACKOFF_S[-1]
            if self._not_before > ceiling:
                self._not_before = ceiling
                self._keep_schedule()
            if now < self._not_before:
                return False
        if self._latched is not None:
            failing, at = True, self._latched
        else:
            failing, at = sweep_failing or self._latch_unreadable, last_sweep_at
        try:
            self._api.report_exchange_status(
                socket_serving=socket_serving, sweep_failing=failing, last_sweep_at=at
            )
        except ExchangeStatusUnsupportedError:
            delay = UNSUPPORTED_BACKOFF_S[min(self._unsupported, len(UNSUPPORTED_BACKOFF_S) - 1)]
            if not self._unsupported:
                log.warning("exchange status report unsupported by Core: retried with back-off")
            self._unsupported += 1
            self._not_before = self._clock() + delay
            self._keep_schedule()
            return False
        except Exception as exc:  # noqa: BLE001 - a report must never stall sweeps or polling
            if not self._failing:
                log.warning("exchange status report unavailable (%s): retried", type(exc).__name__)
            self._failing = True
            self._not_before = self._clock() + TRANSIENT_RETRY_S
            self._keep_schedule()
            return False
        if self._unsupported or self._failing:
            log.info("exchange status report accepted")
        scheduled = self._unsupported or self._failing or self._not_before is not None
        self._unsupported, self._failing, self._not_before = 0, False, None
        if scheduled:
            self._keep_schedule()
        if failing:
            if self._latched == at:
                self._latched = None
            self._latch_unreadable = False
            if self._state is not None:
                try:
                    self._state.clear_sweep_failure_latch(at)
                except Exception:  # noqa: BLE001 - reported again: harmless, never lost
                    self._storage_failed()
        return True


class Agent:
    def __init__(
        self,
        api: CoreApi,
        handlers: Handlers,
        state: State,
        config: Config | None = None,
        *,
        visibility_timeout_s: float = VISIBILITY_TIMEOUT_S,
        wall_time: Callable[[], float] = wall_clock,
        monotonic: Callable[[], float] = monotonic_clock,
    ) -> None:
        self._api, self._handlers, self._state = api, handlers, state
        self.exchange_config = config
        self._pending_commands: set[str] = set()
        self._warned_unapplied = False
        self._warned_unswept = False
        self.exchange_synapse: Synapse | None = None
        self.visibility_timeout_s = visibility_timeout_s
        self._wall_time, self._monotonic = wall_time, monotonic
        # Mirrors the durable barrier, so a failed write still holds this process.
        self._barrier_until: float | None = None
        # When this process last armed the barrier, on the monotonic clock: a full window must
        # also elapse on it, so a forward step of the wall clock cannot end the wait early.
        self._barrier_armed_at: float | None = None

    def sweep_exchange(self) -> bool:
        """Cleanup runs with the flag on or off; no listener is started here."""
        config, synapse = self.exchange_config, self.exchange_synapse
        if config is None or synapse is None:
            # Nothing can sweep: failing while any exchange cleanup is outstanding (IC-13).
            try:
                outstanding = self._state.exchange_cleanup_outstanding()
            except Exception:  # noqa: BLE001 - unreadable state is outstanding, never raises
                outstanding = True
            if outstanding and not self._warned_unswept:
                log.warning("exchange sweep unavailable: cleanup outstanding without Synapse")
            self._warned_unswept = outstanding
            return not outstanding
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
        """Activation (`run`'s first bind): discard any earlier pull, and arm the visibility
        barrier first, so a command Core hid from a pull before this process stays awaited."""
        self._arm_visibility_barrier()
        self._state.forget_pull()

    def _arm_visibility_barrier(self) -> None:
        # Armed now, it ends no earlier than any barrier armed before (the clock moves forward;
        # one set back is clamped at the check).
        self._barrier_armed_at = self._monotonic()
        until = self._wall_time() + self.visibility_timeout_s
        self._barrier_until = until
        self._state.keep_visibility_barrier(until)

    def _visibility_barrier_open(self, now: float, now_monotonic: float) -> bool:
        """Whether a page requested at `now` (wall) and `now_monotonic` may still miss a hidden
        command. Both are read before the request: Core fixes its selection time when the
        request arrives, so a page selected inside the window proves nothing, whenever its
        answer arrives."""
        if (
            self._barrier_armed_at is not None
            and now_monotonic - self._barrier_armed_at < self.visibility_timeout_s
        ):
            return True
        horizon = now + self.visibility_timeout_s
        if self._barrier_until is not None:
            self._barrier_until = min(self._barrier_until, horizon)
            if now < self._barrier_until:
                return True
        try:
            until = self._state.visibility_barrier()
        except (OSError, ValueError, TypeError):
            until = None
            unreadable = True
        else:
            unreadable = False
        if unreadable or (until is not None and until > horizon):
            # Unreadable, or set by a clock now behind: a full window from now covers it, on
            # both clocks, so a forward step of the wall clock cannot end the replacement early.
            self._barrier_armed_at = self._monotonic()
            self._barrier_until = horizon
            with contextlib.suppress(OSError):
                self._state.keep_visibility_barrier(horizon)
            return True
        return until is not None and now < until

    def _retain_unapplied_members(self, commands: list[dict[str, Any]]) -> None:
        """Before any command of a page runs, durably hold the highest member-set revision it
        carries that is not applied yet: if the process stops between commands (a failed ack
        or result report, a crash), the next process still waits for it. The hold clears only
        once a set at least that recent is applied and its result recorded."""
        revisions: list[int | None] = []
        for command in commands:
            command_id = str(command.get("command_id", ""))
            if command.get("kind") != MEMBER_KIND or not _COMMAND_ID.fullmatch(command_id):
                continue
            if self._state.result(command_id) is not None:
                continue  # a replay: handled by the stored result
            payload = command.get("payload")
            revision = payload.get("revision") if isinstance(payload, dict) else None
            revisions.append(revision if type(revision) is int and revision >= 1 else None)
        if not revisions:
            return
        members = self._state.member_set()
        current = members.revision if members is not None else 0
        required = max(current + 1 if revision is None else revision for revision in revisions)
        if required > current:
            self._state.hold_member_sync(required)

    def _hold_in_memory(self, revision: object) -> None:
        """A failed hold, clear or read leaves this process held, visible to admission through
        `State.member_sync_hold`, until a set at least this recent is applied and recorded.
        Without a revision, the next one after the set in force is required; if even that
        cannot be read, only a set newly applied releases the hold (never a replay)."""
        if type(revision) is int and revision >= 1:
            self._state.hold_member_sync_in_memory(revision)
            return
        try:
            members = self._state.member_set()
        except (OSError, ValueError, KeyError, TypeError):
            self._state.hold_member_sync_in_memory(None)
            return
        self._state.hold_member_sync_in_memory(members.revision + 1 if members is not None else 1)

    @staticmethod
    def _page_revision(commands: list[dict[str, Any]]) -> int | None:
        revisions = [
            command["payload"]["revision"]
            for command in commands
            if command.get("kind") == MEMBER_KIND
            and isinstance(command.get("payload"), dict)
            and type(command["payload"].get("revision")) is int
        ]
        return max(revisions) if revisions else None

    def _release_satisfied_hold(
        self, *, newly_applied: bool, proven: int | None = None, propagate_oserror: bool = False
    ) -> None:
        """After a member set is applied and its result recorded (durably, both): release what
        the set in force satisfies, never a hold on a higher revision. A set not newly applied
        (a replay, or an older set that kept a newer one) never releases a hold whose revision
        is unknown. With `proven` (a replayed result's `revision_applied`), release no more
        than that revision, and nothing while the set in force is older than it: a set written
        after that result was recorded proves nothing until its own result is. With
        `propagate_oserror` (a replay), storage that fails raises after holding in memory, so the
        command stays pending and nothing is reported."""
        members = None
        try:
            members = self._state.member_set()
            if members is None or (proven is not None and members.revision < proven):
                return
            revision = members.revision if proven is None else min(proven, members.revision)
            self._state.clear_member_sync_hold(revision, newly_applied=newly_applied)
        except OSError:
            self._hold_in_memory(
                proven if proven is not None else (None if members is None else members.revision)
            )
            if propagate_oserror:
                log.warning(
                    "exchange bookkeeping unavailable: member sync hold could not be released"
                )
                raise
        except (ValueError, KeyError, TypeError):
            self._hold_in_memory(None if members is None else members.revision)

    def _hold_releasable(self) -> bool:
        """Whether a hold is in force that a release could clear. A record that cannot be
        parsed cannot be released; storage that fails to read it (`EIO`) raises, so that the
        replay is neither confirmed nor reported and Core delivers the command again."""
        try:
            return self._state.member_sync_hold() is not None
        except OSError:
            log.warning("exchange bookkeeping unavailable: member sync hold unreadable")
            raise
        except (ValueError, KeyError, TypeError):
            return False

    def _retain_unproven_set(self, proven: int) -> bool:
        """A replayed `succeeded` result proves that revision `proven` was applied; the set in
        force must be at least that recent. A set missing, unreadable or older (a partial
        restore of the state directory) is held at `proven`, durably or, failing that, in
        memory, so no admission and no recorded pull certifies it. Returns whether it held.
        Storage that fails (`EIO`) holds in memory and raises: the replay is neither confirmed
        nor reported until the set can be read and any hold it needs is durable."""
        try:
            members = self._state.member_set()
            if members is not None and members.revision >= proven:
                return False
        except OSError:
            self._hold_in_memory(proven)
            log.warning("exchange bookkeeping unavailable: member set unreadable during replay")
            raise
        except (ValueError, KeyError, TypeError):
            pass  # A corrupt set proves nothing: hold durably below.
        try:
            self._state.hold_member_sync(proven)
        except OSError:
            self._hold_in_memory(proven)
            log.warning("exchange bookkeeping unavailable: unproven set hold not durable")
            raise
        except (ValueError, KeyError, TypeError):
            # A corrupt durable hold already closes admission across restarts: keep it.
            self._hold_in_memory(proven)
        log.warning("member set older than a recorded result: held until it is applied again")
        return True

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
        active = self._exchange_active()
        # Read before the request: what the page can prove is fixed when Core selects it.
        poll_started, poll_started_monotonic = self._wall_time(), self._monotonic()
        try:
            commands = self._api.commands(self._handlers.kinds, wait_s)
        except Exception:
            if active:
                # The pull may have reached Core and its answer been lost: whatever it
                # delivered stays hidden for Core's visibility timeout.
                try:
                    self._arm_visibility_barrier()
                except (OSError, ValueError, TypeError):
                    log.warning("exchange bookkeeping unavailable: barrier kept in memory")
            raise
        # A non-empty page may be truncated. Wait for an empty page before declaring
        # membership current, and retain failures across turns while Core hides dispatches.
        self._pending_commands.update(
            str(command["command_id"])
            for command in commands
            if _COMMAND_ID.fullmatch(str(command.get("command_id", "")))
        )
        if active:
            # Durable before the first command runs. Storage that fails here blocks this
            # process in memory, as every other bookkeeping failure does, and never stops the
            # page: results and later commands are preserved (A3).
            try:
                self._retain_unapplied_members(commands)
            except (OSError, ValueError, KeyError, TypeError):
                self._hold_in_memory(self._page_revision(commands))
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
                        self._hold_in_memory(None)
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
                    payload = command.get("payload")
                    target_rev = payload.get("revision") if isinstance(payload, dict) else None
                    try:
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
                        self._hold_in_memory(target_rev)
                elif command.get("kind") == MEMBER_KIND and stored.get("status") != "failed":
                    # The process may have stopped after recording this result and before
                    # releasing the hold its set satisfies: Core accepts the replay and never
                    # sends that revision again, so reconcile now, up to the revision the
                    # result itself proves applied. A hold on a higher revision stays; a failed
                    # result, or one that proves no revision, never releases anything. Done
                    # with the exchange disabled too: a hold written now still guards it once
                    # it is enabled on this state directory.
                    proven = _proven_revision(stored)
                    if (
                        proven is not None
                        and not self._retain_unproven_set(proven)
                        and self._hold_releasable()
                    ):
                        # The result may have been renamed into place by a write whose
                        # directory flush failed: durable first, or nothing is released and
                        # nothing reported, so Core delivers the command again.
                        try:
                            self._state.confirm_durable(command_id)
                        except OSError:
                            log.warning("exchange bookkeeping unavailable: replay not durable")
                            raise
                        self._release_satisfied_hold(
                            newly_applied=False, proven=proven, propagate_oserror=True
                        )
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
            applied_members = False
            if self._exchange_active() and command.get("kind") == MEMBER_KIND:
                target_rev = payload.get("revision") if isinstance(payload, dict) else None
                try:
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
                        applied_members = True
                except (OSError, ValueError, KeyError, TypeError):
                    self._hold_in_memory(target_rev)
            result = outcome.as_dict()
            # Recorded before it is reported: a crash between the two replays the same result.
            # A failed `record` raises here, before any hold is released.
            self._state.record(command_id, result)
            if applied_members:
                # Only now, applied and recorded (both durably), may the hold this set
                # satisfies clear. A set this command did not write (an older one, delivered
                # after a newer one) is flushed again first: its own write may have failed
                # after its rename. If that flush fails, nothing is released and nothing
                # reported, exactly as for a replay: Core delivers the command again.
                if outcome.applied_new:
                    self._release_satisfied_hold(newly_applied=True)
                else:
                    try:
                        self._state.confirm_durable(command_id)
                    except OSError:
                        log.warning("exchange bookkeeping unavailable: member set not durable")
                        raise
                    self._release_satisfied_hold(newly_applied=False)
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
            unapplied = bool(self._pending_commands) or hold_active
            # Within Core's visibility window an empty page may hide a delivered command: the
            # page counts only if it was requested after the whole window, on both clocks.
            hidden = self._visibility_barrier_open(poll_started, poll_started_monotonic)
            if not commands:
                if unapplied or hidden:
                    if not self._warned_unapplied:
                        if unapplied:
                            log.warning(
                                "exchange bookkeeping unavailable: commands remain unapplied"
                            )
                        else:
                            log.info("exchange admission waits for Core's visibility window")
                        self._warned_unapplied = True
                else:
                    try:
                        self._state.record_pull()
                        self._warned_unapplied = False
                    except OSError:
                        log.warning("exchange bookkeeping unavailable: pull recording failed")
        return reported
