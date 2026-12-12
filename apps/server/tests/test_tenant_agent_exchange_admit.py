"""ADR-0027 A2a: admission, bounded transport and the release floor's entry point."""

import errno
import io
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
from tenant_agent.assertion import Signer, SigningKeyError
from tenant_agent.channels import CHANNEL_KIND, Applied
from tenant_agent.config import Config
from tenant_agent.core_api import CoreApi, CoreUnavailableError
from tenant_agent.engines import EngineError
from tenant_agent.exchange import PULL_MAX_AGE_S, Exchange
from tenant_agent.exchange_socket import SocketSupervisor
from tenant_agent.guard import RosterGuard
from tenant_agent.handlers import MEMBER_KIND, Handlers, Outcome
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
        monkeypatch.setattr("tenant_agent.exchange.wall_time", lambda: NOW)
        monkeypatch.setattr("tenant_agent.state.time", SimpleNamespace(time=lambda: NOW))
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
    monkeypatch.setattr(api, "_opener", SimpleNamespace(open=Mock(side_effect=errors[cause])))
    agent = Agent(api, SimpleNamespace(kinds=()), rig.state, rig.config)
    for age in (1, 300, 600, 601):
        monkeypatch.setattr("tenant_agent.exchange.wall_time", lambda age=age: NOW + age)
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
        monkeypatch.setattr("tenant_agent.exchange.wall_time", lambda: NOW + 601)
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
    try:
        peer.settimeout(1)
        peer.connect(str(rig.config.exchange_socket))
    except BaseException:
        peer.close()
        raise
    return peer


def rpc(rig, **overrides):
    request = json.dumps(
        {
            "op": "admit",
            "sub": SUB,
            "jti": "socket-private-id",
            "iat": NOW,
            "exp": NOW + 300,
            "device_id": DEVICE,
        }
        | overrides
    ).encode()
    with connect(rig) as peer:
        peer.sendall(struct.pack("!I", len(request)) + request)
        header = exchange_socket._read(peer, 4, time.monotonic() + 1)
        size = struct.unpack("!I", header)[0]
        return json.loads(exchange_socket._read(peer, size, time.monotonic() + 1))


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
def test_oversized_and_stalled_peers_do_not_hold_poll_or_sweep(rig, serving, monkeypatch, frame):
    entered, release = threading.Event(), threading.Event()
    read = exchange_socket._read

    def blocked(*args):
        entered.set()
        assert release.wait(5)
        return read(*args)

    monkeypatch.setattr(exchange_socket, "_read", blocked)
    with connect(rig) as peer:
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
        with ThreadPoolExecutor(1) as pool:
            try:
                assert entered.wait(2)
                pool.submit(periodic.run, 1).result(timeout=2)
                assert pool.submit(agent.poll_once).result(timeout=2) == 0
                sweep.assert_called_once()
                assert not release.is_set()
            finally:
                release.set()
        assert peer.recv(1) == b""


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
            try:
                assert peer.recv(1) == b""
            except ConnectionResetError:
                pass  # Linux raises ECONNRESET when closing an AF_UNIX socket with unread trickled bytes.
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


def test_main_without_a_synapse_admin_starts_no_socket_even_with_all_settings(rig, monkeypatch):
    # A4's release floor (`run` binds iff all three settings are set) is covered in
    # test_tenant_agent_exchange_status.py; with no Synapse admin there is nothing to serve.
    monkeypatch.setattr(entry.Config, "from_env", lambda _: rig.config)
    monkeypatch.setattr(entry.Handlers, "reapply", lambda _: None)
    monkeypatch.setattr(entry.Agent, "poll_once", lambda *args, **kwargs: 0)
    monkeypatch.setattr(
        entry, "make_server", lambda *args: SimpleNamespace(serve_forever=lambda: None)
    )
    monkeypatch.setattr(entry.time, "sleep", Mock(side_effect=KeyboardInterrupt))
    start = Mock(side_effect=AssertionError("socket started without a Synapse admin"))
    monkeypatch.setattr(SocketSupervisor, "reconcile", start)
    with pytest.raises(KeyboardInterrupt):
        entry.main(["tenant_agent", "run"])
    start.assert_not_called()
    assert not rig.config.exchange_socket.exists()


@pytest.mark.parametrize("exp", [10**400, 10**300, 1e300, NOW + 901])
def test_excessive_expiry_refused_before_replay_write(rig, serving, exp):
    assert rpc(rig, exp=exp) == {"status": "not-ready"}
    assert not (rig.config.state_dir / "exchange" / "jti.json").exists()


def test_backward_clock_makes_pull_stale(rig, monkeypatch):
    monkeypatch.setattr("tenant_agent.exchange.wall_time", lambda: NOW - 1)
    assert rig.admit() == {"status": "unavailable"}
    assert not (rig.config.state_dir / "exchange" / "jti.json").exists()


@pytest.mark.parametrize("sub", [SUB.upper(), SUB[:8].upper() + SUB[8:]])
@pytest.mark.parametrize("refusal", ["membership", "binding"])
def test_real_user_normalization_requires_exact_membership_and_binding(rig, sub, refusal):
    assert rig.synapse.user_id(sub) == USER
    if refusal == "binding":
        rig.state.keep(MemberSet(2, frozenset({sub}), frozenset(), frozenset()))
        # A binding for the canonical subject does not bind this case-sensitive subject.
        rig.responses.binding = None
    assert rig.admit(sub=sub) == {"status": "not-ready"}
    assert rig.state.exchanged_devices("test-ledger", rig.signer.fingerprint) == {}
    if refusal == "binding":
        assert ("GET", f"/_synapse/admin/v1/auth_providers/oidc-realm/users/{sub}") in rig.calls
    else:
        assert rig.calls == []


