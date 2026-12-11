"""ADR-0027 A2b: `sign_out` through the agent's socket (IC-1 agent side, IC-12 sign-out half)."""

import io
import json
import logging
import os
import re
import socket
import struct
import tempfile
import threading
import time
import urllib.parse
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock

import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec

from tenant_agent import exchange_socket
from tenant_agent.agent import Agent
from tenant_agent.assertion import Signer
from tenant_agent.config import Config
from tenant_agent.core_api import CoreUnavailableError
from tenant_agent.engines import EngineError
from tenant_agent.exchange import (
    ADMIN_CALL_TIMEOUT_S,
    SIGN_OUT_DEADLINE_S,
    Exchange,
    _SignOutDeadlineError,
)
from tenant_agent.exchange_socket import SocketSupervisor
from tenant_agent.handlers import Outcome
from tenant_agent.state import MemberSet, State
from tenant_agent.synapse import Synapse, SynapseUnavailableError

SUB = "0b9e6c1e-6a1f-4b8e-9d0c-2f9a7c3e5d41"
USER = f"@{SUB}:tenant.test"
APP = "KDR" + "A" * 26
NOTIFY = "KDR" + "B" * 26
WEB = "WEBDEVICE1"
NOW = 1_800_000_000
_DEVICE_PATH = re.compile(r"/_synapse/admin/v2/users/([^/]+)/devices/([^/]+)")
_PUSHERS_PATH = re.compile(r"/_synapse/admin/v1/users/([^/]+)/pushers")
_ACCOUNT_PATH = re.compile(r"/_synapse/admin/v2/users/([^/]+)")


@pytest.fixture
def rig(tmp_path, monkeypatch):
    # Keep AF_UNIX paths below the macOS limit as well as Linux's.
    with tempfile.TemporaryDirectory(prefix="so-", dir="/tmp") as directory:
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
        synapse = Synapse("http://synapse.test", "admin-secret-token", "tenant.test")
        # A fake homeserver: accounts, their devices and pushers, and injectable failures.
        server = SimpleNamespace(
            accounts={USER},
            devices={USER: {APP, NOTIFY, WEB}},
            pushers={USER: [{"device_id": APP, "pushkey": "push-secret"}]},
            keep_devices=False,
            keep_pushers=False,
            fail={},
            answers={},
            stall=None,
            before=None,
        )
        calls = []

        def call(method, path, body=None, *, ok=(200,), timeout=None):
            device = _DEVICE_PATH.fullmatch(path)
            pushers = _PUSHERS_PATH.fullmatch(path)
            operation = (
                ("delete" if method == "DELETE" else "device")
                if device
                else "pushers"
                if pushers
                else "other"
            )
            calls.append(
                SimpleNamespace(
                    operation=operation,
                    method=method,
                    path=path,
                    timeout=timeout,
                    watermarked=all(
                        state.watermark(d) is not None for d in server.__dict__.get("expect", ())
                    ),
                )
            )
            if server.before is not None:
                server.before(operation)
            if server.stall is not None and operation != "other":
                server.stall.wait(30)
            if operation in server.fail:
                raise server.fail[operation]
            if operation in server.answers:
                return 200, server.answers[operation]
            if path == "/_matrix/client/v3/login":
                return 200, {
                    "flows": [{"type": "m.login.sso", "identity_providers": [{"id": "oidc-realm"}]}]
                }
            if "/auth_providers/" in path:
                return 200, {"user_id": USER}
            match = device or pushers or _ACCOUNT_PATH.fullmatch(path)
            user = urllib.parse.unquote(match.group(1)) if match else ""
            if user not in server.accounts:
                if 404 not in ok:
                    raise EngineError("unexpected missing account")
                return 404, {}
            if device:
                device_id = urllib.parse.unquote(device.group(2))
                held = server.devices.setdefault(user, set())
                if method == "DELETE":
                    if not server.keep_devices:
                        held.discard(device_id)
                    if not server.keep_pushers:
                        server.pushers[user] = [
                            p for p in server.pushers.get(user, []) if p["device_id"] != device_id
                        ]
                    return 200, {}
                if device_id in held:
                    return 200, {"device_id": device_id, "user_id": user}
                return 404, {}
            if pushers:
                found = server.pushers.get(user, [])
                return 200, {"pushers": found, "total": len(found)}
            return 200, {"name": user, "deactivated": False}

        monkeypatch.setattr(synapse, "_call", call)
        monkeypatch.setattr("tenant_agent.exchange.wall_time", lambda: NOW)
        monkeypatch.setattr("tenant_agent.state.time", SimpleNamespace(time=lambda: NOW))
        service = Exchange(state, synapse, signer, "test-ledger")
        counter = iter(range(10_000))

        def sign_out(**overrides):
            return service.sign_out(
                **(
                    {
                        "sub": SUB,
                        "jti": f"private-jti-{next(counter)}",
                        "exp": NOW + 300,
                        "device_ids": [APP, NOTIFY],
                    }
                    | overrides
                )
            )

        def admit(**overrides):
            return service.admit(
                **(
                    {
                        "sub": SUB,
                        "jti": f"private-jti-{next(counter)}",
                        "exp": NOW + 300,
                        "iat": NOW,
                        "device_id": APP,
                    }
                    | overrides
                )
            )

        try:
            yield SimpleNamespace(**locals())
        finally:
            if server.stall is not None:
                server.stall.set()


