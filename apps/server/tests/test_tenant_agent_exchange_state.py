"""The tenant agent's Matrix session exchange primitives (ADR-0027, slice A1): durable state that
survives a restart, the login-assertion signer and its signing rule (IC-12), and the settings FL2
delivers. Every key is generated here; none is stored in the repository."""

import hashlib
import json
import os
import re
import stat
import time
import uuid
from pathlib import Path

import jwt
import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec, ed25519, rsa

from tenant_agent import assertion, state as state_module
from tenant_agent.assertion import Signer, SigningKeyError, SigningRefusedError, require_signable
from tenant_agent.config import Config, ConfigError
from tenant_agent.state import ExchangedDevice, Resweep, State, ledger_marker

SERVER = "acme.kodera.test"
SUB = str(uuid.UUID("0b9e6c1e-6a1f-4b8e-9d0c-2f9a7c3e5d41"))
DEVICE = "KDR" + "A" * 26
OTHER_DEVICE = "KDR" + "B2" * 13
T0 = 1_800_000_000.0


def _pem(key: object) -> bytes:
    return key.private_bytes(  # type: ignore[attr-defined]
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    )


def _key_file(
    directory: Path, key: object | None = None, mode: int = 0o600, name: str = "signing.pem"
) -> Path:
    path = directory / name
    path.write_bytes(_pem(key or ec.generate_private_key(ec.SECP256R1())))
    os.chmod(path, mode)
    return path


# -- durable state across a restart ---------------------------------------------------------


def test_a_consumed_jti_is_refused_after_a_restart_until_exp_plus_60(tmp_path):
    exp = int(T0) + 300
    assert State(tmp_path).consume_jti("jti-1", exp, now=T0) is True
    assert State(tmp_path).consume_jti("jti-1", exp, now=T0 + 1) is False
    assert State(tmp_path).consume_jti("jti-1", exp, now=exp + 59) is False
    assert State(tmp_path).consume_jti("jti-1", exp, now=exp + 59.5) is False
    # At `exp` plus 60 s exactly the record is gone; the token itself is long expired by then.
    assert State(tmp_path).consume_jti("jti-1", exp, now=exp + 60) is True
    assert State(tmp_path).consume_jti("jti-1", exp, now=exp + 61) is True
    assert State(tmp_path).consume_jti("jti-2", exp, now=T0) is True


def test_the_jti_ledger_holds_only_digests(tmp_path):
    State(tmp_path).consume_jti("a-secret-token-identifier", int(T0) + 300, now=T0)
    stored = (tmp_path / "exchange" / "jti.json").read_text()
    assert "a-secret-token-identifier" not in stored
    assert oct(os.stat(tmp_path / "exchange" / "jti.json").st_mode & 0o777) == "0o600"


def test_consume_jti_refuses_malformed_input(tmp_path):
    state = State(tmp_path)
    for jti, exp in (("", 1), ("x", True), ("x", "1"), (None, 1)):
        with pytest.raises(ValueError):
            state.consume_jti(jti, exp, now=T0)


def test_a_watermark_holds_after_a_restart_for_15_minutes(tmp_path):
    State(tmp_path).write_watermarks([DEVICE, OTHER_DEVICE], now=T0)
    restarted = State(tmp_path)
    assert restarted.watermark(DEVICE, now=T0 + 899) == T0
    assert restarted.watermark(OTHER_DEVICE, now=T0 + 899) == T0
    assert restarted.watermark(DEVICE, now=T0 + 900) is None
    # A later write prunes the expired ones and keeps the new.
    restarted.write_watermarks([DEVICE], now=T0 + 1000)
    assert State(tmp_path).watermark(DEVICE, now=T0 + 1001) == T0 + 1000
    assert OTHER_DEVICE not in (tmp_path / "exchange" / "watermarks.json").read_text()


def test_a_watermark_never_moves_backwards(tmp_path):
    """A second sign-out read off a clock stepped back keeps the first sign-out's cutoff, which
    still bars a token issued between the two."""
    State(tmp_path).write_watermarks([DEVICE], now=T0 + 1040)
    State(tmp_path).write_watermarks([DEVICE, OTHER_DEVICE], now=T0 + 1000)
    restarted = State(tmp_path)
    assert restarted.watermark(DEVICE, now=T0 + 1041) == T0 + 1040
    assert restarted.watermark(OTHER_DEVICE, now=T0 + 1041) == T0 + 1000
    # A later sign-out still moves it forwards.
    restarted.write_watermarks([DEVICE], now=T0 + 1100)
    assert State(tmp_path).watermark(DEVICE, now=T0 + 1101) == T0 + 1100


class _TrackedLock:
    def __init__(self, inner: object) -> None:
        self.inner = inner
        self.depth = 0

    def __enter__(self) -> "_TrackedLock":
        self.inner.__enter__()  # type: ignore[attr-defined]
        self.depth += 1
        return self

    def __exit__(self, *exc: object) -> None:
        self.depth -= 1
        self.inner.__exit__(*exc)  # type: ignore[attr-defined]


def test_the_default_clock_is_read_under_the_lock(tmp_path, monkeypatch):
    """`now` is taken once the lock is held, so two racing sign-outs write in clock order."""
    state = State(tmp_path)
    lock = _TrackedLock(state._lock)
    state._lock = lock
    held: list[bool] = []
    real_time = time.time

    def clock() -> float:
        held.append(lock.depth > 0)
        return real_time()

    monkeypatch.setattr(state_module.time, "time", clock)
    state.write_watermarks([DEVICE])
    state.watermark(DEVICE)
    state.consume_jti("jti-1", int(real_time()) + 300)
    state.bind_exchanged_devices("m", "fp")
    state.record_exchanged_device(DEVICE, "@a:b", marker="m", key_fingerprint="fp")
    assert len(held) == 4
    assert all(held)