@pytest.mark.parametrize("lookup", ["account", "bound_user"])
def test_blocked_lookup_does_not_hold_member_update_or_roster_sweep(rig, monkeypatch, lookup):
    entered, release = threading.Event(), threading.Event()
    original = getattr(rig.synapse, lookup)

    def blocked(value):
        entered.set()
        assert release.wait(5)
        return original(value)

    monkeypatch.setattr(rig.synapse, lookup, blocked)
    livekit = Mock()
    livekit.rooms.return_value = ["call"]
    livekit.participants.return_value = [{"identity": SUB}]
    guard = RosterGuard(livekit, None, rig.state)
    with ThreadPoolExecutor(3) as pool:
        admission = pool.submit(rig.admit)
        try:
            assert entered.wait(1)
            update = pool.submit(
                rig.state.keep, MemberSet(2, frozenset(), frozenset({SUB}), frozenset())
            )
            assert update.result(timeout=1).in_force.revision == 2
            report = pool.submit(guard.enforce).result(timeout=1)
            assert report.removed == [("call", SUB)]
            livekit.remove.assert_called_once_with("call", SUB)
        finally:
            release.set()
        assert admission.result(timeout=1) == {"status": "ended"}
    assert rig.state.exchanged_devices("test-ledger", rig.signer.fingerprint) == {}


@pytest.mark.parametrize("change", ["same-revision", "erasure", "watermark", "future-pull"])
def test_final_gate_rechecks_state_after_lookup(rig, monkeypatch, change):
    def account(_):
        if change == "same-revision":
            rig.state.keep(MemberSet(1, frozenset(), frozenset({SUB}), frozenset()))
        elif change == "erasure":
            rig.state.record_erased(USER)
        elif change == "watermark":
            rig.state.write_watermarks([DEVICE], now=NOW)
        else:
            rig.state.record_pull(now=NOW + 1)
        return {"deactivated": False}

    monkeypatch.setattr(rig.synapse, "account", account)
    result = rig.admit()
    assert result["status"] == (
        "signed-out"
        if change == "watermark"
        else "ended"
        if change in {"same-revision", "erasure"}
        else "unavailable"
    )
    assert rig.state.exchanged_devices("test-ledger", rig.signer.fingerprint) == {}


def revocation_agent(rig):
    command = {
        "command_id": "c0ffee00-1111-4222-8333-444455556666",
        "kind": "engine_set_member_subjects",
        "expires_at": "2099-01-01T00:00:00Z",
        "payload": {"revision": 2},
    }
    api = Mock()
    api.commands.return_value = [command]
    api.ack.return_value = {"cancelled": False}

    def handle(*args):
        rig.state.keep(MemberSet(2, frozenset(), frozenset({SUB}), frozenset()))
        return Outcome("succeeded")

    handlers = SimpleNamespace(kinds=(command["kind"],), handle=Mock(side_effect=handle))
    agent = Agent(api, handlers, rig.state, rig.config)
    rig.state.record_pull(now=NOW - 601)
    return agent, api, handlers, command


def test_ack_failure_never_refreshes_pull_including_later_empty_poll(rig):
    agent, api, handlers, command = revocation_agent(rig)
    api.ack.side_effect = CoreUnavailableError("private-core-error")
    with pytest.raises(CoreUnavailableError):
        agent.poll_once()
    assert rig.state.last_pull() == NOW - 601
    assert rig.state.member_set().revision == 1
    handlers.handle.assert_not_called()
    api.commands.return_value = []  # Core hides the dispatched command until its timeout.
    agent.poll_once()
    assert rig.state.last_pull() == NOW - 601
    assert rig.admit()["status"] == "unavailable"
    api.ack.side_effect = None
    api.commands.return_value = [command]
    assert agent.poll_once() == 1
    assert rig.state.last_pull() == NOW - 601
    api.commands.return_value = []
    agent.poll_once()
    assert rig.state.last_pull() == NOW
    assert rig.admit()["status"] == "ended"


def test_truncated_page_then_failure_never_refreshes_pull(rig):
    agent, api, _, command = revocation_agent(rig)
    api.commands.return_value = [
        command | {"command_id": f"c0ffee00-1111-4222-8333-{index:012d}"} for index in range(20)
    ]
    assert agent.poll_once() == 20
    assert rig.state.last_pull() == NOW - 601
    api.commands.return_value = [command]
    api.ack.side_effect = CoreUnavailableError("unreachable")
    with pytest.raises(CoreUnavailableError):
        agent.poll_once()
    assert rig.state.last_pull() == NOW - 601


def test_pull_write_failure_isolated_from_current_and_future_revocations(rig, monkeypatch, caplog):
    agent, api, handlers, command = revocation_agent(rig)
    write = Mock(side_effect=OSError("secret-path private-filesystem-error"))
    monkeypatch.setattr(rig.state, "record_pull", write)
    assert agent.poll_once() == 1
    api.ack.assert_called_once_with(command["command_id"])
    assert rig.state.member_set().revision == 2
    api.result.assert_called_once()
    write.assert_not_called()  # A non-empty page cannot establish queue exhaustion.
    api.commands.return_value = []
    assert agent.poll_once() == 0
    write.assert_called_once()
    api.commands.return_value = [command | {"command_id": "c0ffee00-1111-4222-8333-444455556667"}]
    assert agent.poll_once() == 1
    assert api.ack.call_count == handlers.handle.call_count == api.result.call_count == 2
    assert rig.state.last_pull() == NOW - 601
    assert "exchange bookkeeping unavailable: pull recording failed" in caplog.text
    assert "secret-path" not in caplog.text and "private-filesystem-error" not in caplog.text


