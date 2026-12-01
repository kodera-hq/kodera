"""Safe local filesystem archive admission for the workspace importer.

The reader walks a path one component at a time from ``"/"`` (absolute paths) or ``"."`` (relative
paths) using directory descriptors opened with ``O_DIRECTORY | O_NOFOLLOW``, closing each parent
descriptor as soon as its child is opened so descriptor usage stays ``O(1)`` regardless of depth.
The leaf is opened ``O_NOFOLLOW | O_NONBLOCK | O_NOCTTY`` relative to its immediate parent,
verified to be a positive-size regular file within ``max_bytes``, read from that exact descriptor up
to ``max_bytes + 1`` bytes, and cross-checked after reading for size, timestamp, and directory-entry
identity stability.
"""

from __future__ import annotations

import hashlib
import os
import stat
from dataclasses import dataclass

_O_NOFOLLOW = getattr(os, "O_NOFOLLOW", 0)
_O_DIRECTORY = getattr(os, "O_DIRECTORY", 0)
_O_NONBLOCK = getattr(os, "O_NONBLOCK", 0)
_O_NOCTTY = getattr(os, "O_NOCTTY", 0)
_O_CLOEXEC = getattr(os, "O_CLOEXEC", 0)

_DIR_FLAGS = os.O_RDONLY | _O_DIRECTORY | _O_NOFOLLOW | _O_CLOEXEC
_LEAF_FLAGS = os.O_RDONLY | _O_NOFOLLOW | _O_NONBLOCK | _O_NOCTTY | _O_CLOEXEC

_READ_CHUNK = 1024 * 1024


class ArchiveAdmissionError(OSError):
    """A local archive path was refused before any bytes crossed the importer boundary.

    Subclasses ``OSError`` so the management command's existing filesystem failure handler folds
    admission refusals into the same opaque ``CommandError`` without leaking the probed path.
    """


@dataclass(frozen=True)
class ArchiveCapture:
    """Bytes captured from one descriptor plus their hex SHA-256, ready for the bounded parser."""

    data: bytes
    sha256: str


def _ensure_descriptor_primitives() -> None:
    if (
        not _O_NOFOLLOW
        or not _O_DIRECTORY
        or not _O_NONBLOCK
        or not _O_NOCTTY
        or os.open not in os.supports_dir_fd
        or os.stat not in os.supports_dir_fd
        or os.stat not in os.supports_follow_symlinks
    ):
        raise ArchiveAdmissionError("platform lacks required POSIX descriptor-safety primitives")


def _parse_raw_path(path: os.PathLike[str] | str) -> tuple[str, list[str]]:
    try:
        raw_text = os.fsdecode(os.fspath(path))
    except (TypeError, ValueError) as exc:
        raise ArchiveAdmissionError("invalid archive path type or encoding") from exc
    if not raw_text or "\x00" in raw_text:
        raise ArchiveAdmissionError("empty or NUL-containing archive path refused")
    if os.sep == "/" and "\\" in raw_text:
        raise ArchiveAdmissionError("backslash path separator refused")
    if raw_text.endswith("/"):
        raise ArchiveAdmissionError("archive path must name a file, not a trailing directory slash")

    is_abs = raw_text.startswith("/")
    raw_segments = raw_text.split("/")
    components = [seg for seg in raw_segments if seg != ""]
    if not components:
        raise ArchiveAdmissionError("archive path has no leaf component")
    if any(seg in (".", "..") for seg in components):
        raise ArchiveAdmissionError("archive path must not contain '.' or '..' segments")
    return ("/" if is_abs else "."), components


def _capture_leaf(
    fd: int,
    max_bytes: int,
    *,
    parent_fd: int,
    leaf_name: str,
) -> ArchiveCapture:
    before = os.fstat(fd)
    if not stat.S_ISREG(before.st_mode):
        raise ArchiveAdmissionError("archive path is not a regular file")
    if before.st_size <= 0:
        raise ArchiveAdmissionError("archive file is empty")
    if before.st_size > max_bytes:
        raise ArchiveAdmissionError("archive file exceeds the permitted byte ceiling")

    digest = hashlib.sha256()
    chunks: list[bytes] = []
    total = 0
    limit = max_bytes + 1
    while total < limit:
        chunk = os.read(fd, min(_READ_CHUNK, limit - total))
        if not chunk:
            break
        total += len(chunk)
        if total > max_bytes:
            raise ArchiveAdmissionError("archive file grew past the permitted byte ceiling")
        digest.update(chunk)
        chunks.append(chunk)

    if total == 0:
        raise ArchiveAdmissionError("archive file is empty")

    after = os.fstat(fd)
    if (after.st_ino, after.st_dev) != (before.st_ino, before.st_dev):
        raise ArchiveAdmissionError("archive file identity changed during read")

    entry_after = os.stat(leaf_name, dir_fd=parent_fd, follow_symlinks=False)
    if not stat.S_ISREG(entry_after.st_mode) or (
        entry_after.st_ino,
        entry_after.st_dev,
    ) != (before.st_ino, before.st_dev):
        raise ArchiveAdmissionError("archive directory entry was replaced during read")

    if after.st_size > max_bytes:
        raise ArchiveAdmissionError("archive file grew past the permitted byte ceiling")
    if before.st_size != total or after.st_size != total:
        raise ArchiveAdmissionError("archive file size changed during read")
    if (after.st_mtime_ns, after.st_ctime_ns) != (before.st_mtime_ns, before.st_ctime_ns):
        raise ArchiveAdmissionError("archive file metadata changed during read")

    return ArchiveCapture(data=b"".join(chunks), sha256=digest.hexdigest())


def read_archive(path: os.PathLike[str] | str, *, max_bytes: int) -> ArchiveCapture:
    """Admit one local archive file, refusing symlinks, non-regular files, and unstable reads."""
    if not isinstance(max_bytes, int) or isinstance(max_bytes, bool) or max_bytes <= 0:
        raise ArchiveAdmissionError("archive admission requires a positive byte ceiling")
    _ensure_descriptor_primitives()
    anchor, components = _parse_raw_path(path)

    dir_fd: int | None = None
    leaf_fd: int | None = None
    try:
        dir_fd = os.open(anchor, _DIR_FLAGS)
        for component in components[:-1]:
            next_fd = os.open(component, _DIR_FLAGS, dir_fd=dir_fd)
            prev_fd = dir_fd
            dir_fd = next_fd
            os.close(prev_fd)
        leaf_name = components[-1]
        leaf_fd = os.open(leaf_name, _LEAF_FLAGS, dir_fd=dir_fd)
        return _capture_leaf(leaf_fd, max_bytes, parent_fd=dir_fd, leaf_name=leaf_name)
    except ArchiveAdmissionError:
        raise
    except (OSError, NotImplementedError) as exc:
        raise ArchiveAdmissionError(
            "local archive path refused during descriptor traversal"
        ) from exc
    finally:
        if leaf_fd is not None:
            try:
                os.close(leaf_fd)
            except OSError:
                pass
        if dir_fd is not None:
            try:
                os.close(dir_fd)
            except OSError:
                pass
