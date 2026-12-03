"""`engine_set_member_subjects` (ADR-0016): converge every engine of the VM to the member set.

Applying a set twice changes nothing, so a set is applied whole every time: when it arrives, every
15 minutes, and after a restore. A set with a lower revision than the one in force is not applied.
"""

import logging
import re
from dataclasses import dataclass
from typing import Any

from .channels import CHANNEL_KIND, Channels, parse as parse_channels
from .docker_exec import ExecError
from .engines import Docs, EngineError, Meet
from .guard import RosterGuard
from .state import MemberSet, State
from .synapse import Synapse

log = logging.getLogger("tenant_agent")
MEMBER_KIND = "engine_set_member_subjects"
_SUBJECT = re.compile(r"[\x21-\x7e]{1,255}")
MAX_SUBJECTS = 10_000


@dataclass(frozen=True)
class Outcome:
    status: str  # succeeded | failed
    error_code: str | None = None
    detail: str | None = None
    artefacts: dict[str, Any] | None = None

    def as_dict(self) -> dict[str, Any]:
        return {
            "status": self.status,
            "error_code": self.error_code,
            "detail": self.detail,
            "artefacts": self.artefacts,
        }


def _failed(code: str, detail: str) -> Outcome:
    return Outcome("failed", code, detail[:2000])


def _subjects(payload: dict[str, Any], name: str) -> frozenset[str] | None:
    value = payload.get(name)
    if not isinstance(value, list):
        return None
    if not all(isinstance(s, str) and _SUBJECT.fullmatch(s) for s in value):
        return None
    return frozenset(value)


def parse(payload: dict[str, Any]) -> MemberSet | None:
    revision = payload.get("revision")
    if not isinstance(revision, int) or isinstance(revision, bool) or revision < 1:
        return None
    active = _subjects(payload, "active_subjects")
    inactive = _subjects(payload, "inactive_subjects")
    released = _subjects(payload, "released_subjects")
    erased = _subjects(payload, "erased_subjects") if "erased_subjects" in payload else frozenset()
    if active is None or inactive is None or released is None or erased is None:
        return None
    if len(active) + len(inactive) + len(released) + len(erased) > MAX_SUBJECTS:
        return None
    if active & inactive or not erased <= inactive:
        return None
    return MemberSet(revision, active, inactive, released, erased)


