"""What room-access decides (ADR-0018): who gets a token, who stays in a call, and who is shown in it.

- **Rate.** A caller's identity is the Matrix user its own token names; the listener counts each
  identity's token requests through `admit`, before the room or LiveKit is asked anything.
- **Token.** Only for an audio channel's room that is not archived, only to a joined member, for
  that room only. Publishing is withheld in a listen-only room from members outside `may_publish`.
  The identity is the caller's Matrix user and device, read from their own token.
- **Policy.** A room's `io.kodera.room.policy` counts only when the agent sent it: in a direct
  message a member holds every power level and could write one. Token and guard read it alike.
- **Invitations.** Only the agent's are accepted; any other is declined.
- **Guard.** On every `participant_joined` and every reconciliation pass: a participant whose user
  is not joined to the room, or who is in an archived room, is removed. A participant whose publish
  right no longer matches the policy (listen-only switched during the call) is updated.
- **Occupancy.** Who is in the room, on how many devices, sharing a screen or a camera, written as
  `io.kodera.room.occupancy` when it changes. After a restart, the first pass compares with the
  event already in the room, so an unchanged call writes nothing.
"""

import logging
import threading
import time
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from dataclasses import dataclass, field
from typing import Any, TypeGuard
from uuid import UUID

from .clients import LiveKit, Matrix, UpstreamError
from .rooms import (
    CONFIDENTIAL,
    CREATE,
    ENCRYPTION,
    MLS_V1_ALGORITHM,
    OCCUPANCY,
    POLICY,
    SFRAME_V1_MEDIA,
    identity,
    livekit_room,
    user_of,
)

log = logging.getLogger("room_access")
SCREEN_SHARE, CAMERA = ("SCREEN_SHARE", 3), ("CAMERA", 1)
ROOM_LOCK_TIMEOUT_S = 5.0


@dataclass(frozen=True)
class Grant:
    url: str
    token: str
    listen_only: bool
    e2ee_required: bool = False


class RefusedError(Exception):
    def __init__(self, status: int) -> None:
        super().__init__(status)
        self.status = status


class RateLimitedError(Exception):
    """The caller's identity has spent its token requests for now: `429`, after `retry_after_s`."""

    def __init__(self, retry_after_s: int) -> None:
        super().__init__(retry_after_s)
        self.retry_after_s = retry_after_s


def _publishes(participant: dict[str, Any]) -> bool:
    return bool(participant.get("tracks"))


def _source(track: dict[str, Any]) -> Any:
    return track.get("source")


AI_LOCALPART_PREFIXES = (
    "_kodera_ai",
    "kodera_ai",
    "kodera-ai",
    "ai-",
    "ai_",
    "bot-",
    "bot_",
    "agent-",
    "agent_",
    "_agent_",
    "livekit-agent",
)
AI_LOCALPART_SUFFIXES = ("-bot", "_bot", "-agent", "_agent")


def _is_ai_user(user_id: str, ai_users: frozenset[str], *, agent_user: str = "") -> bool:
    normalized = user_id.strip().lower()
    if not normalized or (agent_user and normalized == agent_user.strip().lower()):
        return False
    configured = {entry.strip().lower() for entry in ai_users if entry.strip()}
    if normalized in configured:
        return True
    local = normalized.partition(":")[0].lstrip("@")
    return local.startswith(AI_LOCALPART_PREFIXES) or local.endswith(AI_LOCALPART_SUFFIXES)


def _canonical_uuid_str(value: Any) -> str | None:
    if not isinstance(value, str) or not value:
        return None
    try:
        return str(UUID(value))
    except ValueError:
        return None


def _policy_e2ee_media_valid(policy: dict[str, Any]) -> bool:
    e2ee_media = policy.get("e2ee_media")
    if e2ee_media not in (None, SFRAME_V1_MEDIA):
        return False
    rekey_required = policy.get("rekey_required")
    if rekey_required is not None and type(rekey_required) is not bool:
        return False
    for key in (CONFIDENTIAL, "confidential"):
        marker = policy.get(key)
        if marker is not None and type(marker) is not bool:
            return False
    if (policy.get(CONFIDENTIAL) is True or policy.get("confidential") is True) and (
        e2ee_media != SFRAME_V1_MEDIA
    ):
        return False
    return not (e2ee_media == SFRAME_V1_MEDIA and policy.get("ai_enabled", False) is True)