def test_existing_read_only_ancestors_are_opened_without_mkdir(rig, monkeypatch):
    path = rig.config.exchange_socket
    path.parent.mkdir(mode=0o750)
    mkdir = Mock(side_effect=OSError(errno.EROFS, "read-only ancestor"))
    monkeypatch.setattr(exchange_socket.os, "mkdir", mkdir)
    fd = exchange_socket._directory(path)
    try:
        assert os.fstat(fd).st_ino == path.parent.stat().st_ino
        mkdir.assert_not_called()
    finally:
        os.close(fd)


def test_directory_creation_tolerates_concurrent_creator(rig, monkeypatch):
    mkdir = os.mkdir

    def racing(component, mode, *, dir_fd):
        mkdir(component, mode, dir_fd=dir_fd)
        raise FileExistsError

    monkeypatch.setattr(exchange_socket.os, "mkdir", racing)
    fd = exchange_socket._directory(rig.config.exchange_socket)
    os.close(fd)


def test_stale_owned_socket_recovered_and_live_listener_locked(rig):
    path = rig.config.exchange_socket
    path.parent.mkdir(mode=0o750)
    with socket.socket(socket.AF_UNIX) as stale:
        stale.bind(str(path))
    first = SocketSupervisor(rig.state, rig.synapse, credentials=lambda _: os.geteuid())
    second = SocketSupervisor(rig.state, rig.synapse, credentials=lambda _: os.geteuid())
    try:
        first.reconcile(rig.config)
        assert rpc(rig)["status"] == "ready"
        inode = path.stat().st_ino
        with pytest.raises(BlockingIOError):
            second.reconcile(rig.config)
        assert path.stat().st_ino == inode
        assert rpc(rig, jti="after-lock-refusal")["status"] == "ready"
    finally:
        first.stop()
        second.stop()


@pytest.mark.parametrize("kind", ["regular", "foreign-socket"])
def test_existing_untrusted_leaf_is_never_unlinked(rig, monkeypatch, kind):
    path = rig.config.exchange_socket
    path.parent.mkdir(mode=0o750)
    if kind == "regular":
        path.write_text("keep")
    else:
        with socket.socket(socket.AF_UNIX) as stale:
            stale.bind(str(path))
        original = os.stat

        def foreign(name, *args, **kwargs):
            info = original(name, *args, **kwargs)
            if name == path.name and "dir_fd" in kwargs:
                return SimpleNamespace(st_mode=info.st_mode, st_uid=os.geteuid() + 1)
            return info

        monkeypatch.setattr(exchange_socket.os, "stat", foreign)
    supervisor = SocketSupervisor(rig.state, rig.synapse)
    with pytest.raises(OSError):
        supervisor.reconcile(rig.config)
    assert path.exists()


@pytest.mark.parametrize("failure", ["stale-unlink", "chmod-and-unlink", "thread-start"])
def test_setup_failure_always_closes_directory_and_lock(rig, monkeypatch, failure):
    path = rig.config.exchange_socket
    path.parent.mkdir(mode=0o750)
    if failure == "stale-unlink":
        with socket.socket(socket.AF_UNIX) as stale:
            stale.bind(str(path))
    original_directory = exchange_socket._directory
    descriptors = []

    def directory(value):
        fd = original_directory(value)
        descriptors.append(fd)
        return fd

    original_open = os.open

    def opened(name, *args, **kwargs):
        fd = original_open(name, *args, **kwargs)
        if name == path.name + ".lock":
            descriptors.append(fd)
        return fd

    monkeypatch.setattr(exchange_socket, "_directory", directory)
    monkeypatch.setattr(exchange_socket.os, "open", opened)
    if failure in {"stale-unlink", "chmod-and-unlink"}:
        monkeypatch.setattr(exchange_socket.os, "unlink", Mock(side_effect=PermissionError))
    if failure == "chmod-and-unlink":
        monkeypatch.setattr(exchange_socket.os, "chmod", Mock(side_effect=PermissionError))
    if failure == "thread-start":
        monkeypatch.setattr(threading.Thread, "start", Mock(side_effect=RuntimeError))
    supervisor = SocketSupervisor(rig.state, rig.synapse)
    with pytest.raises((OSError, RuntimeError)):
        supervisor.reconcile(rig.config)
    assert len(descriptors) == 2
    for fd in descriptors:
        with pytest.raises(OSError):
            os.fstat(fd)
    assert supervisor._server is None
    monkeypatch.undo()


def test_worker_start_failure_closes_request_and_releases_capacity(rig, serving, monkeypatch):
    server = serving._server
    with socket.socket(socket.AF_UNIX) as request:
        monkeypatch.setattr(threading.Thread, "start", Mock(side_effect=RuntimeError))
        with pytest.raises(RuntimeError):
            server.process_request(request, None)
        assert request.fileno() == -1
        assert not server.clients
        assert all(server.slots.acquire(blocking=False) for _ in range(16))
        assert not server.slots.acquire(blocking=False)
        for _ in range(16):
            server.slots.release()


