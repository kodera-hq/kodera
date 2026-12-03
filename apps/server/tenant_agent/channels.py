"""`engine_set_channel_members` (ADR-0018, agent-api 0.5.0): converge the tenant's Matrix rooms to
the organisation's Espace channels.

For each channel the room exists under its alias, carries its name, topic and
`io.kodera.room.policy`, holds exactly its members, and has the power levels `read_only` asks for.
A member removed from an audio room also leaves its live call. A room made for a channel the set no
longer lists is emptied and archived.

An application runs in two phases, because a removal must close access within seconds of the
admin's click whatever the number of channels. The first takes access away, in every room the agent
has recorded: it reads each room's membership once and kicks whoever the channel no longer holds,
on a small pool of workers, one room per task; it then ends, one room after the other so a LiveKit
that does not answer still costs one call, the live call of each audio room it kicked someone from:
everyone whose Matrix user the channel does not hold leaves (everyone, in an archived channel). The
room is recorded as owing that check before LiveKit is asked, and forgotten once LiveKit has
answered, so a call LiveKit could not end is ended by a later application although no one is left
to kick; an archived channel's call is checked on every pass, so it is never recorded. It then empties and archives the rooms of deleted channels. The pool is there for large
sets (up to `MAX_CHANNELS`, 500): at the pilot's channel counts a sequential pass would do. An
archived channel whose state was not yet applied has its policy and power levels written before its
call is ended: ending the call first would let a member back in until the policy reached the room. The
second phase does the rest, channel by channel: it finds or creates each room, converges its
state, joins whoever is missing and posts the notices. It reuses the membership the first phase
read, less the members kicked. Canonical community rooms with audience `all` and no deny
exceptions use native public joins, restricted by the policy module to local users, and skip
per-user joining. Other rooms remain invitation-only and restore missing members.

The room state last applied whole to a channel's room is fingerprinted in the agent's state: the
digest of the policy, power levels, name and topic the channel asks for, which are all its state
depends on. A channel whose room is recorded and whose fingerprint matches skips its alias, its
creator and its state, and gets only the membership check. A channel that fails, in either phase,
loses its fingerprint, and a stale one is dropped before anything is written. The periodic
re-application is `full` and ignores the fingerprints: it re-reads every room's state and repairs
any drift. Two cases are left to that full pass: a homeserver restored from a backup on its own,
whose rooms went back to older state while the fingerprints still match; and a full pass stopped
by a crash halfway through repairing a room, whose fingerprint still names the state it was
repairing towards.

Each channel converges on its own: one that fails is reported in `failed_channel_ids`, and the
others are applied. A homeserver that does not answer at all ends the pass at once, every channel
left reported failed, so a hung Synapse costs one timeout (at most one call per worker in flight)
and not one per channel; every recorded room of a deleted channel not yet emptied is then reported
not closed, so the command fails and Core retries it. Applying a set twice changes nothing.

A room is recorded in the agent's state as soon as it is created or found, and a room found under a
channel's alias is the channel's only if the agent created it.
"""

import hashlib
import json
import logging
import re
import threading
import time
from collections.abc import Callable, Iterable
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
from functools import partial
from typing import Any

from . import federation
from .engines import EngineError, LiveKit, LiveKitUnavailableError
from .synapse import (
    CONFIDENTIAL_ALGORITHMS,
    OCCUPANCY,
    POLICY,
    Synapse,
    SynapseUnavailableError,
    livekit_room,
)

log = logging.getLogger("tenant_agent.channels")
CHANNEL_KIND = "engine_set_channel_members"
_UUID = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
_SUBJECT = re.compile(r"[\x21-\x7e]{1,255}")
_ROOM_V12_CHARS = frozenset("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-")
_ROOM_DOMAIN_CHARS = frozenset("abcdefghijklmnopqrstuvwxyz0123456789.-")


def _valid_matrix_room_id(room: str) -> bool:
    if not room.startswith("!") or not 2 <= len(room) <= 255:
        return False
    body = room[1:]
    if ":" not in body:
        return all(ch in _ROOM_V12_CHARS for ch in body)
    local, _, domain = body.partition(":")
    if not local or not 1 <= len(domain) <= 253 or ":" in domain:
        return False
    if not all(ch in _ROOM_DOMAIN_CHARS for ch in domain):
        return False
    return not any(ch.isspace() or ord(ch) <= 0x1F or 0x7F <= ord(ch) <= 0x9F for ch in local)


MAX_CHANNELS, MAX_MEMBERS = 500, 10_000
# ESPACE_STRUCTURE.md §12: read-only posting at 20, held by owners and admins; the room-access
# account at 10, below kick, ban, redact and invite (50).
AGENT_LEVEL, MODERATION_LEVEL, POST_LEVEL, OCCUPANCY_LEVEL = 100, 50, 20, 10
# Removals across rooms run on this many workers: Synapse persists each room's events in turn but
# serves different rooms at once. Small, so a pass never floods the tenant's homeserver.
REMOVAL_WORKERS = 4
POWER_LEVELS = "m.room.power_levels"
JOIN_RULES = "m.room.join_rules"


def native_public(channel: dict[str, Any], synapse: Synapse, *, shared_realm: bool = False) -> bool:
    """Only the canonical community's own namespace permits local native joins.

    Shared-realm PME organisations hosted on the community homeserver, any deny override, a
    restricted audience or an archive always enforce invitation-only room access. Customer
    homeservers retain their existing membership convergence.
    """
    return (
        not shared_realm
        and synapse.server_name.startswith("community.")
        and channel["audience"] == "all"
        and not channel["denied"]
        and not channel["archived"]
    )


class RoomOwnershipError(EngineError):
    """The room cannot be attributed to the requested channel and organisation."""


@dataclass(frozen=True)
class ChannelSet:
    revision: int
    channels: tuple[dict[str, Any], ...]
    all_members: frozenset[str] = frozenset()
    banned_subjects: frozenset[str] = frozenset()
    muted_subjects: tuple[tuple[str, str], ...] = ()
    moderation_present: bool = False
    organisation_id: str | None = None
    shared_realm: bool = False
    dedicated_agent: bool = False
    legacy_deleted_channel_ids: tuple[str, ...] = ()


def room_members(channel: dict[str, Any], all_members: frozenset[str]) -> list[str]:
    """Who the room holds: everyone less `denied` (`audience: all`), or its `members`."""
    if channel["audience"] == "all":
        return sorted(all_members - set(channel["denied"]))
    return list(channel["members"])


def _subjects(value: Any) -> bool:
    return (
        isinstance(value, list)
        and all(isinstance(s, str) and _SUBJECT.fullmatch(s) for s in value)
        and len(set(value)) == len(value)
    )


def _confidential_algorithm(value: Any) -> str | None:
    if value is None or value is False:
        return None
    if value is True:
        return "io.kodera.mls.v1"
    if isinstance(value, str) and value in CONFIDENTIAL_ALGORITHMS:
        return value
    raise ValueError("invalid confidential designation")


def parse(payload: dict[str, Any]) -> ChannelSet | None:
    """The set, or None when it breaks the contract: then nothing is touched."""
    revision, channels = payload.get("revision"), payload.get("channels")
    everyone = payload.get("all_members")
    raw_org_id = payload.get("organisation_id")
    if raw_org_id is not None and (
        not isinstance(raw_org_id, str) or not _UUID.fullmatch(raw_org_id)
    ):
        return None
    raw_shared_realm = payload.get("shared_realm", False)
    if type(raw_shared_realm) is not bool:
        return None
    if raw_shared_realm and raw_org_id is None:
        return None
    dedicated_agent = payload.get("dedicated_agent", False)
    if type(dedicated_agent) is not bool or (dedicated_agent and not raw_shared_realm):
        return None
    if not isinstance(revision, int) or isinstance(revision, bool) or revision < 1:
        return None
    if not isinstance(channels, list) or len(channels) > MAX_CHANNELS:
        return None
    if not isinstance(everyone, list) or not _subjects(everyone):
        return None
    legacy_deleted = payload.get("legacy_deleted_channel_ids", [])
    if (
        not isinstance(legacy_deleted, list)
        or len(legacy_deleted) > 50
        or (legacy_deleted and not dedicated_agent)
        or any(not isinstance(c, str) or not _UUID.fullmatch(c) for c in legacy_deleted)
        or len(set(legacy_deleted)) != len(legacy_deleted)
    ):
        return None
    all_members = frozenset(everyone)
    seen, members = set(), len(all_members)
    for channel in channels:
        if not isinstance(channel, dict):
            return None
        channel_id = channel.get("channel_id")
        if not isinstance(channel_id, str) or not _UUID.fullmatch(channel_id) or channel_id in seen:
            return None
        seen.add(channel_id)
        if channel.get("kind") not in ("text", "audio"):
            return None
        name, topic = channel.get("name"), channel.get("topic")
        if not isinstance(name, str) or not 1 <= len(name) <= 100 or not isinstance(topic, str):
            return None
        if not all(
            isinstance(channel.get(k), bool) for k in ("archived", "read_only", "listen_only")
        ):
            return None
        if "matrix_room_id" in channel and (
            not isinstance(channel["matrix_room_id"], str)
            or not _valid_matrix_room_id(channel["matrix_room_id"])
        ):
            return None
        if "allow_member_invites" in channel and type(channel["allow_member_invites"]) is not bool:
            return None
        if "confidential" in channel:
            try:
                confidential_algo = _confidential_algorithm(channel.get("confidential"))
            except ValueError:
                return None
            if confidential_algo is not None and channel.get("kind") != "text":
                return None
        if not all(_subjects(channel.get(k)) for k in ("members", "denied", "exempt")):
            return None
        grants = channel.get("guest_grants", [])
        if (
            not isinstance(grants, list)
            or len(grants) > 200
            or any(
                not isinstance(grant, dict)
                or (set(grant) - {"call_expires_at"}) != {"user_id", "room_id"}
                or (
                    "call_expires_at" in grant
                    and (
                        not isinstance(grant["call_expires_at"], int)
                        or isinstance(grant["call_expires_at"], bool)
                        or grant["call_expires_at"] < 1
                    )
                )
                or not isinstance(grant["user_id"], str)
                or re.fullmatch(r"@[^\s:]{1,255}:[a-z0-9.-]{1,253}", grant["user_id"]) is None
                or not isinstance(grant["room_id"], str)
                or not _valid_matrix_room_id(grant["room_id"])
                for grant in grants
            )
            or len({grant["user_id"] for grant in grants}) != len(grants)
        ):
            return None
        members += len(grants)
        has_speak_exempt = "speak_exempt" in channel
        if has_speak_exempt and (
            channel.get("kind") != "audio" or not _subjects(channel.get("speak_exempt"))
        ):
            return None
        audience = channel.get("audience")
        if audience not in ("all", "listed"):
            return None
        if (audience == "all" and channel["members"]) or (
            audience == "listed" and channel["denied"]
        ):
            return None
        if not set(channel["members"]) | set(channel["denied"]) <= all_members:
            return None
        admitted_subjects = set(room_members(channel, all_members))
        if not set(channel["exempt"]) <= admitted_subjects:
            return None
        if has_speak_exempt and not set(channel["speak_exempt"]) <= admitted_subjects:
            return None
        notices = channel.get("notices")
        if not isinstance(notices, list) or not all(
            isinstance(n, dict)
            and isinstance(n.get("notice_id"), str)
            and _UUID.fullmatch(n["notice_id"])
            and isinstance(n.get("body"), str)
            and 1 <= len(n["body"]) <= 500
            for n in notices
        ):
            return None
        members += (
            len(channel["members"])
            + len(channel["denied"])
            + len(channel["exempt"])
            + (len(channel["speak_exempt"]) if has_speak_exempt else 0)
        )
    if set(legacy_deleted) & seen:
        return None
    if members > MAX_MEMBERS:
        return None
    banned, muted = payload.get("banned_subjects", []), payload.get("muted_subjects", [])
    if (
        not _subjects(banned)
        or not isinstance(muted, list)
        or len(banned) + len(muted) > MAX_MEMBERS
    ):
        return None
    expirations = []
    for item in muted:
        if (
            not isinstance(item, dict)
            or set(item) != {"subject", "expires_at"}
            or not _subjects([item["subject"]])
        ):
            return None
        try:
            from datetime import datetime

            stamp = datetime.fromisoformat(item["expires_at"].replace("Z", "+00:00"))
            if stamp.tzinfo is None:
                return None
        except (ValueError, TypeError, AttributeError):
            return None
        expirations.append((item["subject"], item["expires_at"]))
    if len({subject for subject, _ in expirations}) != len(expirations):
        return None
    return ChannelSet(
        revision,
        tuple(channels),
        all_members,
        frozenset(banned),
        tuple(expirations),
        "banned_subjects" in payload or "muted_subjects" in payload,
        raw_org_id,
        raw_shared_realm,
        dedicated_agent,
        tuple(legacy_deleted),
    )


