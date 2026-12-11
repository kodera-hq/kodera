"""ADR-0027 A2a: admission, bounded transport and the dark release floor."""

import json
import os
import socket
import stat
import struct
import tempfile
import threading
import time
import urllib.error
from concurrent.futures import ThreadPoolExecutor
from dataclasses import replace
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock

import jwt
import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec

from tenant_agent import __main__ as entry, exchange_socket
from tenant_agent.agent import Agent
from tenant_agent.assertion import Signer
from tenant_agent.config import Config
from tenant_agent.core_api import CoreApi, CoreUnavailableError
from tenant_agent.engines import EngineError
from tenant_agent.exchange import Exchange
from tenant_agent.exchange_socket import SocketSupervisor
from tenant_agent.state import MemberSet, State
from tenant_agent.synapse import Synapse

SUB = "0b9e6c1e-6a1f-4b8e-9d0c-2f9a7c3e5d41"
USER = f"@{SUB}:tenant.test"
DEVICE = "KDR" + "A" * 26
NOW = 1_800_000_000


@pytest.fixture
def rig(tmp_path, monkeypatch):
    # Keep AF_UNIX paths below the macOS limit as well as Linux's.
    with tempfile.TemporaryDirectory(prefix="ex-", dir="/tmp") as directory:
        key = ec.generate_private_key(ec.SECP256R1())
        pem = tmp_path / "key.pem"
        pem.write_bytes(
            key.private_bytes(
                serialization.Encoding.PEM,
                serialization.PrivateFormat.PKCS8,
                serialization.NoEncryption(),
            )
        )
        pem.chmod(0o600)
        marker = tmp_path / "marker"
        marker.write_text("test-ledger")
        config = Config(
            "https://core.test",
            "test-token",
            tmp_path / "state",
            "test",
            "",
            "",
            "",
            apps=frozenset({"matrix"}),
            matrix_server_name="tenant.test",
            exchange_socket=Path(directory).resolve() / "rpc" / "s",
            exchange_signing_key=pem,
            exchange_peer_uid=os.geteuid(),
            exchange_ledger_marker=marker,
        )
        state = State(config.state_dir)
        signer = Signer.load(pem, config.matrix_server_name)
        state.bind_exchanged_devices("test-ledger", signer.fingerprint)
        state.keep(MemberSet(1, frozenset({SUB}), frozenset(), frozenset()))
        state.record_pull(now=NOW)
        synapse = Synapse("http://synapse.test", "test-token", "tenant.test")
        responses = SimpleNamespace(binding=USER, account={"deactivated": False})
        calls = []

        def call(method, path, *args, **kwargs):
            calls.append((method, path))
            if path == "/_matrix/client/v3/login":
                return 200, {
                    "flows": [{"type": "m.login.sso", "identity_providers": [{"id": "oidc-realm"}]}]
                }
            value = responses.binding if "/auth_providers/" in path else responses.account
            if isinstance(value, Exception):
                raise value
            return (
                (404, {})
                if value is None
                else (200, {"user_id": value} if "/auth_providers/" in path else value)
            )

        monkeypatch.setattr(synapse, "_call", call)
        monkeypatch.setattr("tenant_agent.exchange.time.time", lambda: NOW)
        service = Exchange(state, synapse, signer, "test-ledger")
        counter = iter(range(1000))

        def admit(**overrides):
            return service.admit(
                **(
                    {
                        "sub": SUB,
                        "jti": f"private-id-{next(counter)}",
                        "exp": NOW + 300,
                        "iat": NOW,
                        "device_id": DEVICE,
                    }
                    | overrides
                )
            )

        yield SimpleNamespace(**locals())


def test_ready_assertion_binding_and_durable_device(rig):
    result = rig.admit()
    assert result["status"] == "ready"
    claims = jwt.decode(
        result["assertion"],
        rig.key.public_key(),
        algorithms=["ES256"],
        audience="synapse:tenant.test",
        issuer="kodera-matrix-session",
        options={"verify_iat": False, "verify_nbf": False},
    )
    assert claims["sub"] == SUB
    assert claims["iat"] == NOW and claims["exp"] == NOW + 30
    assert ("GET", f"/_synapse/admin/v1/auth_providers/oidc-realm/users/{SUB}") in rig.calls
    stored = State(rig.config.state_dir).exchanged_devices("test-ledger", rig.signer.fingerprint)
    assert stored[DEVICE].user_id == USER and stored[DEVICE].admitted_at == NOW