def test_seventeenth_connection_dropped_and_slots_reusable(rig, monkeypatch):
    # Keep sixteen accepted readers blocked deterministically, without frame-timeout races.
    entered, release, completed = threading.Condition(), threading.Event(), threading.Condition()
    accepted = finished = 0
    original = exchange_socket._Handler.handle
    process = exchange_socket._Server.process_request_thread

    def blocked(handler):
        nonlocal accepted
        with entered:
            accepted += 1
            entered.notify_all()
        assert release.wait(5)
        original(handler)

    def processed(server, request, address):
        nonlocal finished
        try:
            process(server, request, address)
        finally:
            with completed:
                finished += 1
                completed.notify_all()

    monkeypatch.setattr(exchange_socket._Handler, "handle", blocked)
    monkeypatch.setattr(exchange_socket._Server, "process_request_thread", processed)
    supervisor = SocketSupervisor(rig.state, rig.synapse, credentials=lambda _: os.geteuid())
    peers = []
    supervisor.reconcile(rig.config)
    server = supervisor._server
    try:
        for count in range(1, 17):
            peers.append(connect(rig))
            with entered:
                assert entered.wait_for(lambda count=count: accepted == count, timeout=2)
        with connect(rig) as refused:
            assert refused.recv(1) == b""
        assert accepted == 16
        for peer in peers:
            peer.close()
        release.set()
        with completed:
            assert completed.wait_for(lambda: finished == 16, timeout=2)
        assert not server.clients
        assert all(server.slots.acquire(blocking=False) for _ in range(16))
        assert not server.slots.acquire(blocking=False)
        for _ in range(16):
            server.slots.release()
        assert rpc(rig)["status"] == "ready"
    finally:
        release.set()
        for peer in peers:
            peer.close()
        supervisor.stop()


def test_stop_during_lookup_returns_unavailable_and_preserves_populated_state(
    rig, serving, monkeypatch
):
    assert rig.admit()["status"] == "ready"
    before = (rig.config.state_dir / "exchange" / "devices.json").read_bytes()
    entered, release = threading.Event(), threading.Event()

    def account(_):
        entered.set()
        assert release.wait(5)
        return {"deactivated": False}

    monkeypatch.setattr(rig.synapse, "account", account)
    service = serving._server.exchange
    with ThreadPoolExecutor(2) as pool:
        admission = pool.submit(service.admit, SUB, "stop-id", NOW + 300, NOW, DEVICE)
        try:
            assert entered.wait(1)
            pool.submit(serving.stop).result(timeout=1)
        finally:
            release.set()
        assert admission.result(timeout=1) == {"status": "unavailable"}
    assert (rig.config.state_dir / "exchange" / "devices.json").read_bytes() == before
    assert State(rig.config.state_dir).exchanged_devices("test-ledger", rig.signer.fingerprint)


def test_unrelated_configuration_change_keeps_listener(rig, serving):
    server, fd = serving._server, serving._directory_fd
    serving.reconcile(replace(rig.config, webhook_port=9000))
    assert serving._server is server and serving._directory_fd == fd
    assert rpc(rig)["status"] == "ready"


def test_socket_warnings_redact_secrets_and_suppress_tracebacks(
    rig, serving, monkeypatch, caplog, capsys
):
    caplog.set_level("DEBUG", logger="tenant_agent")
    result = rpc(rig, jti="private-replay-marker")
    assert result["status"] == "ready"
    secrets = (
        result["assertion"],
        "private-replay-marker",
        "private-installation-marker",
        "private-key-material",
    )
    assert rpc(rig, installation_id=secrets[2])["status"] == "not-ready"
    monkeypatch.setattr(Signer, "sign", Mock(side_effect=SigningKeyError(" ".join(secrets))))
    assert rpc(rig, jti="key-error-id")["status"] == "unavailable"
    (rig.config.state_dir / "exchange" / "devices.json").unlink()
    assert rpc(rig, jti="lost-ledger-id")["status"] == "unavailable"
    dispatch = Mock(side_effect=RuntimeError(" ".join(secrets)))
    monkeypatch.setattr(serving._server.exchange, "dispatch", dispatch)
    with pytest.raises(OSError, match="incomplete frame"):
        rpc(rig, jti="handler-error-id")
    # Synchronize with the handler's warning and close before examining stderr.
    serving.stop()
    assert "request handler failure" in caplog.text
    assert "lookup or durable state failure" in caplog.text
    output = capsys.readouterr()
    assert output.err == ""
    for secret in (*secrets, "installation_id", "assertion", "jti"):
        assert secret not in caplog.text + output.err + output.out


@pytest.mark.parametrize("lookup", ["bound_user", "account", "sso_provider"])
def test_synapse_admission_reads_are_capped(rig, monkeypatch, lookup):
    raw = b" " * (64 * 1024 + 1)
    response = io.BytesIO(raw)
    response.status = 200
    read = Mock(wraps=response.read)
    monkeypatch.setattr(response, "read", read)
    monkeypatch.setattr(rig.synapse._opener, "open", lambda *args, **kwargs: response)
    # Exercise the real transport, bypassing only the fixture's response simulator.
    monkeypatch.setattr(rig.synapse, "_call", Synapse._call.__get__(rig.synapse))
    if lookup == "bound_user":
        rig.synapse._sso_provider = "oidc-realm"
    with pytest.raises(EngineError, match="size limit"):
        getattr(rig.synapse, lookup)(*(() if lookup == "sso_provider" else (SUB,)))
    read.assert_called_once_with(64 * 1024 + 1)