def remote(rig):
    return [c for c in rig.calls if c.operation != "other"]


def nothing_written(rig):
    exchange_dir = rig.config.state_dir / "exchange"
    return (
        not (exchange_dir / "jti.json").exists() and not (exchange_dir / "watermarks.json").exists()
    )


# -- the operation ----------------------------------------------------------------------------


def test_watermarks_first_then_both_devices_and_their_pushers_confirmed_gone(rig):
    rig.server.expect = (APP, NOTIFY)
    rig.server.pushers[USER].append({"device_id": WEB, "pushkey": "web-push"})
    assert rig.sign_out() == {"status": "done"}
    assert [c.operation for c in remote(rig)] == ["delete", "delete", "device", "device", "pushers"]
    # Every administrator call ran after both watermarks were durable.
    assert all(c.watermarked for c in remote(rig))
    assert all(0 < c.timeout <= ADMIN_CALL_TIMEOUT_S for c in remote(rig))
    # Only the listed devices: the member's web device and its pusher survive.
    assert rig.server.devices[USER] == {WEB}
    assert rig.server.pushers[USER] == [{"device_id": WEB, "pushkey": "web-push"}]
    assert rig.state.watermark(APP) == NOW and rig.state.watermark(NOTIFY) == NOW
    # An ID token issued before the sign-out (plus the margin) is never admitted again.
    assert rig.admit(iat=NOW + 30)["status"] == "signed-out"
    assert rig.admit(iat=NOW + 31)["status"] == "ready"


def test_watermarks_survive_a_restart(rig):
    assert rig.sign_out(device_ids=[APP])["status"] == "done"
    assert State(rig.config.state_dir).watermark(APP) == NOW


@pytest.mark.parametrize("devices", [set(), {WEB}])
def test_missing_account_or_already_absent_devices_are_done(rig, devices):
    if devices:
        rig.server.devices[USER] = devices
    else:
        rig.server.accounts.clear()
    assert rig.sign_out() == {"status": "done"}
    assert rig.state.watermark(APP) == NOW


def test_ended_member_and_stale_member_set_can_still_sign_out(rig):
    rig.state.keep(MemberSet(2, frozenset(), frozenset({SUB}), frozenset()))
    rig.state.record_pull(now=NOW - 3600)
    assert rig.sign_out() == {"status": "done"}