@pytest.mark.parametrize(
    "case",
    [
        "inactive",
        "erased-subject",
        "erased-account",
        "absent-set",
        "unknown",
        "missing-binding",
        "mismatch",
        "missing-account",
        "deactivated",
        "missing-active-status",
    ],
)
def test_membership_and_account_eligibility(rig, case):
    if case in {"inactive", "erased-subject", "unknown"}:
        rig.state.keep(
            MemberSet(
                2,
                frozenset(),
                frozenset({SUB}) if case == "inactive" else frozenset(),
                frozenset(),
                frozenset({SUB}) if case == "erased-subject" else frozenset(),
            )
        )
    elif case == "erased-account":
        rig.state.record_erased(USER)
    elif case == "absent-set":
        (rig.config.state_dir / "member_set.json").unlink()
    elif case in {"missing-binding", "mismatch"}:
        rig.responses.binding = None if case == "missing-binding" else "@someone:tenant.test"
    else:
        rig.responses.account = (
            {"deactivated": True}
            if case == "deactivated"
            else ({} if case == "missing-active-status" else None)
        )
    assert rig.admit() == {
        "status": "ended" if case.startswith("erased") or case == "inactive" else "not-ready"
    }
    assert rig.state.exchanged_devices("test-ledger", rig.signer.fingerprint) == {}


def test_released_active_subject_waits_for_reactivation(rig):
    rig.state.keep(MemberSet(2, frozenset({SUB}), frozenset(), frozenset({SUB})))
    rig.responses.account = {"deactivated": True}
    assert rig.admit()["status"] == "not-ready"
    rig.responses.account = {"deactivated": False}
    assert rig.admit()["status"] == "ready"


def test_replay_is_atomic_and_survives_restart(rig):
    with ThreadPoolExecutor(2) as pool:
        results = list(pool.map(lambda _: rig.admit(jti="one-use"), range(2)))
    assert sorted(result["status"] for result in results) == ["ready", "replayed"]
    rig.service.state = State(rig.config.state_dir)
    assert rig.admit(jti="one-use")["status"] == "replayed"


def test_watermark_margin_monotonicity_and_restart(rig):
    rig.state.write_watermarks([DEVICE], now=NOW - 30)
    rig.state.write_watermarks([DEVICE], now=NOW - 40)
    rig.service.state = State(rig.config.state_dir)
    assert rig.admit(iat=NOW) == {"status": "signed-out", "watermark": NOW - 30}
    assert rig.admit(iat=NOW + 1)["status"] == "ready"


@pytest.mark.parametrize("sub", ["kodera-agent", "kodera-rooms", "invalid", SUB.upper()])
def test_localpart_rule_never_records_service_or_noncanonical_accounts(rig, monkeypatch, sub):
    rig.state.keep(MemberSet(2, frozenset({sub}), frozenset(), frozenset()))
    monkeypatch.setattr(rig.synapse, "user_id", lambda _: f"@{sub}:tenant.test")
    assert rig.admit(sub=sub)["status"] == "not-ready"
    assert rig.state.exchanged_devices("test-ledger", rig.signer.fingerprint) == {}


@pytest.mark.parametrize("device", ["web", "KDR" + "A" * 25, DEVICE + "\n", "KDR" + "8" * 26])
def test_device_namespace_refused_before_any_write(rig, device):
    assert rig.admit(device_id=device) == {"status": "not-ready"}
    assert not (rig.config.state_dir / "exchange" / "jti.json").exists()


@pytest.mark.parametrize("cause", ["core-unreachable", "credential-revoked", "egress-blocked"])
def test_unsuccessful_pulls_expire_within_ten_minutes(rig, monkeypatch, cause):
    api = CoreApi("https://core.test", "test-token", "test-boot")
    errors = {
        "core-unreachable": OSError("unreachable"),
        "credential-revoked": urllib.error.HTTPError("https://core.test", 401, "refused", {}, None),
        "egress-blocked": TimeoutError("blocked"),
    }
    monkeypatch.setattr("urllib.request.urlopen", Mock(side_effect=errors[cause]))
    agent = Agent(api, SimpleNamespace(kinds=()), rig.state, rig.config)
    for age in (1, 300, 600, 601):
        monkeypatch.setattr("tenant_agent.exchange.time.time", lambda age=age: NOW + age)
        with pytest.raises(CoreUnavailableError):
            agent.poll_once()
        assert rig.state.last_pull() == NOW
        assert rig.admit(exp=NOW + 900)["status"] == ("unavailable" if age > 600 else "ready")
    assert rig.admit(exp=NOW + 900)["status"] == "unavailable"