@pytest.mark.parametrize("override", ["subclass", "instance"])
@pytest.mark.parametrize("lookup", ["bound_user", "account", "sso_provider"])
def test_bounded_lookups_preserve_existing_transport_overrides(monkeypatch, override, lookup):
    answer = {"padding": " " * (64 * 1024)}

    class Transport(Synapse):
        def _call(self, method, path, body=None, *, ok=(200,)):
            return 200, answer

    synapse = (
        Transport("http://synapse.test", "test-token", "tenant.test")
        if override == "subclass"
        else Synapse("http://synapse.test", "test-token", "tenant.test")
    )
    if override == "instance":
        monkeypatch.setattr(
            synapse, "_call", lambda method, path, body=None, *, ok=(200,): (200, answer)
        )
    request = Mock(side_effect=AssertionError("transport override was bypassed"))
    monkeypatch.setattr(synapse, "_request", request)
    if lookup == "bound_user":
        synapse._sso_provider = "oidc-realm"
    with pytest.raises(EngineError, match="size limit"):
        getattr(synapse, lookup)(*(() if lookup == "sso_provider" else (SUB,)))
    request.assert_not_called()


def member_command(revision=2, **overrides):
    return {
        "command_id": f"c0ffee00-1111-4222-8333-{revision:012d}",
        "kind": MEMBER_KIND,
        "expires_at": "2099-01-01T00:00:00Z",
        "payload": {
            "revision": revision,
            "active_subjects": [],
            "inactive_subjects": [SUB],
            "released_subjects": [],
        },
    } | overrides


def member_agent(rig):
    livekit = Mock()
    livekit.rooms.return_value = []
    handlers = Handlers(None, None, RosterGuard(livekit, None, rig.state), rig.state)
    api = Mock()
    api.ack.return_value = {"cancelled": False}
    return Agent(api, handlers, rig.state, rig.config), api


@pytest.mark.parametrize("failure", ["keep", "expired", "invalid_payload", "command_id"])
def test_unapplied_member_sync_blocks_freshness_until_valid_sync(rig, monkeypatch, caplog, failure):
    agent, api = member_agent(rig)
    command = member_command()
    keep = rig.state.keep
    if failure == "keep":
        monkeypatch.setattr(rig.state, "keep", Mock(side_effect=OSError("write failed")))
    elif failure == "expired":
        command["expires_at"] = "2000-01-01T00:00:00Z"
    elif failure == "invalid_payload":
        command["payload"] = {"revision": 2}
    else:
        command["command_id"] = "malformed"
    api.commands.return_value = [command]
    assert agent.poll_once() == (0 if failure == "command_id" else 1)
    if failure == "command_id":
        api.result.assert_not_called()
    else:
        result = api.result.call_args.args[1]
        assert result["status"] == "failed"
        assert result["error_code"] == ("internal_error" if failure == "keep" else failure)
    assert rig.state.member_set().revision == 1
    api.commands.return_value = []
    for age in (3, 300, PULL_MAX_AGE_S, PULL_MAX_AGE_S + 1):
        monkeypatch.setattr(
            "tenant_agent.state.time", SimpleNamespace(time=lambda age=age: NOW + age)
        )
        monkeypatch.setattr("tenant_agent.exchange.wall_time", lambda age=age: NOW + age)
        assert agent.poll_once() == 0
        assert rig.state.last_pull() == NOW
        # The unapplied set is held durably: admission closes at once, not when the pull ages.
        assert rig.admit(exp=NOW + 900)["status"] == "unavailable"
    assert "commands remain unapplied" in caplog.text
    monkeypatch.setattr(rig.state, "keep", keep)
    api.commands.return_value = [member_command(3)]
    assert agent.poll_once() == 1
    assert rig.state.member_set().revision == 3
    assert rig.state.last_pull() == NOW
    api.commands.return_value = []
    assert agent.poll_once() == 0
    assert rig.state.last_pull() == NOW + PULL_MAX_AGE_S + 1
    assert rig.admit(exp=NOW + 900) == {"status": "ended"}


@pytest.mark.parametrize("failure_first", [True, False])
def test_member_sync_recovery_follows_delivery_order(rig, failure_first):
    agent, api = member_agent(rig)
    failed = member_command(2, payload={"revision": 2})
    succeeded = member_command(3)
    api.commands.return_value = [failed, succeeded] if failure_first else [succeeded, failed]
    assert agent.poll_once() == 2
    api.commands.return_value = []
    rig.state.record_pull(now=NOW - 601)
    assert agent.poll_once() == 0
    assert rig.state.last_pull() == (NOW if failure_first else NOW - 601)


def test_successful_member_sync_report_outage_does_not_wedge_freshness(rig):
    agent, api = member_agent(rig)
    command = member_command()
    api.commands.return_value = [command]
    api.result.side_effect = CoreUnavailableError("report unavailable")
    with pytest.raises(CoreUnavailableError):
        agent.poll_once()
    assert rig.state.member_set().revision == 2
    assert rig.state.result(command["command_id"])["status"] == "succeeded"
    rig.state.record_pull(now=NOW - 601)
    api.commands.return_value = []
    assert agent.poll_once() == 0
    assert rig.state.last_pull() == NOW
    assert rig.admit() == {"status": "ended"}