def _active_audio_policy(policy: dict[str, Any] | None) -> TypeGuard[dict[str, Any]]:
    """A missing, retired or malformed policy cannot admit or retain a media participant."""
    return (
        isinstance(policy, dict)
        and type(policy.get("version")) is int
        and policy["version"] == 1
        and policy.get("kind") == "audio"
        and policy.get("archived") is False
        and type(policy.get("ai_enabled", False)) is bool
        and _policy_e2ee_media_valid(policy)
        and type(policy.get("listen_only")) is bool
        and isinstance(policy.get("may_publish"), list)
        and all(isinstance(user, str) for user in policy["may_publish"])
    )


def _room_is_confidential_or_encrypted(
    matrix: Matrix, room_id: str, policy: dict[str, Any] | None
) -> bool:
    if isinstance(policy, dict) and (
        bool(policy.get(CONFIDENTIAL)) or bool(policy.get("confidential"))
    ):
        return True
    if matrix.state(room_id, ENCRYPTION) is not None:
        return True
    if matrix.state(room_id, CONFIDENTIAL) is not None:
        return True
    created = matrix.state(room_id, CREATE)
    return isinstance(created, dict) and bool(created.get(CONFIDENTIAL))


def _audience_allows(policy: dict[str, Any], user: str, agent: str) -> bool:
    """Additional private-room authority, independent of accidental Matrix membership."""
    audience = policy.get("audience")
    if audience is not None:
        if audience not in ("all", "listed"):
            return False
        if audience == "listed":
            members = policy.get("members")
            if not isinstance(members, list) or not all(isinstance(u, str) for u in members):
                return False
            if user not in members:
                return False
    local_only = policy.get("local_only", False)
    if type(local_only) is not bool:
        return False
    banned = policy.get("banned", [])
    if (
        not isinstance(banned, list)
        or not all(isinstance(value, str) for value in banned)
        or user in banned
    ):
        return False
    return not local_only or user.partition(":")[2] == agent.partition(":")[2]


def _muted(policy: dict[str, Any], user: str) -> bool:
    from datetime import UTC, datetime

    muted = policy.get("muted_until", {})
    if not isinstance(muted, dict):
        return True
    if user not in muted:
        return False
    try:
        until = datetime.fromisoformat(muted[user].replace("Z", "+00:00"))
        return until.tzinfo is None or until > datetime.now(UTC)
    except (ValueError, TypeError, AttributeError):
        return True


@dataclass
class Stats:
    passes: int = 0
    removed: int = 0
    updated: int = 0
    writes: int = 0
    pass_ms_max: float = 0.0


@dataclass
class _RoomLock:
    lock: Any = field(default_factory=threading.Lock)
    refresh_lock: threading.Lock = field(default_factory=threading.Lock)
    users: int = 0  # Includes waiters that already hold a reference.
    state_gen: int = 0  # Incremented only by occupancy/retirement state writes.
    state_writers: int = 0