def power_levels(channel: dict[str, Any], synapse: Synapse, exempt: list[str]) -> dict[str, Any]:
    """Every state change is the agent's; members post at 0 unless the channel is read-only (or
    archived), when only the exempt, at the posting level, may. Reactions stay open in a read-only
    channel. The room-access account writes occupancy and nothing else.

    Rooms are created at room version 12, where the creator (the agent) holds unlimited power and
    must not be listed in `users`: Synapse refuses a power-levels event that names it."""
    users: dict[str, int] = {}
    closed = channel["archived"] or channel["read_only"]
    if closed and not channel["archived"]:
        users.update({user: POST_LEVEL for user in exempt})
    if channel["kind"] == "audio" and synapse.room_access_user:
        users[synapse.room_access_user] = OCCUPANCY_LEVEL
    return {
        "users": users,
        "users_default": 0,
        "events_default": AGENT_LEVEL if channel["archived"] else POST_LEVEL if closed else 0,
        "state_default": AGENT_LEVEL,
        "invite": AGENT_LEVEL,
        "kick": AGENT_LEVEL,
        "ban": AGENT_LEVEL,
        "redact": MODERATION_LEVEL,
        "events": {
            "m.reaction": 0,
            # Deleting one's own earlier messages stays allowed in a read-only channel (§6).
            "m.room.redaction": 0,
            "m.room.encryption": AGENT_LEVEL,
            POLICY: AGENT_LEVEL,
            OCCUPANCY: OCCUPANCY_LEVEL,
        },
        "notifications": {"room": MODERATION_LEVEL},
    }


def policy(
    channel: dict[str, Any],
    exempt: list[str],
    members: frozenset[str],
    speak_exempt: list[str] | None = None,
) -> dict[str, Any]:
    publishers = exempt if speak_exempt is None else speak_exempt
    return {
        "version": 1,
        "channel_id": channel["channel_id"],
        "kind": channel["kind"],
        "read_only": channel["read_only"],
        "audience": channel["audience"],
        "members": sorted(members) if channel["audience"] == "listed" else [],
        "exempt": sorted(exempt),
        "listen_only": channel["listen_only"],
        "may_publish": sorted(publishers) if channel["listen_only"] else [],
        "archived": channel["archived"],
    }


@dataclass
class Applied:
    channels_applied: int = 0
    channel_rooms: dict[str, str] = field(default_factory=dict)
    deleted_channel_rooms: dict[str, str] = field(default_factory=dict)
    checked_deleted_channel_ids: list[str] = field(default_factory=list)
    failed: list[str] = field(default_factory=list)
    notices_posted: int = 0
    removed_from_calls: int = 0
    # Members with no account, and none could be made: joined once they first sign in
    # (`Channels.signed_in`).
    waiting: set[str] = field(default_factory=set)
    not_closed: list[str] = field(default_factory=list)  # deleted channels whose room still holds
    unavailable: bool = False
    livekit_unavailable: bool = False


@dataclass(frozen=True)
class _Wanted:
    """What one channel asks of its room."""

    users: frozenset[str]  # the Matrix users it holds
    state: tuple[
        tuple[str, dict[str, Any]], ...
    ]  # (event type, content): policy, levels, name, topic
    digest: str
    public: bool = False
    federation_servers: tuple[str, ...] = ()
    federation_blocked: bool = False
    banned: frozenset[str] = frozenset()
    confidential: str | None = None
    guest_users: frozenset[str] = frozenset()
    dedicated_agent: bool = False
    known_non_member_guests: frozenset[str] = frozenset()
    room_known_guests: frozenset[str] = frozenset()
    scope_id: str | None = None
    mapped_room: str | None = None

    @property
    def closing(self) -> tuple[tuple[str, dict[str, Any]], ...]:
        """The state that takes access away: the policy and the power levels."""
        return self.state[:2]


class _Owed:
    """The audio rooms owing a call check (see `State.calls_owed`), saved only when they change."""

    def __init__(self, state: Any, *, scope_id: str | None = None) -> None:
        self._state = state
        self._scope_id = scope_id
        self.rooms: set[str] = state.calls_owed(scope_id=scope_id)
        self._saved = set(self.rooms)

    def save(self) -> None:
        if self.rooms != self._saved:
            self._state.keep_calls_owed(self.rooms, scope_id=self._scope_id)
            self._saved = set(self.rooms)


