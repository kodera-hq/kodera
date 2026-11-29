"""The agent's local state on the VM: the command ledger (a command delivered twice is executed
once, its stored result is replayed) and the latest member set applied."""

import contextlib
import json
import os
import re
import threading
import time
from collections.abc import Iterable, Iterator
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from .synapse import livekit_room

_UUID = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
_GUEST_HISTORY_MARKER_VERSION = 6


def _write(path: Path, value: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(".tmp")
    temporary.write_text(json.dumps(value))
    os.chmod(temporary, 0o600)
    os.replace(temporary, path)  # atomic: a crash leaves the old file or the new one


@dataclass(frozen=True)
class MemberSet:
    revision: int
    active: frozenset[str]
    inactive: frozenset[str]
    released: frozenset[str]
    erased: frozenset[str] = frozenset()  # inactive subjects of erased people (ADR-0018)


class State:
    def __init__(self, directory: Path) -> None:
        self._dir = directory
        self._member_gate = threading.RLock()
        self._lock = threading.RLock()
        self._room_locks_guard = threading.Lock()
        self._room_locks: dict[str, threading.RLock] = {}
        self._room_dispute_epochs: dict[str, int] = {}
        self._in_v0_fp_trim: int = 0

    def member_gate(self) -> threading.RLock:
        """Member-set publication lock ordered `room_lock -> _member_gate -> _lock`."""
        return self._member_gate

    def room_lock(self, livekit_name: str) -> threading.RLock:
        """Per-room lock ordered strictly outer to `self._lock` (`room_lock -> _lock`)."""
        with self._room_locks_guard:
            return self._room_locks.setdefault(livekit_name, threading.RLock())

    def room_dispute_epoch(self, room_id: str) -> int:
        with self._room_locks_guard:
            return self._room_dispute_epochs.get(room_id, 0)

    def livekit_dispute_epoch(self, lk_name: str) -> int:
        with self._room_locks_guard:
            return sum(
                ep
                for room_id, ep in self._room_dispute_epochs.items()
                if livekit_room(room_id) == lk_name
            )

    def livekit_dispute_epochs(self) -> dict[str, int]:
        with self._room_locks_guard:
            totals: dict[str, int] = {}
            for room_id, ep in self._room_dispute_epochs.items():
                lk = livekit_room(room_id)
                totals[lk] = totals.get(lk, 0) + ep
            return totals

    def _bump_room_dispute_epochs(self, rooms: Iterable[str]) -> None:
        with self._room_locks_guard:
            for room_id in rooms:
                if room_id:
                    self._room_dispute_epochs[room_id] = (
                        self._room_dispute_epochs.get(room_id, 0) + 1
                    )

    @contextlib.contextmanager
    def lock_rooms(self, room_ids: Iterable[str]) -> Iterator[None]:
        names = sorted({livekit_room(r) for r in room_ids if r})
        with contextlib.ExitStack() as stack:
            for name in names:
                stack.enter_context(self.room_lock(name))
            yield

    def _ledger(self, command_id: str) -> Path:
        if not command_id.replace("-", "").isalnum():
            raise ValueError("command_id is not an id")
        return self._dir / "ledger" / f"{command_id}.json"

    def result(self, command_id: str) -> dict[str, Any] | None:
        path = self._ledger(command_id)
        if not path.exists():
            return None
        value: dict[str, Any] = json.loads(path.read_text())
        return value

    def record(self, command_id: str, result: dict[str, Any]) -> None:
        _write(self._ledger(command_id), result)

    def prune(self, older_than_s: float = 30 * 24 * 3600) -> int:
        """Forget ledger entries past any redelivery: Core's commands expire within 30 days."""
        ledger = self._dir / "ledger"
        if not ledger.exists():
            return 0
        cutoff, pruned = time.time() - older_than_s, 0
        for entry in ledger.glob("*.json"):
            if entry.stat().st_mtime < cutoff:
                entry.unlink()
                pruned += 1
        return pruned

    def member_set(self) -> MemberSet | None:
        path = self._dir / "member_set.json"
        if not path.exists():
            return None
        value = json.loads(path.read_text())
        return MemberSet(
            int(value["revision"]),
            frozenset(value["active"]),
            frozenset(value["inactive"]),
            frozenset(value["released"]),
            frozenset(value.get("erased", [])),
        )

    def keep(self, candidate: MemberSet) -> MemberSet:
        """Store `candidate` unless a higher revision is stored; return the set now in force."""
        with self._member_gate, self._lock:
            current = self.member_set()
            if current is not None and current.revision > candidate.revision:
                return current
            _write(
                self._dir / "member_set.json",
                {
                    "revision": candidate.revision,
                    "active": sorted(candidate.active),
                    "inactive": sorted(candidate.inactive),
                    "released": sorted(candidate.released),
                    "erased": sorted(candidate.erased),
                },
            )
            return candidate

    # -- the channel set (ADR-0018) ----------------------------------------------------------

    def _scope_dir(self, scope_id: str | None) -> Path:
        if scope_id is None:
            return self._dir
        if not isinstance(scope_id, str) or _UUID.fullmatch(scope_id) is None:
            raise ValueError("scope_id must be a canonical lowercase UUID")
        return self._dir / "orgs" / scope_id

    def channel_scopes(self) -> list[str | None]:
        """All channel scopes persisted on disk: host/default (`None`) plus sorted PME org UUIDs."""
        scopes: list[str | None] = [None]
        orgs_dir = self._dir / "orgs"
        if orgs_dir.is_dir():
            scopes.extend(
                sorted(
                    entry.name
                    for entry in orgs_dir.iterdir()
                    if entry.is_dir() and _UUID.fullmatch(entry.name) is not None
                )
            )
        return scopes

    def channel_set(self, *, scope_id: str | None = None) -> dict[str, Any] | None:
        path = self._scope_dir(scope_id) / "channel_set.json"
        if not path.exists():
            return None
        value: dict[str, Any] = json.loads(path.read_text())
        return value

    def _collect_candidate_rooms(
        self,
        channels: list[dict[str, Any]],
        *,
        scope_id: str | None = None,
        include_legacy: bool = False,
    ) -> set[str]:
        found: set[str] = {
            str(r) for c in channels if isinstance((r := c.get("matrix_room_id")), str) and r
        }
        found.update(self.channel_rooms(scope_id=scope_id).values())
        scoped_stored = self.channel_set(scope_id=scope_id)
        if scoped_stored:
            found.update(
                str(r)
                for c in scoped_stored.get("channels", [])
                if isinstance((r := c.get("matrix_room_id")), str) and r
            )
        if include_legacy:
            found.update(self.channel_rooms().values())
            legacy_stored = self.channel_set()
            if legacy_stored:
                found.update(
                    str(r)
                    for c in legacy_stored.get("channels", [])
                    if isinstance((r := c.get("matrix_room_id")), str) and r
                )
        return found

    def _keep_channel_set_locked(
        self,
        revision: int,
        channels: list[dict[str, Any]],
        all_members: list[str],
        moderation: dict[str, Any] | None = None,
        *,
        scope_id: str | None = None,
        shared_realm: bool = False,
        dedicated_agent: bool = False,
        legacy_deleted_channel_ids: tuple[str, ...] = (),
    ) -> dict[str, Any]:
        original_scoped = self.channel_set(scope_id=scope_id)
        current = original_scoped
        legacy: dict[str, Any] | None = None
        if dedicated_agent and scope_id is not None:
            legacy = self.channel_set()
            if (
                legacy
                and not legacy.get("organisation_id")
                and (
                    current is None
                    or legacy["revision"] > current["revision"]
                    or (
                        moderation is None
                        and any(
                            key in legacy and key not in current
                            for key in ("banned_subjects", "muted_subjects")
                        )
                    )
                )
            ):
                if current is None or legacy["revision"] >= current["revision"]:
                    current = {
                        **legacy,
                        "organisation_id": scope_id,
                        "shared_realm": True,
                        "dedicated_agent": True,
                    }
                else:
                    raise ValueError("legacy moderation cannot be silently dropped")
                self._record_channel_disputes_locked(current["channels"], scope_id=scope_id)
                merged_promo_channels = (
                    *(
                        original_scoped.get("channels", [])
                        if isinstance(original_scoped, dict)
                        else ()
                    ),
                    *current["channels"],
                )
                self._record_resolved_channel_rooms_locked(
                    self.extract_channel_room_sets(merged_promo_channels),
                    scope_id=scope_id,
                )
                self._record_known_room_guest_users_locked(
                    self.extract_room_guest_users(merged_promo_channels),
                    scope_id=scope_id,
                )
                self._record_known_guest_users_locked(
                    self.extract_guest_users(merged_promo_channels),
                    scope_id=scope_id,
                )
                _write(self._scope_dir(scope_id) / "channel_set.json", current)
        if current is not None and int(current["revision"]) > revision:
            return current
        if (
            current is not None
            and any(key in current for key in ("banned_subjects", "muted_subjects"))
            and moderation is None
        ):
            raise ValueError("moderation projection cannot be silently dropped")
        value: dict[str, Any] = {
            "revision": revision,
            "all_members": all_members,
            "channels": channels,
            **(moderation or {}),
            **({"organisation_id": scope_id} if scope_id is not None else {}),
            **({"shared_realm": True} if shared_realm else {}),
            **({"dedicated_agent": True} if dedicated_agent else {}),
            **(
                {"legacy_deleted_channel_ids": list(legacy_deleted_channel_ids)}
                if legacy_deleted_channel_ids
                else {}
            ),
        }
        # Publish the enforcement fence first. A crash between these writes can only
        # leave extra rooms fenced, never expose a new roster on a disputed binding.
        self._record_channel_disputes_locked(channels, scope_id=scope_id)
        prior_scoped_channels = (
            original_scoped.get("channels", []) if isinstance(original_scoped, dict) else []
        )
        current_channels = current.get("channels", []) if isinstance(current, dict) else []
        legacy_channels = (
            legacy.get("channels", [])
            if isinstance(legacy, dict) and not legacy.get("organisation_id")
            else []
        )
        all_harvest_channels = (
            *prior_scoped_channels,
            *current_channels,
            *legacy_channels,
            *channels,
        )
        self._record_resolved_channel_rooms_locked(
            self.extract_channel_room_sets(all_harvest_channels),
            scope_id=scope_id,
        )
        self._record_known_room_guest_users_locked(
            self.extract_room_guest_users(all_harvest_channels),
            scope_id=scope_id,
        )
        self._record_known_guest_users_locked(
            self.extract_guest_users(all_harvest_channels),
            scope_id=scope_id,
        )
        _write(self._scope_dir(scope_id) / "channel_set.json", value)
        return value

    @staticmethod
    def extract_channel_room_sets(channels: Iterable[dict[str, Any]]) -> dict[str, set[str]]:
        by_cid: dict[str, set[str]] = {}
        for ch in channels:
            if isinstance(ch, dict) and ch.get("channel_id") and ch.get("matrix_room_id"):
                by_cid.setdefault(str(ch["channel_id"]), set()).add(str(ch["matrix_room_id"]))
        return by_cid

    @staticmethod
    def extract_fingerprint_room_sets(
        prints: dict[str, dict[str, str]],
    ) -> dict[str, set[str]]:
        by_cid: dict[str, set[str]] = {}
        for cid, info in prints.items():
            if cid and isinstance(info, dict) and info.get("room"):
                by_cid.setdefault(str(cid), set()).add(str(info["room"]))
        return by_cid

    @staticmethod
    def extract_guest_users(channels: Iterable[dict[str, Any]]) -> set[str]:
        return {
            str(grant["user_id"])
            for ch in channels
            if isinstance(ch, dict)
            for grant in (ch.get("guest_grants") or ())
            if isinstance(grant, dict) and grant.get("user_id")
        }

    @staticmethod
    def extract_room_guest_users(channels: Iterable[dict[str, Any]]) -> dict[str, set[str]]:
        by_room: dict[str, set[str]] = {}
        for ch in channels:
            if not isinstance(ch, dict):
                continue
            for grant in ch.get("guest_grants") or ():
                if isinstance(grant, dict) and grant.get("user_id") and grant.get("room_id"):
                    by_room.setdefault(str(grant["room_id"]), set()).add(str(grant["user_id"]))
        return by_room

    def keep_channel_set(
        self,
        revision: int,
        channels: list[dict[str, Any]],
        all_members: list[str],
        moderation: dict[str, Any] | None = None,
        *,
        scope_id: str | None = None,
        shared_realm: bool = False,
        dedicated_agent: bool = False,
        legacy_deleted_channel_ids: tuple[str, ...] = (),
    ) -> dict[str, Any]:
        """Store this set unless a higher revision is stored; return the set now in force."""
        include_legacy = dedicated_agent and scope_id is not None
        while True:
            candidate_rooms = self._collect_candidate_rooms(
                channels, scope_id=scope_id, include_legacy=include_legacy
            )
            with self.lock_rooms(candidate_rooms), self._lock:
                rechecked = self._collect_candidate_rooms(
                    channels, scope_id=scope_id, include_legacy=include_legacy
                )
                if not rechecked <= candidate_rooms:
                    continue
                return self._keep_channel_set_locked(
                    revision,
                    channels,
                    all_members,
                    moderation=moderation,
                    scope_id=scope_id,
                    shared_realm=shared_realm,
                    dedicated_agent=dedicated_agent,
                    legacy_deleted_channel_ids=legacy_deleted_channel_ids,
                )

    def _record_channel_disputes_locked(
        self, channels: list[dict[str, Any]], *, scope_id: str | None = None
    ) -> set[str]:
        rooms = self.channel_rooms(scope_id=scope_id)
        disputed = self.disputed_rooms(scope_id=scope_id)
        bindings = self.channel_disputes(scope_id=scope_id)
        fenced_now: set[str] = set()
        for channel in channels:
            cached = rooms.get(channel["channel_id"])
            bound = channel.get("matrix_room_id")
            if cached and bound and cached != bound:
                existing = set(bindings.get(channel["channel_id"], []))
                if not {cached, bound} <= existing:
                    fenced_now.update((cached, bound))
                disputed.update((cached, bound))
                bindings[channel["channel_id"]] = sorted(existing | {cached, bound})
        if fenced_now:
            self._bump_room_dispute_epochs(fenced_now)
            closed_now = self.closed_owned_rooms(scope_id=scope_id)
            if fenced_now & closed_now:
                _write(
                    self._scope_dir(scope_id) / "closed_owned_rooms.json",
                    sorted(closed_now - fenced_now),
                )
        self.keep_disputed_rooms(disputed, scope_id=scope_id)
        _write(self._scope_dir(scope_id) / "channel_disputes.json", bindings)
        return disputed

    def record_channel_disputes(
        self, channels: list[dict[str, Any]], *, scope_id: str | None = None
    ) -> set[str]:
        """Fence conflicts before publishing a snapshot; omissions never resolve them."""
        while True:
            candidate_rooms = self._collect_candidate_rooms(channels, scope_id=scope_id)
            with self.lock_rooms(candidate_rooms), self._lock:
                if (
                    not self._collect_candidate_rooms(channels, scope_id=scope_id)
                    <= candidate_rooms
                ):
                    continue
                return self._record_channel_disputes_locked(channels, scope_id=scope_id)

    def hold_channel_dispute(
        self, channel_id: str, rooms: set[str], *, scope_id: str | None = None
    ) -> None:
        """Keep an unowned legacy recovery room out of every roster enforcement path."""
        with self.lock_rooms(rooms), self._lock:
            bindings = self.channel_disputes(scope_id=scope_id)
            bindings[channel_id] = sorted(set(bindings.get(channel_id, [])) | rooms)
            merged = self.disputed_rooms(scope_id=scope_id) | rooms
            self._bump_room_dispute_epochs(rooms)
            closed_now = self.closed_owned_rooms(scope_id=scope_id)
            if rooms & closed_now:
                _write(
                    self._scope_dir(scope_id) / "closed_owned_rooms.json",
                    sorted(closed_now - rooms),
                )
            self.keep_disputed_rooms(merged, scope_id=scope_id)
            _write(self._scope_dir(scope_id) / "channel_disputes.json", bindings)

    def channel_disputes(self, *, scope_id: str | None = None) -> dict[str, list[str]]:
        path = self._scope_dir(scope_id) / "channel_disputes.json"
        bindings: dict[str, list[str]] = json.loads(path.read_text()) if path.exists() else {}
        return bindings

    def resolve_channel_dispute(
        self,
        channel_id: str,
        *,
        resolved_rooms: set[str] | None = None,
        keep_unverified: bool = False,
        scope_id: str | None = None,
    ) -> None:
        """Clear a positively repaired binding, including an interrupted older repair."""
        with self._lock:
            bindings = self.channel_disputes(scope_id=scope_id)
            had_channel = channel_id in bindings
            if resolved_rooms is None:
                target_rooms = set(bindings.pop(channel_id, []))
            else:
                existing = set(bindings.get(channel_id, []))
                if keep_unverified:
                    remaining = existing - resolved_rooms
                    if remaining:
                        bindings[channel_id] = sorted(remaining)
                    else:
                        bindings.pop(channel_id, None)
                else:
                    bindings.pop(channel_id, None)
                # Only rooms positively verified/repaired by the caller leave disputed_rooms.
                target_rooms = set(resolved_rooms)
            current_disputed = self.disputed_rooms(scope_id=scope_id) | {
                room for values in bindings.values() for room in values
            }
            if not had_channel and not (target_rooms & current_disputed):
                return
            rooms = self.channel_rooms(scope_id=scope_id)
            stored = self.channel_set(scope_id=scope_id)
            still_disputed = {room for values in bindings.values() for room in values}
            still_disputed.update(
                rooms[cid] for cid in self.held_deleted_channels(scope_id=scope_id) if cid in rooms
            )
            if stored is not None:
                still_disputed.update(
                    room
                    for channel in stored.get("channels", [])
                    if channel.get("matrix_room_id")
                    and rooms.get(channel["channel_id"])
                    and rooms[channel["channel_id"]] != channel["matrix_room_id"]
                    for room in (rooms[channel["channel_id"]], channel["matrix_room_id"])
                )
            next_disputed = (current_disputed - target_rooms) | still_disputed
            if not had_channel and current_disputed == next_disputed:
                return
            # Keep the channel retryable until its room fences have been cleared.
            self.keep_disputed_rooms(next_disputed, scope_id=scope_id)
            _write(self._scope_dir(scope_id) / "channel_disputes.json", bindings)

    def roster_snapshots(
        self,
    ) -> tuple[
        MemberSet | None,
        set[str],
        set[str],
        list[tuple[str | None, dict[str, Any] | None, dict[str, str], set[str]]],
    ]:
        """Read one coherent O(N) snapshot of members, rooms, and dispute fences."""
        with self._lock:
            previous = None
            accumulated_fences: dict[str | None, set[str]] = {}
            all_observed_rooms: set[str] = set()
            for _ in range(3):
                current_members = self.member_set()
                erased = self.erased_accounts()
                scopes = self.channel_scopes()
                raw: list[
                    tuple[
                        str | None,
                        dict[str, Any] | None,
                        dict[str, str],
                        set[str],
                        dict[str, list[str]],
                        set[str],
                    ]
                ] = []
                for scope_id in scopes:
                    stored = self.channel_set(scope_id=scope_id)
                    rooms = self.channel_rooms(scope_id=scope_id)
                    disputed_file = self.disputed_rooms(scope_id=scope_id)
                    bindings = self.channel_disputes(scope_id=scope_id)
                    held = self.held_deleted_channels(scope_id=scope_id)
                    all_observed_rooms.update(rooms.values())
                    all_observed_rooms.update(disputed_file)
                    all_observed_rooms.update(
                        room for values in bindings.values() for room in values
                    )
                    if stored is not None:
                        all_observed_rooms.update(
                            ch["matrix_room_id"]
                            for ch in stored.get("channels", [])
                            if ch.get("matrix_room_id")
                        )
                    raw.append((scope_id, stored, rooms, disputed_file, bindings, held))
                legacy_set = raw[0][1] if raw and raw[0][0] is None else None
                unreconciled: set[str] = set()
                if legacy_set and not legacy_set.get("organisation_id"):
                    dedicated_indices = [
                        idx
                        for idx, (sid, st, _, _, _, _) in enumerate(raw)
                        if sid is not None and st and st.get("dedicated_agent") is True
                    ]
                    if dedicated_indices:
                        for idx in [0, *dedicated_indices]:
                            _, st, rms, _, _, _ = raw[idx]
                            unreconciled.update(rms.values())
                            unreconciled.update(
                                ch["matrix_room_id"]
                                for ch in (st or {}).get("channels", [])
                                if ch.get("matrix_room_id")
                            )
                all_observed_rooms.update(unreconciled)
                snapshots: list[
                    tuple[str | None, dict[str, Any] | None, dict[str, str], set[str]]
                ] = []
                for scope_id, stored, rooms, disputed_file, bindings, held in raw:
                    fences = set(disputed_file)
                    fences.update(room for values in bindings.values() for room in values)
                    fences.update(rooms[cid] for cid in held if cid in rooms)
                    if stored is not None:
                        listed_ids = {ch["channel_id"] for ch in stored.get("channels", [])}
                        fences.update(room for cid, room in rooms.items() if cid not in listed_ids)
                        for ch in stored.get("channels", []):
                            bound = ch.get("matrix_room_id")
                            cached = rooms.get(ch["channel_id"])
                            if bound and cached != bound:
                                fences.add(bound)
                                if cached:
                                    fences.add(cached)
                    prev_fences = accumulated_fences.setdefault(scope_id, set())
                    prev_fences.update(fences)
                    snapshots.append((scope_id, stored, rooms, set(prev_fences)))
                token = (current_members, erased, raw)
                if token == previous:
                    return current_members, erased, unreconciled, snapshots
                previous = token
            # Concurrent external writes changed disk state across all three passes:
            # fail closed by fencing every room observed across all attempts and scopes.
            return current_members, erased, set(all_observed_rooms), snapshots

    def unreconciled_dedicated_rooms(self) -> set[str]:
        """Fence both snapshots while a dedicated migration remains interrupted."""
        legacy = self.channel_set()
        if not legacy or legacy.get("organisation_id"):
            return set()
        scopes = [
            scope_id
            for scope_id in self.channel_scopes()
            if scope_id is not None
            and (stored := self.channel_set(scope_id=scope_id))
            and stored.get("dedicated_agent") is True
        ]
        if not scopes:
            return set()
        rooms: set[str] = set()
        for scope_id in [None, *scopes]:
            rooms.update(self.channel_rooms(scope_id=scope_id).values())
            stored = self.channel_set(scope_id=scope_id) or {}
            rooms.update(
                channel["matrix_room_id"]
                for channel in stored.get("channels", [])
                if channel.get("matrix_room_id")
            )
        return rooms

    def migrate_dedicated_channel_scope(self, scope_id: str) -> None:
        """Adopt pre-scoping state only for Core's own-credential migration command.

        Persist every destination before removing any source. Repeating an interrupted
        migration preserves scoped bindings and still tracks deleted legacy channels.
        """
        while True:
            candidate_rooms = self._collect_candidate_rooms(
                [], scope_id=scope_id, include_legacy=True
            )
            candidate_rooms.update(self.disputed_rooms())
            candidate_rooms.update(self.disputed_rooms(scope_id=scope_id))
            with self.lock_rooms(candidate_rooms), self._lock:
                rechecked = self._collect_candidate_rooms(
                    [], scope_id=scope_id, include_legacy=True
                )
                rechecked.update(self.disputed_rooms())
                rechecked.update(self.disputed_rooms(scope_id=scope_id))
                if not rechecked <= candidate_rooms:
                    continue
                legacy = self.channel_set()
                if legacy is None or legacy.get("organisation_id"):
                    return
                legacy_rooms = self.channel_rooms()
                pre_scoped_rooms = self.channel_rooms(scope_id=scope_id)
                if any(
                    channel in pre_scoped_rooms and pre_scoped_rooms[channel] != room
                    for channel, room in legacy_rooms.items()
                ):
                    raise ValueError("legacy and scoped room bindings conflict")
                root_v2 = self._guest_history_v2(scope_id=None)
                pre_scope_v2 = self._guest_history_v2(scope_id=scope_id) or {}
                pre_root_prints = self.channel_fingerprints()
                pre_scope_prints = self.channel_fingerprints(scope_id=scope_id)
                scoped_set = self.channel_set(scope_id=scope_id) or legacy
                legacy_channels = legacy.get("channels", []) if isinstance(legacy, dict) else ()
                scoped_channels = (
                    scoped_set.get("channels", []) if isinstance(scoped_set, dict) else ()
                )
                cross_cid_to_rooms: dict[str, set[str]] = {}
                for src_map in (
                    self._extract_v2_resolved_rooms(root_v2),
                    self._extract_v2_resolved_rooms(pre_scope_v2),
                    self.extract_fingerprint_room_sets(pre_root_prints),
                    self.extract_fingerprint_room_sets(pre_scope_prints),
                    self.extract_channel_room_sets(legacy_channels),
                    self.extract_channel_room_sets(scoped_channels),
                    {str(cid): {str(rid)} for cid, rid in legacy_rooms.items() if cid and rid},
                    {str(cid): {str(rid)} for cid, rid in pre_scoped_rooms.items() if cid and rid},
                ):
                    for cid, rids in src_map.items():
                        if cid and rids:
                            cross_cid_to_rooms.setdefault(cid, set()).update(rids)
                # Never mutate root source files before every destination file is persisted;
                # resolve destination pending entries (pre-R40, v5, and v6) against cross_cid_to_rooms first.
                self._record_resolved_channel_rooms_locked(cross_cid_to_rooms, scope_id=scope_id)
                root_room_guests = {
                    k: set(v) for k, v in self.known_room_guest_users().items() if k != "*" and v
                }
                for rid, users in self.extract_room_guest_users(legacy_channels).items():
                    if users:
                        root_room_guests.setdefault(rid, set()).update(users)
                root_legacy_guests = self.known_guest_users()
                root_pending: dict[str, set[str]] = self._extract_v2_pending_map(root_v2)
                if root_v2 is None and root_legacy_guests:
                    root_cids = {
                        str(ch["channel_id"])
                        for ch in legacy_channels
                        if isinstance(ch, dict) and ch.get("channel_id")
                    }
                    root_disk_map: dict[str, set[str]] = {}
                    for src_map in (
                        self.extract_fingerprint_room_sets(pre_root_prints),
                        self.extract_channel_room_sets(legacy_channels),
                        {str(cid): {str(rid)} for cid, rid in legacy_rooms.items() if cid and rid},
                    ):
                        for cid, rids in src_map.items():
                            if cid and rids:
                                root_disk_map.setdefault(cid, set()).update(rids)
                    root_existing_rooms = (
                        {r for rids in root_disk_map.values() for r in rids}
                        | {r for cid in root_cids for r in cross_cid_to_rooms.get(cid, ())}
                        | set(root_room_guests.keys())
                    )
                    for rid in root_existing_rooms:
                        root_room_guests.setdefault(rid, set()).update(root_legacy_guests)
                    for cid in root_cids:
                        if cid not in cross_cid_to_rooms:
                            root_pending.setdefault(cid, set()).update(root_legacy_guests)
                self._keep_channel_set_locked(
                    scoped_set["revision"],
                    scoped_set["channels"],
                    scoped_set["all_members"],
                    moderation={
                        key: scoped_set[key]
                        for key in ("banned_subjects", "muted_subjects")
                        if key in scoped_set
                    }
                    or None,
                    scope_id=scope_id,
                    shared_realm=True,
                    dedicated_agent=True,
                    legacy_deleted_channel_ids=tuple(
                        scoped_set.get("legacy_deleted_channel_ids", [])
                    ),
                )
                rooms = self.channel_rooms()
                scoped = self.channel_rooms(scope_id=scope_id)
                if any(
                    channel in scoped and scoped[channel] != room for channel, room in rooms.items()
                ):
                    raise ValueError("legacy and scoped room bindings conflict")
                merged_rooms = {**rooms, **scoped}
                self.keep_channel_rooms(merged_rooms, scope_id=scope_id)
                # Imported legacy bindings were not available to _keep_channel_set_locked's check.
                # Fence them before removing the source snapshot's migration-wide fence.
                migrated = self.channel_set(scope_id=scope_id)
                if migrated is not None:
                    self._record_channel_disputes_locked(migrated["channels"], scope_id=scope_id)
                raw_all_prints = {
                    **self.channel_fingerprints(),
                    **self.channel_fingerprints(scope_id=scope_id),
                }
                mig_channels = (
                    *legacy_channels,
                    *scoped_channels,
                    *(migrated.get("channels", []) if isinstance(migrated, dict) else ()),
                )
                scope_v2 = self._guest_history_v2(scope_id=scope_id) or {}
                mig_cid_to_rooms: dict[str, set[str]] = {
                    cid: set(rids) for cid, rids in cross_cid_to_rooms.items()
                }
                for src_map in (
                    self._extract_v2_resolved_rooms(scope_v2),
                    self.extract_fingerprint_room_sets(raw_all_prints),
                    self.extract_channel_room_sets(mig_channels),
                    {str(cid): {str(rid)} for cid, rid in merged_rooms.items() if cid and rid},
                ):
                    for cid, rids in src_map.items():
                        if cid and rids:
                            mig_cid_to_rooms.setdefault(cid, set()).update(rids)
                merged_pending: dict[str, set[str]] = {
                    cid: set(users) for cid, users in root_pending.items()
                }
                for src_v2 in (pre_scope_v2, scope_v2):
                    for cid, users in self._extract_v2_pending_map(src_v2).items():
                        merged_pending.setdefault(cid, set()).update(users)
                merged_room_guests = {rid: set(users) for rid, users in root_room_guests.items()}
                for rid, users in self.known_room_guest_users(scope_id=scope_id).items():
                    if rid != "*" and users:
                        merged_room_guests.setdefault(rid, set()).update(users)
                for rid, users in self.extract_room_guest_users(mig_channels).items():
                    if users:
                        merged_room_guests.setdefault(rid, set()).update(users)
                unresolved_pending: dict[str, set[str]] = {}
                for cid, p_users in merged_pending.items():
                    if cid in mig_cid_to_rooms:
                        if p_users:
                            for rid in mig_cid_to_rooms[cid]:
                                merged_room_guests.setdefault(rid, set()).update(p_users)
                    elif p_users:
                        unresolved_pending[cid] = set(p_users)
                all_migrated_guest_rooms = {
                    rid for rid, users in merged_room_guests.items() if users
                }
                merged_prints = {
                    cid: info
                    for cid, info in raw_all_prints.items()
                    if not (isinstance(info, dict) and info.get("room") in all_migrated_guest_rooms)
                }
                sorted_unresolved = {
                    cid: sorted(users) for cid, users in sorted(unresolved_pending.items()) if users
                }
                sorted_mig_resolved = {
                    cid: sorted(rids) for cid, rids in sorted(mig_cid_to_rooms.items()) if rids
                }
                self._merge_known_room_guest_users_file_locked(
                    merged_room_guests, scope_id=scope_id
                )
                _write(
                    self._scope_dir(scope_id) / "guest_history_v2.json",
                    {
                        "version": 0,
                        "pending_channel_guests": sorted_unresolved,
                        "resolved_channel_rooms": sorted_mig_resolved,
                    },
                )
                self._in_v0_fp_trim += 1
                try:
                    self.keep_channel_fingerprints(merged_prints, scope_id=scope_id)
                finally:
                    self._in_v0_fp_trim -= 1
                _write(
                    self._scope_dir(scope_id) / "guest_history_v2.json",
                    {
                        "version": _GUEST_HISTORY_MARKER_VERSION,
                        "pending_channel_guests": sorted_unresolved,
                        "resolved_channel_rooms": sorted_mig_resolved,
                    },
                )
                self._record_known_guest_users_locked(
                    self.known_guest_users() | self.extract_guest_users(mig_channels),
                    scope_id=scope_id,
                )
                self.keep_calls_owed(
                    self.calls_owed() | self.calls_owed(scope_id=scope_id), scope_id=scope_id
                )
                merged_disputed = self.disputed_rooms() | self.disputed_rooms(scope_id=scope_id)
                if merged_disputed:
                    self._bump_room_dispute_epochs(merged_disputed)
                self.keep_disputed_rooms(merged_disputed, scope_id=scope_id)
                self.keep_held_deleted_channels(
                    self.held_deleted_channels() | self.held_deleted_channels(scope_id=scope_id),
                    scope_id=scope_id,
                )
                bindings = self.channel_disputes(scope_id=scope_id)
                for channel_id, values in self.channel_disputes().items():
                    bindings[channel_id] = sorted(set(values) | set(bindings.get(channel_id, [])))
                _write(self._scope_dir(scope_id) / "channel_disputes.json", bindings)
                for name in (
                    "held_deleted_channels",
                    "channel_disputes",
                    "channel_rooms",
                    "channel_fingerprints",
                    "calls_owed",
                    "disputed_rooms",
                    "known_guest_users",
                    "known_room_guest_users",
                    "guest_history_v2",
                    "channel_set",
                ):
                    (self._dir / f"{name}.json").unlink(missing_ok=True)
                return

    def channel_rooms(self, *, scope_id: str | None = None) -> dict[str, str]:
        """channel id → the Matrix room the agent made for it."""
        path = self._scope_dir(scope_id) / "channel_rooms.json"
        rooms: dict[str, str] = json.loads(path.read_text()) if path.exists() else {}
        return rooms

    def keep_channel_rooms(self, rooms: dict[str, str], *, scope_id: str | None = None) -> None:
        with self._lock:
            combined: dict[str, set[str]] = {}
            for src in (self.channel_rooms(scope_id=scope_id), rooms):
                for cid, rid in src.items():
                    if cid and rid:
                        combined.setdefault(str(cid), set()).add(str(rid))
            if combined:
                self._record_resolved_channel_rooms_locked(combined, scope_id=scope_id)
            _write(self._scope_dir(scope_id) / "channel_rooms.json", rooms)

    def held_deleted_channels(self, *, scope_id: str | None = None) -> set[str]:
        return set(self.held_deleted_channel_queue(scope_id=scope_id))

    def held_deleted_channel_queue(self, *, scope_id: str | None = None) -> list[str]:
        path = self._scope_dir(scope_id) / "held_deleted_channels.json"
        if not path.exists():
            return []
        seen: dict[str, None] = {}
        for item in json.loads(path.read_text()):
            seen.setdefault(str(item))
        return list(seen)

    def keep_held_deleted_channel_queue(
        self, channels: list[str], *, scope_id: str | None = None
    ) -> None:
        with self._lock:
            seen: dict[str, None] = {}
            for item in channels:
                seen.setdefault(item)
            _write(self._scope_dir(scope_id) / "held_deleted_channels.json", list(seen))

    def keep_held_deleted_channels(
        self, channels: set[str], *, scope_id: str | None = None
    ) -> None:
        with self._lock:
            _write(self._scope_dir(scope_id) / "held_deleted_channels.json", sorted(channels))

    def disputed_rooms(self, *, scope_id: str | None = None) -> set[str]:
        """Matrix bindings which no enforcement path may treat as authoritative."""
        path = self._scope_dir(scope_id) / "disputed_rooms.json"
        return set(json.loads(path.read_text())) if path.exists() else set()

    def keep_disputed_rooms(self, rooms: set[str], *, scope_id: str | None = None) -> None:
        with self._lock:
            _write(self._scope_dir(scope_id) / "disputed_rooms.json", sorted(rooms))

    def closed_owned_rooms(self, *, scope_id: str | None = None) -> set[str]:
        path = self._scope_dir(scope_id) / "closed_owned_rooms.json"
        return set(json.loads(path.read_text())) if path.exists() else set()

    def record_closed_owned_room(self, room_id: str, *, scope_id: str | None = None) -> None:
        with self._lock:
            current = self.closed_owned_rooms(scope_id=scope_id)
            if room_id not in current:
                current.add(room_id)
                _write(self._scope_dir(scope_id) / "closed_owned_rooms.json", sorted(current))

    def pending_deleted_channel_rooms(self, *, scope_id: str | None = None) -> dict[str, str]:
        path = self._scope_dir(scope_id) / "pending_deleted_channel_rooms.json"
        if not path.exists():
            return {}
        loaded = json.loads(path.read_text())
        return {str(k): str(v) for k, v in loaded.items()} if isinstance(loaded, dict) else {}

    def record_pending_deleted_channel_room(
        self, channel_id: str, room_id: str, *, scope_id: str | None = None
    ) -> None:
        with self._lock:
            current = self.pending_deleted_channel_rooms(scope_id=scope_id)
            if current.get(channel_id) != room_id:
                current[channel_id] = room_id
                _write(
                    self._scope_dir(scope_id) / "pending_deleted_channel_rooms.json",
                    dict(sorted(current.items())),
                )

    def clear_pending_deleted_channel_room(
        self, channel_id: str, *, scope_id: str | None = None
    ) -> None:
        with self._lock:
            current = self.pending_deleted_channel_rooms(scope_id=scope_id)
            if channel_id in current:
                current.pop(channel_id, None)
                _write(
                    self._scope_dir(scope_id) / "pending_deleted_channel_rooms.json",
                    dict(sorted(current.items())),
                )

    def known_guest_users(self, *, scope_id: str | None = None) -> set[str]:
        path = self._scope_dir(scope_id) / "known_guest_users.json"
        return set(json.loads(path.read_text())) if path.exists() else set()

    def _record_known_guest_users_locked(
        self, users: set[str], *, scope_id: str | None = None
    ) -> None:
        if not users:
            return
        current = self.known_guest_users(scope_id=scope_id)
        if not users <= current:
            _write(self._scope_dir(scope_id) / "known_guest_users.json", sorted(current | users))

    def record_known_guest_users(self, users: set[str], *, scope_id: str | None = None) -> None:
        if not users:
            return
        with self._lock:
            self._record_known_guest_users_locked(users, scope_id=scope_id)

    def known_room_guest_users(self, *, scope_id: str | None = None) -> dict[str, set[str]]:
        path = self._scope_dir(scope_id) / "known_room_guest_users.json"
        if not path.exists():
            return {}
        loaded = json.loads(path.read_text())
        if not isinstance(loaded, dict):
            return {}
        return {
            str(rid): {str(u) for u in users}
            for rid, users in loaded.items()
            if isinstance(users, list)
        }

    def _guest_history_v2(self, *, scope_id: str | None = None) -> dict[str, Any] | None:
        path = self._scope_dir(scope_id) / "guest_history_v2.json"
        if not path.exists():
            return None
        loaded = json.loads(path.read_text())
        return loaded if isinstance(loaded, dict) else None

    @staticmethod
    def _extract_v2_pending_map(marker: dict[str, Any] | None) -> dict[str, set[str]]:
        if not isinstance(marker, dict):
            return {}
        out: dict[str, set[str]] = {}
        raw_pending = marker.get("pending_channel_guests")
        if isinstance(raw_pending, dict):
            for cid, users in raw_pending.items():
                if cid and isinstance(users, list):
                    cleaned = {str(u) for u in users if u}
                    if cleaned:
                        out.setdefault(str(cid), set()).update(cleaned)
        legacy_unmapped = marker.get("unmapped_channels")
        legacy_guests = marker.get("guests")
        if isinstance(legacy_unmapped, list) and isinstance(legacy_guests, list):
            cleaned_legacy = {str(u) for u in legacy_guests if u}
            if cleaned_legacy:
                for cid in legacy_unmapped:
                    if cid:
                        out.setdefault(str(cid), set()).update(cleaned_legacy)
        return out

    @staticmethod
    def _extract_v2_resolved_rooms(marker: dict[str, Any] | None) -> dict[str, set[str]]:
        if not isinstance(marker, dict):
            return {}
        raw = marker.get("resolved_channel_rooms")
        if not isinstance(raw, dict):
            return {}
        out: dict[str, set[str]] = {}
        for cid, val in raw.items():
            if not cid:
                continue
            if isinstance(val, str) and val:
                out.setdefault(str(cid), set()).add(val)
            elif isinstance(val, list):
                cleaned = {str(r) for r in val if r}
                if cleaned:
                    out.setdefault(str(cid), set()).update(cleaned)
        return out

    def _record_resolved_channel_rooms_locked(
        self,
        cid_to_rooms: dict[str, set[str]],
        *,
        scope_id: str | None = None,
        trim_fingerprints: bool = True,
    ) -> tuple[set[str], dict[str, Any] | None]:
        cleaned = {
            str(cid): {str(r) for r in rids if r}
            for cid, rids in cid_to_rooms.items()
            if cid and rids
        }
        cleaned = {cid: rids for cid, rids in cleaned.items() if rids}
        on_disk_prints = self.channel_fingerprints(scope_id=scope_id)
        if on_disk_prints:
            for cid, rids in self.extract_fingerprint_room_sets(on_disk_prints).items():
                if cid and rids:
                    cleaned.setdefault(cid, set()).update(rids)
        upg_invalidated, upg_done_marker = self._upgrade_pre_r40_room_guests_locked(
            scope_id=scope_id,
            extra_cid_to_rooms=cleaned,
            trim_fingerprints=trim_fingerprints,
        )
        cur_prints = self.channel_fingerprints(scope_id=scope_id) if trim_fingerprints else {}
        if cur_prints:
            for cid, rids in self.extract_fingerprint_room_sets(cur_prints).items():
                if cid and rids:
                    cleaned.setdefault(cid, set()).update(rids)
        if not cleaned:
            return upg_invalidated, upg_done_marker
        v2 = self._guest_history_v2(scope_id=scope_id)
        resolved_rooms = self._extract_v2_resolved_rooms(v2)
        pending_map = self._extract_v2_pending_map(v2)
        newly_resolved_rooms: dict[str, set[str]] = {}
        changed = False
        for cid, rids in cleaned.items():
            existing_rids = resolved_rooms.setdefault(cid, set())
            if not rids <= existing_rids:
                existing_rids.update(rids)
                changed = True
            if cid in pending_map:
                guests = pending_map.pop(cid)
                changed = True
                if guests:
                    for rid in existing_rids:
                        newly_resolved_rooms.setdefault(rid, set()).update(guests)
        if not changed:
            return upg_invalidated, upg_done_marker
        sorted_pending = {cid: sorted(users) for cid, users in sorted(pending_map.items()) if users}
        sorted_resolved = {
            cid: sorted(rids) for cid, rids in sorted(resolved_rooms.items()) if rids
        }
        v2_path = self._scope_dir(scope_id) / "guest_history_v2.json"
        done_marker: dict[str, Any] = {
            "version": _GUEST_HISTORY_MARKER_VERSION,
            "pending_channel_guests": sorted_pending,
            "resolved_channel_rooms": sorted_resolved,
        }
        if not newly_resolved_rooms:
            if upg_done_marker is not None and not trim_fingerprints:
                _write(
                    v2_path,
                    {
                        "version": 0,
                        "pending_channel_guests": sorted_pending,
                        "resolved_channel_rooms": sorted_resolved,
                    },
                )
                return upg_invalidated, done_marker
            _write(v2_path, done_marker)
            return upg_invalidated, None
        self._merge_known_room_guest_users_file_locked(newly_resolved_rooms, scope_id=scope_id)
        _write(
            v2_path,
            {
                "version": 0,
                "pending_channel_guests": sorted_pending,
                "resolved_channel_rooms": sorted_resolved,
            },
        )
        invalidated = upg_invalidated | set(newly_resolved_rooms)
        if trim_fingerprints:
            if cur_prints:
                trimmed = {
                    cid: info
                    for cid, info in cur_prints.items()
                    if not (isinstance(info, dict) and info.get("room") in invalidated)
                }
                if trimmed != cur_prints:
                    self._in_v0_fp_trim += 1
                    try:
                        self.keep_channel_fingerprints(trimmed, scope_id=scope_id)
                    finally:
                        self._in_v0_fp_trim -= 1
            _write(v2_path, done_marker)
            return invalidated, None
        return invalidated, done_marker

    def known_guest_users_for_room(
        self,
        room_id: str,
        *,
        channel_id: str | None = None,
        scope_id: str | None = None,
    ) -> set[str]:
        if channel_id is not None:
            scope_dir = self._scope_dir(scope_id)
            v2 = self._guest_history_v2(scope_id=scope_id)
            needs_upgrade = (
                v2 is not None and v2.get("version") != _GUEST_HISTORY_MARKER_VERSION
            ) or (
                v2 is None
                and (
                    (scope_dir / "known_guest_users.json").exists()
                    or (scope_dir / "known_room_guest_users.json").exists()
                )
            )
            if needs_upgrade or channel_id in self._extract_v2_pending_map(v2):
                with self._lock:
                    self._record_resolved_channel_rooms_locked(
                        {channel_id: {room_id}}, scope_id=scope_id
                    )
        else:
            self.upgrade_pre_r40_room_guests(scope_id=scope_id)
        by_room = self.known_room_guest_users(scope_id=scope_id)
        return set(by_room.get(room_id, set()))

    def _upgrade_pre_r40_room_guests_locked(
        self,
        *,
        scope_id: str | None = None,
        extra_cid_to_rooms: dict[str, set[str]] | None = None,
        trim_fingerprints: bool = True,
    ) -> tuple[set[str], dict[str, Any] | None]:
        scope_dir = self._scope_dir(scope_id)
        v2_path = scope_dir / "guest_history_v2.json"
        existing_v2 = self._guest_history_v2(scope_id=scope_id)
        if existing_v2 is not None and existing_v2.get("version") == _GUEST_HISTORY_MARKER_VERSION:
            return set(), None
        has_legacy_global = (scope_dir / "known_guest_users.json").exists()
        has_partial_room = (scope_dir / "known_room_guest_users.json").exists()
        if not has_legacy_global and not has_partial_room and existing_v2 is None:
            return set(), None
        legacy_guests = self.known_guest_users(scope_id=scope_id)
        stored = self.channel_set(scope_id=scope_id)
        stored_channels = stored.get("channels", []) if isinstance(stored, dict) else ()
        stored_cids = {
            str(ch["channel_id"])
            for ch in stored_channels
            if isinstance(ch, dict) and ch.get("channel_id")
        }
        rooms_map = self.channel_rooms(scope_id=scope_id)
        prints_map = self.channel_fingerprints(scope_id=scope_id)
        by_room = {
            k: v for k, v in self.known_room_guest_users(scope_id=scope_id).items() if k != "*"
        }
        disk_cid_to_rooms: dict[str, set[str]] = self._extract_v2_resolved_rooms(existing_v2)
        for src_map in (
            self.extract_fingerprint_room_sets(prints_map),
            self.extract_channel_room_sets(stored_channels),
            {str(cid): {str(rid)} for cid, rid in rooms_map.items() if cid and rid},
        ):
            for cid, rids in src_map.items():
                if cid and rids:
                    disk_cid_to_rooms.setdefault(cid, set()).update(rids)
        cid_to_rooms: dict[str, set[str]] = {
            cid: set(rids) for cid, rids in disk_cid_to_rooms.items()
        }
        if extra_cid_to_rooms:
            for cid, rids in extra_cid_to_rooms.items():
                if cid and rids:
                    cid_to_rooms.setdefault(str(cid), set()).update(str(r) for r in rids if r)
        existing_rooms = (
            {r for rids in disk_cid_to_rooms.values() for r in rids}
            | {r for cid in stored_cids for r in cid_to_rooms.get(cid, ())}
            | set(self.extract_room_guest_users(stored_channels).keys())
            | set(by_room.keys())
        )
        if existing_v2 is None and legacy_guests:
            for rid in existing_rooms:
                by_room.setdefault(rid, set()).update(legacy_guests)
        prior_pending = self._extract_v2_pending_map(existing_v2)
        pending_out: dict[str, set[str]] = {}
        for cid, p_guests in prior_pending.items():
            if cid in cid_to_rooms:
                for rid in cid_to_rooms[cid]:
                    by_room.setdefault(rid, set()).update(p_guests)
            elif p_guests:
                pending_out.setdefault(cid, set()).update(p_guests)
        if existing_v2 is None and legacy_guests:
            for ch in stored_channels:
                if (
                    isinstance(ch, dict)
                    and ch.get("channel_id")
                    and str(ch["channel_id"]) not in cid_to_rooms
                ):
                    pending_out.setdefault(str(ch["channel_id"]), set()).update(legacy_guests)
        sorted_pending = {cid: sorted(users) for cid, users in sorted(pending_out.items()) if users}
        sorted_resolved = {cid: sorted(rids) for cid, rids in sorted(cid_to_rooms.items()) if rids}
        _write(
            scope_dir / "known_room_guest_users.json",
            {rid: sorted(users) for rid, users in sorted(by_room.items())},
        )
        _write(
            v2_path,
            {
                "version": 0,
                "pending_channel_guests": sorted_pending,
                "resolved_channel_rooms": sorted_resolved,
            },
        )
        rooms_with_guests = {rid for rid, users in by_room.items() if users}
        upgrade_done_marker: dict[str, Any] = {
            "version": _GUEST_HISTORY_MARKER_VERSION,
            "pending_channel_guests": sorted_pending,
            "resolved_channel_rooms": sorted_resolved,
        }
        if not trim_fingerprints:
            return rooms_with_guests, upgrade_done_marker
        if rooms_with_guests and prints_map:
            trimmed_prints = {
                cid: info
                for cid, info in prints_map.items()
                if not (isinstance(info, dict) and info.get("room") in rooms_with_guests)
            }
            if trimmed_prints != prints_map:
                self._in_v0_fp_trim += 1
                try:
                    self.keep_channel_fingerprints(trimmed_prints, scope_id=scope_id)
                finally:
                    self._in_v0_fp_trim -= 1
        _write(v2_path, upgrade_done_marker)
        return rooms_with_guests, None

    def upgrade_pre_r40_room_guests(self, *, scope_id: str | None = None) -> None:
        scope_dir = self._scope_dir(scope_id)
        existing_v2 = self._guest_history_v2(scope_id=scope_id)
        if existing_v2 is not None and existing_v2.get("version") == _GUEST_HISTORY_MARKER_VERSION:
            return
        if (
            not (scope_dir / "known_guest_users.json").exists()
            and not (scope_dir / "known_room_guest_users.json").exists()
            and existing_v2 is None
        ):
            return
        with self._lock:
            self._upgrade_pre_r40_room_guests_locked(scope_id=scope_id)

    def _merge_known_room_guest_users_file_locked(
        self, by_room: dict[str, set[str]], *, scope_id: str | None = None
    ) -> None:
        if not by_room:
            return
        current = {
            k: v for k, v in self.known_room_guest_users(scope_id=scope_id).items() if k != "*"
        }
        changed = False
        for rid, users in by_room.items():
            if not users:
                continue
            existing = current.setdefault(rid, set())
            if not users <= existing:
                existing.update(users)
                changed = True
        if changed:
            _write(
                self._scope_dir(scope_id) / "known_room_guest_users.json",
                {rid: sorted(users) for rid, users in sorted(current.items())},
            )

    def _record_known_room_guest_users_locked(
        self, by_room: dict[str, set[str]], *, scope_id: str | None = None
    ) -> None:
        self._upgrade_pre_r40_room_guests_locked(scope_id=scope_id)
        scope_dir = self._scope_dir(scope_id)
        v2_path = scope_dir / "guest_history_v2.json"
        if not v2_path.exists():
            _write(
                v2_path,
                {
                    "version": _GUEST_HISTORY_MARKER_VERSION,
                    "pending_channel_guests": {},
                    "resolved_channel_rooms": {},
                },
            )
        self._merge_known_room_guest_users_file_locked(by_room, scope_id=scope_id)

    def record_known_room_guest_users(
        self, by_room: dict[str, set[str]], *, scope_id: str | None = None
    ) -> None:
        if not by_room:
            return
        with self._lock:
            self._record_known_room_guest_users_locked(by_room, scope_id=scope_id)

    def channel_fingerprints(self, *, scope_id: str | None = None) -> dict[str, dict[str, str]]:
        """channel id → {"room": room id, "state": digest} of the room state last applied whole."""
        path = self._scope_dir(scope_id) / "channel_fingerprints.json"
        prints: dict[str, dict[str, str]] = json.loads(path.read_text()) if path.exists() else {}
        return prints

    def keep_channel_fingerprints(
        self, prints: dict[str, dict[str, str]], *, scope_id: str | None = None
    ) -> None:
        with self._lock:
            if self._in_v0_fp_trim > 0:
                _write(self._scope_dir(scope_id) / "channel_fingerprints.json", prints)
                return
            v2_before = self._guest_history_v2(scope_id=scope_id)
            had_unfinished_upgrade = (
                v2_before is not None and v2_before.get("version") != _GUEST_HISTORY_MARKER_VERSION
            ) or (
                v2_before is None
                and (
                    (self._scope_dir(scope_id) / "known_guest_users.json").exists()
                    or (self._scope_dir(scope_id) / "known_room_guest_users.json").exists()
                )
            )
            fp_rooms: dict[str, set[str]] = {}
            for src in (self.channel_fingerprints(scope_id=scope_id), prints):
                for cid, rids in self.extract_fingerprint_room_sets(src).items():
                    fp_rooms.setdefault(cid, set()).update(rids)
            invalidated: set[str] = set()
            v5_after: dict[str, Any] | None = None
            if fp_rooms or had_unfinished_upgrade:
                invalidated, v5_after = self._record_resolved_channel_rooms_locked(
                    fp_rooms, scope_id=scope_id, trim_fingerprints=False
                )
                if had_unfinished_upgrade:
                    invalidated |= {
                        rid
                        for rid, users in self.known_room_guest_users(scope_id=scope_id).items()
                        if rid != "*" and users
                    }
            prints_to_write = (
                {
                    cid: info
                    for cid, info in prints.items()
                    if not (isinstance(info, dict) and info.get("room") in invalidated)
                }
                if invalidated
                else prints
            )
            _write(self._scope_dir(scope_id) / "channel_fingerprints.json", prints_to_write)
            if v5_after is not None:
                _write(self._scope_dir(scope_id) / "guest_history_v2.json", v5_after)

    def calls_owed(self, *, scope_id: str | None = None) -> set[str]:
        """Audio rooms whose call still holds someone the agent removed: checked again each pass
        until LiveKit has answered for them."""
        path = self._scope_dir(scope_id) / "calls_owed.json"
        return set(json.loads(path.read_text())) if path.exists() else set()

    def keep_calls_owed(self, rooms: set[str], *, scope_id: str | None = None) -> None:
        _write(self._scope_dir(scope_id) / "calls_owed.json", sorted(rooms))

    def posted_notices(self) -> set[str]:
        path = self._dir / "notices.json"
        return set(json.loads(path.read_text())) if path.exists() else set()

    def record_notice(self, notice_id: str) -> None:
        """Recorded right after the notice is sent: a crash between the two resends it once, and
        Synapse drops that resend because the transaction id is the notice id."""
        _write(self._dir / "notices.json", sorted(self.posted_notices() | {notice_id}))

    # -- erased messaging accounts (ADR-0018) ------------------------------------------------

    def erased_accounts(self) -> set[str]:
        path = self._dir / "erased.json"
        return set(json.loads(path.read_text())) if path.exists() else set()

    def record_erased(self, user_id: str) -> None:
        """An erasure is final: recorded once done, never asked of Synapse again."""
        with self._lock:
            _write(self._dir / "erased.json", sorted(self.erased_accounts() | {user_id}))