@pytest.mark.parametrize("failure", ["keep", "expired", "invalid_payload"])
def test_failed_member_sync_hold_survives_restart_and_result_replay(rig, monkeypatch, failure):
    agent, api = member_agent(rig)
    command = member_command()
    if failure == "keep":
        monkeypatch.setattr(rig.state, "keep", Mock(side_effect=OSError("write failed")))
    elif failure == "expired":
        command["expires_at"] = "2000-01-01T00:00:00Z"
    else:
        command["payload"] = {"revision": 2}
    api.commands.return_value = [command]
    api.result.side_effect = CoreUnavailableError("report unavailable")
    with pytest.raises(CoreUnavailableError):
        agent.poll_once()
    assert rig.state.result(command["command_id"])["status"] == "failed"
    assert rig.state.member_sync_hold() == 2

    rig.state = State(rig.config.state_dir)
    rig.service.state = rig.state
    agent, api = member_agent(rig)
    pull = Mock(wraps=rig.state.record_pull)
    monkeypatch.setattr(rig.state, "record_pull", pull)
    api.commands.return_value = []
    assert agent.poll_once() == 0
    pull.assert_not_called()
    assert rig.state.member_sync_hold() == 2
    api.commands.return_value = [command]
    assert agent.poll_once() == 1
    assert api.result.call_args.args[1] == rig.state.result(command["command_id"])
    assert rig.state.member_sync_hold() == 2
    monkeypatch.setattr("tenant_agent.exchange.wall_time", lambda: NOW + PULL_MAX_AGE_S + 1)
    monkeypatch.setattr(
        "tenant_agent.state.time", SimpleNamespace(time=lambda: NOW + PULL_MAX_AGE_S + 1)
    )
    api.commands.return_value = []
    agent.poll_once()
    pull.assert_not_called()
    assert rig.state.last_pull() == NOW
    assert rig.admit(exp=NOW + 900)["status"] == "unavailable"

    api.commands.return_value = [
        member_command(2, command_id="c0ffee00-1111-4222-8333-000000000022")
    ]
    assert agent.poll_once() == 1
    assert rig.state.member_sync_hold() is None
    api.commands.return_value = []
    agent.poll_once()
    pull.assert_called_once_with()
    assert rig.state.last_pull() == NOW + PULL_MAX_AGE_S + 1
    assert rig.admit(exp=NOW + 900)["status"] == "ended"


@pytest.mark.parametrize("applied_revision", [1, 2, 3])
@pytest.mark.parametrize("payload", [{"revision": 2}, None, {"revision": "2"}])
def test_failed_result_replay_arms_hold_only_for_unapplied_revision(rig, applied_revision, payload):
    rig.state.keep(MemberSet(applied_revision, frozenset({SUB}), frozenset(), frozenset()))
    agent, api = member_agent(rig)
    command = member_command(payload=payload)
    result = Outcome("failed", "internal_error").as_dict()
    rig.state.record(command["command_id"], result)
    api.commands.return_value = [command]
    assert agent.poll_once() == 1
    api.result.assert_called_once_with(command["command_id"], result)
    expected = (
        applied_revision + 1
        if not isinstance(payload, dict) or not isinstance(payload.get("revision"), int)
        else 2
        if applied_revision < 2
        else None
    )
    assert rig.state.member_sync_hold() == expected


@pytest.mark.parametrize("enabled", [False, True])
def test_corrupt_member_set_does_not_stop_recording_or_downstream_channels(
    rig, monkeypatch, enabled
):
    agent, api = member_agent(rig)
    agent.exchange_config = rig.config if enabled else None
    channels = Mock()
    channels.apply.return_value = Applied()
    agent._handlers._channels = channels
    (rig.config.state_dir / "member_set.json").write_text("{corrupt")
    read_members = Mock(wraps=rig.state.member_set)
    pull = Mock(wraps=rig.state.record_pull)
    monkeypatch.setattr(rig.state, "member_set", read_members)
    monkeypatch.setattr(rig.state, "record_pull", pull)
    member = member_command()
    channel = member_command(
        3, kind=CHANNEL_KIND, payload={"revision": 1, "channels": [], "all_members": []}
    )
    api.commands.return_value = [member, channel]
    assert agent.poll_once() == 2
    assert rig.state.result(member["command_id"])["error_code"] == "internal_error"
    assert rig.state.result(channel["command_id"])["status"] == "succeeded"
    channels.apply.assert_called_once()
    assert rig.state.channel_set()["revision"] == 1
    assert api.result.call_count == 2
    # Enabled, the page's member revisions are also retained before it runs (A4).
    assert read_members.call_count == (3 if enabled else 1)
    api.commands.return_value = []
    assert agent.poll_once() == 0
    pull.assert_not_called()
    assert rig.state.last_pull() == NOW


@pytest.mark.parametrize("config", ["absent", "socket-off"])
def test_disabled_exchange_never_touches_bookkeeping_or_warns(rig, monkeypatch, caplog, config):
    agent, api = member_agent(rig)
    agent.exchange_config = (
        None if config == "absent" else replace(rig.config, exchange_socket=None)
    )
    calls = []
    for name in ("member_set", "hold_member_sync", "member_sync_hold", "clear_member_sync_hold"):
        call = Mock(side_effect=AssertionError("disabled exchange bookkeeping"))
        monkeypatch.setattr(rig.state, name, call)
        calls.append(call)
    failed = member_command(payload=None)
    rig.state.record(failed["command_id"], Outcome("failed", "invalid_payload").as_dict())
    api.commands.return_value = [
        failed,
        member_command(3, payload=None),
        member_command(command_id="malformed"),
    ]
    assert agent.poll_once() == 2
    api.commands.return_value = []
    for _ in range(3):
        agent.poll_once()
    for call in calls:
        call.assert_not_called()
    assert "exchange bookkeeping unavailable" not in caplog.text


