"""The LiveKit roster guard (ADR-0016, extended by ADR-0018).

A LiveKit grant is a bearer token valid for hours, and deactivating a member does not end the call
they are in. The guard removes from every room each participant whose subject is inactive in the
member set in force, and each one Meet knows as a deactivated user. Room-level access (roles, the
lobby, moderation) stays Meet's: a participant Meet admitted is never second-guessed, and anonymous
guests are Meet's to admit.

An Espace audio room (`kodera-…`, ADR-0018) is checked against the channel set in force instead:
anyone whose Matrix user is not a member of the room's channel, or whose subject is inactive, is
removed, and Meet is not asked. The room-access service runs the same check on every
reconciliation pass; this guard is its 5-minute and on-webhook backstop.

One room's failure does not stop the others: it is counted and logged, and the next run retries it.
"""

import logging
import time
from dataclasses import dataclass, field
from typing import Any

from .channels import native_public, room_members
from .docker_exec import ExecError
from .engines import EngineError, LiveKit, LiveKitUnavailableError, Meet
from .state import MemberSet, State
from .synapse import POLICY, Synapse, livekit_room

log = logging.getLogger("tenant_agent.guard")
_UNSET = object()


@dataclass
class GuardReport:
    rooms: int = 0
    removed: list[tuple[str, str]] = field(default_factory=list)
    failed_rooms: int = 0


