"""`engine_set_member_subjects` (ADR-0016): converge every engine of the VM to the member set.

Applying a set twice changes nothing, so a set is applied whole every time: when it arrives, every
15 minutes, and after a restore. A set with a lower revision than the one in force is not applied.
"""

import logging
import re
from dataclasses import dataclass, field, replace
from typing import Any

from .channels import CHANNEL_KIND, Channels, _valid_matrix_room_id, parse as parse_channels
from .docker_exec import ExecError
from .engines import Docs, EngineError, Meet
from .guard import RosterGuard
from .state import MemberSet, State
from .synapse import POLICY, Synapse, livekit_room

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
    # Local only, never reported: whether this command's member set advanced the stored
    # revision (`State.keep`). Only such a set releases a hold of unknown revision.
    applied_new: bool = field(default=False, compare=False)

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


def _is_consistent_member_set(member_set: MemberSet) -> bool:
    return (
        not (member_set.active & member_set.inactive)
        and member_set.released <= member_set.active
        and member_set.erased <= member_set.inactive
    )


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
    member_set = MemberSet(revision, active, inactive, released, erased)
    if not _is_consistent_member_set(member_set):
        return None
    return member_set


class Handlers:
    def __init__(
        self,
        docs: Docs | None,
        meet: Meet | None,
        guard: RosterGuard,
        state: State,
        synapse: Synapse | None = None,
        channels: Channels | None = None,
        *,
        reconcile_on_init: bool = True,
    ) -> None:
        self._docs, self._meet, self._guard, self._state = docs, meet, guard, state
        self._synapse, self._channels = synapse, channels
        if reconcile_on_init:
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
            kept = self._state.keep(candidate)
            if not _is_consistent_member_set(kept.in_force):
                return _failed("internal_error", "the stored member set is inconsistent")
            outcome = self.apply(kept.in_force, received=True)
            return replace(outcome, applied_new=kept.applied_new)
        except Exception:  # noqa: BLE001 - reported as internal_error, never a crash
            log.exception("applying revision %s failed", candidate.revision)
            return _failed("internal_error", "the agent failed unexpectedly; see the agent log")

    def apply(self, member_set: MemberSet, *, received: bool) -> Outcome:
        """Converge each engine on its own, then guard LiveKit: one engine's failure stops
        neither the others nor the guard. A received set also reactivates, and re-runs the
        follow-up steps for every inactive user; the periodic re-application only deactivates."""
        inactive = sorted(member_set.inactive)
        released = (
            sorted((member_set.released & member_set.active) - member_set.inactive)
            if received
            else []
        )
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
            if not _is_consistent_member_set(current):
                return _failed("internal_error", "the stored member set is inconsistent")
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

    def repair_legacy_rooms(self, *, dry_run: bool = False) -> Outcome:
        """Operator-only pre-v12 room repair: verify alias, creator, and v1 policy across all
        stored channel scopes, stamp missing channel_id/organisation_id in Synapse, and clear
        recorded disputes. Preflight validation is all-or-nothing with zero writes on refusal;
        if a write fails midway, already-stamped channels are listed in `repaired_channel_ids`
        so an idempotent re-run can finish remaining rooms. Never invoked by automatic loops."""
        if self._synapse is None or self._channels is None:
            return _failed("unsupported_kind", "this agent does not run the Matrix channel engine")
        if self._state.unreconciled_dedicated_rooms():
            return _failed(
                "precondition_failed",
                "dedicated channel scope migration is incomplete; start or reconcile first",
            )
        try:
            agent_mxid = self._synapse.me()
        except EngineError as exc:
            return _failed("service_unhealthy", f"cannot verify agent Matrix identity: {exc}")

        refusals: list[str] = []
        global_seen_rooms: dict[str, tuple[str, str]] = {}
        cached_owners_by_room: dict[str, list[tuple[str, str]]] = {}
        for existing_scope in self._state.channel_scopes():
            existing_key = existing_scope or "default"
            for existing_cid, existing_room in self._state.channel_rooms(
                scope_id=existing_scope
            ).items():
                if existing_room:
                    cached_owners_by_room.setdefault(existing_room, []).append(
                        (existing_key, existing_cid)
                    )
        plan: list[tuple[str | None, str, str, str, dict[str, Any], dict[str, Any]]] = []
        scopes_out: dict[str, dict[str, str]] = {}

        for scope_id in self._state.channel_scopes():
            stored = self._state.channel_set(scope_id=scope_id)
            if stored is None:
                continue
            scope_key = scope_id or "default"
            parsed = parse_channels(stored)
            if parsed is None:
                refusals.append(f"{scope_key}: stored channel set is unreadable")
                continue
            cached = self._state.channel_rooms(scope_id=scope_id)
            disputes_map = self._state.channel_disputes(scope_id=scope_id)
            scope_bindings: dict[str, str] = {}
            for ch in parsed.channels:
                cid = ch["channel_id"]
                try:
                    resolved = self._synapse.resolve(cid)
                except EngineError as exc:
                    refusals.append(f"{scope_key}/{cid}: alias lookup failed ({exc})")
                    continue
                cached_room = cached.get(cid)
                bound_room = ch.get("matrix_room_id")
                if not resolved or not _valid_matrix_room_id(resolved):
                    refusals.append(f"{scope_key}/{cid}: canonical alias did not resolve")
                    continue
                if cached_room and cached_room != resolved:
                    refusals.append(
                        f"{scope_key}/{cid}: alias {resolved} conflicts with cached {cached_room}"
                    )
                    continue
                if bound_room and bound_room != resolved:
                    refusals.append(
                        f"{scope_key}/{cid}: alias {resolved} conflicts with Core binding {bound_room}"
                    )
                    continue
                foreign_cached = [
                    owner
                    for owner in cached_owners_by_room.get(resolved, [])
                    if owner != (scope_key, cid)
                ]
                if foreign_cached:
                    refusals.append(
                        f"{scope_key}/{cid}: room {resolved} cached under {foreign_cached[0][0]}/{foreign_cached[0][1]}"
                    )
                    continue
                conflicting_disputes = sorted(set(disputes_map.get(cid, ())) - {resolved})
                if conflicting_disputes:
                    refusals.append(
                        f"{scope_key}/{cid}: unresolved conflicting room dispute {conflicting_disputes}"
                    )
                    continue
                prior = global_seen_rooms.get(resolved)
                if prior is not None and prior != (scope_key, cid):
                    refusals.append(
                        f"{scope_key}/{cid}: room {resolved} already claimed by {prior[0]}/{prior[1]}"
                    )
                    continue
                global_seen_rooms[resolved] = (scope_key, cid)
                try:
                    creator = self._synapse.creator(resolved)
                    pol = self._synapse.state(resolved, POLICY)
                except EngineError as exc:
                    refusals.append(f"{scope_key}/{cid}: Synapse state inspection failed ({exc})")
                    continue
                if creator != agent_mxid:
                    refusals.append(
                        f"{scope_key}/{cid}: room {resolved} creator {creator!r} != {agent_mxid!r}"
                    )
                    continue
                if (
                    not pol
                    or type(pol.get("version")) is not int
                    or pol.get("version") != 1
                    or pol.get("kind") not in ("text", "audio")
                ):
                    refusals.append(
                        f"{scope_key}/{cid}: room {resolved} lacks a valid v1 io.kodera.room.policy"
                    )
                    continue
                if pol.get("kind") != ch["kind"]:
                    refusals.append(
                        f"{scope_key}/{cid}: room {resolved} policy kind {pol.get('kind')!r} != {ch['kind']!r}"
                    )
                    continue
                pol_cid = pol.get("channel_id")
                if pol_cid not in (None, "", cid):
                    refusals.append(
                        f"{scope_key}/{cid}: room {resolved} policy belongs to channel {pol_cid!r}"
                    )
                    continue
                pol_org = pol.get("organisation_id")
                if scope_id is not None:
                    if pol_org not in (None, "", scope_id):
                        refusals.append(
                            f"{scope_key}/{cid}: room {resolved} policy belongs to org {pol_org!r}"
                        )
                        continue
                elif pol_org not in (None, ""):
                    refusals.append(
                        f"{scope_key}/{cid}: unscoped room {resolved} carries org {pol_org!r}"
                    )
                    continue
                desired_pol = dict(pol)
                desired_pol["channel_id"] = cid
                if scope_id is not None:
                    desired_pol["organisation_id"] = scope_id
                scope_bindings[cid] = resolved
                plan.append((scope_id, cid, ch["kind"], resolved, pol, desired_pol))
            scopes_out[scope_key] = dict(sorted(scope_bindings.items()))

        if refusals:
            return Outcome(
                "failed",
                "precondition_failed",
                "; ".join(refusals)[:2000],
                {"dry_run": dry_run, "refusals": refusals},
            )

        if not dry_run:
            conflict = self.reconcile_startup()
            if conflict is not None:
                return conflict

        repaired_policies = 0
        cleared_disputes = 0
        repaired_channel_ids: list[str] = []
        try:
            for scope_id, cid, expected_kind, resolved, pol, desired_pol in plan:
                had_dispute = cid in self._state.channel_disputes(
                    scope_id=scope_id
                ) or resolved in self._state.disputed_rooms(scope_id=scope_id)
                if dry_run:
                    if desired_pol != pol:
                        repaired_policies += 1
                    if had_dispute:
                        cleared_disputes += 1
                    continue
                with self._state.room_lock(livekit_room(resolved)):
                    if set(self._state.channel_disputes(scope_id=scope_id).get(cid, ())) - {
                        resolved
                    }:
                        raise EngineError(
                            f"conflicting room dispute recorded concurrently for channel {cid}"
                        )
                    if self._synapse.resolve(cid) != resolved:
                        raise EngineError(f"alias changed concurrently for channel {cid}")
                    if self._synapse.creator(resolved) != agent_mxid:
                        raise EngineError(f"creator changed concurrently for room {resolved}")
                    fresh_pol = self._synapse.state(resolved, POLICY)
                    if (
                        not fresh_pol
                        or type(fresh_pol.get("version")) is not int
                        or fresh_pol.get("version") != 1
                        or fresh_pol.get("kind") != expected_kind
                        or fresh_pol.get("channel_id") not in (None, "", cid)
                        or (
                            fresh_pol.get("organisation_id") not in (None, "", scope_id)
                            if scope_id is not None
                            else fresh_pol.get("organisation_id") not in (None, "")
                        )
                    ):
                        raise EngineError(f"policy changed concurrently for room {resolved}")
                    stamped_pol = dict(fresh_pol)
                    stamped_pol["channel_id"] = cid
                    if scope_id is not None:
                        stamped_pol["organisation_id"] = scope_id
                    if stamped_pol != fresh_pol:
                        self._synapse.put_state(resolved, POLICY, stamped_pol)
                        repaired_policies += 1
                    rooms = self._state.channel_rooms(scope_id=scope_id)
                    if rooms.get(cid) != resolved:
                        rooms[cid] = resolved
                        self._state.keep_channel_rooms(rooms, scope_id=scope_id)
                    if had_dispute:
                        self._state.resolve_channel_dispute(
                            cid, resolved_rooms={resolved}, scope_id=scope_id
                        )
                        cleared_disputes += 1
                    repaired_channel_ids.append(cid)
        except (EngineError, OSError) as exc:
            return Outcome(
                "failed",
                "service_unhealthy",
                f"legacy room repair failed during write: {exc}"[:2000],
                {"repaired_channel_ids": repaired_channel_ids},
            )
        except Exception:  # noqa: BLE001 - reported cleanly without traceback
            log.exception("legacy room repair failed unexpectedly")
            return Outcome(
                "failed",
                "internal_error",
                "the agent failed unexpectedly; see the agent log",
                {"repaired_channel_ids": repaired_channel_ids},
            )

        return Outcome(
            "succeeded",
            artefacts={
                "dry_run": dry_run,
                "agent": agent_mxid,
                "verified_channels": len(plan),
                "repaired_policies": repaired_policies,
                "cleared_disputes": cleared_disputes,
                "scopes": scopes_out,
            },
        )