def test_highest_member_sync_hold_survives_older_success_and_warning_resets(rig, caplog):
    agent, api = member_agent(rig)
    rig.state.record_pull(now=NOW - 601)
    api.commands.return_value = [member_command(3, payload={"revision": 3})]
    assert agent.poll_once() == 1
    assert rig.state.member_sync_hold() == 3
    api.commands.return_value = []
    for _ in range(3):
        agent.poll_once()
    assert caplog.text.count("commands remain unapplied") == 1
    api.commands.return_value = [member_command(2)]
    assert agent.poll_once() == 1
    assert rig.state.member_set().revision == 2
    assert rig.state.member_sync_hold() == 3
    api.commands.return_value = []
    agent.poll_once()
    assert rig.state.last_pull() == NOW - 601
    assert caplog.text.count("commands remain unapplied") == 1
    api.commands.return_value = [
        member_command(3, command_id="c0ffee00-1111-4222-8333-000000000033")
    ]
    assert agent.poll_once() == 1
    assert rig.state.member_sync_hold() is None
    api.commands.return_value = []
    agent.poll_once()
    assert rig.state.last_pull() == NOW
    api.commands.return_value = [member_command(4, payload={"revision": 4})]
    agent.poll_once()
    api.commands.return_value = []
    agent.poll_once()
    assert caplog.text.count("commands remain unapplied") == 2


def test_unhealthy_engine_after_member_persistence_allows_pull_refresh(rig):
    agent, api = member_agent(rig)
    agent._handlers._docs = Mock()
    agent._handlers._docs.converge.side_effect = EngineError("engine unavailable")
    rig.state.hold_member_sync(2)
    api.commands.return_value = [member_command()]
    assert agent.poll_once() == 1
    assert rig.state.member_set().revision == 2
    assert api.result.call_args.args[1]["error_code"] == "service_unhealthy"
    assert rig.state.member_sync_hold() is None
    rig.state.record_pull(now=NOW - 601)
    api.commands.return_value = []
    agent.poll_once()
    assert rig.state.last_pull() == NOW


@pytest.mark.parametrize("error", [OSError, ValueError, KeyError, TypeError])
@pytest.mark.parametrize(
    "operation", ["member_set", "hold_member_sync", "member_sync_hold", "clear_member_sync_hold"]
)
def test_exchange_state_errors_preserve_results_and_later_commands(
    rig, monkeypatch, operation, error
):
    agent, api = member_agent(rig)
    channel = member_command(3, kind=CHANNEL_KIND)
    agent._handlers = SimpleNamespace(
        kinds=(MEMBER_KIND, CHANNEL_KIND), handle=Mock(return_value=Outcome("succeeded"))
    )
    if operation in {"member_sync_hold", "clear_member_sync_hold"}:
        rig.state.keep(MemberSet(2, frozenset(), frozenset({SUB}), frozenset()))
    monkeypatch.setattr(rig.state, operation, Mock(side_effect=error("state unavailable")))
    member = member_command()
    api.commands.return_value = [member, channel]
    assert agent.poll_once() == 2
    for command in (member, channel):
        assert rig.state.result(command["command_id"])["status"] == "succeeded"
    assert api.result.call_count == 2
    # The failure leaves this process held, and admission sees it (or the read still fails).
    if operation == "member_sync_hold":
        assert rig.state._member_sync_hold_memory is None
    else:
        assert rig.state._member_sync_hold_memory is not None or (
            rig.state._member_sync_hold_unknown
        )
    api.commands.return_value = []
    rig.state.record_pull(now=NOW - 601)
    assert agent.poll_once() == 0
    assert rig.state.last_pull() == NOW - 601


@pytest.mark.parametrize(
    "corrupt",
    ["{corrupt", "null", "[]", "{}", '{"required_revision": true}', '{"required_revision": 0}'],
)
def test_corrupt_hold_is_preserved_and_blocks_empty_poll(rig, corrupt):
    path = rig.config.state_dir / "exchange" / "member_sync_hold.json"
    path.write_text(corrupt)
    with pytest.raises(ValueError):
        rig.state.member_sync_hold()
    with pytest.raises(ValueError):
        rig.state.hold_member_sync(2)
    assert path.read_text() == corrupt
    agent, api = member_agent(rig)
    api.commands.return_value = []
    rig.state.record_pull(now=NOW - 601)
    agent.poll_once()
    assert rig.state.last_pull() == NOW - 601


def test_member_sync_hold_is_monotonic_durable_and_independent_of_pull(rig):
    assert rig.state.member_sync_hold() is None
    rig.state.hold_member_sync(0)
    assert rig.state.member_sync_hold() == 1
    rig.state.hold_member_sync(3)
    rig.state.hold_member_sync(2)
    state = State(rig.config.state_dir)
    assert state.member_sync_hold() == 3
    path = rig.config.state_dir / "exchange" / "member_sync_hold.json"
    assert json.loads(path.read_text()) == {"required_revision": 3}
    assert stat.S_IMODE(path.stat().st_mode) == 0o600
    assert state.last_pull() == NOW
    state.clear_member_sync_hold(2)
    assert state.member_sync_hold() == 3  # a higher hold survives an older applied set
    state.clear_member_sync_hold(3)
    state.clear_member_sync_hold(3)
    assert state.member_sync_hold() is None
    assert state.last_pull() == NOW


