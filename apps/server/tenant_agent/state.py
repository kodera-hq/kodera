"""The agent's local state on the VM: the command ledger (a command delivered twice is executed
once, its stored result is replayed), the latest member set applied and the Matrix session
exchange's durable records (ADR-0027)."""

import contextlib
import errno
import hashlib
import json
import math
import os
import re
import threading
import time
from collections.abc import Callable, Iterable, Iterator
from dataclasses import dataclass
from pathlib import Path
from time import monotonic
from typing import Any

from .core_api import utc_instant_valid
from .synapse import livekit_room

_UUID = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
_GUEST_HISTORY_MARKER_VERSION = 6

# The Matrix session exchange (ADR-0027).
DEVICE_ID = re.compile(r"KDR[A-Z2-7]{26}")
JTI_RETENTION_S = 60  # a consumed `jti` is refused until its `exp` plus this
WATERMARK_RETENTION_S = 15 * 60  # longer than any admissible ID token
RESWEEP_DELAY_S = 170  # the assertion's 150 s acceptance window plus the login's 20 s timeout


class CutoffDeadlineError(Exception):
    """A sign-out's budget ran out, or its caller stopped waiting, before its cutoff was
    published: nothing further is written."""


def _write(path: Path, value: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(".tmp")
    temporary.write_text(json.dumps(value))
    os.chmod(temporary, 0o600)
    os.replace(temporary, path)  # atomic: a crash leaves the old file or the new one


_synced_exchange_dirs: set[Path] = set()


def _write_durable(
    path: Path, value: Any, *, before_replace: Callable[[], None] | None = None
) -> None:
    """`_write` for the exchange's records, which must survive a power loss as well as a crash:
    the file is created owner-only, flushed to disk before the rename, and the rename is flushed
    with its directory. A consumed `jti` or a sign-out watermark lost to the page cache would
    readmit what it refused. The first write also flushes the new `exchange/` directory's entry
    in the state directory, or a power loss could take the whole directory with it.

    `before_replace` runs once the temporary file is flushed, immediately before the rename: if
    it raises, the temporary file is removed and nothing is published (a sign-out whose caller
    stopped waiting during a stalled `fsync`)."""
    try:
        path.parent.mkdir(mode=0o700, parents=True)
    except FileExistsError:
        # After a restart a finalized record proves that a writer passed the parent sync.
        if path.parent not in _synced_exchange_dirs and not any(path.parent.glob("*.json")):
            _fsync_directory(path.parent.parent)
    else:
        _synced_exchange_dirs.discard(path.parent)
        _fsync_directory(path.parent.parent)
    _synced_exchange_dirs.add(path.parent)
    encoded = json.dumps(value).encode("utf-8")
    temporary = path.with_name(f".{path.name}.tmp")
    flags = os.O_WRONLY | os.O_CREAT | os.O_TRUNC | getattr(os, "O_NOFOLLOW", 0)
    fd = os.open(temporary, flags, 0o600)
    try:
        try:
            os.fchmod(fd, 0o600)  # a stale temporary keeps its old mode through O_CREAT
            view = memoryview(encoded)
            while view:
                view = view[os.write(fd, view) :]
            os.fsync(fd)
        finally:
            os.close(fd)
        if before_replace is not None:
            before_replace()
        os.replace(temporary, path)  # atomic: a crash leaves the old file or the new one
    except BaseException:
        temporary.unlink(missing_ok=True)
        raise
    _fsync_directory(path.parent)


# A filesystem that cannot sync a directory says so with one of these; anything else (`EIO`,
# `ENOSPC`, ...) is the storage failing, and a rename it never flushed may not survive power loss.
_FSYNC_UNSUPPORTED = frozenset(
    {errno.EINVAL, errno.ENOTSUP, errno.EOPNOTSUPP, errno.EBADF, errno.EROFS}
)


def _fsync_file(path: Path) -> None:
    """Flush a file already in place: what a rename whose directory flush failed left behind."""
    fd = os.open(path, os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0))
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def _fsync_directory(path: Path) -> None:
    try:
        directory = os.open(path, os.O_RDONLY)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
    except OSError as exc:
        if exc.errno not in _FSYNC_UNSUPPORTED:
            raise