@pytest.mark.parametrize(
    "failure",
    [
        ("delete", EngineError("synapse answered 500")),
        ("delete", SynapseUnavailableError("synapse refused")),
        ("device", EngineError("synapse answered 502")),
        ("pushers", SynapseUnavailableError("synapse timed out")),
    ],
)
def test_synapse_failure_keeps_the_watermark_and_never_answers_done(rig, failure):
    operation, error = failure
    rig.server.fail[operation] = error
    assert rig.sign_out() == {"status": "unavailable"}
    assert rig.state.watermark(APP) == NOW and rig.state.watermark(NOTIFY) == NOW
    assert rig.admit(iat=NOW)["status"] == "signed-out"
    # A later sign-out read off a clock stepped back never lowers the cutoff.
    rig.monkeypatch.setattr("tenant_agent.exchange.wall_time", lambda: NOW - 100)
    assert rig.sign_out(exp=NOW)["status"] == "unavailable"
    assert State(rig.config.state_dir).watermark(APP) == NOW


@pytest.mark.parametrize(
    "answer",
    [
        ("device", {"device_id": NOTIFY}),
        ("device", []),
        ("pushers", {"pushers": "none"}),
        ("pushers", {"pushers": [{"pushkey": "push-secret"}]}),
        ("pushers", {"pushers": [{"device_id": 7}]}),
        ("pushers", {}),
    ],
)
def test_unreadable_admin_answers_are_unavailable(rig, answer):
    rig.server.answers[answer[0]] = answer[1]
    assert rig.sign_out(device_ids=[APP])["status"] == "unavailable"
    assert rig.state.watermark(APP) == NOW


@pytest.mark.parametrize(
    "pushers",
    [[{"pushkey": "push-secret"}], [{"device_id": 7}], [None], "none", None],
)
def test_synapse_pusher_listing_requires_each_device_id(rig, pushers):
    rig.server.answers["pushers"] = {"pushers": pushers}
    with pytest.raises(EngineError, match="unreadable"):
        rig.synapse.pushers(USER, timeout=1)


@pytest.mark.parametrize("survivor", ["device", "pusher"])
def test_done_requires_both_device_and_pusher_absence(rig, survivor):
    if survivor == "device":
        rig.server.keep_devices = True
    else:
        rig.server.keep_pushers = True
    assert rig.sign_out() == {"status": "unavailable"}
    assert rig.state.watermark(APP) == NOW
    # Once Synapse finally lets go, a retry with a fresh token confirms and answers done.
    rig.server.keep_devices = rig.server.keep_pushers = False
    assert rig.sign_out() == {"status": "done"}


def test_pushers_of_other_devices_or_of_no_device_do_not_block(rig):
    rig.server.pushers[USER] = [{"device_id": WEB}, {"device_id": None}]
    assert rig.sign_out() == {"status": "done"}


# -- IC-12: what the socket may never touch ---------------------------------------------------


@pytest.mark.parametrize(
    "sub",
    [
        "kodera-agent",
        "kodera-rooms",
        "invalid",
        "",
        SUB.upper(),
        SUB[:8].upper() + SUB[8:],
        "0b9e6c1e6a1f4b8e9d0c2f9a7c3e5d41",
        "Bad Localpart!",
        7,
    ],
)
def test_service_noncanonical_or_mismatched_accounts_refused_before_any_write(rig, sub):
    rig.server.accounts.add(f"@{str(sub).lower()}:tenant.test")
    assert rig.sign_out(sub=sub) == {"status": "unavailable"}
    assert remote(rig) == [] and nothing_written(rig)


def test_a_resolved_account_other_than_the_sub_is_refused(rig, monkeypatch):
    other = "11111111-2222-4333-8444-555555555555"
    monkeypatch.setattr(rig.synapse, "user_id", lambda _: f"@{other}:tenant.test")
    assert rig.sign_out() == {"status": "unavailable"}
    assert remote(rig) == [] and nothing_written(rig)


@pytest.mark.parametrize(
    "devices",
    [
        [WEB],
        [APP, WEB],
        ["KDR" + "A" * 25],
        ["KDR" + "a" * 26],
        ["KDR" + "8" * 26],
        [APP + "\n"],
        ["kdr" + "A" * 26],
        [APP, APP],
        [APP, NOTIFY, "KDR" + "C" * 26],
        [],
        APP,
        None,
        [7],
    ],
)
def test_non_exchanged_device_ids_refused_before_any_write(rig, devices):
    assert rig.sign_out(device_ids=devices) == {"status": "unavailable"}
    assert remote(rig) == [] and nothing_written(rig)
    assert rig.server.devices[USER] == {APP, NOTIFY, WEB}