def test_pull_recording_gated_and_missing_pull_unavailable(rig):
    (rig.config.state_dir / "exchange" / "last_pull.json").unlink()
    assert rig.admit()["status"] == "unavailable"
    api = SimpleNamespace(commands=lambda *args: [])
    agent = Agent(
        api, SimpleNamespace(kinds=()), rig.state, replace(rig.config, exchange_socket=None)
    )
    agent.poll_once()
    assert rig.state.last_pull() is None
    agent.exchange_config = rig.config
    agent.poll_once()
    assert rig.state.last_pull() == NOW


@pytest.mark.parametrize("lookup", ["binding", "account"])
def test_lookup_failure_unavailable_without_leaks(rig, caplog, lookup):
    setattr(rig.responses, lookup, EngineError("private-id installation-marker"))
    assert rig.admit(jti="private-id")["status"] == "unavailable"
    assert "private-id" not in caplog.text and "installation-marker" not in caplog.text


def test_malformed_admin_answers_are_unavailable(rig):
    rig.responses.account = []
    assert rig.admit()["status"] == "unavailable"


def test_lost_ledger_and_log_leak_capture(rig, caplog):
    caplog.set_level("DEBUG", logger="tenant_agent")
    result = rig.admit(jti="secret-replay-marker")
    assert result["status"] == "ready"
    assert rig.service.dispatch(
        {"op": "admit", "installation_id": "secret-installation-marker"}
    ) == {"status": "not-ready"}
    (rig.config.state_dir / "exchange" / "devices.json").unlink()
    assert rig.admit()["status"] == "unavailable"
    for secret in (result["assertion"], "secret-replay-marker", "secret-installation-marker"):
        assert secret not in caplog.text


def test_linux_peer_credentials_cannot_be_overridden(monkeypatch):
    monkeypatch.setattr(exchange_socket.sys, "platform", "linux")
    monkeypatch.setattr(socket, "SO_PEERCRED", 17, raising=False)
    peer = Mock()
    peer.getsockopt.return_value = struct.pack("iII", 123, 2**32 - 2, 456)
    assert exchange_socket.peer_uid(peer, lambda _: 7) == 2**32 - 2
    peer.getsockopt.assert_called_once_with(socket.SOL_SOCKET, 17, 12)


def test_slow_lookup_cannot_admit_past_the_freshness_boundary(rig, monkeypatch):
    def account(_):
        monkeypatch.setattr("tenant_agent.exchange.time.time", lambda: NOW + 601)
        return {"deactivated": False}

    monkeypatch.setattr(rig.synapse, "account", account)
    assert rig.admit()["status"] == "unavailable"


@pytest.fixture
def serving(rig):
    supervisor = SocketSupervisor(
        rig.state, rig.synapse, credentials=lambda _: os.geteuid(), frame_timeout=0.15
    )
    supervisor.reconcile(rig.config)
    try:
        yield supervisor
    finally:
        supervisor.stop()


def connect(rig):
    peer = socket.socket(socket.AF_UNIX)
    peer.settimeout(1)
    peer.connect(str(rig.config.exchange_socket))
    return peer


def test_socket_roundtrip_and_peer_refusal(rig, serving, monkeypatch):
    request = json.dumps(
        {
            "op": "admit",
            "sub": SUB,
            "jti": "socket-id",
            "iat": NOW,
            "exp": NOW + 300,
            "device_id": DEVICE,
        }
    ).encode()
    request += b" " * (8192 - len(request))
    with connect(rig) as peer:
        peer.sendall(struct.pack("!I", len(request)) + request)
        size = struct.unpack("!I", exchange_socket._read(peer, 4, time.monotonic() + 1))[0]
        assert (
            json.loads(exchange_socket._read(peer, size, time.monotonic() + 1))["status"] == "ready"
        )
    serving._server.uid = os.geteuid() + 1
    with connect(rig) as peer:
        assert peer.recv(1) == b""