BAD_DEVICE_IDS = [
    "KDR" + "A" * 25,  # too short
    "KDR" + "A" * 27,  # too long: a prefix match would accept it
    "KDR" + "A" * 26 + "\n",  # a trailing newline
    "kdr" + "A" * 26,
    "KDR" + "a" * 26,
    "KDR" + "0" + "A" * 25,  # 0, 1, 8 and 9 are not base32 digits
    "KDR" + "1" * 26,
    "KDR" + "8" + "A" * 25,
    "KDR" + "9" + "A" * 25,
    "app",
    "ordinary-device",
]


@pytest.mark.parametrize("device", BAD_DEVICE_IDS)
def test_only_exchanged_device_ids_are_recorded(tmp_path, device):
    state = State(tmp_path)
    with pytest.raises(ValueError, match="exchanged device ID"):
        state.write_watermarks([device], now=T0)
    with pytest.raises(ValueError, match="exchanged device ID"):
        state.watermark(device, now=T0)
    state.bind_exchanged_devices("marker", "fp")
    with pytest.raises(ValueError, match="exchanged device ID"):
        state.record_exchanged_device(device, "@x:y", marker="marker", key_fingerprint="fp")
    with pytest.raises(ValueError, match="exchanged device ID"):
        state.forget_exchanged_device(device, marker="marker", key_fingerprint="fp")
    # Nothing was written for the refused ID.
    assert State(tmp_path).exchanged_devices("marker", "fp") == {}
    assert not (tmp_path / "exchange" / "watermarks.json").exists()


@pytest.mark.parametrize("device", BAD_DEVICE_IDS)
def test_a_stored_ledger_with_a_device_outside_the_namespace_is_lost(tmp_path, device):
    """A restored ledger, validly bound, naming one ordinary device is not handed to the sweep:
    the whole ledger is lost, not just that entry."""
    _bound_ledger_file(tmp_path, {DEVICE: GOOD_ENTRY, device: GOOD_ENTRY})
    assert State(tmp_path).exchanged_devices("m", "fp") is None
    assert State(tmp_path).exchanged_devices("m", None) is None


def test_every_base32_digit_is_accepted(tmp_path):
    """The controls for the refusals above: the full alphabet is admitted everywhere."""
    device = "KDR" + "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    other = "KDR" + "234567" * 4 + "ZZ"
    state = State(tmp_path)
    state.write_watermarks([device, other], now=T0)
    assert state.watermark(other, now=T0) == T0
    state.bind_exchanged_devices("m", "fp")
    state.record_exchanged_device(device, "@a:b", marker="m", key_fingerprint="fp", now=T0)
    state.record_exchanged_device(other, "@a:b", marker="m", key_fingerprint="fp", now=T0)
    assert set(State(tmp_path).exchanged_devices("m", "fp") or {}) == {device, other}
    state.forget_exchanged_device(other, marker="m", key_fingerprint="fp")
    assert set(State(tmp_path).exchanged_devices("m", "fp") or {}) == {device}


def test_the_device_ledger_keeps_its_marker_and_key_fingerprint_across_a_restart(tmp_path):
    state = State(tmp_path)
    assert state.exchanged_devices("marker-1", "fp-1") is None  # absent: lost
    state.bind_exchanged_devices("marker-1", "fp-1")
    state.record_exchanged_device(
        DEVICE, f"@{SUB}:{SERVER}", marker="marker-1", key_fingerprint="fp-1", now=T0
    )
    restarted = State(tmp_path)
    assert restarted.exchanged_devices("marker-1", "fp-1") == {
        DEVICE: ExchangedDevice(f"@{SUB}:{SERVER}", T0)
    }
    # Another marker (a restore, clone or move) or another key: the ledger is lost.
    assert restarted.exchanged_devices("marker-2", "fp-1") is None
    assert restarted.exchanged_devices("marker-1", "fp-2") is None
    with pytest.raises(ValueError, match="lost"):
        restarted.record_exchanged_device(
            OTHER_DEVICE, "@x:y", marker="marker-2", key_fingerprint="fp-1"
        )
    # The marker itself is not copied into the agent's state.
    assert "marker-1" not in (tmp_path / "exchange" / "devices.json").read_text()


def test_a_device_is_not_recorded_onto_a_ledger_bound_to_another_key(tmp_path):
    state = State(tmp_path)
    state.bind_exchanged_devices("m", "fp-1")
    with pytest.raises(ValueError, match="lost"):
        state.record_exchanged_device(DEVICE, "@a:b", marker="m", key_fingerprint="fp-2", now=T0)
    with pytest.raises(ValueError, match="lost"):
        state.forget_exchanged_device(DEVICE, marker="m", key_fingerprint="fp-2")
    assert State(tmp_path).exchanged_devices("m", "fp-1") == {}
    # A ledger bound with no key fails closed for every key.
    state.bind_exchanged_devices("m", None)
    with pytest.raises(ValueError, match="lost"):
        state.record_exchanged_device(DEVICE, "@a:b", marker="m", key_fingerprint="fp-1", now=T0)
    assert State(tmp_path).exchanged_devices("m", None) == {}


def test_a_ledger_bound_with_no_key_survives_a_restart(tmp_path):
    State(tmp_path).bind_exchanged_devices("marker-1", None)
    assert State(tmp_path).exchanged_devices("marker-1", None) == {}
    assert State(tmp_path).exchanged_devices("marker-1", "fp-1") is None