@pytest.mark.parametrize("device", [WEB, "KDR" + "A" * 25, "KDR" + "a" * 26, "", None])
def test_synapse_layer_never_names_a_non_exchanged_device(rig, device):
    for call in (
        lambda: rig.synapse.delete_device(USER, device, timeout=1),
        lambda: rig.synapse.device(USER, device, timeout=1),
    ):
        with pytest.raises(ValueError):
            call()
    assert rig.calls == []


@pytest.mark.parametrize("field", ["jti", "exp"])
def test_malformed_token_fields_refused_before_any_write(rig, field):
    bad = {"jti": ["", None, 7], "exp": ["soon", True, 1.5, None]}[field]
    for value in bad:
        assert rig.sign_out(**{field: value}) == {"status": "unavailable"}
    assert remote(rig) == [] and nothing_written(rig)


# -- replay, expiry, disablement -------------------------------------------------------------


def test_jti_is_consumed_once_shared_with_admit_and_survives_restart(rig):
    assert rig.sign_out(jti="private-jti-once")["status"] == "done"
    assert rig.sign_out(jti="private-jti-once") == {"status": "replayed"}
    rig.admit(jti="private-jti-admit", iat=NOW + 60)
    assert rig.sign_out(jti="private-jti-admit") == {"status": "replayed"}
    restarted = Exchange(State(rig.config.state_dir), rig.synapse, rig.signer, "test-ledger")
    assert restarted.sign_out(SUB, "private-jti-once", NOW + 300, [APP]) == {"status": "replayed"}


@pytest.mark.parametrize("exp", [NOW - 60, NOW - 3600, NOW + 15 * 60 + 1, 2**80])
def test_expiry_outside_retention_refused_before_any_write(rig, exp):
    assert rig.sign_out(exp=exp) == {"status": "unavailable"}
    assert remote(rig) == [] and nothing_written(rig)


def test_disabled_exchange_answers_unavailable_without_writes(rig):
    rig.service.enabled = False
    assert rig.sign_out() == {"status": "unavailable"}
    assert remote(rig) == [] and nothing_written(rig)


def test_durable_state_failure_is_unavailable_and_calls_no_synapse(rig, monkeypatch):
    monkeypatch.setattr(rig.state, "write_watermarks", Mock(side_effect=OSError("disk full")))
    assert rig.sign_out() == {"status": "unavailable"}
    assert remote(rig) == []


# -- the member gate and the sign-out racing an admit -----------------------------------------


def test_member_gate_released_during_admin_calls(rig):
    observed = []

    def before(operation):
        if operation == "delete" and not observed:
            outcome = []

            def contend():
                gate = rig.state.member_gate()
                acquired = gate.acquire(timeout=1)
                outcome.append(acquired)
                if acquired:
                    gate.release()

            worker = threading.Thread(target=contend)
            worker.start()
            worker.join()
            # A member-set update (revocation) is published while the deletion is in flight.
            rig.state.keep(MemberSet(2, frozenset(), frozenset({SUB}), frozenset()))
            observed.append(outcome)

    rig.server.before = before
    assert rig.sign_out()["status"] == "done"
    assert observed == [[True]]
    assert rig.state.member_set().revision == 2


def test_watermarks_wait_for_a_member_set_publication_in_progress(rig):
    gate, held, release = rig.state.member_gate(), threading.Event(), threading.Event()

    def publisher():
        with gate:
            held.set()
            release.wait(5)

    holder = threading.Thread(target=publisher)
    holder.start()
    held.wait(5)
    answers = []
    signing_out = threading.Thread(target=lambda: answers.append(rig.sign_out()))
    signing_out.start()
    try:
        time.sleep(0.2)
        assert rig.state.watermark(APP) is None and remote(rig) == []
    finally:
        release.set()
        holder.join()
        signing_out.join(5)
    assert answers == [{"status": "done"}] and rig.state.watermark(APP) == NOW