class RosterGuard:
    def __init__(
        self, livekit: LiveKit, meet: Meet | None, state: State, synapse: Synapse | None = None
    ) -> None:
        self._livekit, self._meet, self._state, self._synapse = livekit, meet, state, synapse

    def enforce(self, room: str | None = None) -> GuardReport:
        report = GuardReport()
        room_meta: dict[str, tuple[str, str | None, dict[str, Any], bool]] = {}
        closed_owned_lk: set[str] = set()
        pre_epochs = self._state.livekit_dispute_epochs()
        custom_roster_hook = (
            "_audio_roster" in self.__dict__
            or type(self)._audio_roster is not RosterGuard._audio_roster
        )
        if custom_roster_hook:
            cur_pre, _, _, snaps_pre = self._state.roster_snapshots()
            snap_revisions = self._roster_revisions(cur_pre, snaps_pre)
            audio, public_rooms, disputed = self._audio_roster()
            current = self._state.member_set()
        else:
            current, erased, global_fences, snapshots = self._state.roster_snapshots()
            snap_revisions = self._roster_revisions(current, snapshots)
            audio, public_rooms, disputed = self._build_audio_roster(
                current, erased, global_fences, snapshots
            )
            for scope_id, stored, rooms, scope_disputed in snapshots:
                closed_owned_lk.update(
                    livekit_room(r)
                    for r in self._state.closed_owned_rooms(scope_id=scope_id)
                    if r not in scope_disputed and r not in global_fences
                )
                if stored is None:
                    continue
                dedicated = bool(stored.get("dedicated_agent", False))
                for channel in stored.get("channels", []):
                    mx_room = rooms.get(channel["channel_id"])
                    if (
                        channel["kind"] == "audio"
                        and mx_room is not None
                        and mx_room not in scope_disputed
                        and mx_room not in global_fences
                    ):
                        room_meta[livekit_room(mx_room)] = (mx_room, scope_id, channel, dedicated)
        inactive = current.inactive if current else frozenset()
        names = [room] if room else self._livekit.rooms()
        for index, name in enumerate(names):
            report.rooms += 1
            if name in disputed:
                continue
            try:
                identities = [str(p["identity"]) for p in self._livekit.participants(name)]
                if not identities:
                    continue
                if name.startswith("kodera-"):
                    if name in public_rooms:
                        try:
                            allowed = self._public_audio_members(public_rooms[name])
                        except (EngineError, ExecError):
                            log.warning(
                                "roster guard could not read public room %s members; failing closed",
                                name,
                                exc_info=True,
                            )
                            allowed = frozenset()
                            report.failed_rooms += 1
                    else:
                        allowed = audio.get(name, frozenset())
                    ownership_checked = False
                    for identity in identities:
                        user = identity.split("|", 1)[0]
                        is_local_inactive = (
                            self._synapse is None
                            or user.partition(":")[2] == self._synapse.server_name
                        ) and user.split(":")[0][1:] in inactive
                        if user not in allowed or is_local_inactive:
                            if not ownership_checked:
                                if not self._verify_guard_room_ownership(
                                    name,
                                    room_meta,
                                    closed_owned_lk=closed_owned_lk,
                                    allow_unknown=custom_roster_hook,
                                ):
                                    break
                                ownership_checked = True
                            # Hold the per-room lock and member gate across the live fence/revision
                            # check and LiveKit removal so concurrent disputes, channel-set revisions,
                            # and member-set reactivations are strictly serialized.
                            with self._state.room_lock(name), self._state.member_gate():
                                if (
                                    self._state.livekit_dispute_epoch(name)
                                    != pre_epochs.get(name, 0)
                                    or self._is_live_fenced(name)
                                    or self._room_revision_changed(name, snap_revisions)
                                ):
                                    break
                                self._livekit.remove(name, identity)
                            report.removed.append((name, identity))
                    continue
                snap_member_rev = current.revision if current is not None else None
                refused = set(inactive)
                if self._meet is not None:
                    refused |= self._meet.deactivated(identities)
                for identity in identities:
                    if identity in refused:
                        with self._state.member_gate():
                            latest_members = self._state.member_set()
                            if (
                                latest_members.revision if latest_members is not None else None
                            ) != snap_member_rev:
                                break
                            self._livekit.remove(name, identity)
                        report.removed.append((name, identity))
            except LiveKitUnavailableError:
                report.failed_rooms += len(names) - index
                report.rooms += len(names) - index - 1
                log.warning(
                    "livekit did not answer, roster guard stops at room %s", name, exc_info=True
                )
                break
            except (EngineError, ExecError):
                report.failed_rooms += 1
                log.warning("roster guard could not check room %s", name, exc_info=True)
        return report

    @staticmethod
    def _roster_revisions(
        current: MemberSet | None,
        snapshots: list[tuple[str | None, dict[str, Any] | None, dict[str, str], set[str]]],
    ) -> dict[str, tuple[int | None, tuple[tuple[str | None, int | None, str], ...]]]:
        member_rev = current.revision if current is not None else None
        by_lk: dict[str, list[tuple[str | None, int | None, str]]] = {}
        for scope_id, stored, rooms, _ in snapshots:
            ch_rev = int(stored["revision"]) if stored is not None else None
            for cid, mx_room in sorted(rooms.items()):
                by_lk.setdefault(livekit_room(mx_room), []).append((scope_id, ch_rev, cid))
        return {lk: (member_rev, tuple(entries)) for lk, entries in by_lk.items()}

    def _room_revision_changed(
        self,
        lk_name: str,
        snap_revisions: dict[
            str, tuple[int | None, tuple[tuple[str | None, int | None, str], ...]]
        ],
    ) -> bool:
        live_members, _, _, live_snapshots = self._state.roster_snapshots()
        return self._roster_revisions(live_members, live_snapshots).get(
            lk_name
        ) != snap_revisions.get(lk_name)

    def _is_live_fenced(self, lk_name: str) -> bool:
        _, _, global_fences, snapshots = self._state.roster_snapshots()
        if any(livekit_room(r) == lk_name for r in global_fences):
            return True
        return any(livekit_room(r) == lk_name for _, _, _, disp in snapshots for r in disp)

    def _verify_guard_room_ownership(
        self,
        lk_name: str,
        room_meta: dict[str, tuple[str, str | None, dict[str, Any], bool]],
        *,
        closed_owned_lk: set[str] | None = None,
        allow_unknown: bool = False,
    ) -> bool:
        if self._synapse is None:
            return True
        if lk_name not in room_meta:
            return allow_unknown or bool(closed_owned_lk and lk_name in closed_owned_lk)
        mx_room, scope_id, channel, dedicated = room_meta[lk_name]
        if self._synapse.creator(mx_room) != self._synapse.me():
            self._state.hold_channel_dispute(channel["channel_id"], {mx_room}, scope_id=scope_id)
            return False
        policy_state = self._synapse.state(mx_room, POLICY) or {}
        policy_org = policy_state.get("organisation_id")
        legacy_owned = (channel.get("matrix_room_id") == mx_room or dedicated) and policy_org in (
            None,
            "",
        )
        if policy_state.get("channel_id") != channel["channel_id"] or (
            (scope_id and policy_org != scope_id and not legacy_owned)
            or (not scope_id and policy_org not in (None, ""))
        ):
            self._state.hold_channel_dispute(channel["channel_id"], {mx_room}, scope_id=scope_id)
            return False
        return True

    def _excluded_users(
        self,
        stored: dict[str, Any] | None,
        *,
        current: MemberSet | None | object = _UNSET,
        erased: set[str] | None = None,
    ) -> set[str]:
        if self._synapse is None:
            return set()
        member_set = self._state.member_set() if current is _UNSET else current
        raw_banned = (stored or {}).get("banned_subjects", [])
        revoked_subjects = set(raw_banned) if isinstance(raw_banned, list) else set()
        if isinstance(member_set, MemberSet):
            revoked_subjects |= set(member_set.inactive | member_set.erased)
        excluded = {
            u
            for s in revoked_subjects
            if isinstance(s, str) and (u := self._synapse.user_id(s)) is not None
        }
        excluded |= self._state.erased_accounts() if erased is None else erased
        return excluded

    def _public_audio_members(
        self, entry: tuple[str, frozenset[str], frozenset[str]]
    ) -> frozenset[str]:
        if self._synapse is None:
            return frozenset()
        room_id, excluded, guest_users = entry
        membership = self._synapse.members(room_id)
        joined_all = {user for user, m in membership.items() if m == "join"}
        joined_local = {
            user for user in joined_all if user.partition(":")[2] == self._synapse.server_name
        }
        return frozenset((joined_local | (guest_users & joined_all)) - excluded)

    def _build_audio_roster(
        self,
        current: MemberSet | None,
        erased: set[str],
        global_fences: set[str],
        snapshots: list[tuple[str | None, dict[str, Any] | None, dict[str, str], set[str]]],
    ) -> tuple[
        dict[str, frozenset[str]],
        dict[str, tuple[str, frozenset[str], frozenset[str]]],
        set[str],
    ]:
        found: dict[str, frozenset[str]] = {}
        public_rooms: dict[str, tuple[str, frozenset[str], frozenset[str]]] = {}
        disputed_lk_rooms = {livekit_room(room_id) for room_id in global_fences}
        now_ts = time.time()
        for _scope_id, stored, rooms, disputed in snapshots:
            disputed_lk_rooms.update(livekit_room(room_id) for room_id in disputed)
            if stored is None or self._synapse is None:
                continue
            shared_realm = bool(stored.get("shared_realm", False))
            excluded = frozenset(self._excluded_users(stored, current=current, erased=erased))
            everyone = frozenset(stored.get("all_members", []))
            member_users = {u for s in everyone if (u := self._synapse.user_id(s)) is not None}
            self._state.upgrade_pre_r40_room_guests(scope_id=_scope_id)
            observed_by_room = self._state.extract_room_guest_users(stored.get("channels", []))
            if observed_by_room:
                self._state.record_known_room_guest_users(observed_by_room, scope_id=_scope_id)
            observed_scope_guests = self._state.extract_guest_users(stored.get("channels", []))
            if observed_scope_guests:
                self._state.record_known_guest_users(observed_scope_guests, scope_id=_scope_id)
            known_non_members = self._state.known_guest_users(scope_id=_scope_id) - member_users
            for channel in stored.get("channels", []):
                room_id = rooms.get(channel["channel_id"])
                if (
                    channel["kind"] != "audio"
                    or room_id is None
                    or room_id in disputed
                    or room_id in global_fences
                    or channel["archived"]
                ):
                    continue
                lk_name = livekit_room(room_id)
                all_room_guests = frozenset(
                    str(grant["user_id"])
                    for grant in channel.get("guest_grants", [])
                    if grant.get("room_id") == room_id and grant.get("user_id")
                )
                guest_users = frozenset(
                    str(grant["user_id"])
                    for grant in channel.get("guest_grants", [])
                    if grant.get("room_id") == room_id
                    and grant.get("user_id")
                    and isinstance((exp := grant.get("call_expires_at")), int)
                    and not isinstance(exp, bool)
                    and exp > now_ts
                )
                if native_public(channel, self._synapse, shared_realm=shared_realm):
                    public_rooms[lk_name] = (
                        room_id,
                        excluded | ((all_room_guests | known_non_members) - guest_users),
                        guest_users,
                    )
                else:
                    users = (self._synapse.user_id(s) for s in room_members(channel, everyone))
                    found[lk_name] = (
                        frozenset(u for u in users if u is not None) | guest_users
                    ) - excluded
        return found, public_rooms, disputed_lk_rooms

    def _audio_roster(
        self,
    ) -> tuple[
        dict[str, frozenset[str]],
        dict[str, tuple[str, frozenset[str], frozenset[str]]],
        set[str],
    ]:
        current, erased, global_fences, snapshots = self._state.roster_snapshots()
        return self._build_audio_roster(current, erased, global_fences, snapshots)