def test_turning_the_exchange_off_keeps_the_ledger_for_the_ordinary_sweep(tmp_path):
    """FL2 removes the signing key with the flag but keeps the marker: the 24-hour sweep still
    needs the record of fresh logins, so the marker alone decides while no key is configured."""
    state = State(tmp_path)
    state.bind_exchanged_devices("m", "fp-1")
    state.record_exchanged_device(DEVICE, "@a:b", marker="m", key_fingerprint="fp-1", now=T0)
    state.record_exchanged_device(OTHER_DEVICE, "@c:d", marker="m", key_fingerprint="fp-1", now=T0)

    # The flag goes off: no key, same marker.
    off = State(tmp_path)
    assert off.exchanged_devices("m", None) == {
        DEVICE: ExchangedDevice("@a:b", T0),
        OTHER_DEVICE: ExchangedDevice("@c:d", T0),
    }
    # A cleanup while off keeps the stored fingerprint.
    off.forget_exchanged_device(OTHER_DEVICE, marker="m", key_fingerprint=None)
    stored = json.loads((tmp_path / "exchange" / "devices.json").read_text())
    assert stored["key_fingerprint"] == "fp-1"

    # Back on with the same key: the ledger, cleanup included, is intact.
    assert State(tmp_path).exchanged_devices("m", "fp-1") == {DEVICE: ExchangedDevice("@a:b", T0)}
    # Back on with another key: the rotation is still seen, and the ledger is lost.
    assert State(tmp_path).exchanged_devices("m", "fp-2") is None
    with pytest.raises(ValueError, match="lost"):
        State(tmp_path).record_exchanged_device(
            DEVICE, "@a:b", marker="m", key_fingerprint="fp-2", now=T0
        )


def test_a_write_with_the_exchange_off_never_clears_the_stored_key(tmp_path):
    state = State(tmp_path)
    state.bind_exchanged_devices("m", "fp-1")
    state.record_exchanged_device(DEVICE, "@a:b", marker="m", key_fingerprint=None, now=T0)
    state.forget_exchanged_device(OTHER_DEVICE, marker="m", key_fingerprint=None)  # absent
    state.forget_exchanged_device(DEVICE, marker="m", key_fingerprint=None)
    assert State(tmp_path).exchanged_devices("m", "fp-2") is None
    assert State(tmp_path).exchanged_devices("m", "fp-1") == {}


@pytest.mark.parametrize("marker", ["", "other-marker", None])
def test_with_the_exchange_off_a_missing_or_wrong_marker_is_still_lost(tmp_path, marker):
    state = State(tmp_path)
    state.bind_exchanged_devices("m", "fp-1")
    state.record_exchanged_device(DEVICE, "@a:b", marker="m", key_fingerprint="fp-1", now=T0)
    assert state.exchanged_devices(marker, None) is None
    assert state.exchanged_devices(marker, "fp-1") is None
    with pytest.raises(ValueError, match="lost"):
        state.record_exchanged_device(DEVICE, "@a:b", marker=marker, key_fingerprint=None)
    with pytest.raises(ValueError, match="lost"):
        state.forget_exchanged_device(DEVICE, marker=marker, key_fingerprint=None)


def test_a_ledger_with_no_stored_marker_is_lost_with_the_exchange_off(tmp_path):
    (tmp_path / "exchange").mkdir()
    (tmp_path / "exchange" / "devices.json").write_text(
        json.dumps({"key_fingerprint": None, "devices": {}})
    )
    assert State(tmp_path).exchanged_devices("m", None) is None


def test_the_empty_marker_is_refused(tmp_path):
    state = State(tmp_path)
    with pytest.raises(ValueError, match="marker"):
        state.bind_exchanged_devices("", "fp")
    with pytest.raises(ValueError, match="marker"):
        state.bind_exchanged_devices("", None)
    assert not (tmp_path / "exchange" / "devices.json").exists()
    # A ledger bound to the digest of the empty string is still not read with an empty marker.
    _bound_ledger_file(tmp_path, {}, marker="")
    assert state.exchanged_devices("", "fp") is None
    assert state.exchanged_devices("", None) is None


@pytest.mark.parametrize("fingerprint", ["", 7, b"fp"])
def test_a_ledger_is_bound_only_to_a_real_fingerprint(tmp_path, fingerprint):
    with pytest.raises(ValueError, match="fingerprint"):
        State(tmp_path).bind_exchanged_devices("m", fingerprint)


GOOD_ENTRY = {"user_id": "@a:b", "admitted_at": T0}


def _bound_ledger_file(
    directory: Path, devices: object, *, marker: str = "m", fingerprint: object = "fp"
) -> Path:
    path = directory / "exchange" / "devices.json"
    path.parent.mkdir(exist_ok=True)
    path.write_text(
        json.dumps(
            {
                "marker_hash": hashlib.sha256(marker.encode()).hexdigest(),
                "key_fingerprint": fingerprint,
                "devices": devices,
            }
        )
    )
    return path


@pytest.mark.parametrize(
    "content",
    [
        b"",  # an empty file
        b'{"marker_hash":',  # a torn write
        b"\xff\xfe",  # not UTF-8
        b"[]",  # the wrong top-level type
        b"null",
        b'"devices"',
        b"[" * 100_000 + b"]" * 100_000,  # nested beyond the parser's recursion limit
    ],
)
def test_an_unparseable_ledger_is_lost(tmp_path, content):
    (tmp_path / "exchange").mkdir()
    (tmp_path / "exchange" / "devices.json").write_bytes(content)
    state = State(tmp_path)
    assert state.exchanged_devices("m", "fp") is None
    assert state.exchanged_devices("m", None) is None
    with pytest.raises(ValueError, match="lost"):
        state.record_exchanged_device(DEVICE, "@a:b", marker="m", key_fingerprint="fp")
    with pytest.raises(ValueError, match="lost"):
        state.forget_exchanged_device(DEVICE, marker="m", key_fingerprint="fp")
    # Recovery rebinds over it.
    state.bind_exchanged_devices("m", "fp")
    assert state.exchanged_devices("m", "fp") == {}


def test_a_ledger_that_is_not_a_file_is_lost(tmp_path):
    (tmp_path / "exchange" / "devices.json").mkdir(parents=True)
    assert State(tmp_path).exchanged_devices("m", None) is None


M_HASH = hashlib.sha256(b"m").hexdigest()