@pytest.mark.parametrize(
    "frame",
    [
        struct.pack("!I", 0),
        struct.pack("!I", 8193),
        struct.pack("!I", 2**32 - 1),
        b"\x00",
        struct.pack("!I", 8192) + b"{",
    ],
)
def test_oversized_and_stalled_peers_do_not_hold_poll_or_sweep(rig, serving, frame):
    with connect(rig) as peer:
        started = time.monotonic()
        peer.sendall(frame)
        agent = Agent(
            SimpleNamespace(commands=lambda *args: []),
            SimpleNamespace(kinds=(), waiting=False),
            rig.state,
            rig.config,
        )
        sweep = Mock(side_effect=rig.state.prune)
        guard = SimpleNamespace(enforce=sweep)
        periodic = entry.Periodic(agent, guard, 0)
        periodic.next_reapply = 100
        periodic.run(1)
        assert agent.poll_once() == 0
        sweep.assert_called_once()
        assert time.monotonic() - started < 0.1
        assert peer.recv(1) == b""
        assert time.monotonic() - started < 0.6


def test_trickled_bytes_do_not_extend_the_frame_deadline(rig, serving):
    with connect(rig) as peer:
        peer.sendall(struct.pack("!I", 8192))
        stop = threading.Event()

        def trickle():
            while not stop.wait(0.03):
                try:
                    peer.sendall(b" ")
                except OSError:
                    return

        thread = threading.Thread(target=trickle)
        started = time.monotonic()
        thread.start()
        try:
            assert peer.recv(1) == b""
            assert time.monotonic() - started < 0.6
        finally:
            stop.set()
            thread.join()


@pytest.mark.parametrize(
    "missing", ["exchange_socket", "exchange_signing_key", "exchange_peer_uid"]
)
def test_three_setting_start_stop_gate_keeps_state_and_sweeps(rig, missing):
    supervisor = SocketSupervisor(rig.state, rig.synapse, credentials=lambda _: os.geteuid())
    off = replace(rig.config, **{missing: None})
    try:
        supervisor.reconcile(off)
        assert not rig.config.exchange_socket.exists()
        supervisor.reconcile(rig.config)
        assert stat.S_IMODE(rig.config.exchange_socket.stat().st_mode) == 0o660
        with connect(rig) as stalled:
            supervisor.reconcile(off)
            try:
                assert stalled.recv(1) == b""
            except ConnectionResetError:
                pass  # A queued connection can be reset before the listener accepts it.
        assert not rig.config.exchange_socket.exists()
        periodic = entry.Periodic(Mock(waiting=False), Mock(), 0)
        periodic.next_reapply = 100
        periodic.run(1)
        periodic._guard.enforce.assert_called_once()
        assert rig.state.exchanged_devices("test-ledger", rig.signer.fingerprint) == {}
    finally:
        supervisor.stop()


def test_socket_refuses_symlink_directories_and_existing_files(rig):
    path = rig.config.exchange_socket
    path.parent.symlink_to(rig.tmp_path, target_is_directory=True)
    supervisor = SocketSupervisor(rig.state, rig.synapse)
    with pytest.raises(OSError):
        supervisor.reconcile(rig.config)
    path.parent.unlink()
    path.parent.mkdir(mode=0o750)
    target = rig.tmp_path / "untouched"
    target.write_text("keep")
    path.symlink_to(target)
    with pytest.raises(OSError):
        supervisor.reconcile(rig.config)
    assert target.read_text() == "keep" and path.is_symlink()


def test_main_starts_no_socket_with_all_settings_present(rig, monkeypatch):
    monkeypatch.setattr(entry.Config, "from_env", lambda _: rig.config)
    monkeypatch.setattr(entry.Handlers, "reapply", lambda _: None)
    monkeypatch.setattr(entry.Agent, "poll_once", lambda *args, **kwargs: 0)
    monkeypatch.setattr(
        entry, "make_server", lambda *args: SimpleNamespace(serve_forever=lambda: None)
    )
    monkeypatch.setattr(entry.time, "sleep", Mock(side_effect=KeyboardInterrupt))
    start = Mock(side_effect=AssertionError("dark socket started"))
    monkeypatch.setattr(SocketSupervisor, "reconcile", start)
    with pytest.raises(KeyboardInterrupt):
        entry.main(["tenant_agent", "run"])
    start.assert_not_called()
    assert not rig.config.exchange_socket.exists()