@dataclass
class Service:
    matrix: Matrix
    livekit: LiveKit
    ws_url: str
    agent: str  # the tenant agent's Matrix account: the only sender of a policy that counts
    token_ttl_s: int = 600
    lock_timeout_s: float = ROOM_LOCK_TIMEOUT_S
    ai_users: frozenset[str] = frozenset()
    e2ee_room_ready: Callable[[str, dict[str, Any]], bool] | None = None
    stats: Stats = field(default_factory=Stats)
    _rooms: dict[str, str] = field(default_factory=dict)  # LiveKit room → Matrix room
    _published: dict[str, Any] = field(default_factory=dict)  # LiveKit room → occupancy written
    _locks: dict[str, _RoomLock] = field(default_factory=dict)
    authority: Any = None
    # LiveKit room → (identity → the publish right that participant holds, as last set or seen).
    _rights: dict[str, dict[str, bool]] = field(default_factory=dict)
    _guard: threading.Lock = field(default_factory=threading.Lock)

    def _policy(self, room_id: str) -> dict[str, Any] | None:
        """The room's policy content, or None unless the agent sent it."""
        event = self.matrix.state_event(room_id, POLICY)
        if not isinstance(event, dict):
            return None
        if event.get("sender") != self.agent:
            if (
                self.authority is None
                or not hasattr(self.authority, "partner_room")
                or not self.authority.partner_room(self.agent, room_id)
            ):
                return None
            creation = self.matrix.state_event(room_id, CREATE)
            if not isinstance(creation, dict) or creation.get("sender") != event.get("sender"):
                return None
            created = creation.get("content")
            if (
                not isinstance(created, dict)
                or created.get("m.federate") is not True
                or created.get("io.kodera.room.federation") != "partner"
            ):
                return None
        content = event.get("content")
        return content if isinstance(content, dict) else None

    def _authority_allows(self, user: str, room: str, channel_id: str = "") -> bool:
        if self.authority is None:
            return True
        if channel_id:
            try:
                return bool(self.authority.allows(user, room, channel_id=channel_id))
            except TypeError:
                pass
        return bool(self.authority.allows(user, room))

    def _authority_is_guest(self, user: str, room: str, channel_id: str = "") -> bool:
        if self.authority is None or not hasattr(self.authority, "is_guest"):
            return False
        if channel_id:
            try:
                return bool(self.authority.is_guest(user, room, channel_id=channel_id))
            except TypeError:
                pass
        return bool(self.authority.is_guest(user, room))

    def _audience(self, policy: dict[str, Any], user: str, room: str) -> bool:
        if _audience_allows(policy, user, self.agent):
            return True
        channel_id = policy.get("channel_id")
        if not self._authority_is_guest(
            user, room, channel_id if isinstance(channel_id, str) else ""
        ):
            return False
        members = policy.get("members", [])
        if not isinstance(members, list):
            return False
        return _audience_allows({**policy, "members": [*members, user]}, user, self.agent)

    def _matrix_confidential_state_ready(self, room_id: str, policy: dict[str, Any]) -> bool:
        """Verify authoritative Matrix confidential room state (`epoch >= 1`, `rekey_required is False`)."""
        if "rekey_required" in policy and policy["rekey_required"] is not False:
            return False
        create_event = self.matrix.state_event(room_id, CREATE)
        if not isinstance(create_event, dict) or create_event.get("sender") != self.agent:
            return False
        create_content = create_event.get("content")
        if not isinstance(create_content, dict) or create_content.get(CONFIDENTIAL) not in (
            True,
            MLS_V1_ALGORITHM,
        ):
            return False
        enc_event = self.matrix.state_event(room_id, ENCRYPTION)
        if not isinstance(enc_event, dict) or enc_event.get("sender") != self.agent:
            return False
        enc_content = enc_event.get("content")
        if not isinstance(enc_content, dict) or enc_content.get("algorithm") != MLS_V1_ALGORITHM:
            return False
        conf_event = self.matrix.state_event(room_id, CONFIDENTIAL)
        if not isinstance(conf_event, dict) or conf_event.get("sender") != self.agent:
            return False
        conf_content = conf_event.get("content")
        if not isinstance(conf_content, dict):
            return False
        if conf_content.get("rekey_required") is not False:
            return False
        epoch = conf_content.get("epoch")
        if type(epoch) is not int or not (1 <= epoch <= 2**53 - 1):
            return False
        if "algorithm" in conf_content and conf_content["algorithm"] != MLS_V1_ALGORITHM:
            return False
        conf_uuid = _canonical_uuid_str(conf_content.get("room_id"))
        if conf_uuid is None:
            return False
        if policy.get("e2ee_room_id") is not None:
            policy_uuid = _canonical_uuid_str(policy.get("e2ee_room_id"))
            if policy_uuid is None or policy_uuid != conf_uuid:
                return False
        return True

    def _confidential_e2ee_state_ready(self, room_id: str, policy: dict[str, Any]) -> bool:
        """Fail closed (`403`) unless BOTH authoritative Matrix room state AND `e2ee_room_ready` confirm readiness."""
        if self.e2ee_room_ready is None:
            return False
        if not self._matrix_confidential_state_ready(room_id, policy):
            return False
        return bool(self.e2ee_room_ready(room_id, policy))

    # -- the token ---------------------------------------------------------------------------

    def _authorize_room_grant(
        self, user_id: str, room_id: str, *, touch: bool
    ) -> tuple[bool, bool]:
        try:
            policy = self._policy(room_id)
        except UpstreamError:
            if not self._authority_allows(user_id, room_id):
                raise RefusedError(403) from None
            raise
        raw_cid = policy.get("channel_id") if isinstance(policy, dict) else None
        policy_channel_id = raw_cid if isinstance(raw_cid, str) else ""
        if not self._authority_allows(user_id, room_id, policy_channel_id):
            raise RefusedError(403)
        if not _active_audio_policy(policy):
            raise RefusedError(403)
        confidential = _room_is_confidential_or_encrypted(self.matrix, room_id, policy)
        sframe_e2ee = policy.get("e2ee_media") == SFRAME_V1_MEDIA
        # Confidential or encrypted audio rooms require explicit `e2ee_media == "sframe-v1"`.
        if (
            (confidential and not sframe_e2ee)
            or not self._audience(policy, user_id, room_id)
            or self.matrix.membership(room_id, user_id) != "join"
        ):
            raise RefusedError(403)
        e2ee_required = bool(confidential or sframe_e2ee)
        if e2ee_required and not self._confidential_e2ee_state_ready(room_id, policy):
            raise RefusedError(403)
        if touch and self.authority is not None and hasattr(self.authority, "touch_activity"):
            channel_id = policy.get("channel_id")
            if isinstance(channel_id, str):
                organisation_id = policy.get("organisation_id")
                self.authority.touch_activity(
                    user_id,
                    room_id,
                    channel_id,
                    organisation_id if isinstance(organisation_id, str) else "",
                )
        listen_only = _muted(policy, user_id) or (
            bool(policy.get("listen_only")) and user_id not in policy.get("may_publish", [])
        )
        return listen_only, e2ee_required

    def grant(
        self, matrix_token: str, room_id: Any, *, admit: Callable[[str], None] | None = None
    ) -> Grant:
        """`admit` is called with the caller's Matrix user once Synapse has named it, before the
        room is read and before LiveKit is asked anything; it raises to refuse (the listener's
        per-identity rate limit)."""
        if not isinstance(room_id, str) or not room_id.startswith("!") or len(room_id) > 255:
            raise RefusedError(400)
        if (
            not isinstance(matrix_token, str)
            or not matrix_token
            or any(c.isspace() or ord(c) < 0x21 or ord(c) > 0x7E for c in matrix_token)
        ):
            raise RefusedError(401)
        caller = self.matrix.whoami(matrix_token)
        if caller is None:
            raise RefusedError(401)
        user_id, device_id = caller
        if admit is not None:
            admit(user_id)
        if _is_ai_user(user_id, self.ai_users, agent_user=self.agent):
            raise RefusedError(403)
        name = livekit_room(room_id)
        with self._hold_room_entry(name) as entry:
            deadline = time.monotonic() + self.lock_timeout_s
            touch = True
            while True:
                with self._guard:
                    seen_gen = entry.state_gen
                    writer_active = entry.state_writers > 0
                listen_only, e2ee_required = self._authorize_room_grant(
                    user_id, room_id, touch=touch
                )
                touch = False
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise UpstreamError("room state busy")
                with self._acquire_entry_lock(entry, timeout_s=remaining):
                    with self._guard:
                        unchanged = (
                            not writer_active
                            and entry.state_writers == 0
                            and entry.state_gen == seen_gen
                        )
                    if unchanged:
                        # LiveKit closes empty rooms. Reopen under the same lock as retirement.
                        self.livekit.create_room(name, room_id)
                        with self._guard:
                            self._rooms[name] = room_id
                        token = self.livekit.token(
                            name,
                            identity(user_id, device_id),
                            can_publish=not listen_only,
                            ttl_s=self.token_ttl_s,
                        )
                        return Grant(
                            self.ws_url,
                            token,
                            listen_only,
                            e2ee_required=e2ee_required,
                        )

    # -- guard and occupancy -----------------------------------------------------------------

    @contextmanager
    def _hold_room_entry(self, name: str) -> Iterator[_RoomLock]:
        with self._guard:
            entry = self._locks.setdefault(name, _RoomLock())
            entry.users += 1
        try:
            yield entry
        finally:
            with self._guard:
                entry.users -= 1
                if entry.users == 0 and name not in self._rooms:
                    del self._locks[name]

    @contextmanager
    def _acquire_entry_lock(
        self,
        entry: _RoomLock,
        *,
        timeout_s: float | None = None,
        state_write: bool = False,
    ) -> Iterator[None]:
        lock = entry.lock
        acquire = getattr(lock, "acquire", None)
        release = getattr(lock, "release", None)
        if callable(acquire) and callable(release):
            acquired = bool(acquire() if timeout_s is None else acquire(True, timeout_s))
            if not acquired:
                raise UpstreamError("room state busy")
            try:
                if state_write:
                    with self._guard:
                        entry.state_writers += 1
                        entry.state_gen += 1
                try:
                    yield
                finally:
                    if state_write:
                        with self._guard:
                            entry.state_writers -= 1
                            entry.state_gen += 1
            finally:
                release()
        else:
            with lock:
                if state_write:
                    with self._guard:
                        entry.state_writers += 1
                        entry.state_gen += 1
                try:
                    yield
                finally:
                    if state_write:
                        with self._guard:
                            entry.state_writers -= 1
                            entry.state_gen += 1

    @contextmanager
    def _room_lock(
        self,
        name: str,
        *,
        timeout_s: float | None = None,
        state_write: bool = False,
    ) -> Iterator[None]:
        with (
            self._hold_room_entry(name) as entry,
            self._acquire_entry_lock(entry, timeout_s=timeout_s, state_write=state_write),
        ):
            yield

    @contextmanager
    def _refresh_scope(self, name: str) -> Iterator[None]:
        with self._hold_room_entry(name) as entry, entry.refresh_lock:
            yield

    def refresh(self, name: str, room_id: str | None = None) -> None:
        with self._refresh_scope(name):
            with self._guard:
                if room_id is None:
                    room_id = self._rooms.get(name)
                    if room_id is None:
                        return
                else:
                    self._rooms[name] = room_id
                rights = self._rights.setdefault(name, {})
            participants = self.livekit.participants(name)
            try:
                policy = self._policy(room_id) or {}
            except UpstreamError:
                if self.authority is not None:
                    for participant in participants:
                        who = str(participant.get("identity", ""))
                        if not self._authority_allows(user_of(who), room_id):
                            self.livekit.remove(name, who)
                            with self._guard:
                                self.stats.removed += 1
                raise
            raw_cid = policy.get("channel_id")
            policy_channel_id = raw_cid if isinstance(raw_cid, str) else ""
            if self.authority is not None:
                retained = []
                for participant in participants:
                    who = str(participant.get("identity", ""))
                    if self._authority_allows(user_of(who), room_id, policy_channel_id):
                        retained.append(participant)
                    else:
                        self.livekit.remove(name, who)
                        with self._guard:
                            self.stats.removed += 1
                participants = retained
            confidential = (
                _room_is_confidential_or_encrypted(self.matrix, room_id, policy)
                if participants
                else False
            )
            sframe_e2ee = isinstance(policy, dict) and policy.get("e2ee_media") == SFRAME_V1_MEDIA
            e2ee_required = bool(confidential or sframe_e2ee)
            active_audio = (
                _active_audio_policy(policy)
                and (not confidential or sframe_e2ee)
                and (not e2ee_required or self._confidential_e2ee_state_ready(room_id, policy))
            )
            ai_allowed = active_audio and not e2ee_required and (policy.get("ai_enabled") is True)
            # Invalidated policy is enough to remove everyone, even if membership is unreadable.
            joined = self.matrix.joined_members(room_id) if participants and active_audio else set()
            may_publish = set(policy["may_publish"]) if active_audio else set()
            seen: dict[str, dict[str, Any]] = {}
            removed = updated = 0
            for participant in participants:
                who = str(participant.get("identity", ""))
                user = user_of(who)
                if (
                    not active_audio
                    or not self._authority_allows(user, room_id, policy_channel_id)
                    or (_is_ai_user(user, self.ai_users, agent_user=self.agent) and not ai_allowed)
                    or user not in joined
                    or not self._audience(policy, user, room_id)
                ):
                    self.livekit.remove(name, who)
                    removed += 1
                    continue
                allowed = not _muted(policy, user) and (
                    not policy.get("listen_only") or user in may_publish
                )
                permission = participant.get("permission") or {}
                if who not in rights:
                    # First sight (or after a restart): what LiveKit says, else what the token
                    # was minted with under the policy then, which is the policy now.
                    # LiveKit's Twirp JSON answers in proto field names (`can_publish`).
                    rights[who] = bool(
                        permission.get("can_publish", permission.get("canPublish", allowed))
                    )
                if rights[who] != allowed or (not allowed and _publishes(participant)):
                    self.livekit.set_publish(name, who, allowed)
                    rights[who] = allowed
                    updated += 1
                entry = seen.setdefault(
                    user, {"user_id": user, "devices": 0, "screen_share": False, "camera": False}
                )
                entry["devices"] += 1
                for track in participant.get("tracks", []):
                    entry["screen_share"] |= _source(track) in SCREEN_SHARE
                    entry["camera"] |= _source(track) in CAMERA
            present = {str(p.get("identity", "")) for p in participants}
            for who in [k for k in rights if k not in present]:
                del rights[who]
            if removed or updated:
                with self._guard:
                    self.stats.removed += removed
                    self.stats.updated += updated
            occupancy = [seen[u] for u in sorted(seen)]
            with self._room_lock(name, state_write=True):
                self._publish(name, room_id, occupancy)

    def _publish(
        self, name: str, room_id: str, occupancy: list[dict[str, Any]], *, final: bool = False
    ) -> None:
        with self._guard:
            known = name in self._published
            previous = self._published.get(name)
        if not known:
            # After a restart: compare with what the room already shows.
            current = self.matrix.state(room_id, OCCUPANCY)
            previous = current.get("participants") if current else None
            with self._guard:
                self._published[name] = previous
        if previous == occupancy or (previous is None and not occupancy and not final):
            return
        self.matrix.put_state(
            room_id,
            OCCUPANCY,
            {"version": 1, "participants": occupancy, "at_ms": int(time.time() * 1000)},
        )
        with self._guard:
            self._published[name] = occupancy
            self.stats.writes += 1

    def _retire_if_absent(self, name: str) -> None:
        with self._refresh_scope(name), self._room_lock(name, state_write=True):
            with self._guard:
                room_id = self._rooms.get(name)
            # A grant can recreate even an empty room after the reconciliation snapshot.
            if room_id is None or self.livekit.rooms(name):
                return
            self._publish(name, room_id, [], final=True)
            with self._guard:
                del self._rooms[name]
                self._rights.pop(name, None)
                del self._published[name]

    def reconcile_once(self) -> None:
        started = time.monotonic()
        try:
            for room_id in self.matrix.accept_invites(self.agent):
                log.info("joined audio room %s", room_id)
        except UpstreamError:
            log.warning("invite acceptance failed; the next pass retries", exc_info=True)
        try:
            names = set()
            for room in self.livekit.rooms():
                name, room_id = str(room.get("name", "")), str(room.get("metadata", ""))
                if (
                    name.startswith("kodera-")
                    and room_id.startswith("!")
                    and livekit_room(room_id) == name
                ):
                    names.add(name)
                    self._guarded(name, room_id)
            # A room LiveKit closed: whoever it showed has left.
            with self._guard:
                absent = self._rooms.keys() - names
            for name in absent:
                try:
                    self._retire_if_absent(name)
                except UpstreamError:
                    log.warning("room %s not retired; the next pass retries", name, exc_info=True)
        except UpstreamError:
            log.warning("reconciliation pass failed; the next one retries", exc_info=True)
        elapsed_ms = (time.monotonic() - started) * 1000
        with self._guard:
            self.stats.passes += 1
            self.stats.pass_ms_max = max(self.stats.pass_ms_max, elapsed_ms)

    def _guarded(self, name: str, room_id: str | None) -> None:
        try:
            self.refresh(name, room_id)
        except UpstreamError:
            log.warning("room %s not reconciled", name, exc_info=True)

    def on_webhook(self, event: dict[str, Any]) -> None:
        room = event.get("room") or {}
        name, room_id = str(room.get("name", "")), str(room.get("metadata", ""))
        if not name.startswith("kodera-"):
            return  # a Meet room: the tenant agent's guard
        self._guarded(
            name, room_id if room_id.startswith("!") and livekit_room(room_id) == name else None
        )