@pytest.mark.parametrize(
    "document",
    [
        # Each is bound to marker "m": only the named defect makes it lost.
        {"marker_hash": M_HASH, "devices": {}},  # no key_fingerprint
        {"marker_hash": M_HASH, "key_fingerprint": "fp"},  # no devices
        {"key_fingerprint": "fp", "devices": {}},  # no marker_hash
        {"marker": M_HASH, "key_fingerprint": "fp", "devices": {}},  # another field name
        {"marker_hash": M_HASH, "key_fingerprint": 1, "devices": {}},
        {"marker_hash": M_HASH, "key_fingerprint": "", "devices": {}},
        {"marker_hash": M_HASH, "key_fingerprint": "fp", "devices": []},
        {"marker_hash": M_HASH.upper(), "key_fingerprint": "fp", "devices": {}},
        {"marker_hash": 7, "key_fingerprint": "fp", "devices": {}},
        {"marker_hash": M_HASH, "key_fingerprint": "fp", "devices": {}, "extra": 1},
        {"marker_hash": M_HASH, "key_fingerprint": None, "devices": {}, "extra": 1},
    ],
)
def test_a_ledger_with_a_malformed_document_is_lost(tmp_path, document):
    (tmp_path / "exchange").mkdir()
    (tmp_path / "exchange" / "devices.json").write_text(json.dumps(document))
    assert State(tmp_path).exchanged_devices("m", "fp") is None
    assert State(tmp_path).exchanged_devices("m", None) is None


@pytest.mark.parametrize(
    "entry",
    [
        {"admitted_at": T0},  # no user_id
        {"user_id": "@a:b"},  # no admitted_at
        {"user_id": "", "admitted_at": T0},
        {"user_id": 7, "admitted_at": T0},
        {"user_id": "@a:b", "admitted_at": "1800000000"},  # not a number
        {"user_id": "@a:b", "admitted_at": True},
        {"user_id": "@a:b", "admitted_at": None},
        {"user_id": "@a:b", "admitted_at": 10**400},  # too large for a float
        {"user_id": "@a:b", "admitted_at": T0, "extra": 1},
        [],
        "@a:b",
    ],
)
def test_a_ledger_with_one_malformed_entry_is_lost_whole(tmp_path, entry):
    _bound_ledger_file(tmp_path, {DEVICE: GOOD_ENTRY, OTHER_DEVICE: entry})
    assert State(tmp_path).exchanged_devices("m", "fp") is None
    assert State(tmp_path).exchanged_devices("m", None) is None


@pytest.mark.parametrize("number", ["NaN", "Infinity", "-Infinity"])
def test_a_ledger_with_a_non_finite_admission_time_is_lost(tmp_path, number):
    path = _bound_ledger_file(tmp_path, {DEVICE: GOOD_ENTRY})
    path.write_text(path.read_text().replace(str(T0), number))
    assert number in path.read_text()
    assert State(tmp_path).exchanged_devices("m", "fp") is None


def _duplicate_devices_ledger(directory: Path) -> Path:
    """A ledger bound to marker "m" and key "fp" whose first `devices` map holds a tracked device
    and a malformed ID, followed by a second, empty `devices` map."""
    path = directory / "exchange" / "devices.json"
    path.parent.mkdir(exist_ok=True)
    entry = json.dumps(GOOD_ENTRY)
    path.write_text(
        f'{{"marker_hash": "{M_HASH}", "key_fingerprint": "fp", '
        f'"devices": {{"{DEVICE}": {entry}, "ordinary-device": {entry}}}, '
        f'"devices": {{}}}}'
    )
    return path


def test_a_second_devices_member_cannot_hide_the_first(tmp_path):
    path = _duplicate_devices_ledger(tmp_path)
    # The parser alone would keep only the empty map: the ledger would read as healthy and empty.
    assert json.loads(path.read_text())["devices"] == {}
    state = State(tmp_path)
    assert state.exchanged_devices("m", "fp") is None
    assert state.exchanged_devices("m", None) is None
    with pytest.raises(ValueError, match="lost"):
        state.record_exchanged_device(DEVICE, "@a:b", marker="m", key_fingerprint="fp")
    with pytest.raises(ValueError, match="lost"):
        state.forget_exchanged_device(DEVICE, marker="m", key_fingerprint=None)


@pytest.mark.parametrize(
    "duplicate",
    [
        # A device listed twice: the later entry would replace the earlier admission.
        lambda e: f'"devices": {{"{DEVICE}": {e}, "{DEVICE}": {e}}}',
        # A member repeated inside one entry.
        lambda e: (
            f'"devices": {{"{DEVICE}": {{"user_id": "@a:b", "user_id": "@c:d", '
            f'"admitted_at": {T0}}}}}'
        ),
        # The binding itself repeated.
        lambda e: f'"key_fingerprint": "fp", "devices": {{"{DEVICE}": {e}}}',
        lambda e: f'"marker_hash": "{M_HASH}", "devices": {{"{DEVICE}": {e}}}',
    ],
)
def test_any_duplicate_member_name_makes_the_ledger_lost(tmp_path, duplicate):
    path = tmp_path / "exchange" / "devices.json"
    path.parent.mkdir()
    body = duplicate(json.dumps(GOOD_ENTRY))
    path.write_text(f'{{"marker_hash": "{M_HASH}", "key_fingerprint": "fp", {body}}}')
    assert isinstance(json.loads(path.read_text()), dict)  # well formed but for the duplicate
    assert State(tmp_path).exchanged_devices("m", "fp") is None
    assert State(tmp_path).exchanged_devices("m", None) is None


