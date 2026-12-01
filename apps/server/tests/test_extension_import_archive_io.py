"""Admission tests for the safe local workspace-import archive reader and the hardened
`import_workspace` management command (`O_NOFOLLOW` descriptor traversal + `--dry-run` preview)."""

from __future__ import annotations

import hashlib
import io
import json
import os
import time

import pytest
from customer_http_fixtures import configure, http_signer as http_signer, token, trust_entry
from workspace_safety.test_moderation import world as world  # noqa: F401

import apps.extensions.import_archive_io as archive_io
from apps.extensions.import_archive_io import (
    ArchiveAdmissionError,
    ArchiveCapture,
    read_archive,
)
from apps.extensions.import_parsers import MAX_ARCHIVE


def _real_root(tmp_path):
    """Build fixtures under a fully resolved directory so no legitimate ancestor is a symlink.

    Platform temp roots (`/var` -> `/private/var` on macOS) are themselves symlinks; the reader
    deliberately refuses symlinked ancestors, so the real path is the honest admission anchor.
    """
    root = tmp_path.resolve()
    root.mkdir(parents=True, exist_ok=True)
    return root


class _StatShim:
    def __init__(self, source, *, size=None, mtime_ns=None, ino=None):
        self.st_mode = source.st_mode
        self.st_size = source.st_size if size is None else size
        self.st_ino = source.st_ino if ino is None else ino
        self.st_dev = source.st_dev
        self.st_mtime_ns = source.st_mtime_ns if mtime_ns is None else mtime_ns
        self.st_ctime_ns = source.st_ctime_ns


def test_admission_error_is_an_oserror_so_the_command_boundary_catches_it():
    assert issubclass(ArchiveAdmissionError, OSError)


def test_valid_regular_file_returns_exact_bytes_and_sha256(tmp_path):
    root = _real_root(tmp_path)
    payload = b"PK\x03\x04" + b"synthetic workspace archive bytes" * 7
    archive = root / "good.zip"
    archive.write_bytes(payload)

    capture = read_archive(archive, max_bytes=MAX_ARCHIVE)

    assert isinstance(capture, ArchiveCapture)
    assert capture.data == payload
    assert capture.sha256 == hashlib.sha256(payload).hexdigest()


def test_relative_path_uses_curdir_descriptor_without_getcwd_race(tmp_path, monkeypatch):
    root = _real_root(tmp_path)
    nested = root / "sub" / "nested"
    nested.mkdir(parents=True)
    payload = b'{"channel":{"id":"1","name":"studio"},"messages":[]}'
    (nested / "export.json").write_bytes(payload)
    monkeypatch.chdir(root)
    monkeypatch.setattr(
        os,
        "getcwd",
        lambda: (_ for _ in ()).throw(AssertionError("read_archive must not call os.getcwd")),
    )

    capture = read_archive("sub/nested/export.json", max_bytes=MAX_ARCHIVE)

    assert capture.data == payload


def test_refuses_leaf_symlink(tmp_path):
    root = _real_root(tmp_path)
    target = root / "target.zip"
    target.write_bytes(b"PK\x03\x04payload")
    link = root / "link.zip"
    os.symlink(target, link)

    with pytest.raises(ArchiveAdmissionError):
        read_archive(link, max_bytes=MAX_ARCHIVE)


def test_refuses_ancestor_directory_symlink(tmp_path):
    root = _real_root(tmp_path)
    real_dir = root / "real"
    real_dir.mkdir()
    inner = real_dir / "inner.zip"
    inner.write_bytes(b"PK\x03\x04payload")
    linked_dir = root / "linked"
    os.symlink(real_dir, linked_dir)

    with pytest.raises(ArchiveAdmissionError):
        read_archive(linked_dir / "inner.zip", max_bytes=MAX_ARCHIVE)


@pytest.mark.parametrize(
    "bad_suffix",
    [
        "/",
        "/.",
        "/..",
        "\x00evil",
    ],
)
def test_refuses_trailing_slash_dot_segments_and_nul_bytes(tmp_path, bad_suffix):
    root = _real_root(tmp_path)
    archive = root / "good.zip"
    archive.write_bytes(b"PK\x03\x04payload")

    with pytest.raises(ArchiveAdmissionError):
        read_archive(f"{archive}{bad_suffix}", max_bytes=MAX_ARCHIVE)