class Channels:
    def __init__(
        self,
        synapse: Synapse,
        livekit: LiveKit,
        state: Any,
        workers: int = REMOVAL_WORKERS,
        *,
        partner_channels: tuple[tuple[str, tuple[str, ...]], ...] = (),
    ) -> None:
        self._synapse, self._livekit, self._state = synapse, livekit, state
        self._workers = max(1, workers)
        self._partner_channels = dict(partner_channels)
        # Who the last application per scope could not join for want of an account. In memory only:
        # the agent re-applies the sets in force when it starts, which finds them again.
        self._waiting_by_scope: dict[str | None, frozenset[str]] = {}
        # This pass's active member users → their realm subjects: the only users joined.
        self._subjects: dict[str, str] = {}
        self._barred: set[str] = set()  # erased accounts, never joined again

    @property
    def waiting(self) -> frozenset[str]:
        if not self._waiting_by_scope:
            return frozenset()
        return frozenset().union(*self._waiting_by_scope.values())

    @waiting.setter
    def waiting(self, users: Iterable[str]) -> None:
        frozen = frozenset(users)
        self._waiting_by_scope = {None: frozen} if frozen else {}

    def scope_waiting(self, scope_id: str | None) -> bool:
        return bool(self._waiting_by_scope.get(scope_id))

    def _accounts_owed(self, channel_set: ChannelSet) -> None:
        """Who `_join` may join, and make an account for (`Synapse.create_account`): a member the
        set names whom the member set in force holds active. Anyone else is never joined nor given
        an account: a subject held inactive (an erased person's included) or released, anyone at
        all while no member set is stored, and an account the erasure ledger holds. Revocation
        wins even against a set that still names the member."""
        synapse = self._synapse
        members = self._state.member_set()
        active = frozenset() if members is None else members.active
        self._subjects = {
            user: subject
            for channel in channel_set.channels
            for subject in room_members(channel, channel_set.all_members)
            if subject in active and (user := synapse.user_id(subject)) is not None
        }
        self._barred = set(self._state.erased_accounts())

    def _join(self, room_id: str, user: str, waiting: set[str]) -> None:
        """Join a member the room lacks. The account is read first: Synapse's admin join joins a
        deactivated account too. A missing one is made first, and the member waits for their
        first sign-in only when none could be made; a deactivated one, a member not held
        active, or one barred, is not joined and does not wait."""
        synapse = self._synapse
        subject = self._subjects.get(user)
        if subject is None or user in self._barred:
            return
        found = synapse.account(user)
        if found is None:
            if not synapse.create_account(user, subject):
                waiting.add(user)
                return
        elif found.get("deactivated"):
            log.warning("not joining %s: the account is deactivated", user)
            return
        if not synapse.join(room_id, user):
            waiting.add(user)

    def apply(self, channel_set: ChannelSet, *, full: bool = False) -> Applied:
        result = Applied()
        scope_id = channel_set.organisation_id
        if channel_set.dedicated_agent and scope_id is not None:
            self._state.migrate_dedicated_channel_scope(scope_id)
            stored = self._state.channel_set(scope_id=scope_id)
            if stored is not None and stored["revision"] > channel_set.revision:
                raise EngineError("a newer migrated channel set must be applied first")
        self._accounts_owed(channel_set)
        rooms = self._state.channel_rooms(scope_id=scope_id)
        channels = channel_set.channels
        wanted = {
            c["channel_id"]: self._wanted(
                c,
                channel_set.all_members,
                channel_set,
                mapped_room=rooms.get(c["channel_id"]),
            )
            for c in channels
        }
        prints = self._state.channel_fingerprints(scope_id=scope_id)
        failed: dict[str, None] = {}  # in order, once each

        def fail(channel_id: str) -> None:
            failed.setdefault(channel_id)
            prints.pop(channel_id, None)

        def applied(channel_id: str) -> dict[str, str] | None:
            room_id = rooms.get(channel_id)
            if room_id is None or channel_id not in wanted:
                return None
            return {"room": room_id, "state": wanted[channel_id].digest}

        # Dropped before anything is written: a pass that stops halfway leaves no fingerprint that
        # names state the room may not hold.
        stale = [c for c, value in prints.items() if value != applied(c)]
        for channel_id in stale:
            del prints[channel_id]
        if stale:
            self._state.keep_channel_fingerprints(prints, scope_id=scope_id)
        written = dict(prints)
        self._state.record_channel_disputes(list(channels), scope_id=scope_id)
        persisted_disputes = self._state.channel_disputes(scope_id=scope_id)
        disputed_rooms = self._state.disputed_rooms(scope_id=scope_id)
        held_queue = self._state.held_deleted_channel_queue(scope_id=scope_id)
        held = set(held_queue)
        room_fenced = {
            c["channel_id"]
            for c in channels
            if rooms.get(c["channel_id"]) in disputed_rooms
            or c.get("matrix_room_id") in disputed_rooms
        }
        fenced_channels = set(persisted_disputes) | held | room_fenced
        for channel in channels:
            channel_id = channel["channel_id"]
            bound = channel.get("matrix_room_id")
            cached = rooms.get(channel_id)
            if bound and cached and cached != bound:
                fail(channel_id)
        owed = _Owed(self._state, scope_id=scope_id)
        all_deleted = sorted(set(rooms) - set(wanted))

        def remove_held(channel_id: str) -> None:
            if channel_id in held:
                held.discard(channel_id)
                held_queue[:] = [cid for cid in held_queue if cid != channel_id]
                self._state.keep_held_deleted_channel_queue(held_queue, scope_id=scope_id)

        def rotate_held(channel_id: str) -> None:
            held.add(channel_id)
            held_queue[:] = [cid for cid in held_queue if cid != channel_id] + [channel_id]
            self._state.keep_held_deleted_channel_queue(held_queue, scope_id=scope_id)

        def fresh(channel_id: str) -> bool:
            return not full and channel_id in prints and channel_id not in fenced_channels

        try:
            synapse = self._synapse
            try:
                keep = {synapse.me()} | (
                    {synapse.room_access_user} if synapse.room_access_user else set()
                )
                legacy_handled: set[str] = set()
                channel_by_id = {c["channel_id"]: c for c in channels}
                pending_deleted_ack = self._state.pending_deleted_channel_rooms(scope_id=scope_id)

                def finalize_deleted_room(
                    cid: str,
                    closed_room: str,
                    close_ep: int,
                    *,
                    record_pending: bool,
                    drop_cached: bool,
                    clear_held_if_clean: bool,
                ) -> None:
                    def _apply_verified() -> None:
                        if record_pending:
                            self._record_pending_deleted_ack(
                                pending_deleted_ack, cid, closed_room, scope_id=scope_id
                            )
                        if drop_cached and rooms.get(cid) == closed_room:
                            rooms.pop(cid, None)
                            owed.rooms.discard(closed_room)
                            prints.pop(cid, None)
                            self._state.keep_channel_rooms(rooms, scope_id=scope_id)
                        if clear_held_if_clean:
                            remaining = set(
                                self._state.channel_disputes(scope_id=scope_id).get(cid, [])
                            ) - {closed_room}
                            if not remaining:
                                remove_held(cid)

                    self._finalize_closed_rooms(
                        cid,
                        {closed_room: close_ep},
                        scope_id=scope_id,
                        on_verified=_apply_verified,
                    )

                def release_sibling_room(
                    cid: str,
                    sib_room: str,
                    sib_ep: int,
                    *,
                    drop_cached: bool = False,
                    replace_cached: str | None = None,
                ) -> None:
                    with self._state.room_lock(livekit_room(sib_room)):
                        if self._state.room_dispute_epoch(sib_room) != sib_ep:
                            raise EngineError(
                                "sibling room was fenced concurrently before dispute release"
                            )
                        if pending_deleted_ack.get(cid) == sib_room:
                            self._state.clear_pending_deleted_channel_room(cid, scope_id=scope_id)
                            pending_deleted_ack.pop(cid, None)
                        if drop_cached and rooms.get(cid) == sib_room:
                            if replace_cached is not None:
                                rooms[cid] = replace_cached
                            else:
                                rooms.pop(cid, None)
                            prints.pop(cid, None)
                            self._state.keep_channel_rooms(rooms, scope_id=scope_id)
                        self._state.resolve_channel_dispute(
                            cid,
                            resolved_rooms={sib_room},
                            keep_unverified=True,
                            scope_id=scope_id,
                        )

                for channel_id in channel_set.legacy_deleted_channel_ids:
                    legacy_handled.add(channel_id)
                    room_id: str | None = None
                    try:
                        pending_room = pending_deleted_ack.get(channel_id)
                        if pending_room is not None:
                            resolved_legacy = synapse.resolve(channel_id)
                            with self._state.room_lock(livekit_room(pending_room)):
                                pending_disputed = pending_room in self._state.disputed_rooms(
                                    scope_id=scope_id
                                ) or pending_room in self._state.channel_disputes(
                                    scope_id=scope_id
                                ).get(channel_id, [])
                                can_fast_replay = (
                                    not pending_disputed
                                    and pending_room
                                    in self._state.closed_owned_rooms(scope_id=scope_id)
                                )
                                has_other_disputes = False
                                if can_fast_replay:
                                    if rooms.get(channel_id) == pending_room:
                                        rooms.pop(channel_id, None)
                                        owed.rooms.discard(pending_room)
                                        prints.pop(channel_id, None)
                                        self._state.keep_channel_rooms(rooms, scope_id=scope_id)
                                    has_other_disputes = bool(
                                        self._state.channel_disputes(scope_id=scope_id).get(
                                            channel_id
                                        )
                                    )
                                    if (
                                        not (resolved_legacy and resolved_legacy != pending_room)
                                        and not has_other_disputes
                                    ):
                                        remove_held(channel_id)
                            if can_fast_replay:
                                if resolved_legacy and resolved_legacy != pending_room:
                                    self._state.hold_channel_dispute(
                                        channel_id,
                                        {resolved_legacy},
                                        scope_id=scope_id,
                                    )
                                    rotate_held(channel_id)
                                elif has_other_disputes:
                                    rotate_held(channel_id)
                                result.deleted_channel_rooms[channel_id] = pending_room
                                continue
                            room_id = pending_room
                            alias_conflict_pending = (
                                resolved_legacy is not None and resolved_legacy != pending_room
                            )
                            if alias_conflict_pending and resolved_legacy is not None:
                                self._state.hold_channel_dispute(
                                    channel_id,
                                    {pending_room, resolved_legacy},
                                    scope_id=scope_id,
                                )
                            try:
                                pending_ep = self._state.room_dispute_epoch(pending_room)
                                kind_pending = self._classify_disputed_candidate_room(
                                    pending_room,
                                    channel_id,
                                    channel_by_id,
                                    rooms,
                                    scope_id=scope_id,
                                    dedicated_agent=True,
                                    active_alias_room=resolved_legacy,
                                )
                                if kind_pending == "sibling":
                                    release_sibling_room(
                                        channel_id,
                                        pending_room,
                                        pending_ep,
                                        drop_cached=True,
                                    )
                                    if resolved_legacy and resolved_legacy != pending_room:
                                        self._state.hold_channel_dispute(
                                            channel_id,
                                            {resolved_legacy},
                                            scope_id=scope_id,
                                        )
                                        rotate_held(channel_id)
                                    else:
                                        with self._state.room_lock(livekit_room(pending_room)):
                                            if not self._state.channel_disputes(
                                                scope_id=scope_id
                                            ).get(channel_id):
                                                remove_held(channel_id)
                                            else:
                                                rotate_held(channel_id)
                                    result.checked_deleted_channel_ids.append(channel_id)
                                    continue
                                close_ep = self._close(
                                    pending_room,
                                    keep,
                                    result,
                                    channel_id=channel_id,
                                    scope_id=scope_id,
                                    dedicated_agent=True,
                                )
                            except RoomOwnershipError:
                                self._state.clear_pending_deleted_channel_room(
                                    channel_id, scope_id=scope_id
                                )
                                pending_deleted_ack.pop(channel_id, None)
                                if resolved_legacy and resolved_legacy != pending_room:
                                    self._state.hold_channel_dispute(
                                        channel_id,
                                        {pending_room, resolved_legacy},
                                        scope_id=scope_id,
                                    )
                                raise
                            finalize_deleted_room(
                                channel_id,
                                pending_room,
                                close_ep,
                                record_pending=True,
                                drop_cached=True,
                                clear_held_if_clean=not alias_conflict_pending,
                            )
                            if alias_conflict_pending and resolved_legacy is not None:
                                self._state.hold_channel_dispute(
                                    channel_id,
                                    {resolved_legacy},
                                    scope_id=scope_id,
                                )
                                rotate_held(channel_id)
                            elif self._state.channel_disputes(scope_id=scope_id).get(channel_id):
                                rotate_held(channel_id)
                            result.deleted_channel_rooms[channel_id] = pending_room
                            continue
                        resolved_legacy = synapse.resolve(channel_id)
                        cached_legacy = rooms.get(channel_id)
                        room_id = resolved_legacy or cached_legacy
                        if room_id is None:
                            disputed_candidates = self._state.channel_disputes(
                                scope_id=scope_id
                            ).get(channel_id, [])
                            if not disputed_candidates:
                                remove_held(channel_id)
                                result.checked_deleted_channel_ids.append(channel_id)
                                continue
                            closed_from_dispute: str | None = None
                            unresolved_cands: set[str] = set()
                            for cand_room in sorted(disputed_candidates):
                                try:
                                    cand_ep = self._state.room_dispute_epoch(cand_room)
                                    cand_kind = self._classify_disputed_candidate_room(
                                        cand_room,
                                        channel_id,
                                        channel_by_id,
                                        rooms,
                                        scope_id=scope_id,
                                        dedicated_agent=True,
                                        active_alias_room=resolved_legacy,
                                    )
                                    if cand_kind == "sibling":
                                        release_sibling_room(channel_id, cand_room, cand_ep)
                                        continue
                                    close_ep = self._close(
                                        cand_room,
                                        keep,
                                        result,
                                        channel_id=channel_id,
                                        scope_id=scope_id,
                                        dedicated_agent=True,
                                    )
                                    finalize_deleted_room(
                                        channel_id,
                                        cand_room,
                                        close_ep,
                                        record_pending=True,
                                        drop_cached=False,
                                        clear_held_if_clean=False,
                                    )
                                    closed_from_dispute = cand_room
                                except RoomOwnershipError:
                                    unresolved_cands.add(cand_room)
                            if unresolved_cands:
                                self._state.hold_channel_dispute(
                                    channel_id, unresolved_cands, scope_id=scope_id
                                )
                                rotate_held(channel_id)
                            else:
                                with self._state.lock_rooms(disputed_candidates):
                                    if not self._state.channel_disputes(scope_id=scope_id).get(
                                        channel_id
                                    ):
                                        remove_held(channel_id)
                                    else:
                                        rotate_held(channel_id)
                            if closed_from_dispute is not None:
                                result.deleted_channel_rooms[channel_id] = closed_from_dispute
                            else:
                                result.checked_deleted_channel_ids.append(channel_id)
                            continue
                        if cached_legacy and resolved_legacy and cached_legacy != resolved_legacy:
                            cached_sib_ep = self._state.room_dispute_epoch(cached_legacy)
                            cached_is_sibling = False
                            try:
                                cached_is_sibling = (
                                    self._classify_disputed_candidate_room(
                                        cached_legacy,
                                        channel_id,
                                        channel_by_id,
                                        rooms,
                                        scope_id=scope_id,
                                        dedicated_agent=True,
                                        active_alias_room=resolved_legacy,
                                    )
                                    == "sibling"
                                )
                            except RoomOwnershipError:
                                cached_is_sibling = False
                            if cached_is_sibling:
                                release_sibling_room(
                                    channel_id,
                                    cached_legacy,
                                    cached_sib_ep,
                                    drop_cached=True,
                                    replace_cached=resolved_legacy,
                                )
                                cached_legacy = None
                                room_id = resolved_legacy
                            else:
                                self._state.hold_channel_dispute(
                                    channel_id,
                                    {cached_legacy, resolved_legacy},
                                    scope_id=scope_id,
                                )
                                rotate_held(channel_id)
                                closed_legacy = False
                                try:
                                    close_ep = self._close(
                                        cached_legacy,
                                        keep,
                                        result,
                                        channel_id=channel_id,
                                        scope_id=scope_id,
                                        dedicated_agent=True,
                                    )
                                    finalize_deleted_room(
                                        channel_id,
                                        cached_legacy,
                                        close_ep,
                                        record_pending=True,
                                        drop_cached=True,
                                        clear_held_if_clean=False,
                                    )
                                    self._state.hold_channel_dispute(
                                        channel_id,
                                        {resolved_legacy},
                                        scope_id=scope_id,
                                    )
                                    closed_legacy = True
                                except RoomOwnershipError:
                                    pass
                                rotate_held(channel_id)
                                if closed_legacy:
                                    result.deleted_channel_rooms[channel_id] = cached_legacy
                                else:
                                    result.checked_deleted_channel_ids.append(channel_id)
                                continue
                        legacy_room_ep = self._state.room_dispute_epoch(room_id)
                        if (
                            self._classify_disputed_candidate_room(
                                room_id,
                                channel_id,
                                channel_by_id,
                                rooms,
                                scope_id=scope_id,
                                dedicated_agent=True,
                                active_alias_room=resolved_legacy,
                            )
                            == "sibling"
                        ):
                            release_sibling_room(
                                channel_id, room_id, legacy_room_ep, drop_cached=True
                            )
                            with self._state.room_lock(livekit_room(room_id)):
                                if not self._state.channel_disputes(scope_id=scope_id).get(
                                    channel_id
                                ):
                                    remove_held(channel_id)
                                else:
                                    rotate_held(channel_id)
                            result.checked_deleted_channel_ids.append(channel_id)
                            continue
                        close_ep = self._close(
                            room_id,
                            keep,
                            result,
                            channel_id=channel_id,
                            scope_id=scope_id,
                            dedicated_agent=True,
                        )
                        finalize_deleted_room(
                            channel_id,
                            room_id,
                            close_ep,
                            record_pending=True,
                            drop_cached=True,
                            clear_held_if_clean=True,
                        )
                        if self._state.channel_disputes(scope_id=scope_id).get(channel_id):
                            rotate_held(channel_id)
                        result.deleted_channel_rooms[channel_id] = room_id
                    except SynapseUnavailableError:
                        raise
                    except RoomOwnershipError:
                        # An unowned legacy alias is an ownership hold, not a live
                        # convergence failure. Fence the room before persisting the hold.
                        self._state.hold_channel_dispute(
                            channel_id,
                            {room for room in (room_id, rooms.get(channel_id)) if room},
                            scope_id=scope_id,
                        )
                        rotate_held(channel_id)
                        result.checked_deleted_channel_ids.append(channel_id)
                    except EngineError:
                        if channel_id in held:
                            rotate_held(channel_id)
                        result.not_closed.append(channel_id)
                post_legacy_disputed = self._state.disputed_rooms(scope_id=scope_id)
                post_legacy_bindings = self._state.channel_disputes(scope_id=scope_id)
                for channel in channels:
                    cid = channel["channel_id"]
                    bound = channel.get("matrix_room_id")
                    cached = rooms.get(cid)
                    if (
                        cid in post_legacy_bindings
                        or cached in post_legacy_disputed
                        or bound in post_legacy_disputed
                    ):
                        fenced_channels.add(cid)
                seen, phase1_epochs = self._remove(
                    tuple(
                        c
                        for c in channels
                        if c["channel_id"] not in failed and c["channel_id"] not in fenced_channels
                    ),
                    wanted,
                    rooms,
                    keep,
                    fresh,
                    fail,
                    owed,
                    result,
                    scope_id=scope_id,
                )
            except SynapseUnavailableError:
                for channel in channels:
                    fail(channel["channel_id"])
                raise
            deleted_set = set(all_deleted) - legacy_handled
            unheld_deleted = [c for c in all_deleted if c in deleted_set and c not in held]
            queued_held = [c for c in held_queue if c in deleted_set]
            extra_held = [
                c for c in all_deleted if c in deleted_set and c in held and c not in queued_held
            ]
            deleted = unheld_deleted + (queued_held + extra_held)[:50]
            deleted_handled: set[str] = set()
            for channel_id in deleted:
                deleted_handled.add(channel_id)
                resolved_alias: str | None = None
                try:
                    resolved_alias = synapse.resolve(channel_id)
                    closed = rooms[channel_id]
                    closed_sib_ep = self._state.room_dispute_epoch(closed)
                    closed_is_sibling = False
                    try:
                        closed_is_sibling = (
                            self._classify_disputed_candidate_room(
                                closed,
                                channel_id,
                                channel_by_id,
                                rooms,
                                scope_id=scope_id,
                                dedicated_agent=channel_set.dedicated_agent,
                                active_alias_room=resolved_alias,
                            )
                            == "sibling"
                        )
                    except RoomOwnershipError:
                        closed_is_sibling = False
                    if closed_is_sibling:
                        release_sibling_room(
                            channel_id,
                            closed,
                            closed_sib_ep,
                            drop_cached=True,
                            replace_cached=resolved_alias,
                        )
                        if resolved_alias is None:
                            with self._state.room_lock(livekit_room(closed)):
                                if not self._state.channel_disputes(scope_id=scope_id).get(
                                    channel_id
                                ):
                                    remove_held(channel_id)
                                else:
                                    rotate_held(channel_id)
                            continue
                        closed = resolved_alias
                        alias_conflict = False
                    else:
                        alias_conflict = resolved_alias is not None and resolved_alias != closed
                    if alias_conflict and resolved_alias is not None:
                        self._state.hold_channel_dispute(
                            channel_id,
                            {closed, resolved_alias},
                            scope_id=scope_id,
                        )
                    close_ep = self._close(
                        closed,
                        keep,
                        result,
                        channel_id=channel_id,
                        scope_id=scope_id,
                        dedicated_agent=channel_set.dedicated_agent,
                    )
                    finalize_deleted_room(
                        channel_id,
                        closed,
                        close_ep,
                        record_pending=channel_set.dedicated_agent,
                        drop_cached=True,
                        clear_held_if_clean=not alias_conflict,
                    )
                    if alias_conflict and resolved_alias is not None:
                        self._state.hold_channel_dispute(
                            channel_id, {resolved_alias}, scope_id=scope_id
                        )
                        if channel_set.dedicated_agent:
                            rotate_held(channel_id)
                        else:
                            result.not_closed.append(channel_id)
                    elif self._state.channel_disputes(scope_id=scope_id).get(channel_id):
                        rotate_held(channel_id)
                except SynapseUnavailableError:
                    for channel in channels:
                        fail(channel["channel_id"])
                    raise
                except RoomOwnershipError:
                    # Fence in every scope so RosterGuard never evicts participants from an unowned room.
                    self._state.hold_channel_dispute(
                        channel_id,
                        {room for room in (rooms.get(channel_id), resolved_alias) if room},
                        scope_id=scope_id,
                    )
                    if channel_set.dedicated_agent:
                        # Rotate to the tail so >50 held channels advance fairly across passes,
                        # and never append to checked_deleted_channel_ids (bounded to Core's <=50 batch).
                        rotate_held(channel_id)
                    else:
                        result.not_closed.append(channel_id)
                except EngineError:
                    log.warning(
                        "the room of deleted channel %s was not emptied", channel_id, exc_info=True
                    )
                    if channel_id in held:
                        rotate_held(channel_id)
                    # Kept, so the next application tries again; reported as a failure.
                    result.not_closed.append(channel_id)
            current_disputes = self._state.channel_disputes(scope_id=scope_id)
            for cid in sorted(current_disputes):
                if (
                    cid not in held
                    and cid not in rooms
                    and cid not in wanted
                    and cid not in legacy_handled
                    and cid not in deleted_handled
                ):
                    rotate_held(cid)
            orphan_held = [
                cid
                for cid in list(held_queue)
                if cid not in rooms
                and cid not in wanted
                and cid not in legacy_handled
                and cid not in deleted_handled
            ][:50]
            for channel_id in orphan_held:
                orphan_room: str | None = None
                try:
                    orphan_room = synapse.resolve(channel_id)
                    candidate_rooms = set(current_disputes.get(channel_id, [])) | (
                        {orphan_room} if orphan_room else set()
                    )
                    unresolved_for_orphan: set[str] = set()
                    engine_failed_for_orphan = False
                    for cand_room in sorted(candidate_rooms):
                        try:
                            cand_ep = self._state.room_dispute_epoch(cand_room)
                            cand_kind = self._classify_disputed_candidate_room(
                                cand_room,
                                channel_id,
                                channel_by_id,
                                rooms,
                                scope_id=scope_id,
                                dedicated_agent=channel_set.dedicated_agent,
                                active_alias_room=orphan_room,
                            )
                            if cand_kind == "sibling":
                                # Stale cross-binding onto a live sibling channel's owned room:
                                # release the orphan's claim without closing the live sibling's room.
                                release_sibling_room(channel_id, cand_room, cand_ep)
                                continue
                            close_ep = self._close(
                                cand_room,
                                keep,
                                result,
                                channel_id=channel_id,
                                scope_id=scope_id,
                                dedicated_agent=channel_set.dedicated_agent,
                            )
                            finalize_deleted_room(
                                channel_id,
                                cand_room,
                                close_ep,
                                record_pending=channel_set.dedicated_agent,
                                drop_cached=False,
                                clear_held_if_clean=False,
                            )
                        except SynapseUnavailableError:
                            raise
                        except RoomOwnershipError:
                            unresolved_for_orphan.add(cand_room)
                        except EngineError:
                            engine_failed_for_orphan = True
                    if unresolved_for_orphan:
                        self._state.hold_channel_dispute(
                            channel_id, unresolved_for_orphan, scope_id=scope_id
                        )
                        rotate_held(channel_id)
                    if engine_failed_for_orphan:
                        rotate_held(channel_id)
                        result.not_closed.append(channel_id)
                    elif not unresolved_for_orphan:
                        with self._state.lock_rooms(candidate_rooms):
                            if not candidate_rooms:
                                self._state.resolve_channel_dispute(
                                    channel_id,
                                    resolved_rooms=set(),
                                    keep_unverified=True,
                                    scope_id=scope_id,
                                )
                            if not self._state.channel_disputes(scope_id=scope_id).get(channel_id):
                                remove_held(channel_id)
                            else:
                                rotate_held(channel_id)
                except SynapseUnavailableError:
                    for channel in channels:
                        fail(channel["channel_id"])
                    raise
                except EngineError:
                    rotate_held(channel_id)
                    result.not_closed.append(channel_id)
            phase2_disputed = self._state.disputed_rooms(scope_id=scope_id)
            phase2_bindings = self._state.channel_disputes(scope_id=scope_id)
            for channel in channels:
                cid = channel["channel_id"]
                bound = channel.get("matrix_room_id")
                cached = rooms.get(cid)
                if cid in phase2_bindings or cached in phase2_disputed or bound in phase2_disputed:
                    fenced_channels.add(cid)
                    if (cid in phase2_bindings or cached in phase2_disputed) and not (
                        bound and cached in (None, bound)
                    ):
                        fail(cid)
            for index, channel in enumerate(channels):
                channel_id = channel["channel_id"]
                if channel_id in failed:
                    continue
                try:
                    room_id, conv_epoch = self._converge(
                        channel,
                        wanted[channel_id],
                        rooms,
                        seen,
                        keep,
                        fresh(channel_id),
                        owed,
                        result,
                        channel_set if channel_set.moderation_present else None,
                        scope_id=scope_id,
                        fenced=channel_id in fenced_channels,
                        initial_verified_epoch=phase1_epochs.get(channel_id),
                    )
                except SynapseUnavailableError:
                    for left in channels[index:]:
                        fail(left["channel_id"])
                    raise
                except RoomOwnershipError:
                    log.warning(
                        "channel %s failed ownership verification", channel_id, exc_info=True
                    )
                    fenced_set = {
                        r for r in (rooms.get(channel_id), channel.get("matrix_room_id")) if r
                    }
                    if fenced_set:
                        self._state.hold_channel_dispute(channel_id, fenced_set, scope_id=scope_id)
                    fail(channel_id)
                    continue
                except EngineError:
                    log.warning("channel %s did not converge", channel_id, exc_info=True)
                    fail(channel_id)
                    continue
                if channel_id not in failed:
                    with self._state.room_lock(livekit_room(room_id)):
                        if conv_epoch is not None:
                            if self._state.room_dispute_epoch(room_id) != conv_epoch:
                                fail(channel_id)
                                continue
                            remove_held(channel_id)
                            if (
                                channel_id in fenced_channels
                                or channel.get("matrix_room_id") == room_id
                            ):
                                self._state.resolve_channel_dispute(
                                    channel_id, resolved_rooms={room_id}, scope_id=scope_id
                                )
                        else:
                            if room_id in self._state.disputed_rooms(
                                scope_id=scope_id
                            ) or channel_id in self._state.channel_disputes(scope_id=scope_id):
                                fail(channel_id)
                                continue
                            remove_held(channel_id)
                    result.channels_applied += 1
                    result.channel_rooms[channel_id] = room_id
                    prints[channel_id] = {"room": room_id, "state": wanted[channel_id].digest}
        except SynapseUnavailableError as exc:
            result.unavailable = True
            log.warning("synapse did not answer, the pass ends here: %s", exc)
            # Wherever the pass stopped, a deleted channel's room still recorded still holds its
            # members: reported, so the command fails and Core retries it.
            result.not_closed.extend(
                c
                for c in all_deleted
                if c in rooms and c not in held and c not in result.not_closed
            )
        result.failed = list(failed)
        # A pass that stopped early did not reach every channel: whoever was waiting still is.
        prev_waiting = self._waiting_by_scope.get(scope_id, frozenset())
        next_waiting = frozenset(
            result.waiting | (prev_waiting if result.unavailable else frozenset())
        )
        if next_waiting:
            self._waiting_by_scope[scope_id] = next_waiting
        else:
            self._waiting_by_scope.pop(scope_id, None)
        if not result.unavailable and not failed:
            owed.rooms &= set(rooms.values())  # a room no longer recorded owes nothing
        self._state.keep_channel_rooms(rooms, scope_id=scope_id)
        if prints != written:
            self._state.keep_channel_fingerprints(prints, scope_id=scope_id)
        owed.save()
        return result

    def _moderate_room(
        self,
        room_id: str,
        channel_set: ChannelSet,
        *,
        mapped_room: str | None = None,
        scope_id: str | None = None,
        verified_epoch: int | None = None,
    ) -> None:
        wanted = {
            u
            for subject in channel_set.banned_subjects
            if (u := self._synapse.user_id(subject)) is not None
        }
        # Only bans carrying our fixed reason are reversed. Human/operator bans are preserved.
        everyone, owned = self._synapse.moderation_bans(room_id)
        for user in sorted(wanted - everyone):
            self._fenced_room_op(
                room_id,
                partial(self._synapse.ban, room_id, user),
                mapped_room=mapped_room,
                scope_id=scope_id,
                verified_epoch=verified_epoch,
            )
        for user in sorted(owned - wanted):
            self._fenced_room_op(
                room_id,
                partial(self._synapse.unban, room_id, user),
                mapped_room=mapped_room,
                scope_id=scope_id,
                verified_epoch=verified_epoch,
            )

    def signed_in(self) -> bool:
        """Whether someone the last application was waiting for has an account now: they signed in
        to Espace, and applying the set again joins them. One paged admin read; nothing when no one
        is waiting."""
        return bool(self.waiting) and not self.waiting.isdisjoint(self._synapse.active_users())

    def _wanted(
        self,
        channel: dict[str, Any],
        all_members: frozenset[str],
        moderation: ChannelSet | None = None,
        *,
        mapped_room: str | None = None,
    ) -> _Wanted:
        synapse = self._synapse
        scope_id = moderation.organisation_id if moderation is not None else None
        member_users = frozenset(
            u for s in room_members(channel, all_members) if (u := synapse.user_id(s)) is not None
        )
        all_member_users = frozenset(
            u for s in all_members if (u := synapse.user_id(s)) is not None
        )
        if mapped_room is None:
            mapped_room = self._state.channel_rooms(scope_id=scope_id).get(channel["channel_id"])
        self._state.upgrade_pre_r40_room_guests(scope_id=scope_id)
        observed_by_room = self._state.extract_room_guest_users([channel])
        if observed_by_room:
            self._state.record_known_room_guest_users(observed_by_room, scope_id=scope_id)
        observed_guests = {
            str(grant["user_id"])
            for grant in channel.get("guest_grants", [])
            if grant.get("user_id")
        }
        if observed_guests:
            self._state.record_known_guest_users(observed_guests, scope_id=scope_id)
        known_non_member_guests = (
            frozenset(self._state.known_guest_users(scope_id=scope_id)) - all_member_users
        )
        guest_users: frozenset[str] = frozenset(
            str(grant["user_id"])
            for grant in channel.get("guest_grants", [])
            if grant["room_id"] == mapped_room
        )
        users: frozenset[str] = member_users | guest_users
        banned_users: frozenset[str] = frozenset()
        if moderation is not None:
            banned_users = frozenset(
                u
                for subject in moderation.banned_subjects
                if (u := synapse.user_id(subject)) is not None
            )
            users = users - banned_users
        exempt = sorted(
            u for s in channel["exempt"] if (u := synapse.user_id(s)) is not None and u in users
        )
        raw_speak_exempt = (
            channel["speak_exempt"]
            if "speak_exempt" in channel
            else (
                channel["exempt"] if channel["kind"] == "audio" and not channel["read_only"] else []
            )
        )
        speak_exempt = sorted(
            u for s in raw_speak_exempt if (u := synapse.user_id(s)) is not None and u in users
        )
        confidential = _confidential_algorithm(channel.get("confidential"))
        requested = self._partner_channels.get(channel["channel_id"], ())
        partners = requested if (federation.eligible(channel) and confidential is None) else ()
        blocked = bool(requested and not partners)
        is_shared_realm = bool(moderation and moderation.shared_realm)
        public = (
            native_public(
                channel,
                synapse,
                shared_realm=is_shared_realm,
            )
            and not requested
            and confidential is None
        )
        member_invites = (
            channel.get("allow_member_invites", bool(partners))
            and confidential is None
            and not channel["archived"]
        )
        governance = policy(channel, exempt, users, speak_exempt=speak_exempt)
        if moderation is not None and moderation.organisation_id:
            governance["organisation_id"] = moderation.organisation_id
        governance.update(
            local_only=not bool(partners),
            allow_member_invites=bool(partners) or member_invites,
            allow_federated_invites=bool(partners),
            federation_servers=list(partners),
        )
        if partners or is_shared_realm:
            governance["local_members"] = sorted(users)
        if moderation is not None and moderation.moderation_present:
            governance["banned"] = sorted(
                u
                for subject in moderation.banned_subjects
                if (u := synapse.user_id(subject)) is not None
            )
            governance["muted_until"] = {
                u: expires
                for subject, expires in moderation.muted_subjects
                if (u := synapse.user_id(subject)) is not None
            }
        if public:
            governance["local_only"] = True
        levels = power_levels(channel, synapse, exempt)
        # Keep the bounded partner policy shape while the power level fences new invitations.
        if member_invites:
            levels["invite"] = 0
        state = (
            (POLICY, governance),
            (POWER_LEVELS, levels),
            ("m.room.name", {"name": channel["name"]}),
            ("m.room.topic", {"topic": channel["topic"]}),
            (JOIN_RULES, {"join_rule": "public" if public else "invite"}),
            ("m.room.server_acl", federation.acl(synapse.server_name, partners)),
        )
        now_ts = time.time()
        eligible_call_guests = (
            frozenset(
                str(grant["user_id"])
                for grant in channel.get("guest_grants", [])
                if grant["room_id"] == mapped_room
                and isinstance((exp := grant.get("call_expires_at")), int)
                and not isinstance(exp, bool)
                and exp > now_ts
            )
            - banned_users
        )
        room_known_guests = (
            frozenset(
                self._state.known_guest_users_for_room(
                    mapped_room, channel_id=channel["channel_id"], scope_id=scope_id
                )
            )
            if mapped_room
            else frozenset()
        )
        digest_input: object = state if confidential is None else (state, confidential)
        if guest_users:
            guest_digest = sorted(
                (
                    str(grant["user_id"]),
                    int(exp)
                    if str(grant["user_id"]) in eligible_call_guests
                    and isinstance((exp := grant.get("call_expires_at")), int)
                    and not isinstance(exp, bool)
                    else 0,
                )
                for grant in channel.get("guest_grants", [])
                if grant["room_id"] == mapped_room
            )
            digest_input = (digest_input, guest_digest)
        digest = hashlib.sha256(json.dumps(digest_input, sort_keys=True).encode()).hexdigest()
        return _Wanted(
            users,
            state,
            digest,
            public,
            partners,
            blocked,
            banned_users,
            confidential,
            guest_users,
            bool(moderation and moderation.dedicated_agent),
            known_non_member_guests,
            room_known_guests,
            scope_id,
            mapped_room,
        )

    # -- phase 1: take access away -----------------------------------------------------------

    def _remove(
        self,
        channels: tuple[dict[str, Any], ...],
        wanted: dict[str, _Wanted],
        rooms: dict[str, str],
        keep: set[str],
        fresh: Callable[[str], bool],
        fail: Callable[[str], None],
        owed: _Owed,
        result: Applied,
        *,
        scope_id: str | None = None,
    ) -> tuple[dict[str, set[str]], dict[str, int | None]]:
        """Kick, in every recorded room, whoever its channel no longer holds, then end the calls
        owed. Returns (room id → who the room holds now, channel id → verified epoch or None)."""
        tasks = [c for c in channels if c["channel_id"] in rooms]
        seen: dict[str, set[str]] = {}
        joined_by_room: dict[str, set[str]] = {}
        recheck_by_room: dict[str, bool] = {}
        removed: dict[str, list[str]] = {}
        verified_epochs: dict[str, int | None] = {}
        clear_failed: set[str] = set()
        if not tasks:
            return seen, verified_epochs
        stop = threading.Event()
        unavailable: SynapseUnavailableError | None = None
        with ThreadPoolExecutor(max_workers=min(self._workers, len(tasks))) as pool:
            futures = [
                (
                    channel,
                    pool.submit(
                        self._clear,
                        channel,
                        rooms[channel["channel_id"]],
                        wanted[channel["channel_id"]],
                        keep,
                        not fresh(channel["channel_id"]),
                        stop,
                        scope_id=scope_id,
                        room_owed=rooms[channel["channel_id"]] in owed.rooms,
                    ),
                )
                for channel in tasks
            ]
            for channel, future in futures:
                cid = channel["channel_id"]
                room_id = rooms[cid]
                try:
                    (
                        seen[room_id],
                        joined_by_room[room_id],
                        removed[room_id],
                        verified_epochs[cid],
                        recheck_by_room[room_id],
                    ) = future.result()
                except SynapseUnavailableError as exc:
                    unavailable = unavailable or exc
                except RoomOwnershipError:
                    log.warning(
                        "the removals of channel %s failed room ownership verification",
                        cid,
                        exc_info=True,
                    )
                    self._state.hold_channel_dispute(
                        cid,
                        {r for r in (room_id, channel.get("matrix_room_id")) if r},
                        scope_id=scope_id,
                    )
                    clear_failed.add(cid)
                    fail(cid)
                except EngineError:
                    log.warning(
                        "the removals of channel %s did not converge",
                        cid,
                        exc_info=True,
                    )
                    clear_failed.add(cid)
                    fail(cid)
        if unavailable is not None:
            raise unavailable
        audio = [c for c in tasks if c["kind"] == "audio" and c["channel_id"] not in clear_failed]
        # Saved before LiveKit is asked: a call it cannot end now is ended by a later pass. An
        # archived channel's call is checked on every pass anyway, so it is not recorded.
        owed.rooms |= {
            rooms[c["channel_id"]]
            for c in audio
            if removed.get(rooms[c["channel_id"]])
            or recheck_by_room.get(rooms[c["channel_id"]], False)
        }
        owed.save()
        for channel in audio:
            room_id = rooms[channel["channel_id"]]
            if room_id not in owed.rooms and not channel["archived"]:
                continue
            try:
                ver_ep = verified_epochs.get(channel["channel_id"])
                if (ver_ep is not None and self._state.room_dispute_epoch(room_id) != ver_ep) or (
                    room_id in self._state.disputed_rooms(scope_id=scope_id)
                    and channel.get("matrix_room_id") != room_id
                ):
                    raise EngineError("room was fenced concurrently before call removal")
                result.removed_from_calls += self._end_calls(
                    room_id,
                    self._admitted(
                        channel,
                        wanted[channel["channel_id"]],
                        seen.get(room_id),
                        joined=joined_by_room.get(room_id),
                    ),
                    result,
                    check_fence=True,
                    mapped_room=channel.get("matrix_room_id"),
                    scope_id=scope_id,
                    verified_epoch=ver_ep,
                )
                owed.rooms.discard(room_id)
            except EngineError:
                log.warning("channel %s's call was not ended", channel["channel_id"], exc_info=True)
                fail(channel["channel_id"])
        return seen, verified_epochs

    @staticmethod
    def _admitted(
        channel: dict[str, Any],
        wanted: _Wanted,
        present: set[str] | None = None,
        *,
        joined: set[str] | None = None,
    ) -> frozenset[str]:
        """Native public calls follow current joined room membership."""
        if channel["archived"]:
            return frozenset()
        public_joined = joined if joined is not None else present
        base = (
            frozenset(public_joined - wanted.banned - wanted.known_non_member_guests)
            if wanted.public and public_joined is not None
            else wanted.users
        )
        if not wanted.guest_users:
            return base
        now_ts = time.time()
        call_guests = {
            grant["user_id"]
            for grant in channel.get("guest_grants", [])
            if grant["user_id"] in wanted.guest_users
            and isinstance((exp := grant.get("call_expires_at")), int)
            and not isinstance(exp, bool)
            and exp > now_ts
        } - wanted.banned
        if wanted.public and public_joined is not None:
            call_guests &= public_joined
        return (base - wanted.guest_users) | call_guests

    def _public_or_guest_call_recheck(
        self,
        channel: dict[str, Any],
        wanted: _Wanted,
        present: set[str],
        joined: set[str],
        *,
        room_id: str,
        fresh: bool,
    ) -> bool:
        if channel["kind"] != "audio" or channel["archived"]:
            return False
        if not fresh:
            if wanted.guest_users:
                return True
            raw_room_known = (
                wanted.room_known_guests
                if room_id == wanted.mapped_room
                else frozenset(
                    self._state.known_guest_users_for_room(
                        room_id,
                        channel_id=(channel["channel_id"] if wanted.mapped_room is None else None),
                        scope_id=wanted.scope_id,
                    )
                )
            )
            if raw_room_known and bool(
                raw_room_known - self._admitted(channel, wanted, present, joined=joined)
            ):
                return True
        if wanted.public and bool(wanted.guest_users - joined):
            return True
        if wanted.public and (present - joined):
            own = {u for u in (self._synapse.me(), self._synapse.room_access_user) if u}
            if (present - joined) - own:
                return True
        return False

    def _removed(self, wanted: _Wanted, present: set[str], keep: set[str]) -> list[str]:
        if not wanted.public:
            return sorted(
                user
                for user in present - wanted.users - keep
                if not federation.remote_user(user, wanted.federation_servers)
                or user in self._barred
            )
        # Local authenticated users join natively before Core's next member-set poll.
        # Absence from an older roster cannot revoke that join; explicit revocation does.
        current = self._state.member_set()
        revoked = (
            set()
            if current is None
            else {self._synapse.user_id(subject) for subject in current.inactive | current.released}
        )
        revoked_guests = wanted.known_non_member_guests - wanted.guest_users
        return sorted(
            user
            for user in present - keep
            if user in revoked
            or user in revoked_guests
            or user in wanted.banned
            or user in self._barred
            or (
                user.partition(":")[2] != self._synapse.server_name
                and user not in wanted.guest_users
            )
        )

    @staticmethod
    def _is_legacy_v1_policy_without_channel_id(current_policy: dict[str, Any] | None) -> bool:
        return bool(
            current_policy
            and type(current_policy.get("version")) is int
            and current_policy.get("version") == 1
            and current_policy.get("kind") in ("text", "audio")
            and current_policy.get("channel_id") in (None, "")
        )

    def _verify_room_ownership(
        self,
        room_id: str,
        channel: dict[str, Any],
        wanted: _Wanted,
        scope_id: str | None,
        check: Callable[[], None],
    ) -> None:
        synapse = self._synapse
        check()
        if (
            room_id in self._state.disputed_rooms(scope_id=scope_id)
            and channel.get("matrix_room_id") != room_id
        ):
            raise EngineError("room is currently disputed before mutation")
        if synapse.creator(room_id) != synapse.me():
            raise RoomOwnershipError("room creator mismatch before mutation")
        check()
        current_policy = synapse.state(room_id, POLICY) or {}
        policy_cid = current_policy.get("channel_id")
        policy_org = current_policy.get("organisation_id")
        legacy_channel_owned = (
            channel.get("matrix_room_id") == room_id or wanted.dedicated_agent
        ) and (
            policy_cid == channel["channel_id"]
            or (
                self._is_legacy_v1_policy_without_channel_id(current_policy)
                and synapse.resolve(channel["channel_id"]) == room_id
            )
        )
        legacy_owned = legacy_channel_owned and policy_org in (None, "")
        if (policy_cid != channel["channel_id"] and not legacy_channel_owned) or (
            (scope_id and policy_org != scope_id and not legacy_owned)
            or (not scope_id and policy_org not in (None, ""))
        ):
            raise RoomOwnershipError("room policy mismatch before mutation")

    def _fenced_room_op(
        self,
        room_id: str,
        fn: Callable[[], Any],
        *,
        mapped_room: str | None,
        scope_id: str | None,
        verified_epoch: int | None = None,
    ) -> Any:
        with self._state.room_lock(livekit_room(room_id)):
            if (
                verified_epoch is not None
                and self._state.room_dispute_epoch(room_id) != verified_epoch
            ) or (
                room_id in self._state.disputed_rooms(scope_id=scope_id) and mapped_room != room_id
            ):
                raise EngineError("room was fenced concurrently during mutation")
            return fn()

    def _classify_disputed_candidate_room(
        self,
        cand_room: str,
        channel_id: str,
        channel_by_id: dict[str, dict[str, Any]],
        rooms: dict[str, str],
        *,
        scope_id: str | None,
        dedicated_agent: bool,
        active_alias_room: str | None = None,
    ) -> str:
        synapse = self._synapse
        if synapse.creator(cand_room) != synapse.me():
            raise RoomOwnershipError("disputed candidate room creator mismatch")
        cand_policy = synapse.state(cand_room, POLICY) or {}
        cand_org = cand_policy.get("organisation_id")
        legacy_cand = dedicated_agent and cand_org in (None, "")
        scope_matches = bool(scope_id and (cand_org == scope_id or legacy_cand)) or (
            not scope_id and cand_org in (None, "")
        )
        if not scope_matches:
            raise RoomOwnershipError("disputed candidate room organisation mismatch")
        cand_cid = cand_policy.get("channel_id")
        sibling = channel_by_id.get(cand_cid) if isinstance(cand_cid, str) else None
        sibling_bound = sibling.get("matrix_room_id") if sibling is not None else None
        sibling_cached = rooms.get(cand_cid) if isinstance(cand_cid, str) else None
        if (
            cand_room != active_alias_room
            and sibling is not None
            and cand_cid != channel_id
            and (
                sibling_cached == cand_room
                or (sibling_cached is None and sibling_bound == cand_room)
                or (
                    isinstance(cand_cid, str)
                    and sibling_cached is None
                    and not sibling_bound
                    and synapse.resolve(cand_cid) == cand_room
                )
            )
        ):
            return "sibling"
        if cand_cid != channel_id:
            raise RoomOwnershipError("disputed candidate room policy mismatch")
        return "owned"

    def _record_pending_deleted_ack(
        self,
        pending_deleted_ack: dict[str, str],
        channel_id: str,
        room_id: str,
        *,
        scope_id: str | None,
    ) -> None:
        self._state.record_pending_deleted_channel_room(channel_id, room_id, scope_id=scope_id)
        pending_deleted_ack[channel_id] = room_id

    def _finalize_closed_rooms(
        self,
        channel_id: str,
        closed_epochs: dict[str, int],
        *,
        scope_id: str | None,
        on_verified: Callable[[], None] | None = None,
    ) -> None:
        with self._state.lock_rooms(closed_epochs):
            for room_id, expected_epoch in closed_epochs.items():
                if self._state.room_dispute_epoch(room_id) != expected_epoch:
                    raise EngineError("deleted room was fenced concurrently before finalization")
            if on_verified is not None:
                on_verified()
            self._state.resolve_channel_dispute(
                channel_id,
                resolved_rooms=set(closed_epochs),
                keep_unverified=True,
                scope_id=scope_id,
            )

    def _fenced_kick(
        self,
        room_id: str,
        user: str,
        *,
        mapped_room: str | None,
        scope_id: str | None,
        verified_epoch: int | None = None,
    ) -> None:
        self._fenced_room_op(
            room_id,
            lambda: self._synapse.kick(room_id, user),
            mapped_room=mapped_room,
            scope_id=scope_id,
            verified_epoch=verified_epoch,
        )

    def _clear(
        self,
        channel: dict[str, Any],
        room_id: str,
        wanted: _Wanted,
        keep: set[str],
        unapplied: bool,
        stop: threading.Event,
        *,
        scope_id: str | None = None,
        room_owed: bool = False,
    ) -> tuple[set[str], set[str], list[str], int | None, bool]:
        """One room's removals, on a worker. Touches neither the result nor the agent's state."""

        def check() -> None:
            if stop.is_set():
                raise SynapseUnavailableError("synapse did not answer earlier in this pass")

        verified = False
        verified_epoch: int | None = None
        try:
            if channel["archived"] and unapplied:
                verified_epoch = self._state.room_dispute_epoch(room_id)
                self._verify_room_ownership(room_id, channel, wanted, scope_id, check)
                verified = True
                self._put_state(
                    room_id,
                    wanted.closing,
                    check,
                    mapped_room=channel.get("matrix_room_id"),
                    dedicated_agent=wanted.dedicated_agent,
                    scope_id=scope_id,
                    verified_epoch=verified_epoch,
                )
            check()
            present, joined = self._present_and_joined(room_id)
            removed = self._removed(wanted, present, keep)
            removed_set = set(removed)
            post_present = present - removed_set
            post_joined = joined - removed_set
            call_recheck = self._public_or_guest_call_recheck(
                channel, wanted, post_present, post_joined, room_id=room_id, fresh=not unapplied
            )
            if not verified and (
                removed
                or (
                    channel["kind"] == "audio"
                    and (channel["archived"] or room_owed or call_recheck)
                )
            ):
                verified_epoch = self._state.room_dispute_epoch(room_id)
                self._verify_room_ownership(room_id, channel, wanted, scope_id, check)
                verified = True
            for user in removed:
                check()
                self._fenced_kick(
                    room_id,
                    user,
                    mapped_room=channel.get("matrix_room_id"),
                    scope_id=scope_id,
                    verified_epoch=verified_epoch,
                )
        except SynapseUnavailableError:
            stop.set()
            raise
        return post_present, post_joined, removed, verified_epoch, call_recheck

    # -- phase 2: everything else ------------------------------------------------------------

    def _converge(
        self,
        channel: dict[str, Any],
        wanted: _Wanted,
        rooms: dict[str, str],
        seen: dict[str, set[str]],
        keep: set[str],
        fresh: bool,
        owed: _Owed,
        result: Applied,
        moderation: ChannelSet | None = None,
        *,
        scope_id: str | None = None,
        fenced: bool = False,
        initial_verified_epoch: int | None = None,
    ) -> tuple[str, int | None]:
        synapse = self._synapse
        channel_id = channel["channel_id"]
        room_id = rooms.get(channel_id)
        verified = initial_verified_epoch is not None
        verified_epoch: int | None = initial_verified_epoch
        if not fresh or room_id is None:
            recorded = room_id or channel.get("matrix_room_id")
            room_id = synapse.resolve(channel_id)
            if recorded and room_id != recorded:
                if room_id is not None:
                    self._state.hold_channel_dispute(
                        channel_id,
                        {r for r in (room_id, recorded) if r},
                        scope_id=scope_id,
                    )
                raise EngineError("channel alias differs from its durable room binding")
            if room_id is not None:
                verified_epoch = self._state.room_dispute_epoch(room_id)
                live_disputed = self._state.disputed_rooms(scope_id=scope_id)
                if room_id in live_disputed and channel.get("matrix_room_id") != room_id:
                    raise EngineError("channel alias targets an explicitly disputed room")
                if synapse.creator(room_id) != synapse.me():
                    if rooms.get(channel_id) == room_id or channel.get("matrix_room_id") == room_id:
                        raise RoomOwnershipError(
                            f"the room under channel {channel_id}'s alias is not the agent's"
                        )
                    raise EngineError(
                        f"the room under channel {channel_id}'s alias is not the agent's"
                    )
                current_policy = synapse.state(room_id, POLICY) or {}
                expected_policy = dict(wanted.state)[POLICY]
                # A missing local binding requires positive policy ownership,
                # including the Community host's own unscoped rooms.
                # room_id was resolved from channel_id's canonical alias above; require
                # exact alias match alongside Core binding or dedicated agent ownership.
                policy_cid = current_policy.get("channel_id")
                policy_org = current_policy.get("organisation_id")
                legacy_channel_owned = (
                    (channel.get("matrix_room_id") == room_id or wanted.dedicated_agent)
                    and (
                        policy_cid == channel_id
                        or self._is_legacy_v1_policy_without_channel_id(current_policy)
                    )
                    and synapse.creator(room_id) == synapse.me()
                )
                legacy_owned = legacy_channel_owned and policy_org in (None, "")
                if (
                    (policy_cid in (None, "") and not legacy_channel_owned)
                    or (scope_id and not policy_org and not legacy_owned)
                    or (
                        not recorded
                        and (
                            (policy_cid != channel_id and not legacy_channel_owned)
                            or (scope_id and policy_org != scope_id and not legacy_owned)
                            or (not scope_id and policy_org)
                        )
                    )
                ):
                    if rooms.get(channel_id) == room_id:
                        raise RoomOwnershipError(
                            "room lacks positive channel and organisation ownership"
                        )
                    raise EngineError("room lacks positive channel and organisation ownership")
                if (policy_cid != channel_id and not legacy_channel_owned) or policy_org not in (
                    None,
                    "",
                    expected_policy.get("organisation_id"),
                ):
                    if rooms.get(channel_id) == room_id:
                        raise RoomOwnershipError(
                            "room policy belongs to another channel or organisation"
                        )
                    raise EngineError("room policy belongs to another channel or organisation")
                verified = True
            if room_id is not None and rooms.get(channel_id) != room_id:
                # A room the agent has not recorded: converged only if the agent created it.
                if synapse.creator(room_id) != synapse.me():
                    raise EngineError(
                        f"the room under channel {channel_id}'s alias is not the agent's"
                    )
            if room_id is None:
                if wanted.federation_blocked:
                    raise EngineError(
                        "partner opt-in requires an unrestricted non-read-only active text channel"
                    )
                room_id = synapse.create(
                    channel_id,
                    channel["name"],
                    channel["topic"],
                    [
                        {"type": kind, "state_key": "", "content": content}
                        for kind, content in wanted.state
                        if kind in (POLICY, JOIN_RULES)
                    ],
                    wanted.state[1][1],
                    federation_servers=wanted.federation_servers,
                    confidential=wanted.confidential,
                )
                verified_epoch = self._state.room_dispute_epoch(room_id)
                verified = True
            else:
                if not wanted.federation_servers:
                    self._put_state(
                        room_id,
                        wanted.state,
                        mapped_room=channel.get("matrix_room_id"),
                        dedicated_agent=wanted.dedicated_agent,
                        scope_id=scope_id,
                        verified_epoch=verified_epoch,
                    )
                try:
                    if wanted.federation_blocked:
                        raise EngineError(
                            "partner opt-in requires an unrestricted non-read-only active text channel"
                        )
                    synapse.require_federation_mode(
                        room_id, wanted.federation_servers, confidential=wanted.confidential
                    )
                except EngineError:
                    if not wanted.federation_servers:
                        for user in self._removed(wanted, self._present(room_id), keep):
                            self._fenced_kick(
                                room_id,
                                user,
                                mapped_room=channel.get("matrix_room_id"),
                                scope_id=scope_id,
                                verified_epoch=verified_epoch,
                            )
                    raise
                if wanted.federation_servers:
                    self._put_state(
                        room_id,
                        wanted.state,
                        mapped_room=channel.get("matrix_room_id"),
                        dedicated_agent=wanted.dedicated_agent,
                        scope_id=scope_id,
                        verified_epoch=verified_epoch,
                    )
            if rooms.get(channel_id) != room_id:
                # Recorded at once: a deleted channel's room is then emptied even if this pass stops.
                rooms[channel_id] = room_id
                self._state.keep_channel_rooms(rooms, scope_id=scope_id)
                self._state.known_guest_users_for_room(
                    room_id, channel_id=channel_id, scope_id=scope_id
                )
        elif wanted.federation_blocked:
            raise EngineError(
                "partner opt-in requires an unrestricted non-read-only active text channel"
            )
        if moderation is not None and not fresh:
            # Policy is current before ban changes. Clear our old bans before inviting/joining
            # a readmitted member; an operator's independent ban is never overwritten.
            self._moderate_room(
                room_id,
                moderation,
                mapped_room=channel.get("matrix_room_id"),
                scope_id=scope_id,
                verified_epoch=verified_epoch,
            )
        present = seen.get(room_id)
        if present is None:
            # Not read by the first phase: a room found or made just now, or one whose removals
            # failed there. Its removals run here.
            if not verified and rooms.get(channel_id) == room_id:
                if (
                    room_id in self._state.disputed_rooms(scope_id=scope_id)
                    and channel.get("matrix_room_id") != room_id
                ):
                    raise EngineError("cached channel room was fenced earlier in this pass")
                verified_epoch = self._state.room_dispute_epoch(room_id)
                self._verify_room_ownership(room_id, channel, wanted, scope_id, lambda: None)
                verified = True
            present, joined = self._present_and_joined(room_id)
            removed = self._removed(wanted, present, keep)
            for user in removed:
                self._fenced_kick(
                    room_id,
                    user,
                    mapped_room=channel.get("matrix_room_id"),
                    scope_id=scope_id,
                    verified_epoch=verified_epoch,
                )
            removed_set = set(removed)
            present -= removed_set
            joined -= removed_set
            guest_call_recheck = self._public_or_guest_call_recheck(
                channel, wanted, present, joined, room_id=room_id, fresh=fresh
            )
            if channel["kind"] == "audio" and (
                removed or channel["archived"] or room_id in owed.rooms or guest_call_recheck
            ):
                if removed or guest_call_recheck:
                    owed.rooms.add(room_id)
                    owed.save()  # as in the first phase: before LiveKit is asked
                result.removed_from_calls += self._end_calls(
                    room_id,
                    self._admitted(channel, wanted, present, joined=joined),
                    result,
                    check_fence=True,
                    mapped_room=channel.get("matrix_room_id"),
                    scope_id=scope_id,
                    verified_epoch=verified_epoch,
                )
                owed.rooms.discard(room_id)
        posted = self._state.posted_notices()
        access = synapse.room_access_user
        needs_phase_two_write = (
            (not wanted.public and bool(wanted.users - present))
            or (channel["kind"] == "audio" and bool(access) and access not in present)
            or any(notice["notice_id"] not in posted for notice in channel["notices"])
        )
        if needs_phase_two_write and not verified:
            if (
                room_id in self._state.disputed_rooms(scope_id=scope_id)
                and channel.get("matrix_room_id") != room_id
            ):
                raise EngineError("cached channel room was fenced earlier in this pass")
            verified_epoch = self._state.room_dispute_epoch(room_id)
            self._verify_room_ownership(room_id, channel, wanted, scope_id, lambda: None)
            verified = True
        mapped_room = channel.get("matrix_room_id")
        if not wanted.public:
            for user in sorted(wanted.users - present):
                if user in wanted.guest_users:
                    # Invite the exact existing Matrix identity; never create a realm member
                    # or impersonate a guest by joining through the admin account.
                    self._fenced_room_op(
                        room_id,
                        partial(synapse.invite, room_id, user),
                        mapped_room=mapped_room,
                        scope_id=scope_id,
                        verified_epoch=verified_epoch,
                    )
                else:
                    self._fenced_room_op(
                        room_id,
                        partial(self._join, room_id, user, result.waiting),
                        mapped_room=mapped_room,
                        scope_id=scope_id,
                        verified_epoch=verified_epoch,
                    )
        # Joined at once, as members are: invited only, room-access would refuse every token for
        # a new audio room until its next pass accepted the invite. Invited when its account does
        # not exist yet, and it accepts on its first pass.
        if channel["kind"] == "audio" and access and access not in present:

            def _admit_access(target: str = access) -> None:
                if not synapse.join(room_id, target):
                    synapse.invite(room_id, target)

            self._fenced_room_op(
                room_id,
                _admit_access,
                mapped_room=mapped_room,
                scope_id=scope_id,
                verified_epoch=verified_epoch,
            )
        for notice in channel["notices"]:
            if notice["notice_id"] not in posted:
                if wanted.confidential is None:
                    self._fenced_room_op(
                        room_id,
                        partial(synapse.notice, room_id, notice["notice_id"], notice["body"]),
                        mapped_room=mapped_room,
                        scope_id=scope_id,
                        verified_epoch=verified_epoch,
                    )
                self._state.record_notice(notice["notice_id"])
                result.notices_posted += 1
        return room_id, (verified_epoch if verified else None)

    def _present(self, room_id: str) -> set[str]:
        """Who the room holds or has invited."""
        membership = self._synapse.members(room_id)
        return {u for u, m in membership.items() if m in ("join", "invite")}

    def _present_and_joined(self, room_id: str) -> tuple[set[str], set[str]]:
        """Who the room holds or has invited, paired with who is currently joined."""
        membership = self._synapse.members(room_id)
        present = {u for u, m in membership.items() if m in ("join", "invite")}
        joined = {u for u, m in membership.items() if m == "join"}
        return present, joined

    def _put_state(
        self,
        room_id: str,
        state: Iterable[tuple[str, dict[str, Any]]],
        check: Callable[[], None] = lambda: None,
        *,
        mapped_room: str | None = None,
        dedicated_agent: bool = False,
        scope_id: str | None = None,
        verified_epoch: int | None = None,
    ) -> None:
        """Write each state event whose content differs from what the room holds."""
        synapse = self._synapse
        for event_type, desired in state:
            check()
            current = synapse.state(room_id, event_type)
            if event_type == POLICY:
                desired_cid = desired.get("channel_id")
                current_cid = current.get("channel_id") if current else None
                legacy_cid_repair = (
                    self._is_legacy_v1_policy_without_channel_id(current)
                    and (mapped_room == room_id or dedicated_agent)
                    and isinstance(desired_cid, str)
                    and synapse.creator(room_id) == synapse.me()
                    and synapse.resolve(desired_cid) == room_id
                )
                if desired.get("organisation_id") and not (
                    current and current.get("organisation_id")
                ):
                    if (
                        (mapped_room != room_id and not dedicated_agent)
                        or not current
                        or (current_cid != desired_cid and not legacy_cid_repair)
                        or synapse.creator(room_id) != synapse.me()
                    ):
                        raise EngineError(
                            "legacy policy repair requires Core binding or dedicated agent ownership"
                        )
                if (
                    not current
                    or (current_cid != desired_cid and not legacy_cid_repair)
                    or current.get("organisation_id")
                    not in (None, "", desired.get("organisation_id"))
                ):
                    raise EngineError("room policy belongs to another channel or organisation")
            if current is None or (
                current != desired
                if event_type == "m.room.server_acl"
                else any(current.get(k) != v for k, v in desired.items())
            ):
                check()
                payload = (
                    desired if event_type == "m.room.server_acl" else {**(current or {}), **desired}
                )
                self._fenced_room_op(
                    room_id,
                    partial(synapse.put_state, room_id, event_type, payload),
                    mapped_room=mapped_room,
                    scope_id=scope_id,
                    verified_epoch=verified_epoch,
                )

    def _end_calls(
        self,
        room_id: str,
        admitted: frozenset[str],
        result: Applied,
        *,
        check_fence: bool = False,
        mapped_room: str | None = None,
        scope_id: str | None = None,
        verified_epoch: int | None = None,
    ) -> int:
        """Remove from the room's live call everyone whose Matrix user is not `admitted`. LiveKit
        identities are `{user_id}|{device_id}` (room_access), so a member's every device leaves.
        Once LiveKit fails to answer in a pass, later audio channels fail immediately without
        waiting for another timeout."""
        if result.livekit_unavailable:
            raise LiveKitUnavailableError("livekit did not answer earlier in this pass")
        name, removed = livekit_room(room_id), 0
        try:
            for participant in self._livekit.participants(name):
                identity = str(participant.get("identity", ""))
                if identity.split("|", 1)[0] not in admitted:
                    if check_fence:
                        with self._state.room_lock(name):
                            if (
                                verified_epoch is not None
                                and self._state.room_dispute_epoch(room_id) != verified_epoch
                            ) or (
                                room_id in self._state.disputed_rooms(scope_id=scope_id)
                                and mapped_room != room_id
                            ):
                                raise EngineError(
                                    "room was fenced concurrently during call removal"
                                )
                            self._livekit.remove(name, identity)
                    else:
                        self._livekit.remove(name, identity)
                    removed += 1
        except LiveKitUnavailableError:
            result.livekit_unavailable = True
            raise
        return removed

    def _close(
        self,
        room_id: str,
        keep: set[str],
        result: Applied,
        *,
        channel_id: str,
        scope_id: str | None,
        dedicated_agent: bool,
    ) -> int:
        """A deleted channel: archive the room's policy so room-access admits no one, end its call,
        and remove every member."""
        synapse = self._synapse
        close_epoch = self._state.room_dispute_epoch(room_id)
        if synapse.creator(room_id) != synapse.me():
            raise RoomOwnershipError("deleted room creator mismatch")
        current = synapse.state(room_id, POLICY) or {}
        if scope_id is not None:
            policy_org = current.get("organisation_id")
            legacy_owned = dedicated_agent and policy_org in (None, "")
            if current.get("channel_id") != channel_id or (
                policy_org != scope_id and not legacy_owned
            ):
                raise RoomOwnershipError("deleted room lacks channel and organisation ownership")
            # Deleted channels cannot appear in the command's channel_rooms result.
            # Preserve positive scope on their remote policy for later erasure.
            current = {**current, "organisation_id": scope_id, "local_members": []}
        elif current.get("organisation_id") not in (None, "") or (
            current.get("channel_id") != channel_id
        ):
            raise RoomOwnershipError("deleted room policy belongs to another channel or scope")
        self._fenced_room_op(
            room_id,
            lambda: synapse.put_state(room_id, POLICY, {**current, "archived": True}),
            mapped_room=room_id,
            scope_id=scope_id,
            verified_epoch=close_epoch,
        )
        self._fenced_room_op(
            room_id,
            lambda: synapse.put_state(room_id, JOIN_RULES, {"join_rule": "invite"}),
            mapped_room=room_id,
            scope_id=scope_id,
            verified_epoch=close_epoch,
        )
        for user, membership in synapse.members(room_id).items():
            if membership in ("join", "invite") and user not in keep:
                self._fenced_kick(
                    room_id,
                    user,
                    mapped_room=room_id,
                    scope_id=scope_id,
                    verified_epoch=close_epoch,
                )
        if current.get("kind") == "audio":
            result.removed_from_calls += self._end_calls(
                room_id,
                frozenset(),
                result,
                check_fence=True,
                mapped_room=room_id,
                scope_id=scope_id,
                verified_epoch=close_epoch,
            )
        with self._state.room_lock(livekit_room(room_id)):
            if self._state.room_dispute_epoch(room_id) != close_epoch:
                raise EngineError("deleted room was fenced concurrently during closure")
            self._state.record_closed_owned_room(room_id, scope_id=scope_id)
        return close_epoch