def test_a_sign_out_during_an_admit_lookup_refuses_that_admit(rig, monkeypatch):
    """The watermark is written under the gate `admit` holds for its final check."""
    lookup = rig.synapse.bound_user
    seen = []

    def bound_user(sub):
        seen.append(rig.sign_out(device_ids=[APP])["status"])
        return lookup(sub)

    monkeypatch.setattr(rig.synapse, "bound_user", bound_user)
    assert rig.admit(iat=NOW)["status"] == "signed-out"
    assert seen == ["done"]
    assert rig.state.exchanged_devices("test-ledger", rig.signer.fingerprint) == {}


# -- IC-1 budgets ------------------------------------------------------------------------------


def test_the_adr_budgets_are_the_defaults(rig):
    assert ADMIN_CALL_TIMEOUT_S == 10.0 and SIGN_OUT_DEADLINE_S == 20.0
    assert rig.service.admin_call_timeout == 10.0 and rig.service.sign_out_deadline == 20.0
    assert rig.synapse._timeout == 10.0


def test_each_call_gets_at_most_ten_seconds_of_what_remains(rig, monkeypatch):
    clock = [0.0]
    monkeypatch.setattr("tenant_agent.exchange.monotonic", lambda: clock[0])

    def slow(operation):
        clock[0] += 8.0  # each call answers after 8 s, inside its own timeout

    rig.server.before = slow
    with pytest.raises(_SignOutDeadlineError):
        rig.service._delete_and_confirm(USER, (APP, NOTIFY), 19.0)
    assert [c.timeout for c in remote(rig)] == [10.0, 10.0, 3.0]
    assert [c.operation for c in remote(rig)] == ["delete", "delete", "device"]


@pytest.mark.parametrize("stalled", ["delete", "device", "pushers"])
def test_a_stalled_synapse_is_answered_inside_the_deadline(rig, stalled):
    # Scaled down 10x: a call that ignores its socket timeout (a stalled name lookup).
    rig.service.admin_call_timeout, rig.service.sign_out_deadline = 1.0, 2.0
    stall = threading.Event()

    def before(operation):
        if operation == stalled:
            stall.wait(30)

    rig.server.before = before
    started = time.monotonic()
    try:
        assert rig.sign_out() == {"status": "unavailable"}
        elapsed = time.monotonic() - started
    finally:
        stall.set()
    assert 0.9 <= elapsed < rig.service.sign_out_deadline
    assert rig.state.watermark(APP) == NOW and rig.state.watermark(NOTIFY) == NOW


def test_a_real_stalled_homeserver_times_out_each_call(tmp_path):
    listener = socket.socket()
    listener.bind(("127.0.0.1", 0))
    listener.listen(4)
    try:
        port = listener.getsockname()[1]
        synapse = Synapse(f"http://127.0.0.1:{port}", "admin-secret-token", "tenant.test")
        for call in (
            lambda: synapse.delete_device(USER, APP, timeout=0.3),
            lambda: synapse.device(USER, APP, timeout=0.3),
            lambda: synapse.pushers(USER, timeout=0.3),
        ):
            started = time.monotonic()
            with pytest.raises(SynapseUnavailableError):
                call()
            assert time.monotonic() - started < 2.0
    finally:
        listener.close()


@pytest.mark.parametrize("operation", ["device", "pushers"])
def test_admin_answers_are_size_capped(monkeypatch, operation):
    synapse = Synapse("http://synapse.test", "admin-secret-token", "tenant.test")
    body = {"device_id": APP, "pushers": [], "padding": " " * (64 * 1024)}
    response = io.BytesIO(json.dumps(body).encode())
    response.status = 200
    monkeypatch.setattr(synapse._opener, "open", lambda *args, **kwargs: response)
    call = getattr(synapse, operation)
    with pytest.raises(EngineError, match="size limit"):
        call(USER, APP, timeout=1) if operation == "device" else call(USER, timeout=1)


# -- the socket -------------------------------------------------------------------------------


@pytest.fixture
def serving(rig):
    supervisor = SocketSupervisor(
        rig.state, rig.synapse, credentials=lambda _: os.geteuid(), frame_timeout=0.5
    )
    supervisor.reconcile(rig.config)
    try:
        yield supervisor
    finally:
        supervisor.stop()