@pytest.mark.parametrize("uid", [-1, 2**32 - 1, 2**32])
def test_socket_rejects_uid_outside_kernel_boundary(rig, uid):
    supervisor = SocketSupervisor(rig.state, rig.synapse)
    with pytest.raises(ValueError, match="incomplete socket configuration"):
        supervisor.reconcile(replace(rig.config, exchange_peer_uid=uid))
    assert supervisor._server is None
    assert not rig.config.exchange_socket.exists()


@pytest.mark.parametrize("kind", ["symlink", "group-readable", "world-writable", "foreign-owner"])
def test_socket_refuses_untrusted_lock(rig, monkeypatch, kind):
    path = rig.config.exchange_socket
    path.parent.mkdir(mode=0o750)
    lock = path.with_name(path.name + ".lock")
    target = path.parent / "target"
    if kind == "symlink":
        target.write_text("keep")
        lock.symlink_to(target)
    else:
        lock.write_text("keep")
        lock.chmod({"group-readable": 0o640, "world-writable": 0o666}.get(kind, 0o600))
    if kind == "foreign-owner":
        original = os.fstat
        lock_inode = lock.stat().st_ino

        def foreign(fd):
            info = original(fd)
            if info.st_ino == lock_inode:
                return SimpleNamespace(
                    st_mode=info.st_mode, st_uid=os.geteuid() + 1, st_nlink=info.st_nlink
                )
            return info

        monkeypatch.setattr(exchange_socket.os, "fstat", foreign)
    supervisor = SocketSupervisor(rig.state, rig.synapse)
    with pytest.raises(OSError):
        supervisor.reconcile(rig.config)
    assert supervisor._server is None
    assert not path.exists()
    assert lock.read_text() == "keep"


@pytest.mark.parametrize("removal", ["before-stat", "before-unlink"])
def test_missing_socket_during_setup_cleanup_preserves_original_error(rig, monkeypatch, removal):
    path = rig.config.exchange_socket
    original_unlink = os.unlink

    def activate(_):
        if removal == "before-stat":
            path.unlink()
        raise RuntimeError("activation failed")

    def unlink(*args, **kwargs):
        original_unlink(*args, **kwargs)
        raise FileNotFoundError

    monkeypatch.setattr(exchange_socket._Server, "server_activate", activate)
    if removal == "before-unlink":
        monkeypatch.setattr(exchange_socket.os, "unlink", unlink)
    supervisor = SocketSupervisor(rig.state, rig.synapse)
    with pytest.raises(RuntimeError, match="activation failed"):
        supervisor.reconcile(rig.config)
    assert supervisor._server is None
    assert not path.exists()
    monkeypatch.undo()
    supervisor.reconcile(rig.config)
    supervisor.stop()


def test_synapse_device_listing_does_not_inherit_admission_size_limit(rig, monkeypatch):
    response = io.BytesIO(json.dumps({"devices": [], "padding": " " * (64 * 1024)}).encode())
    response.status = 200
    read = Mock(wraps=response.read)
    monkeypatch.setattr(response, "read", read)
    monkeypatch.setattr(rig.synapse._opener, "open", lambda *args, **kwargs: response)
    status, answer = Synapse._call(rig.synapse, "GET", f"/_synapse/admin/v2/users/{USER}/devices")
    assert status == 200 and answer["devices"] == []
    read.assert_called_once_with()


@pytest.mark.parametrize("lookup", ["sso_provider", "bound_user", "account"])
def test_synapse_recursive_json_becomes_engine_error(rig, monkeypatch, lookup):
    response = io.BytesIO(b"{}")
    response.status = 200
    monkeypatch.setattr(rig.synapse._opener, "open", lambda *args, **kwargs: response)
    monkeypatch.setattr(rig.synapse, "_call", Synapse._call.__get__(rig.synapse))
    monkeypatch.setattr("tenant_agent.synapse.json.loads", Mock(side_effect=RecursionError))
    if lookup == "bound_user":
        rig.synapse._sso_provider = "oidc-realm"
    with pytest.raises(EngineError, match="unreadable answer"):
        getattr(rig.synapse, lookup)(*(() if lookup == "sso_provider" else (SUB,)))


def test_expiry_retention_warning_contains_no_request_values(rig, caplog):
    assert rig.admit(exp=NOW + 901, jti="private-future-id") == {"status": "not-ready"}
    assert "exchange refused: expiry exceeds retention" in caplog.text
    for value in ("private-future-id", SUB, DEVICE, str(NOW + 901)):
        assert value not in caplog.text


@pytest.mark.parametrize("gate", [1, 2])
def test_pull_is_read_before_wall_clock_at_each_gate(rig, monkeypatch, gate):
    reads = 0
    original = rig.state.last_pull
    current_time = NOW

    def last_pull():
        nonlocal reads, current_time
        reads += 1
        if reads == gate:
            current_time = NOW + 0.001
            rig.state.record_pull(now=current_time)
        return original()

    monkeypatch.setattr(rig.state, "last_pull", last_pull)
    monkeypatch.setattr("tenant_agent.exchange.wall_time", lambda: current_time)
    assert rig.admit()["status"] == "ready"
    assert reads == 2


def test_unrelated_snapshot_change_during_lookup_remains_unavailable(rig, monkeypatch):
    def account(_):
        rig.state.keep(MemberSet(1, frozenset({SUB, "another"}), frozenset(), frozenset()))
        return {"deactivated": False}

    monkeypatch.setattr(rig.synapse, "account", account)
    assert rig.admit() == {"status": "unavailable"}