def _reject_duplicate_json_keys(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    """`object_pairs_hook` for the device ledger: `json` keeps the last of two equal member names,
    so a second `"devices": {}` would hide the tracked and malformed entries of the first."""
    doc = dict(pairs)
    if len(doc) != len(pairs):
        raise ValueError("duplicate key")
    return doc


def ledger_marker(path: Path | None) -> str | None:
    """The VM's ledger marker (FL2), or `None` when it is not configured or not there yet."""
    if path is None:
        return None
    try:
        value = path.read_text(encoding="ascii").strip()
    except FileNotFoundError:
        return None
    return value or None


def _jti_key(jti: str) -> str:
    # Only a digest is kept: the ledger file never holds a token's identifier.
    return hashlib.sha256(jti.encode()).hexdigest()


def _marker_digest(marker: str) -> str:
    return hashlib.sha256(marker.encode()).hexdigest()


def _device_id(device_id: str) -> str:
    if not isinstance(device_id, str) or DEVICE_ID.fullmatch(device_id) is None:
        raise ValueError("device_id is not an exchanged device ID")
    return device_id


def _finite_number(value: object) -> bool:
    if isinstance(value, bool) or not isinstance(value, int | float):
        return False
    try:
        return math.isfinite(value)
    except OverflowError:  # an integer too large for a float
        return False


def _ledger_entry_valid(device: str, entry: object) -> bool:
    return (
        DEVICE_ID.fullmatch(device) is not None
        and isinstance(entry, dict)
        and set(entry) == {"user_id", "admitted_at"}
        and isinstance(entry["user_id"], str)
        and bool(entry["user_id"])
        and _finite_number(entry["admitted_at"])
    )


def _ledger_valid(doc: object) -> bool:
    """The device ledger's exact shape. Every entry is checked before any is trusted: the sweep
    deletes what the ledger lists, so one entry outside the exchanged-device namespace makes the
    whole ledger lost rather than that entry skipped."""
    if not isinstance(doc, dict) or set(doc) != {"marker_hash", "key_fingerprint", "devices"}:
        return False
    marker_hash, fingerprint, devices = doc["marker_hash"], doc["key_fingerprint"], doc["devices"]
    return (
        isinstance(marker_hash, str)  # its value is checked against the marker's digest
        and (fingerprint is None or (isinstance(fingerprint, str) and bool(fingerprint)))
        and isinstance(devices, dict)
        and all(_ledger_entry_valid(device, entry) for device, entry in devices.items())
    )


def _ledger_bound(doc: dict[str, Any], marker: str, key_fingerprint: str | None) -> bool:
    """Whether a well-formed ledger belongs to this VM and, while the exchange is on, its key.

    With the exchange off, FL2 removes the signing key but keeps the marker, and the ordinary
    24-hour sweep still needs the ledger: `key_fingerprint` is then `None`, the marker alone
    decides, and the stored fingerprint is kept untouched for when a key returns. With the
    exchange on, the stored fingerprint must equal the current one; a ledger bound with no key
    never matches a key."""
    if not isinstance(marker, str) or not marker:
        return False
    if doc["marker_hash"] != _marker_digest(marker):
        return False
    if key_fingerprint is None:
        return True
    return isinstance(key_fingerprint, str) and doc["key_fingerprint"] == key_fingerprint


@dataclass(frozen=True)
class ExchangedDevice:
    user_id: str
    admitted_at: float


@dataclass(frozen=True)
class Resweep:
    recorded_at: float
    deactivated_at: float | None  # first seen deactivated; the re-sweep waits on it


@dataclass(frozen=True)
class MemberSet:
    revision: int
    active: frozenset[str]
    inactive: frozenset[str]
    released: frozenset[str]
    erased: frozenset[str] = frozenset()  # inactive subjects of erased people (ADR-0018)


@dataclass(frozen=True)
class KeptMemberSet:
    """What `State.keep` did: the set now in force, and whether the candidate advanced the
    stored revision and was written (`applied_new`), or a higher one was kept instead."""

    in_force: MemberSet
    applied_new: bool


class State:
    def __init__(self, directory: Path) -> None:
        self._dir = directory
        self._member_gate = threading.RLock()
        self._lock = threading.RLock()
        self.sweep_lock = threading.Lock()
        self._sweep_generation = 0
        # Serialize account transitions with deletion of that account's SSO devices.
        self._resweep_locks = tuple(threading.Lock() for _ in range(64))
        self._sweep_unavailable = False
        # Mirrors the durable member sync hold, so a failed write still closes admission in this
        # process (`member_sync_hold` reports the higher of the two).
        self._member_sync_hold_memory: int | None = None
        # A hold whose revision could not be read: only a set newly applied releases it.
        self._member_sync_hold_unknown = False
        # A durable hold already unlinked whose exchange-dir flush failed: retry flush before release.
        self._member_sync_hold_unlink_unflushed: int | None = None
        self._room_locks_guard = threading.Lock()
        self._room_locks: dict[str, threading.RLock] = {}
        self._room_dispute_epochs: dict[str, int] = {}
        self._in_v0_fp_trim: int = 0

    def member_gate(self) -> threading.RLock:
        """Member-set publication lock ordered `room_lock -> _member_gate -> _lock`."""
        return self._member_gate

    def resweep_lock(self, user: str) -> threading.Lock:
        return self._resweep_locks[hash(user) % len(self._resweep_locks)]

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
        """Durable (flushed file, atomic rename, flushed directory): a member sync hold is
        released only after the result it relies on would survive a power loss."""
        _write_durable(self._ledger(command_id), result)

    def confirm_durable(self, command_id: str) -> None:
        """Before a replayed result releases a hold: flush that result and the set in force,
        each with its directory. A rename whose directory flush failed (`EIO`) is visible yet
        may not survive a power loss; any failure raises and the hold stays."""
        with self._member_gate, self._lock:
            path = self._ledger(command_id)
            _fsync_file(path)
            _fsync_directory(path.parent)
            members = self._dir / "member_set.json"
            if members.exists():
                _fsync_file(members)
            # `member_set.json`'s rename, and the `ledger/` entry itself.
            _fsync_directory(self._dir)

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

    def keep(self, candidate: MemberSet) -> KeptMemberSet:
        """Store `candidate` unless a higher revision is stored; return the set now in force
        and whether `candidate` advanced the stored revision (`applied_new`). An older set
        delivered after a newer one keeps the newer one and applies nothing."""
        with self._member_gate, self._lock:
            current = self.member_set()
            if current is not None and current.revision > candidate.revision:
                return KeptMemberSet(current, applied_new=False)
            # Durable before any member sync hold it satisfies is released.
            _write_durable(
                self._dir / "member_set.json",
                {
                    "revision": candidate.revision,
                    "active": sorted(candidate.active),
                    "inactive": sorted(candidate.inactive),
                    "released": sorted(candidate.released),
                    "erased": sorted(candidate.erased),
                },
            )
            return KeptMemberSet(
                candidate, applied_new=current is None or candidate.revision > current.revision
            )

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

    # -- the Matrix session exchange (ADR-0027) ----------------------------------------------
    # Each method holds `_lock` only, the innermost lock: a caller may hold `room_lock` and
    # `_member_gate` around it, in that order, and never the reverse.

    def _exchange(self, name: str) -> Path:
        return self._dir / "exchange" / name

    @staticmethod
    def _parse_bounded_json_int(token: str) -> int | None:
        """Parse JSON integers that can fit in a finite float; ignore oversized tokens so one
        corrupt entry does not trip `int_max_str_digits` across the whole ledger."""
        if len(token.lstrip("-")) > 309:
            return None
        return int(token)

    @staticmethod
    def _parse_strict_bounded_json_int(token: str) -> int:
        value = State._parse_bounded_json_int(token)
        if value is None:
            raise ValueError("unbounded exchange integer")
        return value

    def _read_exchange(
        self,
        name: str,
        *,
        parse_int: Callable[[str], Any] | None = None,
        reject_duplicates: bool = False,
    ) -> Any:
        path = self._exchange(name)
        return (
            json.loads(
                path.read_text(),
                parse_int=parse_int,
                object_pairs_hook=_reject_duplicate_json_keys if reject_duplicates else None,
            )
            if path.exists()
            else None
        )

    def _write_exchange(
        self, name: str, value: Any, *, before_replace: Callable[[], None] | None = None
    ) -> None:
        if before_replace is None:
            _write_durable(self._exchange(name), value)
        else:
            _write_durable(self._exchange(name), value, before_replace=before_replace)

    def _sign_outs_in_flight(self, now: float) -> dict[str, dict[str, Any]]:
        """The unexpired in-flight sign-out records (`key -> {sub, devices, exp}`). A file or an
        entry that is not that shape (a hand edit, a partial restore) is read as absent, never as
        an exception: no request then resumes from it. A read error still raises."""
        try:
            stored = self._read_exchange(
                "sign_out_inflight.json", parse_int=self._parse_bounded_json_int
            )
        except (UnicodeDecodeError, ValueError, RecursionError):
            return {}
        if not isinstance(stored, dict):
            return {}
        records: dict[str, dict[str, Any]] = {}
        for key, record in stored.items():
            if not isinstance(record, dict):
                continue
            sub, devices, exp = record.get("sub"), record.get("devices"), record.get("exp")
            if (
                not isinstance(sub, str)
                or not isinstance(devices, list)
                or not all(isinstance(device, str) for device in devices)
                or isinstance(exp, bool)
                or not isinstance(exp, int | float)
            ):
                continue
            try:
                exp_value = float(exp)
            except OverflowError:
                continue
            if not math.isfinite(exp_value) or exp_value <= now:
                continue
            records[key] = {"sub": sub, "devices": devices, "exp": exp_value}
        return records

    def consume_jti(self, jti: str, exp: int, *, now: float | None = None) -> bool:
        """Record `jti` as used until `exp` plus 60 s; `False` if it was already used, or if a
        sign-out under it is in flight (its own `jti` write may not have landed yet). The record
        is on disk before `True` is returned, so a restart still refuses it."""
        if not isinstance(jti, str) or not jti:
            raise ValueError("jti is required")
        if not isinstance(exp, int) or isinstance(exp, bool):
            raise ValueError("exp must be an integer")
        key = _jti_key(jti)
        with self._lock:
            now = time.time() if now is None else now
            stored = self._read_exchange("jti.json") or {}
            seen = {k: float(v) for k, v in stored.items() if float(v) > now}
            if key in seen or key in self._sign_outs_in_flight(now):
                return False
            seen[key] = float(exp + JTI_RETENTION_S)
            self._write_exchange("jti.json", seen)
            return True

    def write_watermarks(self, device_ids: Iterable[str], *, now: float | None = None) -> None:
        """A sign-out's watermark, the current time, for each device; kept 15 minutes. A
        watermark never moves backwards: a later sign-out read off a clock stepped back keeps
        the newer cutoff, which still bars a token issued before the first sign-out."""
        devices = [_device_id(d) for d in device_ids]
        with self._lock:
            # Read under the lock: two sign-outs racing each see the other's write.
            now = time.time() if now is None else now
            stored = self._read_exchange("watermarks.json") or {}
            kept = {
                d: float(at) for d, at in stored.items() if float(at) + WATERMARK_RETENTION_S > now
            }
            for device in devices:
                kept[device] = max(kept.get(device, now), now)
            self._write_exchange("watermarks.json", kept)

    def record_sign_out_cutoff(
        self,
        jti: str,
        exp: int,
        device_ids: Iterable[str],
        *,
        sub: str = "",
        now: float | None = None,
        deadline: float | None = None,
        cancelled: threading.Event | None = None,
    ) -> bool:
        """A sign-out's cutoff, as a resumable commit: the watermarks (as `write_watermarks`),
        then an in-flight record of the request, then the consumed `jti`, then the in-flight
        record's removal, each durable. `jti.json` keeps its `{digest: expiry}` shape for
        `consume_jti`.

        `False` (`replayed`, nothing written) when `jti` was already consumed or is reserved by
        an in-flight record, except by an identical sign-out (same `sub` and devices) whose
        commit was interrupted (a failed write or directory sync, a crash, a cancelled worker):
        that one is completed and `True`, so its retry reaches Synapse. `admit` meanwhile sees
        the in-flight record or the `jti` and refuses it.

        With `deadline` (a `time.monotonic()` instant) or `cancelled`, the wait for the lock is
        bounded, and both are checked before each publication and again immediately before each
        rename: once either has passed, `CutoffDeadlineError` and nothing further is written. If
        the in-flight record's removal fails, the record is written back (best effort) before the
        error is raised, so the identical retry still resumes."""
        if not isinstance(jti, str) or not jti:
            raise ValueError("jti is required")
        if not isinstance(exp, int) or isinstance(exp, bool):
            raise ValueError("exp must be an integer")
        if not isinstance(sub, str):
            raise ValueError("sub must be a string")
        devices = sorted(_device_id(d) for d in device_ids)
        if not devices:
            raise ValueError("a sign-out names at least one device")
        key = _jti_key(jti)

        def proceed() -> None:
            if (cancelled is not None and cancelled.is_set()) or (
                deadline is not None and monotonic() >= deadline
            ):
                raise CutoffDeadlineError("sign-out deadline exhausted")

        proceed()
        if deadline is None:
            self._lock.acquire()
        elif not self._lock.acquire(timeout=max(0.0, deadline - monotonic())):
            raise CutoffDeadlineError("sign-out deadline exhausted")
        try:
            now = time.time() if now is None else now
            stored_jti = self._read_exchange("jti.json") or {}
            seen = {k: float(v) for k, v in stored_jti.items() if float(v) > now}
            inflight = self._sign_outs_in_flight(now)
            pending = inflight.get(key)
            resuming = key in seen or pending is not None
            if resuming and (
                pending is None or pending["sub"] != sub or pending["devices"] != devices
            ):
                return False
            proceed()
            stored = self._read_exchange("watermarks.json") or {}
            kept = {
                d: float(at) for d, at in stored.items() if float(at) + WATERMARK_RETENTION_S > now
            }
            for device in devices:
                kept[device] = max(kept.get(device, now), now)
            self._write_exchange("watermarks.json", kept, before_replace=proceed)
            if not resuming:
                proceed()
                inflight[key] = {
                    "sub": sub,
                    "devices": devices,
                    "exp": float(exp + JTI_RETENTION_S),
                }
                self._write_exchange("sign_out_inflight.json", inflight, before_replace=proceed)
            if key in seen:
                # The `jti` was renamed into place; flush that rename before finishing.
                _fsync_directory(self._exchange("jti.json").parent)
            else:
                proceed()
                seen[key] = float(exp + JTI_RETENTION_S)
                self._write_exchange("jti.json", seen, before_replace=proceed)
            # Checked here too: a caller that stopped waiting leaves the record for its retry.
            proceed()
            cleared = {k: v for k, v in inflight.items() if k != key}
            try:
                self._write_exchange("sign_out_inflight.json", cleared, before_replace=proceed)
            except OSError:
                # The rename may have happened before the error (a directory sync after it):
                # put the record back, so the identical retry still resumes. Best effort: the
                # rename of the write-back is live even if its own directory sync fails.
                with contextlib.suppress(OSError):
                    self._write_exchange("sign_out_inflight.json", inflight)
                raise
            try:
                proceed()
            except CutoffDeadlineError:
                # Caller timed out or cancelled while the final directory sync stalled:
                # restore the saved intent under the lock so the identical retry resumes.
                with contextlib.suppress(OSError):
                    self._write_exchange("sign_out_inflight.json", inflight)
                raise
            return True
        finally:
            self._lock.release()

    def watermark(self, device_id: str, *, now: float | None = None) -> float | None:
        device = _device_id(device_id)
        with self._lock:
            now = time.time() if now is None else now
            stored = self._read_exchange("watermarks.json") or {}
            at = stored.get(device)
            if at is None or float(at) + WATERMARK_RETENTION_S <= now:
                return None
            return float(at)

    def _ledger_doc(self) -> dict[str, Any] | None:
        """The device ledger, or `None` when it is absent, unreadable or not exactly well formed
        (duplicate member names included): a torn write, a partial restore or a hand edit is a
        lost ledger, never an exception that would stop every sweep before it reached recovery."""
        try:
            doc = json.loads(
                self._exchange("devices.json").read_bytes().decode("utf-8"),
                object_pairs_hook=_reject_duplicate_json_keys,
            )
        except (OSError, UnicodeDecodeError, ValueError, RecursionError):
            return None
        return doc if _ledger_valid(doc) else None

    def _bound_ledger(self, marker: str, key_fingerprint: str | None) -> dict[str, Any]:
        doc = self._ledger_doc()
        if doc is None or not _ledger_bound(doc, marker, key_fingerprint):
            raise ValueError("the exchanged-device ledger is lost")
        return doc

    def exchanged_devices(
        self, marker: str, key_fingerprint: str | None
    ) -> dict[str, ExchangedDevice] | None:
        """The exchanged-device ledger, or `None` when it is lost: absent, unreadable, malformed,
        or bound to another ledger marker or, while the exchange is on, another signing key (A3
        then recovers from Synapse). With the exchange off (`key_fingerprint` is `None`) the
        marker alone decides, so the 24-hour sweep keeps its record of fresh logins."""
        with self._lock:
            doc = self._ledger_doc()
            if doc is None or not _ledger_bound(doc, marker, key_fingerprint):
                return None
            return {
                device: ExchangedDevice(entry["user_id"], float(entry["admitted_at"]))
                for device, entry in doc["devices"].items()
            }

    def known_stale_devices(self, cutoff: float) -> dict[str, str]:
        """During a configuration outage the local ledger still identifies due revocations."""
        with self._lock:
            doc = self._ledger_doc()
            if doc is None:
                return {}
            return {
                d: e["user_id"] for d, e in doc["devices"].items() if e["admitted_at"] <= cutoff
            }

    def forget_known_stale_devices(self, devices: set[str], user: str, cutoff: float) -> None:
        with self._lock:
            doc = self._ledger_doc()
            if doc is None:
                return
            removed = False
            for device in devices:
                entry = doc["devices"].get(device)
                if entry and entry["user_id"] == user and entry["admitted_at"] <= cutoff:
                    del doc["devices"][device]
                    removed = True
            if removed:
                self._write_exchange("devices.json", doc)

    def bind_exchanged_devices(self, marker: str, key_fingerprint: str | None) -> None:
        """Start an empty ledger bound to this marker and key: only once a lost ledger's devices
        are recovered, since it forgets every entry. The only write that sets the stored key
        fingerprint."""
        if not isinstance(marker, str) or not marker:
            raise ValueError("the ledger marker is required")
        if key_fingerprint is not None and (
            not isinstance(key_fingerprint, str) or not key_fingerprint
        ):
            raise ValueError("the key fingerprint must be a string or None")
        with self._lock:
            self._write_exchange(
                "devices.json",
                {
                    "marker_hash": _marker_digest(marker),
                    "key_fingerprint": key_fingerprint,
                    "devices": {},
                },
            )

    def record_exchanged_device(
        self,
        device_id: str,
        user_id: str,
        *,
        marker: str,
        key_fingerprint: str | None,
        now: float | None = None,
    ) -> None:
        """Record a device at its latest `admit`; refused unless the ledger is bound to `marker`
        and, while the exchange is on, to `key_fingerprint`. The stored fingerprint is kept."""
        device = _device_id(device_id)
        if not isinstance(user_id, str) or not user_id:
            raise ValueError("user_id is required")
        with self._lock:
            now = time.time() if now is None else now
            doc = self._bound_ledger(marker, key_fingerprint)
            doc["devices"][device] = {"user_id": user_id, "admitted_at": now}
            self._write_exchange("devices.json", doc)

    def forget_exchanged_device(
        self, device_id: str, *, marker: str, key_fingerprint: str | None
    ) -> None:
        """Drop an entry, only once its device is confirmed absent; refused on a lost ledger like
        `record_exchanged_device`. The stored fingerprint is kept, so a cleanup with the exchange
        off does not hide a key rotation from the next read with a key."""
        device = _device_id(device_id)
        with self._lock:
            doc = self._bound_ledger(marker, key_fingerprint)
            if device not in doc["devices"]:
                return
            del doc["devices"][device]
            self._write_exchange("devices.json", doc)

    def record_resweep(self, user_id: str, *, now: float | None = None) -> None:
        """Written before the deactivation is sent; a new deactivation waits for a new stamp."""
        now = time.time() if now is None else now
        with self._lock:
            stored = self._resweeps()
            stored[user_id] = {"recorded_at": now, "deactivated_at": None}
            self._write_exchange("resweeps.json", stored)

    def ensure_resweep(self, user_id: str) -> None:
        """An already-deactivated account must be swept too; repeated sightings keep its stamp.
        Completed accounts stay completed until a new deactivation explicitly records them.
        """
        with self._lock:
            completed = self._completed_resweeps()
            if user_id not in completed and user_id not in self.pending_resweeps():
                self.record_resweep(user_id)

    def stamp_resweep(self, user_id: str, *, now: float | None = None) -> None:
        """The first time the account is seen deactivated; a later sighting keeps that stamp."""
        now = time.time() if now is None else now
        with self._lock:
            stored = self._resweeps()
            entry = stored.get(user_id)
            if entry is None or entry.get("deactivated_at") is not None:
                return
            entry["deactivated_at"] = now
            self._write_exchange("resweeps.json", stored)

    def pending_resweeps(self) -> dict[str, Resweep]:
        with self._lock:
            stored = self._resweeps()
            return {
                user: Resweep(
                    float(entry["recorded_at"]),
                    None if entry.get("deactivated_at") is None else float(entry["deactivated_at"]),
                )
                for user, entry in stored.items()
            }

    def _resweeps(self) -> dict[str, Any]:
        stored = self._read_exchange(
            "resweeps.json", parse_int=self._parse_strict_bounded_json_int, reject_duplicates=True
        )
        if stored is None and not self._exchange("resweeps.json").exists():
            return {}
        if not isinstance(stored, dict) or not all(
            isinstance(user, str)
            and bool(user)
            and isinstance(entry, dict)
            and set(entry) == {"recorded_at", "deactivated_at"}
            and _finite_number(entry["recorded_at"])
            and (entry["deactivated_at"] is None or _finite_number(entry["deactivated_at"]))
            for user, entry in stored.items()
        ):
            raise ValueError("unreadable pending re-sweeps")
        return stored

    def _completed_resweeps(self) -> set[str]:
        stored = self._read_exchange("resweeps_completed.json")
        if stored is None and not self._exchange("resweeps_completed.json").exists():
            return set()
        if not isinstance(stored, list) or not all(isinstance(u, str) and u for u in stored):
            raise ValueError("unreadable completed re-sweeps")
        return set(stored)

    def prune_completed_resweeps(self, inactive: set[str]) -> None:
        """A full roster supersedes historical completions for members no longer inactive."""
        with self._lock:
            completed = self._completed_resweeps()
            if completed - inactive:
                self._write_exchange("resweeps_completed.json", sorted(completed & inactive))

    def due_resweeps(self, *, now: float | None = None) -> list[str]:
        """Accounts stamped at least 170 s ago: their devices are deleted again."""
        now = time.time() if now is None else now
        return sorted(
            user
            for user, entry in self.pending_resweeps().items()
            if entry.deactivated_at is not None and now - entry.deactivated_at >= RESWEEP_DELAY_S
        )

    def complete_resweep(self, user_id: str, *, recorded_at: float | None = None) -> None:
        with self._lock:
            stored = self._resweeps()
            entry = stored.get(user_id)
            if entry is None or (recorded_at is not None and entry["recorded_at"] != recorded_at):
                return  # an older deletion batch cannot complete a later deactivation
            completed = self._completed_resweeps()
            completed.add(user_id)
            self._write_exchange("resweeps_completed.json", sorted(completed))
            if stored.pop(user_id, None) is not None:
                self._write_exchange("resweeps.json", stored)

    def keep_release_resweep(self, user: str, recorded_at: float, devices: set[str]) -> None:
        with self._member_gate:
            work = self.sweep_work()
            work["targets"] = [
                t for t in work["targets"] if (t["kind"], t["user"]) != ("resweep", user)
            ]
            work["targets"].append(
                {
                    "kind": "resweep",
                    "user": user,
                    "recorded_at": recorded_at,
                    "devices": sorted(devices),
                    "before_release": True,
                }
            )
            work["blocked"] = True
            self.keep_sweep_work(work)

    def cancel_resweep(self, user_id: str) -> None:
        """Disarm old batches after observing or confirming reactivation. The caller holds the member gate."""
        with self._lock:
            work = self.sweep_work()
            targets = [t for t in work["targets"] if (t["kind"], t["user"]) != ("resweep", user_id)]
            if targets != work["targets"]:
                work["targets"] = targets
                self.keep_sweep_work(work)
            completed = self._completed_resweeps()
            if user_id in completed:
                self._write_exchange("resweeps_completed.json", sorted(completed - {user_id}))
            stored = self._resweeps()
            if stored.pop(user_id, None) is not None:
                self._write_exchange("resweeps.json", stored)

    def sweep_work(self) -> dict[str, Any]:
        """Durable scan progress and deletion intents. An unreadable record blocks admission;
        it is never interpreted as an empty queue. Oversized JSON integers stay bounded.
        All writers hold the member gate before the state lock.
        """
        with self._lock:
            doc = self._read_exchange(
                "sweep.json", parse_int=self._parse_strict_bounded_json_int, reject_duplicates=True
            )
            if doc is None and not self._exchange("sweep.json").exists():
                return {"blocked": False, "recovery": None, "targets": []}
            if (
                not isinstance(doc, dict)
                or set(doc) - {"resweep_after"} != {"blocked", "recovery", "targets"}
                or ("resweep_after" in doc and not isinstance(doc["resweep_after"], str))
                or type(doc["blocked"]) is not bool
                or not isinstance(doc["targets"], list)
            ):
                raise ValueError("unreadable sweep work")
            for target in doc["targets"]:
                if not isinstance(target, dict):
                    raise ValueError("unreadable sweep target")
                fields = {"user", "devices", "kind"}
                if target.get("kind") == "resweep":
                    fields.add("recorded_at")
                    if target.get("before_release") is True:
                        fields.add("before_release")
                    if "offset" in target:  # older batches start at their first device
                        fields.add("offset")
                if (
                    set(target) != fields
                    or not isinstance(target["user"], str)
                    or not target["user"]
                    or target["kind"] not in ("stale", "recovery", "resweep")
                    or (target["kind"] == "resweep" and not _finite_number(target["recorded_at"]))
                    or not isinstance(target["devices"], list)
                    or type(target.get("offset", 0)) is not int
                    or not 0 <= target.get("offset", 0) <= len(target["devices"])
                    or not all(isinstance(d, str) and d for d in target["devices"])
                    or (
                        target["kind"] != "resweep"
                        and any(DEVICE_ID.fullmatch(d) is None for d in target["devices"])
                    )
                ):
                    raise ValueError("unreadable sweep target")
            recovery = doc["recovery"]
            if isinstance(recovery, dict):
                recovery.setdefault("tail", [])  # legacy cursor, before overlapping pages
            if recovery is not None and (
                not isinstance(recovery, dict)
                or set(recovery) != {"marker", "key", "cursor", "accounts", "end", "tail"}
                or not isinstance(recovery["marker"], str)
                or not (recovery["key"] is None or isinstance(recovery["key"], str))
                or type(recovery["cursor"]) is not int
                or not 0 <= recovery["cursor"] < 10**16
                or type(recovery["end"]) is not bool
                or not isinstance(recovery["accounts"], list)
                or len(recovery["accounts"]) > 25
                or not isinstance(recovery["tail"], list)
                or len(recovery["tail"]) > 5
                or not all(
                    isinstance(u, str) and u for u in recovery["accounts"] + recovery["tail"]
                )
            ):
                raise ValueError("unreadable recovery progress")
            return doc

    def keep_sweep_work(self, doc: dict[str, Any]) -> None:
        with self._lock:
            # A failed durable write must also close admission in this process.
            self._sweep_unavailable = True
            self._write_exchange("sweep.json", doc)

    def sweep_generation(self) -> int:
        with self._lock:
            return self._sweep_generation

    def hold_sweep(self, *, generation: int | None = None) -> None:
        """Independent of the member gate, including when a roster request owns it."""
        with self._lock:
            if generation is not None and generation != self._sweep_generation:
                return  # the concurrent pass finished before this waiter recorded its timeout
            self._sweep_unavailable = True
            self._write_exchange("sweep_hold.json", True)

    def finish_sweep(self) -> None:
        with self._lock:
            path = self._exchange("sweep_hold.json")
            if path.exists():
                path.unlink()
                _fsync_directory(path.parent)
            self._sweep_unavailable = False
            self._sweep_generation += 1

    def sweep_blocked(self) -> bool:
        with self._lock:
            if self._sweep_unavailable or self._exchange("sweep_hold.json").exists():
                return True
            doc = self.sweep_work()
            return bool(doc["blocked"] or doc["recovery"] or doc["targets"])

    # Records written only once the exchange has been active on this VM. Any of them without a
    # device ledger is a ledger lost (a partial restore): the sweeper would recover it.
    _EXCHANGE_HISTORY = (
        "last_pull.json",
        "sweep.json",
        "sweep_hold.json",
        "jti.json",
        "watermarks.json",
        "sign_out_inflight.json",
        "resweeps.json",
        "resweeps_completed.json",
        "member_sync_hold.json",
        "visibility_barrier.json",
    )

    def exchange_cleanup_outstanding(self) -> bool:
        """Whether any exchange cleanup awaits a sweep: a hold, scan or deletion work, a device
        still in the ledger, a pending re-sweep, or a device ledger missing after the exchange
        has been active (`_EXCHANGE_HISTORY`). A tenant with no exchange history has nothing to
        recover. A ledger present but unreadable is outstanding; any other unreadable record
        raises (the caller reports failing)."""
        with self._lock:
            if self.sweep_blocked():
                return True
            if self._exchange("devices.json").exists():
                doc = self._ledger_doc()
                if doc is None or doc["devices"]:
                    return True
            elif any(self._exchange(name).exists() for name in self._EXCHANGE_HISTORY):
                return True
            return bool(self.pending_resweeps())

    def last_pull(self) -> float | None:
        """When the agent last pulled from Core successfully; `None` before any is recorded."""
        with self._lock:
            stored = self._read_exchange("last_pull.json")
            return None if stored is None else float(stored["at"])

    def _stored_member_sync_hold(self) -> int | None:
        stored = self._read_exchange("member_sync_hold.json")
        if stored is None and not self._exchange("member_sync_hold.json").exists():
            return None
        if not isinstance(stored, dict):
            raise ValueError("unreadable member sync hold")
        revision = stored.get("required_revision")
        if type(revision) is not int or revision < 1:
            raise ValueError("invalid member sync hold revision")
        return revision

    def member_sync_hold(self) -> int | None:
        """The member-set revision that must be applied before admission reopens: the higher
        of the durable hold and this process's in-memory one. An unreadable record raises."""
        with self._lock:
            stored = self._stored_member_sync_hold()
            held = [
                r
                for r in (
                    stored,
                    self._member_sync_hold_memory,
                    self._member_sync_hold_unlink_unflushed,
                )
                if r is not None
            ]
            if self._member_sync_hold_unknown:
                held.append(1)  # held, whatever the revision turns out to be
            return max(held) if held else None

    def hold_member_sync_in_memory(self, required_revision: int | None) -> None:
        """Hold this process only: what a failed durable write still guarantees. `None` is a
        revision that could not be read, released only by a set newly applied."""
        with self._lock:
            if required_revision is None:
                self._member_sync_hold_unknown = True
                return
            revision = max(1, int(required_revision))
            self._member_sync_hold_memory = max(self._member_sync_hold_memory or 0, revision)

    def hold_member_sync(self, required_revision: int) -> None:
        """Held in memory first, so a write that fails still closes admission here."""
        with self._lock:
            revision = max(1, int(required_revision))
            self.hold_member_sync_in_memory(revision)
            # An unreadable hold may contain a higher revision; never overwrite it.
            existing = self._stored_member_sync_hold()
            self._write_exchange(
                "member_sync_hold.json", {"required_revision": max(existing or 0, revision)}
            )
            self._member_sync_hold_unlink_unflushed = None

    def clear_member_sync_hold(self, applied_revision: int, *, newly_applied: bool = True) -> None:
        """Release what a member set at `applied_revision` satisfies, and nothing more: a hold
        on a higher revision stays, in memory and on disk. Called only once that set and its
        command's result are durable. A hold of unknown revision is released only by a set
        `newly_applied` (never by a replayed result). An unreadable hold raises and stays."""
        with self._lock:
            # Durable first: a read, unlink or flush that fails leaves the in-memory hold set,
            # and an unflushed unlink stays pending until the directory flush succeeds.
            stored = self._stored_member_sync_hold()
            path = self._exchange("member_sync_hold.json")
            unflushed = self._member_sync_hold_unlink_unflushed
            need_flush = unflushed is not None and unflushed <= applied_revision
            if stored is not None and stored <= applied_revision:
                self._member_sync_hold_unlink_unflushed = max(unflushed or 0, stored)
                path.unlink(missing_ok=True)
                need_flush = True
            if need_flush:
                _fsync_directory(path.parent)
                if (
                    self._member_sync_hold_unlink_unflushed is not None
                    and self._member_sync_hold_unlink_unflushed <= applied_revision
                ):
                    self._member_sync_hold_unlink_unflushed = None
            if newly_applied:
                self._member_sync_hold_unknown = False
            memory = self._member_sync_hold_memory
            if memory is not None and memory <= applied_revision:
                self._member_sync_hold_memory = None

    def forget_pull(self) -> None:
        """Before a listener starts, admission must wait for a pull made by this process: a
        pull recorded before a restart says nothing about commands that arrived since."""
        with self._lock:
            path = self._exchange("last_pull.json")
            path.unlink(missing_ok=True)
            if path.parent.is_dir():
                _fsync_directory(path.parent)

    def record_pull(self, *, now: float | None = None) -> None:
        now = time.time() if now is None else now
        with self._lock:
            self._write_exchange("last_pull.json", {"at": now})

    # -- what must outlive the process: Core's visibility window, the status report ----------
    # Each record is written by `_write_durable` (owner-only, flushed, atomic rename). Times are
    # wall-clock seconds, the only clock two processes share.

    def visibility_barrier(self) -> float | None:
        """Until when an empty command page proves nothing: Core may still hide a command it
        delivered to an earlier pull (`VISIBILITY_TIMEOUT_S`). Unreadable raises."""
        with self._lock:
            stored = self._read_exchange("visibility_barrier.json", reject_duplicates=True)
            if stored is None and not self._exchange("visibility_barrier.json").exists():
                return None
            if (
                not isinstance(stored, dict)
                or set(stored) != {"until"}
                or not _finite_number(stored["until"])
            ):
                raise ValueError("unreadable visibility barrier")
            return float(stored["until"])

    def keep_visibility_barrier(self, until: float) -> None:
        with self._lock:
            self._write_exchange("visibility_barrier.json", {"until": float(until)})

    def sweep_failure_latch(self) -> str | None:
        """The `last_sweep_at` of a failing sweep Core has not yet acknowledged with `204`.
        Unreadable raises: the caller reports failing."""
        with self._lock:
            stored = self._read_exchange("sweep_failure_latch.json", reject_duplicates=True)
            if stored is None and not self._exchange("sweep_failure_latch.json").exists():
                return None
            if (
                not isinstance(stored, dict)
                or set(stored) != {"last_sweep_at"}
                # The outgoing contract, calendar included: a latch Core would refuse is
                # unreadable, and the caller reports failing with a valid instant instead.
                or not utc_instant_valid(stored["last_sweep_at"])
            ):
                raise ValueError("unreadable sweep failure latch")
            return str(stored["last_sweep_at"])

    def latch_sweep_failure(self, last_sweep_at: str) -> None:
        with self._lock:
            self._write_exchange("sweep_failure_latch.json", {"last_sweep_at": last_sweep_at})

    def clear_sweep_failure_latch(self, last_sweep_at: str) -> None:
        """Only the failure that was reported: a newer one latched since stays."""
        with self._lock:
            try:
                current = self.sweep_failure_latch()
            except ValueError:
                current = None  # unreadable: the report just sent was `sweep_failing=True`
            else:
                if current is not None and current != last_sweep_at:
                    return
            path = self._exchange("sweep_failure_latch.json")
            if path.exists():
                path.unlink()
                _fsync_directory(path.parent)

    def status_report(self) -> dict[str, Any] | None:
        """The report's retry schedule: `{"not_before", "unsupported", "failing"}`."""
        with self._lock:
            stored = self._read_exchange("status_report.json", reject_duplicates=True)
            if stored is None and not self._exchange("status_report.json").exists():
                return None
            if (
                not isinstance(stored, dict)
                or set(stored) != {"not_before", "unsupported", "failing"}
                or not (stored["not_before"] is None or _finite_number(stored["not_before"]))
                or type(stored["unsupported"]) is not int
                or not 0 <= stored["unsupported"] <= 10**6
                or type(stored["failing"]) is not bool
            ):
                raise ValueError("unreadable status report schedule")
            return stored

    def keep_status_report(self, doc: dict[str, Any]) -> None:
        with self._lock:
            self._write_exchange("status_report.json", doc)