class Handlers:
    def __init__(
        self,
        docs: Docs | None,
        meet: Meet | None,
        guard: RosterGuard,
        state: State,
        synapse: Synapse | None = None,
        channels: Channels | None = None,
    ) -> None:
        self._docs, self._meet, self._guard, self._state = docs, meet, guard, state
        self._synapse, self._channels = synapse, channels
        self.reconcile_startup()

    def reconcile_startup(self) -> Outcome | None:
        """Finish disk migration before any command or webhook can enforce a roster.

        Conflicting snapshots remain on disk; RosterGuard fences their rooms until
        reconciliation succeeds or an operator repairs the bindings.
        """
        for scope_id in self._state.channel_scopes():
            stored = self._state.channel_set(scope_id=scope_id)
            if stored is not None:
                stored_channels = list(stored.get("channels", []))
                self._state.record_channel_disputes(stored_channels, scope_id=scope_id)
                self._state.upgrade_pre_r40_room_guests(scope_id=scope_id)
                self._state.record_known_room_guest_users(
                    self._state.extract_room_guest_users(stored_channels), scope_id=scope_id
                )
                self._state.record_known_guest_users(
                    self._state.extract_guest_users(stored_channels), scope_id=scope_id
                )
            rooms = self._state.channel_rooms(scope_id=scope_id)
            for channel_id in self._state.held_deleted_channels(scope_id=scope_id):
                if channel_id in rooms:
                    self._state.hold_channel_dispute(
                        channel_id, {rooms[channel_id]}, scope_id=scope_id
                    )
        for scope_id in self._state.channel_scopes():
            stored = self._state.channel_set(scope_id=scope_id)
            if scope_id is not None and stored and stored.get("dedicated_agent") is True:
                try:
                    self._state.migrate_dedicated_channel_scope(scope_id)
                except ValueError:
                    log.exception("dedicated channel scope migration failed")
                    return _failed("internal_error", "the stored channel scopes conflict")
        return None

    @property
    def kinds(self) -> tuple[str, ...]:
        return (MEMBER_KIND, CHANNEL_KIND) if self._channels is not None else (MEMBER_KIND,)

    def handle(self, kind: str, payload: dict[str, Any]) -> Outcome:
        if kind not in self.kinds:
            return _failed("unsupported_kind", f"this agent does not implement {kind}")
        if kind == CHANNEL_KIND:
            return self.handle_channels(payload)
        candidate = parse(payload)
        if candidate is None:
            return _failed("invalid_payload", "the member set is missing, malformed or too large")
        try:
            in_force = self._state.keep(candidate)
            return self.apply(in_force, received=True)
        except Exception:  # noqa: BLE001 - reported as internal_error, never a crash
            log.exception("applying revision %s failed", candidate.revision)
            return _failed("internal_error", "the agent failed unexpectedly; see the agent log")

    def apply(self, member_set: MemberSet, *, received: bool) -> Outcome:
        """Converge each engine on its own, then guard LiveKit: one engine's failure stops
        neither the others nor the guard. A received set also reactivates, and re-runs the
        follow-up steps for every inactive user; the periodic re-application only deactivates."""
        inactive = sorted(member_set.inactive)
        released = sorted(member_set.released) if received else []
        counts = {"deactivated": 0, "reactivated": 0, "documents_kicked": 0, "erased": 0}
        failed = []
        engines: list[tuple[str, Any]] = [
            (name, engine)
            for name, engine in (("docs", self._docs), ("meet", self._meet))
            if engine is not None  # an app this tenant does not run
        ]
        if self._synapse is not None:
            engines.append(("synapse", self._synapse))
        for name, engine in engines:
            try:
                if name == "synapse":
                    answer = engine.converge(
                        inactive,
                        released,
                        full=received,
                        erased=sorted(member_set.erased),
                        done=self._state,
                    )
                else:
                    answer = engine.converge(inactive, released, full=received)
            except (EngineError, ExecError):
                # The engine's own output stays in the VM's log; Core gets the code only.
                log.warning(
                    "converging %s to revision %s failed", name, member_set.revision, exc_info=True
                )
                failed.append(name)
                continue
            for key in counts:
                counts[key] += int(answer.get(key, 0))
        guard = self._guard.enforce()
        if guard.failed_rooms:
            failed.append(f"{guard.failed_rooms} room(s)")
        if failed:
            return _failed(
                "service_unhealthy", f"not converged: {', '.join(failed)}; see the agent log"
            )
        return Outcome(
            "succeeded",
            artefacts={
                "revision_applied": member_set.revision,
                "users_deactivated": counts["deactivated"],
                "users_reactivated": counts["reactivated"],
                "documents_kicked": counts["documents_kicked"],
                "participants_removed": len(guard.removed),
                **({"users_erased": counts["erased"]} if self._synapse is not None else {}),
            },
        )

    def handle_channels(self, payload: dict[str, Any]) -> Outcome:
        candidate = parse_channels(payload)
        if candidate is None or self._channels is None:
            return _failed("invalid_payload", "the channel set is missing, malformed or too large")
        try:
            in_force = self._state.keep_channel_set(
                candidate.revision,
                list(candidate.channels),
                sorted(candidate.all_members),
                moderation={
                    "banned_subjects": sorted(candidate.banned_subjects),
                    "muted_subjects": [
                        {"subject": subject, "expires_at": until}
                        for subject, until in candidate.muted_subjects
                    ],
                }
                if candidate.moderation_present
                else None,
                scope_id=candidate.organisation_id,
                shared_realm=candidate.shared_realm,
                dedicated_agent=candidate.dedicated_agent,
                legacy_deleted_channel_ids=candidate.legacy_deleted_channel_ids,
            )
            outcome = self.apply_channels(in_force)
            if in_force["revision"] > candidate.revision:
                return Outcome(
                    outcome.status,
                    outcome.error_code,
                    outcome.detail,
                    {"revision_applied": in_force["revision"]},
                )
            return outcome
        except Exception:  # noqa: BLE001 - reported as internal_error, never a crash
            log.exception("applying channel set %s failed", candidate.revision)
            return _failed("internal_error", "the agent failed unexpectedly; see the agent log")

    def apply_channels(self, in_force: dict[str, Any], *, full: bool = False) -> Outcome:
        """A received set skips the room state of every channel unchanged since it was last applied
        (`Channels.apply`); the periodic re-application is `full`, and re-reads all of it."""
        channel_set = parse_channels(in_force)
        if channel_set is None or self._channels is None:
            return _failed("internal_error", "the stored channel set is unreadable")
        if channel_set.dedicated_agent and channel_set.organisation_id is not None:
            self._state.migrate_dedicated_channel_scope(channel_set.organisation_id)
            migrated = self._state.channel_set(scope_id=channel_set.organisation_id)
            channel_set = parse_channels(migrated) if migrated is not None else channel_set
            if channel_set is None:
                return _failed("internal_error", "the migrated channel set is unreadable")
        applied = self._channels.apply(channel_set, full=full)
        artefacts: dict[str, Any] = {
            "revision_applied": channel_set.revision,
            "channels_applied": applied.channels_applied,
            "channel_rooms": dict(sorted(applied.channel_rooms.items())),
            **(
                {"deleted_channel_rooms": dict(sorted(applied.deleted_channel_rooms.items()))}
                if applied.deleted_channel_rooms
                else {}
            ),
            "notices_posted": applied.notices_posted,
            **(
                {"checked_deleted_channel_ids": sorted(applied.checked_deleted_channel_ids)}
                if applied.checked_deleted_channel_ids
                else {}
            ),
        }
        if applied.failed or applied.not_closed or applied.unavailable:
            # A deleted channel is not in the set, so it is never named in `failed_channel_ids`:
            # its room still holding members fails the command, every listed channel that did
            # converge stays reported ready, and Core's retry empties it.
            problems = [
                *(["synapse did not answer"] if applied.unavailable else []),
                *([f"{len(applied.failed)} channel(s) not converged"] if applied.failed else []),
                *(
                    [f"{len(applied.not_closed)} deleted channel room(s) not emptied"]
                    if applied.not_closed
                    else []
                ),
            ]
            return Outcome(
                "failed",
                "service_unhealthy",
                f"{'; '.join(problems)}; see the agent log",
                {**artefacts, "failed_channel_ids": sorted(applied.failed)},
            )
        return Outcome("succeeded", artefacts=artefacts)

    @property
    def waiting(self) -> bool:
        """Whether a member of a channel is still waiting for their first sign-in to Espace."""
        return self._channels is not None and bool(self._channels.waiting)

    def join_waiting(self) -> bool:
        """Apply each channel set in force with waiting members as soon as someone it was waiting
        for has signed in, so their channels open within seconds rather than at the 15-minute
        re-application. Not `full`: unchanged rooms get only their membership check."""
        if self._channels is None or not self._channels.signed_in():
            return False
        joined_any = False
        for scope_id in self._state.channel_scopes():
            if not self._channels.scope_waiting(scope_id):
                continue
            stored = self._state.channel_set(scope_id=scope_id)
            if stored is None:
                continue
            outcome = self.apply_channels(stored)
            log.info("joined members who signed in to Espace: %s", outcome.status)
            joined_any = True
        return joined_any

    def reapply(self) -> Outcome | None:
        """The 15-minute (and after-restore) re-application of the sets in force, if any.

        It deactivates again; it never reactivates. Reactivation happens once, when a set naming
        the subject as released arrives, so an engine administrator's later decision stands. The
        member set comes first: offboarding never waits on the channels' rooms."""
        outcome: Outcome | None = None
        conflict = self.reconcile_startup()
        if conflict is not None:
            return conflict
        current = self._state.member_set()
        if current is not None:
            try:
                outcome = self.apply(current, received=False)
            except Exception:  # noqa: BLE001 - as in handle
                log.exception("re-applying revision %s failed", current.revision)
                outcome = _failed(
                    "internal_error", "the agent failed unexpectedly; see the agent log"
                )
        channel_scopes_applied = 0
        failed_channel_ids: list[str] = []
        channel_problems: list[str] = []
        channel_error_code: str | None = None
        if self._channels is not None:
            for scope_id in self._state.channel_scopes():
                stored = self._state.channel_set(scope_id=scope_id)
                if stored is None:
                    continue
                channel_scopes_applied += 1
                scope_label = scope_id or "default"
                try:
                    channel_outcome = self.apply_channels(stored, full=True)
                except Exception:  # noqa: BLE001 - as in handle
                    log.exception("re-applying channel set %s failed", stored.get("revision"))
                    channel_error_code = "internal_error"
                    channel_problems.append(
                        f"{scope_label}: the agent failed unexpectedly; see the agent log"
                    )
                    continue
                if channel_outcome.status != "succeeded":
                    scope_failed = (channel_outcome.artefacts or {}).get("failed_channel_ids", [])
                    for cid in scope_failed:
                        if isinstance(cid, str) and cid not in failed_channel_ids:
                            failed_channel_ids.append(cid)
                    channel_error_code = (
                        channel_error_code or channel_outcome.error_code or "service_unhealthy"
                    )
                    channel_problems.append(
                        f"{scope_label}: {channel_outcome.detail or 'channel convergence failed'}"
                    )
        if channel_problems:
            failed_count = len(failed_channel_ids)
            failed_scopes = len(channel_problems)
            log.warning(
                "re-applying channel sets finished with errors: failed_channels=%d failed_scopes=%d (%s)",
                failed_count,
                failed_scopes,
                "; ".join(channel_problems),
            )
            base_artefacts = dict(outcome.artefacts) if (outcome and outcome.artefacts) else {}
            detail_parts = []
            if outcome is not None and outcome.status != "succeeded" and outcome.detail:
                detail_parts.append(outcome.detail)
            detail_parts.append(f"failed_channels={failed_count}")
            detail_parts.append(f"failed_scopes={failed_scopes}")
            detail_parts.extend(channel_problems)
            error_code = (
                outcome.error_code
                if (outcome is not None and outcome.status != "succeeded" and outcome.error_code)
                else (channel_error_code or "service_unhealthy")
            )
            return Outcome(
                "failed",
                error_code,
                "; ".join(detail_parts)[:2000],
                {
                    **base_artefacts,
                    "failed_channels": failed_count,
                    "failed_scopes": failed_scopes,
                    "failed_channel_ids": sorted(failed_channel_ids),
                },
            )
        if channel_scopes_applied > 0:
            if outcome is None:
                return Outcome("succeeded", artefacts={"failed_channels": 0})
            if outcome.artefacts is not None:
                return Outcome(
                    outcome.status,
                    outcome.error_code,
                    outcome.detail,
                    {**outcome.artefacts, "failed_channels": 0},
                )
        return outcome