def test_a_well_formed_ledger_written_by_hand_is_read(tmp_path):
    """The control for the malformed cases: the same helper with valid content is accepted."""
    _bound_ledger_file(
        tmp_path, {DEVICE: GOOD_ENTRY, OTHER_DEVICE: {**GOOD_ENTRY, "admitted_at": 5}}
    )
    assert State(tmp_path).exchanged_devices("m", "fp") == {
        DEVICE: ExchangedDevice("@a:b", T0),
        OTHER_DEVICE: ExchangedDevice("@a:b", 5.0),
    }
    _bound_ledger_file(tmp_path, {DEVICE: GOOD_ENTRY}, fingerprint=None)
    assert State(tmp_path).exchanged_devices("m", None) == {DEVICE: ExchangedDevice("@a:b", T0)}


def test_a_device_is_forgotten_and_readmitted(tmp_path):
    state = State(tmp_path)
    state.bind_exchanged_devices("m", "fp")
    state.record_exchanged_device(DEVICE, "@a:b", marker="m", key_fingerprint="fp", now=T0)
    state.record_exchanged_device(DEVICE, "@a:b", marker="m", key_fingerprint="fp", now=T0 + 5)
    assert State(tmp_path).exchanged_devices("m", "fp") == {DEVICE: ExchangedDevice("@a:b", T0 + 5)}
    state.forget_exchanged_device(DEVICE, marker="m", key_fingerprint="fp")
    # Already gone: nothing to do.
    state.forget_exchanged_device(DEVICE, marker="m", key_fingerprint="fp")
    assert State(tmp_path).exchanged_devices("m", "fp") == {}


@pytest.mark.parametrize("user", ["", None, 7])
def test_a_device_needs_a_user(tmp_path, user):
    state = State(tmp_path)
    state.bind_exchanged_devices("m", "fp")
    with pytest.raises(ValueError, match="user_id"):
        state.record_exchanged_device(DEVICE, user, marker="m", key_fingerprint="fp")


@pytest.mark.parametrize(
    ("write", "name"),
    [
        (lambda s: s.consume_jti("j", int(T0) + 300, now=T0), "jti.json"),
        (lambda s: s.write_watermarks([DEVICE], now=T0), "watermarks.json"),
        (lambda s: s.bind_exchanged_devices("m", "fp"), "devices.json"),
        (lambda s: s.record_resweep("@a:b", now=T0), "resweeps.json"),
        (lambda s: s.record_pull(now=T0), "last_pull.json"),
    ],
)
def test_every_exchange_record_is_written_durably_and_owner_only(
    tmp_path, monkeypatch, write, name
):
    """Each record is flushed before its rename and the rename with its directory, so a power
    loss cannot readmit a consumed `jti` or drop a sign-out watermark. The first write creates
    `exchange/` and flushes its entry in the state directory before anything is written in it."""
    synced: list[str] = []
    real_fsync = os.fsync

    def fsync(fd: int) -> None:
        synced.append(_synced_name(tmp_path, fd))
        real_fsync(fd)

    monkeypatch.setattr(state_module.os, "fsync", fsync)
    previous = os.umask(0)  # even a permissive umask leaves the record owner-only
    try:
        write(State(tmp_path))
    finally:
        os.umask(previous)
    path = tmp_path / "exchange" / name
    assert stat.S_IMODE(os.stat(path).st_mode) == 0o600
    assert stat.S_IMODE(os.stat(path.parent).st_mode) == 0o700
    assert synced == ["state", "file", "exchange"]
    assert [p.name for p in path.parent.iterdir()] == [name]  # no temporary is left behind


def _synced_name(state_dir: Path, fd: int) -> str:
    """Which object an `fsync` reached: the state directory, `exchange/`, or a file."""
    st = os.fstat(fd)
    if not stat.S_ISDIR(st.st_mode):
        return "file"
    for name, directory in (("state", state_dir), ("exchange", state_dir / "exchange")):
        if os.path.samestat(st, os.stat(directory)):
            return name
    return "other"


def test_only_the_write_that_creates_exchange_syncs_the_state_directory(tmp_path, monkeypatch):
    synced: list[str] = []
    real_fsync = os.fsync

    def fsync(fd: int) -> None:
        synced.append(_synced_name(tmp_path, fd))
        real_fsync(fd)

    monkeypatch.setattr(state_module.os, "fsync", fsync)
    state = State(tmp_path)
    state.consume_jti("j-1", int(T0) + 300, now=T0)
    assert synced == ["state", "file", "exchange"]
    synced.clear()
    # `exchange/` is there now: later writes, from this process or after a restart, sync only
    # their file and `exchange/`.
    state.write_watermarks([DEVICE], now=T0)
    State(tmp_path).bind_exchanged_devices("m", "fp")
    assert synced == ["file", "exchange", "file", "exchange"]


def test_a_failed_state_directory_sync_does_not_fail_the_first_write(tmp_path, monkeypatch):
    """Best effort, like the sync of `exchange/`: a filesystem that cannot sync a directory
    still takes the record."""
    real_fsync = os.fsync
    failures: list[str] = []

    def fsync(fd: int) -> None:
        if _synced_name(tmp_path, fd) == "state":
            failures.append("state")
            raise OSError(22, "Invalid argument")
        real_fsync(fd)

    monkeypatch.setattr(state_module.os, "fsync", fsync)
    assert State(tmp_path).consume_jti("j-1", int(T0) + 300, now=T0) is True
    assert State(tmp_path).consume_jti("j-1", int(T0) + 300, now=T0) is False
    assert failures == ["state"]


def test_a_stale_temporary_does_not_lend_its_mode(tmp_path):
    (tmp_path / "exchange").mkdir(mode=0o700)
    stale = tmp_path / "exchange" / ".jti.json.tmp"
    stale.write_text("stale")
    stale.chmod(0o644)
    State(tmp_path).consume_jti("j", int(T0) + 300, now=T0)
    assert stat.S_IMODE(os.stat(tmp_path / "exchange" / "jti.json").st_mode) == 0o600
    assert not stale.exists()