def rpc(rig, request):
    encoded = json.dumps(request).encode()
    with socket.socket(socket.AF_UNIX) as peer:
        peer.settimeout(5)
        peer.connect(str(rig.config.exchange_socket))
        peer.sendall(struct.pack("!I", len(encoded)) + encoded)
        size = struct.unpack("!I", exchange_socket._read(peer, 4, time.monotonic() + 5))[0]
        return json.loads(exchange_socket._read(peer, size, time.monotonic() + 5))


def frame(**overrides):
    return {
        "op": "sign_out",
        "sub": SUB,
        "jti": "socket-private-jti",
        "exp": NOW + 300,
        "device_ids": [APP, NOTIFY],
    } | overrides


def test_socket_sign_out_roundtrip(rig, serving):
    assert rpc(rig, frame()) == {"status": "done"}
    assert rig.server.devices[USER] == {WEB}
    assert rpc(rig, frame()) == {"status": "replayed"}


@pytest.mark.parametrize(
    "request_",
    [
        frame(installation_id="private-installation-id"),
        frame(device_id=APP),
        {k: v for k, v in frame().items() if k != "device_ids"},
        frame(op="sign-out"),
    ],
)
def test_socket_sign_out_envelope_is_exact(rig, serving, request_):
    expected = "unavailable" if request_["op"] == "sign_out" else "not-ready"
    assert rpc(rig, request_) == {"status": expected}
    assert remote(rig) == [] and nothing_written(rig)


# -- log-leak capture --------------------------------------------------------------------------


def test_no_secret_reaches_the_agent_logs(rig, caplog, capfd):
    caplog.set_level(logging.DEBUG)
    secret = "private-jti-leak installation-leak push-secret admin-secret-token"
    rig.sign_out(jti="private-jti-leak-1")
    rig.server.fail["delete"] = EngineError(secret)
    rig.sign_out(jti="private-jti-leak-2")
    rig.server.fail = {"pushers": RuntimeError(secret)}
    rig.sign_out(jti="private-jti-leak-3")
    rig.server.fail = {}
    rig.server.keep_pushers = True
    rig.server.devices[USER] = {APP}
    rig.server.pushers[USER] = [{"device_id": APP, "pushkey": "push-secret"}]
    rig.sign_out(jti="private-jti-leak-4")
    rig.sign_out(jti="private-jti-leak-4")
    rig.sign_out(sub="kodera-agent", jti="private-jti-leak-5")
    rig.sign_out(device_ids=[WEB], jti="private-jti-leak-6")
    rig.sign_out(exp=NOW - 3600, jti="private-jti-leak-7")
    rig.service.dispatch(frame(installation_id="installation-leak"))
    captured = caplog.text + "".join(capfd.readouterr())
    assert "exchange sign-out" in caplog.text
    for leaked in ("private-jti", "installation", "push-secret", "admin-secret-token", SUB, APP):
        assert leaked not in captured
    assert "Traceback" not in captured


# -- the agent loop (A2a follow-up) ------------------------------------------------------------


def test_a_failed_result_report_still_recovers_on_later_empty_polls(rig):
    command = {
        "command_id": "c0ffee00-1111-4222-8333-444455556666",
        "kind": "test_kind",
        "expires_at": "2099-01-01T00:00:00Z",
        "payload": {},
    }
    api = Mock()
    api.commands.side_effect = [[command], [], []]
    api.ack.return_value = {"cancelled": False}
    api.result.side_effect = [CoreUnavailableError("report failed"), None]
    handlers = SimpleNamespace(kinds=("test_kind",), handle=Mock(return_value=Outcome("succeeded")))
    agent = Agent(api, handlers, rig.state, rig.config)
    rig.state.record_pull(now=NOW - 601)
    with pytest.raises(CoreUnavailableError):
        agent.poll_once()
    # Recorded before the report failed, so it no longer blocks freshness.
    assert rig.state.result(command["command_id"]) is not None
    assert rig.state.last_pull() == NOW - 601
    agent.poll_once()
    assert rig.state.last_pull() == NOW