def test_fails_closed_when_posix_nofollow_primitive_is_missing(tmp_path, monkeypatch):
    root = _real_root(tmp_path)
    archive = root / "good.zip"
    archive.write_bytes(b"PK\x03\x04payload")
    monkeypatch.setattr(archive_io, "_O_NOFOLLOW", 0)

    with pytest.raises(ArchiveAdmissionError, match="descriptor-safety"):
        read_archive(archive, max_bytes=MAX_ARCHIVE)


def test_refuses_directory(tmp_path):
    root = _real_root(tmp_path)
    directory = root / "a-directory"
    directory.mkdir()

    with pytest.raises(ArchiveAdmissionError):
        read_archive(directory, max_bytes=MAX_ARCHIVE)


def test_refuses_fifo(tmp_path):
    if not hasattr(os, "mkfifo"):
        pytest.skip("mkfifo unavailable on this platform")
    root = _real_root(tmp_path)
    fifo = root / "a.fifo"
    os.mkfifo(fifo)

    with pytest.raises(ArchiveAdmissionError):
        read_archive(fifo, max_bytes=MAX_ARCHIVE)


def test_refuses_empty_file(tmp_path):
    root = _real_root(tmp_path)
    empty = root / "empty.zip"
    empty.write_bytes(b"")

    with pytest.raises(ArchiveAdmissionError):
        read_archive(empty, max_bytes=MAX_ARCHIVE)


def test_refuses_oversized_file(tmp_path):
    root = _real_root(tmp_path)
    oversized = root / "oversized.zip"
    oversized.write_bytes(b"x" * 64)

    with pytest.raises(ArchiveAdmissionError):
        read_archive(oversized, max_bytes=16)


def test_refuses_file_that_grows_past_cap_during_read(tmp_path, monkeypatch):
    """A file that stats within the cap but yields more than `max_bytes` on read is refused."""
    root = _real_root(tmp_path)
    growing = root / "growing.zip"
    growing.write_bytes(b"y" * 200)

    real_fstat = os.fstat
    state = {"first": True}

    def lying_fstat(fd):
        source = real_fstat(fd)
        if state["first"]:
            state["first"] = False
            return _StatShim(source, size=8)
        return source

    monkeypatch.setattr(os, "fstat", lying_fstat)

    with pytest.raises(ArchiveAdmissionError):
        read_archive(growing, max_bytes=16)


def test_refuses_mid_read_truncation_mtime_drift_or_entry_replacement(tmp_path, monkeypatch):
    root = _real_root(tmp_path)
    real_read = os.read

    truncated = root / "truncated.zip"
    truncated.write_bytes(b"z" * 32)
    fired = {"done": False}

    def truncate_on_read(fd, n):
        chunk = real_read(fd, 8)
        if not fired["done"]:
            fired["done"] = True
            with open(truncated, "wb") as handle:
                handle.write(b"z" * 8)
        return chunk

    monkeypatch.setattr(os, "read", truncate_on_read)
    with pytest.raises(ArchiveAdmissionError, match="size changed"):
        read_archive(truncated, max_bytes=MAX_ARCHIVE)

    drifting = root / "drifting.zip"
    drifting.write_bytes(b"m" * 16)
    fired["done"] = False

    def touch_mtime_on_read(fd, n):
        chunk = real_read(fd, n)
        if chunk and not fired["done"]:
            fired["done"] = True
            stat_now = os.fstat(fd)
            os.utime(drifting, ns=(stat_now.st_atime_ns, stat_now.st_mtime_ns + 1_000_000))
        return chunk

    monkeypatch.setattr(os, "read", touch_mtime_on_read)
    with pytest.raises(ArchiveAdmissionError, match="metadata changed"):
        read_archive(drifting, max_bytes=MAX_ARCHIVE)

    swapped = root / "swapped.zip"
    swapped.write_bytes(b"a" * 16)
    replacement = root / "replacement.zip"
    replacement.write_bytes(b"b" * 16)
    fired["done"] = False

    def replace_entry_on_read(fd, n):
        chunk = real_read(fd, n)
        if chunk and not fired["done"]:
            fired["done"] = True
            os.replace(replacement, swapped)
        return chunk

    monkeypatch.setattr(os, "read", replace_entry_on_read)
    with pytest.raises(ArchiveAdmissionError, match="replaced"):
        read_archive(swapped, max_bytes=MAX_ARCHIVE)