def test_a_failed_durable_write_keeps_the_old_record_and_no_temporary(tmp_path, monkeypatch):
    state = State(tmp_path)
    state.consume_jti("j-1", int(T0) + 300, now=T0)
    before = (tmp_path / "exchange" / "jti.json").read_text()

    def failing_fsync(fd: int) -> None:
        raise OSError(5, "I/O error")

    monkeypatch.setattr(state_module.os, "fsync", failing_fsync)
    with pytest.raises(OSError, match="I/O error"):
        state.consume_jti("j-2", int(T0) + 300, now=T0)
    assert (tmp_path / "exchange" / "jti.json").read_text() == before
    assert [p.name for p in (tmp_path / "exchange").iterdir()] == ["jti.json"]


def test_a_pending_resweep_survives_a_restart_and_waits_170s_after_its_stamp(tmp_path):
    user = f"@{SUB}:{SERVER}"
    State(tmp_path).record_resweep(user, now=T0)
    restarted = State(tmp_path)
    assert restarted.pending_resweeps() == {user: Resweep(T0, None)}
    assert restarted.due_resweeps(now=T0 + 10_000) == []  # never stamped: not due
    restarted.stamp_resweep(user, now=T0 + 5)
    State(tmp_path).stamp_resweep(user, now=T0 + 50)  # a later sighting keeps the first stamp
    assert State(tmp_path).pending_resweeps() == {user: Resweep(T0, T0 + 5)}
    assert State(tmp_path).due_resweeps(now=T0 + 5 + 169) == []
    assert State(tmp_path).due_resweeps(now=T0 + 5 + 170) == [user]
    State(tmp_path).complete_resweep(user)
    assert State(tmp_path).pending_resweeps() == {}


def test_a_new_deactivation_waits_for_a_new_stamp(tmp_path):
    state = State(tmp_path)
    state.record_resweep("@a:b", now=T0)
    state.stamp_resweep("@a:b", now=T0 + 1)
    state.record_resweep("@a:b", now=T0 + 500)
    assert state.due_resweeps(now=T0 + 1000) == []
    state.stamp_resweep("@unknown:b", now=T0)  # no record: nothing is stamped
    assert set(state.pending_resweeps()) == {"@a:b"}


def test_the_last_pull_time_survives_a_restart(tmp_path):
    assert State(tmp_path).last_pull() is None
    State(tmp_path).record_pull(now=T0)
    assert State(tmp_path).last_pull() == T0


def test_the_ledger_marker_is_read_from_its_path(tmp_path):
    assert ledger_marker(None) is None
    assert ledger_marker(tmp_path / "absent") is None
    (tmp_path / "marker").write_text("")
    assert ledger_marker(tmp_path / "marker") is None
    (tmp_path / "marker").write_text("c2f1e0\n")
    assert ledger_marker(tmp_path / "marker") == "c2f1e0"


# -- the signer ------------------------------------------------------------------------------


def test_an_assertion_verifies_under_the_public_key_with_the_exact_claims(tmp_path):
    key = ec.generate_private_key(ec.SECP256R1())
    signer = Signer.load(_key_file(tmp_path, key), SERVER)
    token = signer.sign(localpart=SUB, sub=SUB.upper(), now=int(T0))

    header = jwt.get_unverified_header(token)
    assert header == {"alg": "ES256", "typ": "JWT"}
    claims = jwt.decode(
        token,
        key.public_key(),
        algorithms=["ES256"],
        audience=f"synapse:{SERVER}",
        issuer="kodera-matrix-session",
        options={"verify_exp": False, "verify_nbf": False, "verify_iat": False},
    )
    jti = claims.pop("jti")
    assert claims == {
        "iss": "kodera-matrix-session",
        "aud": f"synapse:{SERVER}",
        "sub": SUB,
        "iat": int(T0),
        "nbf": int(T0),
        "exp": int(T0) + 30,
    }
    assert isinstance(jti, str) and len(jti) >= 43
    # A fresh random jti each time.
    other = jwt.decode(
        signer.sign(localpart=SUB, sub=SUB, now=int(T0)),
        key.public_key(),
        algorithms=["ES256"],
        audience=f"synapse:{SERVER}",
        options={"verify_exp": False, "verify_nbf": False, "verify_iat": False},
    )
    assert other["jti"] != jti
    # Another key does not verify it.
    with pytest.raises(jwt.InvalidSignatureError):
        jwt.decode(
            token,
            ec.generate_private_key(ec.SECP256R1()).public_key(),
            algorithms=["ES256"],
            options={"verify_aud": False, "verify_exp": False},
        )


def test_the_fingerprint_is_the_public_key_digest_and_nothing_secret_is_in_the_repr(tmp_path):
    key = ec.generate_private_key(ec.SECP256R1())
    signer = Signer.load(_key_file(tmp_path, key), SERVER)
    assert signer.fingerprint == assertion.public_key_fingerprint(key.public_key())
    assert re.fullmatch(r"[0-9a-f]{64}", signer.fingerprint)
    assert Signer.load(_key_file(tmp_path), SERVER).fingerprint != signer.fingerprint
    assert "PRIVATE" not in repr(signer) and "_key" not in repr(signer)


VALID = (SUB, SUB)


@pytest.mark.parametrize(
    ("localpart", "sub"),
    [
        ("kodera-agent", "kodera-agent"),
        ("kodera-rooms", "kodera-rooms"),
        (SUB.upper(), SUB),  # an uppercase localpart
        (SUB.replace("-", ""), SUB.replace("-", "")),  # not canonical
        ("{" + SUB + "}", "{" + SUB + "}"),
        (SUB + "\n", SUB + "\n"),
        (" " + SUB, " " + SUB),
        (SUB, str(uuid.uuid4())),  # another subject
        (SUB, SUB[:-1]),
        (SUB, ""),
        ("", ""),
        (SUB, None),
    ],
)
def test_each_signing_rule_refusal(tmp_path, localpart, sub):
    signer = Signer.load(_key_file(tmp_path), SERVER)
    signer.sign(localpart=VALID[0], sub=VALID[1], now=int(T0))  # the unmutated pair signs
    with pytest.raises(SigningRefusedError):
        signer.sign(localpart=localpart, sub=sub, now=int(T0))


def test_refusals_name_the_rule_never_the_values():
    with pytest.raises(SigningRefusedError) as refused:
        require_signable(SUB, str(uuid.uuid4()))
    assert SUB not in str(refused.value)


def test_the_reserved_accounts_are_refused_even_if_the_uuid_check_were_weakened(monkeypatch):
    """A mutation of one check must not open the reserved accounts: each check stands alone."""
    monkeypatch.setattr(assertion, "_CANONICAL_UUID", re.compile(r".+"))
    require_signable("anything-else", "anything-else")  # the mutation took effect
    for reserved in ("kodera-agent", "kodera-rooms"):
        with pytest.raises(SigningRefusedError, match="reserved"):
            require_signable(reserved, reserved)


def test_the_uuid_and_sub_checks_hold_without_the_reserved_list(monkeypatch):
    monkeypatch.setattr(assertion, "RESERVED_LOCALPARTS", frozenset())
    with pytest.raises(SigningRefusedError, match="UUID"):
        require_signable("kodera-agent", "kodera-agent")
    with pytest.raises(SigningRefusedError, match="sub"):
        require_signable(SUB, str(uuid.uuid4()))


@pytest.mark.parametrize("mode", [0o640, 0o604, 0o620, 0o602, 0o610, 0o601, 0o644, 0o666])
def test_a_key_file_open_to_group_or_others_is_refused(tmp_path, mode):
    with pytest.raises(SigningKeyError, match="group or to others"):
        Signer.load(_key_file(tmp_path, mode=mode), SERVER)


def test_an_owner_only_key_file_loads(tmp_path):
    Signer.load(_key_file(tmp_path, mode=0o400, name="read-only.pem"), SERVER)
    Signer.load(_key_file(tmp_path, mode=0o600, name="read-write.pem"), SERVER)


def test_a_symlinked_key_is_refused(tmp_path):
    target = _key_file(tmp_path)
    link = tmp_path / "link.pem"
    link.symlink_to(target)
    with pytest.raises(SigningKeyError, match="cannot be opened"):
        Signer.load(link, SERVER)


def test_a_key_that_is_not_a_regular_file_is_refused(tmp_path):
    directory = tmp_path / "dir"
    directory.mkdir(mode=0o700)
    with pytest.raises(SigningKeyError):
        Signer.load(directory, SERVER)
    with pytest.raises(SigningKeyError, match="cannot be opened"):
        Signer.load(tmp_path / "absent.pem", SERVER)


@pytest.mark.parametrize(
    "key",
    [
        lambda: ec.generate_private_key(ec.SECP384R1()),
        lambda: ec.generate_private_key(ec.SECP256K1()),
        lambda: rsa.generate_private_key(public_exponent=65537, key_size=2048),
        lambda: ed25519.Ed25519PrivateKey.generate(),
    ],
)
def test_a_key_that_is_not_p256_is_refused(tmp_path, key):
    with pytest.raises(SigningKeyError, match="P-256"):
        Signer.load(_key_file(tmp_path, key()), SERVER)


def test_a_public_key_garbage_or_an_encrypted_key_is_refused(tmp_path):
    key = ec.generate_private_key(ec.SECP256R1())
    path = tmp_path / "k.pem"
    for data in (
        key.public_key().public_bytes(
            serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo
        ),
        b"not a key",
        key.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.BestAvailableEncryption(b"passphrase"),
        ),
    ):
        path.write_bytes(data)
        os.chmod(path, 0o600)
        with pytest.raises(SigningKeyError):
            Signer.load(path, SERVER)


def test_an_uppercase_uuid_is_refused_by_the_uuid_rule_not_only_the_sub_rule(tmp_path):
    """An uppercase localpart equal to an uppercase sub fails the canonical-UUID rule itself: a
    case-insensitive UUID pattern would let it through to the sub comparison instead."""
    with pytest.raises(SigningRefusedError, match="UUID"):
        require_signable(SUB.upper(), SUB.upper())
    signer = Signer.load(_key_file(tmp_path), SERVER)
    with pytest.raises(SigningRefusedError, match="UUID"):
        signer.sign(localpart=SUB.upper(), sub=SUB.upper(), now=int(T0))


def _padded_key_file(directory: Path, size: int) -> Path:
    """A valid P-256 key padded with trailing newlines, which the PEM parser ignores: only the
    size cap can refuse it."""
    pem = _pem(ec.generate_private_key(ec.SECP256R1()))
    path = directory / f"padded-{size}.pem"
    path.write_bytes(pem + b"\n" * (size - len(pem)))
    path.chmod(0o600)
    return path


def test_a_key_file_at_the_size_cap_loads(tmp_path):
    Signer.load(_padded_key_file(tmp_path, 16 * 1024), SERVER)


def test_a_key_file_over_the_size_cap_is_refused_before_it_is_parsed(tmp_path):
    with pytest.raises(SigningKeyError, match="too large"):
        Signer.load(_padded_key_file(tmp_path, 16 * 1024 + 1), SERVER)
    with pytest.raises(SigningKeyError, match="too large"):
        Signer.load(_padded_key_file(tmp_path, 17 * 1024), SERVER)


def _fstat_with(monkeypatch, **fields: int) -> None:
    """Report the key file's real status with some fields replaced."""
    real_fstat = os.fstat
    names = ("st_mode", "st_ino", "st_dev", "st_nlink", "st_uid", "st_gid", "st_size")

    def fstat(fd: int) -> os.stat_result:
        values = list(real_fstat(fd)[:10])
        for name, value in fields.items():
            values[names.index(name)] = value
        return os.stat_result(values)

    monkeypatch.setattr("tenant_agent.assertion.os.fstat", fstat)