@pytest.mark.django_db(transaction=True)
def test_import_workspace_dry_run_previews_without_persisting_rows(
    world,
    http_signer,
    settings,
    tmp_path,
    monkeypatch,  # noqa: F811
):
    from django.core.management import call_command
    from django.core.management.base import CommandError

    from apps.docs.models import Document
    from apps.extensions.models import ImportBatch, ImportedObject

    org, _, _, tokens = world
    now = int(time.time())
    configure(settings, [trust_entry(http_signer, org.issuer, expires_at=now + 600)])
    raw = json.dumps(
        {
            "channel": {"id": "1", "name": "studio"},
            "messages": [
                {
                    "id": "10",
                    "timestamp": "2026-11-13T12:00:00+00:00",
                    "content": "a synthetic preview message",
                    "author": {"id": "77", "name": "Synthetic Author"},
                }
            ],
        }
    ).encode()
    archive_path = str(_real_root(tmp_path) / "synthetic-discord.json")
    with open(archive_path, "wb") as handle:
        handle.write(raw)

    owner = token(
        http_signer,
        org.issuer,
        subject=tokens[0].subject,
        email_verified=True,
        iat=now,
        exp=now + 300,
    )
    monkeypatch.setattr("sys.stdin", io.StringIO(owner + "\n"))
    output = io.StringIO()
    call_command(
        "import_workspace",
        organisation=org.id,
        source="discord",
        archive=archive_path,
        max_objects=25,
        dry_run=True,
        stdout=output,
    )

    result = json.loads(output.getvalue())
    assert result["dry_run"] is True
    assert result["source"] == "discord"
    assert owner not in output.getvalue()
    assert ImportBatch.objects.count() == 0
    assert ImportedObject.objects.count() == 0
    assert Document.objects.count() == 0

    monkeypatch.setattr("sys.stdin", io.StringIO(owner + "\n"))
    with pytest.raises(CommandError, match="workspace import refused"):
        call_command(
            "import_workspace",
            organisation=org.id,
            source="discord",
            archive=archive_path,
            max_objects=99,
            dry_run=True,
            stdout=io.StringIO(),
        )


@pytest.mark.django_db(transaction=True)
def test_import_workspace_refuses_symlinked_or_trailing_dot_archive_path(
    world,
    http_signer,
    settings,
    tmp_path,
    monkeypatch,  # noqa: F811
):
    from django.core.management import call_command
    from django.core.management.base import CommandError

    from apps.extensions.models import ImportBatch

    org, _, _, tokens = world
    now = int(time.time())
    configure(settings, [trust_entry(http_signer, org.issuer, expires_at=now + 600)])
    root = _real_root(tmp_path)
    target = root / "real-archive.json"
    target.write_bytes(
        json.dumps({"channel": {"id": "1", "name": "studio"}, "messages": []}).encode()
    )
    link = root / "linked-archive.json"
    os.symlink(target, link)

    owner = token(
        http_signer,
        org.issuer,
        subject=tokens[0].subject,
        email_verified=True,
        iat=now,
        exp=now + 300,
    )
    for bad_arg in (str(link), f"{target}/.", f"{target}/\x00"):
        monkeypatch.setattr("sys.stdin", io.StringIO(owner + "\n"))
        with pytest.raises(CommandError, match="workspace import refused"):
            call_command(
                "import_workspace",
                organisation=org.id,
                source="discord",
                archive=bad_arg,
                max_objects=25,
                stdout=io.StringIO(),
            )
    assert ImportBatch.objects.count() == 0