def test_a_key_file_reported_over_the_cap_is_refused_before_it_is_read(tmp_path, monkeypatch):
    path = _key_file(tmp_path)
    _fstat_with(monkeypatch, st_size=16 * 1024 + 1)
    with pytest.raises(SigningKeyError, match="too large"):
        Signer.load(path, SERVER)


def test_a_key_file_that_grows_past_the_cap_while_read_is_refused(tmp_path, monkeypatch):
    """The read itself is bounded: a file reported small by `fstat` but larger on read."""
    path = _padded_key_file(tmp_path, 17 * 1024)
    _fstat_with(monkeypatch, st_size=100)
    with pytest.raises(SigningKeyError, match="too large"):
        Signer.load(path, SERVER)


def test_a_key_file_owned_by_another_user_is_refused(tmp_path, monkeypatch):
    path = _key_file(tmp_path)
    Signer.load(path, SERVER)  # the control: owned by the agent's user, it loads
    _fstat_with(monkeypatch, st_uid=os.geteuid() + 1)
    with pytest.raises(SigningKeyError, match="not owned by the agent's user"):
        Signer.load(path, SERVER)


def test_a_signer_needs_a_homeserver_name(tmp_path):
    for name in ("", "a b"):
        with pytest.raises(SigningKeyError):
            Signer.load(_key_file(tmp_path), name)


# -- configuration (FL2's names) -------------------------------------------------------------

BASE_ENV = {
    "KODERA_CORE_URL": "https://core.example.test",
    "KODERA_AGENT_TOKEN": "synthetic-agent-token",
    "KODERA_AGENT_STATE_DIR": "/var/lib/kodera-agent",
    "KODERA_COMPOSE_PROJECT": "acme",
    "LIVEKIT_URL": "http://livekit:7880",
    "LIVEKIT_API_KEY": "synthetic-livekit-key",
    "LIVEKIT_API_SECRET": "synthetic-livekit-secret",
}
PEER_UID = str(os.geteuid() + 1)


def test_the_exchange_settings_are_optional():
    config = Config.from_env(BASE_ENV)
    assert config.exchange_ledger_marker is None
    assert config.exchange_signing_key is None
    assert config.exchange_socket is None
    assert config.exchange_peer_uid is None
    assert config.exchange_socket_configured is False


def test_the_exchange_settings_are_read():
    config = Config.from_env(
        {
            **BASE_ENV,
            "KODERA_EXCHANGE_LEDGER_MARKER": "/var/lib/kodera-marker/marker",
            "KODERA_EXCHANGE_SIGNING_KEY": "/var/lib/kodera-agent-key/signing.pem",
            "KODERA_EXCHANGE_SOCKET": "/run/kodera-exchange/agent.sock",
            "KODERA_EXCHANGE_PEER_UID": PEER_UID,
        }
    )
    assert config.exchange_ledger_marker == Path("/var/lib/kodera-marker/marker")
    assert config.exchange_signing_key == Path("/var/lib/kodera-agent-key/signing.pem")
    assert config.exchange_socket == Path("/run/kodera-exchange/agent.sock")
    assert config.exchange_peer_uid == int(PEER_UID)
    assert config.exchange_socket_configured is True


@pytest.mark.parametrize(
    "missing", ["KODERA_EXCHANGE_SIGNING_KEY", "KODERA_EXCHANGE_SOCKET", "KODERA_EXCHANGE_PEER_UID"]
)
def test_the_socket_needs_all_three_settings(missing):
    env = {
        **BASE_ENV,
        "KODERA_EXCHANGE_SIGNING_KEY": "/k/signing.pem",
        "KODERA_EXCHANGE_SOCKET": "/run/x/agent.sock",
        "KODERA_EXCHANGE_PEER_UID": PEER_UID,
    }
    del env[missing]
    assert Config.from_env(env).exchange_socket_configured is False


@pytest.mark.parametrize(
    ("name", "value"),
    [
        ("KODERA_EXCHANGE_LEDGER_MARKER", "relative/marker"),
        ("KODERA_EXCHANGE_SIGNING_KEY", "/k/../signing.pem"),
        ("KODERA_EXCHANGE_SOCKET", "agent.sock"),
        ("KODERA_EXCHANGE_PEER_UID", "-1"),
        ("KODERA_EXCHANGE_PEER_UID", "abc"),
        ("KODERA_EXCHANGE_PEER_UID", "0"),
        ("KODERA_EXCHANGE_PEER_UID", str(os.geteuid())),
        ("KODERA_EXCHANGE_PEER_UID", "١٠٠٠"),
        ("KODERA_EXCHANGE_PEER_UID", "+1000"),
        ("KODERA_EXCHANGE_PEER_UID", " 1000"),
        ("KODERA_EXCHANGE_PEER_UID", str(2**32 - 1)),  # (uid_t)-1, no user at all
        ("KODERA_EXCHANGE_PEER_UID", str(2**32)),
        ("KODERA_EXCHANGE_PEER_UID", str(2**64)),
        ("KODERA_EXCHANGE_PEER_UID", "9" * 11),
        ("KODERA_EXCHANGE_PEER_UID", "4" + "0" * 4300),
        ("KODERA_EXCHANGE_PEER_UID", "9" * 5000),  # past `int()`'s digit limit
    ],
)
def test_an_invalid_exchange_setting_is_refused(name, value):
    with pytest.raises(ConfigError, match=name):
        Config.from_env({**BASE_ENV, name: value})


@pytest.mark.parametrize("uid", ["1", str(2**32 - 2), "0000001000"])
def test_a_peer_uid_inside_the_32_bit_range_is_accepted(uid):
    if int(uid) == os.geteuid():
        pytest.skip("the test runs as this user ID")
    assert Config.from_env({**BASE_ENV, "KODERA_EXCHANGE_PEER_UID": uid}).exchange_peer_uid == int(
        uid
    )
