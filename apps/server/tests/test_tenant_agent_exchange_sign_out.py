"""ADR-0027 A2b: `sign_out` through the agent's socket (IC-1 agent side, IC-12 sign-out half)."""

import dataclasses
import datetime
import errno
import http.server
import io
import ipaddress
import json
import logging
import os
import re
import socket
import ssl
import stat
import struct
import tempfile
import threading
import time
import urllib.error
import urllib.parse
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock

import pytest
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID

from tenant_agent import exchange_socket, state as state_module, synapse as synapse_module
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
from tenant_agent.state import CutoffDeadlineError, MemberSet, State
from tenant_agent.synapse import Synapse, SynapseUnavailableError, _HTTPSHandler

SUB = "0b9e6c1e-6a1f-4b8e-9d0c-2f9a7c3e5d41"
USER = f"@{SUB}:tenant.test"
APP = "KDR" + "A" * 26
NOTIFY = "KDR" + "B" * 26
WEB = "WEBDEVICE1"
NOW = 1_800_000_000
NOT_FOUND = {"errcode": "M_NOT_FOUND", "error": "Not found"}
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
            bound=USER,
            providers=["oidc-realm"],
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
            if operation in server.fail:
                raise server.fail[operation]
            if operation in server.answers:
                answer = server.answers[operation]
                return answer if isinstance(answer, tuple) else (200, answer)
            if path == "/_matrix/client/v3/login":
                providers = [{"id": provider} for provider in server.providers]
                return 200, {"flows": [{"type": "m.login.sso", "identity_providers": providers}]}
            if "/auth_providers/" in path:
                if isinstance(server.bound, tuple):
                    return server.bound
                return (200, {"user_id": server.bound}) if server.bound else (404, NOT_FOUND)
            match = device or pushers or _ACCOUNT_PATH.fullmatch(path)
            user = urllib.parse.unquote(match.group(1)) if match else ""
            if user not in server.accounts:
                if 404 not in ok:
                    raise EngineError("unexpected missing account")
                return 404, NOT_FOUND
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
                return 404, NOT_FOUND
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

        yield SimpleNamespace(**locals())
        wait_for_workers()


def remote(rig):
    return [c for c in rig.calls if c.operation != "other"]


def sign_out_workers():
    return [t for t in threading.enumerate() if t.name == "exchange-sign-out"]


def wait_for_workers(limit=10.0):
    stop = time.monotonic() + limit
    while sign_out_workers() and time.monotonic() < stop:
        time.sleep(0.01)
    assert sign_out_workers() == []


EXCHANGE_FILES = ("jti.json", "watermarks.json", "sign_out_inflight.json")


def nothing_written(rig):
    exchange_dir = rig.config.state_dir / "exchange"
    return not any((exchange_dir / name).exists() for name in EXCHANGE_FILES)


def exchange_file(rig, name):
    path = rig.config.state_dir / "exchange" / name
    return json.loads(path.read_text()) if path.exists() else None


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
    monkeypatch.setattr(rig.state, "record_sign_out_cutoff", Mock(side_effect=OSError("disk full")))
    assert rig.sign_out() == {"status": "unavailable"}
    assert rig.calls == []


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
        # Only admit's lookup: the sign-out has its own strict binding check.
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
        if operation != "other":
            clock[0] += 8.0  # each call answers after 8 s, inside its own timeout

    rig.server.before = slow
    with pytest.raises(_SignOutDeadlineError):
        rig.service._delete_and_confirm(SUB, USER, (APP, NOTIFY), 19.0)
    # The binding lookups first, each with the full 10 s; then 8 s per call until 3 s remain,
    # and that third call, answering after 8 s, is past its own limit.
    assert [c.timeout for c in rig.calls] == [10.0, 10.0, 10.0, 10.0, 3.0]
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
        made = len(rig.calls)
    finally:
        stall.set()
    assert 0.9 <= elapsed < rig.service.sign_out_deadline
    assert rig.state.watermark(APP) == NOW and rig.state.watermark(NOTIFY) == NOW
    # Released after its deadline, the worker stops at its next check: no further call.
    wait_for_workers()
    assert len(rig.calls) == made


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


def test_a_call_answering_past_its_own_limit_is_never_done(rig, monkeypatch):
    """The final pusher call takes 12 s: inside the 19 s budget, past its 10 s limit."""
    clock = [0.0]
    monkeypatch.setattr("tenant_agent.exchange.monotonic", lambda: clock[0])
    monkeypatch.setattr("tenant_agent.state.monotonic", lambda: clock[0])

    def slow(operation):
        if operation == "pushers":
            clock[0] += 12.0

    rig.server.before = slow
    assert rig.sign_out() == {"status": "unavailable"}
    assert [c.operation for c in remote(rig)][-1] == "pushers"
    assert clock[0] == 12.0 < SIGN_OUT_DEADLINE_S - 1


def test_the_transport_bounds_a_trickled_answer_by_elapsed_time(monkeypatch):
    synapse = Synapse("http://synapse.test", "admin-secret-token", "tenant.test")
    clock = [0.0]
    monkeypatch.setattr("tenant_agent.synapse.time", SimpleNamespace(monotonic=lambda: clock[0]))

    class Trickle(io.BytesIO):
        status = 200

        def read1(self, size=-1):
            clock[0] += 0.4  # each byte arrives well inside any per-receive timeout
            return super().read1(1)

    monkeypatch.setattr(
        synapse._opener, "open", lambda *args, **kwargs: Trickle(b'{"pushers": []}')
    )
    with pytest.raises(SynapseUnavailableError, match="time limit"):
        synapse.pushers(USER, timeout=1.0)
    assert clock[0] < 2.0


@pytest.fixture
def trickling_homeserver():
    """A real homeserver on loopback that answers everything but the pusher listing promptly,
    and trickles that one a byte at a time, each inside any per-receive timeout."""
    stop = threading.Event()

    class Handler(http.server.BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def answer(self, status, body):
            encoded = json.dumps(body).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(encoded)))
            self.end_headers()
            self.wfile.write(encoded)

        def do_DELETE(self):
            self.answer(200, {})

        def do_GET(self):
            if self.path == "/_matrix/client/v3/login":
                flows = [{"type": "m.login.sso", "identity_providers": [{"id": "oidc-realm"}]}]
                return self.answer(200, {"flows": flows})
            if "/auth_providers/" in self.path:
                return self.answer(200, {"user_id": USER})
            if _DEVICE_PATH.fullmatch(self.path):
                return self.answer(404, NOT_FOUND)
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", "4096")
            self.end_headers()
            try:
                while not stop.is_set():
                    self.wfile.write(b" ")
                    self.wfile.flush()
                    stop.wait(0.05)
            except OSError:
                pass

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    server.daemon_threads = True
    serve = threading.Thread(target=server.serve_forever, daemon=True)
    serve.start()
    try:
        yield f"http://127.0.0.1:{server.server_address[1]}"
    finally:
        stop.set()
        server.shutdown()
        server.server_close()
        serve.join(5)


def test_a_real_trickling_homeserver_is_cut_off_at_the_call_limit(rig, trickling_homeserver):
    synapse = Synapse(trickling_homeserver, "admin-secret-token", "tenant.test")
    started = time.monotonic()
    with pytest.raises(SynapseUnavailableError):
        synapse.pushers(USER, timeout=0.3)
    assert time.monotonic() - started < 5.0
    service = Exchange(rig.state, synapse, rig.signer, "test-ledger")
    service.admin_call_timeout, service.sign_out_deadline = 0.3, 10.0
    started = time.monotonic()
    assert service.sign_out(SUB, "private-jti-trickle", NOW + 300, [APP]) == {
        "status": "unavailable"
    }
    # Cut off by the call's own limit, well before the 9 s join would have answered.
    assert time.monotonic() - started < 5.0
    assert rig.state.watermark(APP) == NOW


# -- 404: absence only when Synapse says the resource is missing --------------------------------


@pytest.mark.parametrize("operation", ["delete", "device", "pushers"])
@pytest.mark.parametrize("body", [{"errcode": "M_UNRECOGNIZED", "error": "Unrecognized"}, {}])
def test_an_unrecognised_or_empty_404_is_never_absence(rig, operation, body):
    rig.server.answers[operation] = (404, body)
    assert rig.sign_out() == {"status": "unavailable"}
    assert rig.state.watermark(APP) == NOW
    call = {
        "delete": lambda: rig.synapse.delete_device(USER, APP, timeout=1),
        "device": lambda: rig.synapse.device(USER, APP, timeout=1),
        "pushers": lambda: rig.synapse.pushers(USER, timeout=1),
    }[operation]
    with pytest.raises(EngineError, match="unrecognised 404"):
        call()


@pytest.mark.parametrize("timeout", [1.0, None])
def test_the_transport_reads_a_404_body_bounded_and_closes_it(monkeypatch, timeout):
    synapse = Synapse("http://synapse.test", "admin-secret-token", "tenant.test")
    closed = []

    class Error(urllib.error.HTTPError):
        def close(self):
            closed.append(self.code)
            super().close()

    def answering(body):
        def open_(request, timeout=None):
            raise Error(request.full_url, 404, "Not Found", {}, io.BytesIO(body))

        return open_

    def lookup(path):
        return synapse._request(
            "GET", path, ok=(200, 404), timeout=timeout, max_bytes=64 * 1024, decode_errors=True
        )

    monkeypatch.setattr(synapse._opener, "open", answering(json.dumps(NOT_FOUND).encode()))
    assert lookup("/x") == (404, NOT_FOUND)
    monkeypatch.setattr(synapse._opener, "open", answering(b"<html>not found</html>"))
    with pytest.raises(EngineError, match="unreadable"):
        lookup("/x")
    monkeypatch.setattr(synapse._opener, "open", answering(b" " * (64 * 1024 + 1)))
    with pytest.raises(EngineError, match="size limit"):
        lookup("/x")
    monkeypatch.setattr(synapse._opener, "open", answering(b""))
    assert lookup("/x") == (404, {})
    # A status the caller does not accept is still refused without reading its body.
    with pytest.raises(EngineError, match="answered 404"):
        synapse._request("GET", "/x", timeout=timeout)
    assert closed == [404] * 5
    monkeypatch.setattr(synapse._opener, "open", answering(json.dumps(NOT_FOUND).encode()))
    if timeout is not None:
        assert synapse.device(USER, APP, timeout=timeout) is None
        assert synapse.pushers(USER, timeout=timeout) is None
        assert synapse.delete_device(USER, APP, timeout=timeout) is None
        assert synapse.bound_user_strict(SUB, "oidc-realm", timeout=timeout) is None


# -- the account binding ------------------------------------------------------------------------


def test_a_matching_binding_is_checked_before_any_deletion(rig):
    assert rig.sign_out() == {"status": "done"}
    paths = [c.path for c in rig.calls]
    binding = f"/_synapse/admin/v1/auth_providers/oidc-realm/users/{SUB}"
    assert binding in paths
    assert paths.index(binding) < [c.operation for c in rig.calls].index("delete")


def test_a_subject_bound_to_another_account_is_refused_without_any_deletion(rig, caplog):
    rig.server.bound = "@11111111-2222-4333-8444-555555555555:tenant.test"
    assert rig.sign_out() == {"status": "unavailable"}
    assert remote(rig) == []
    assert rig.server.devices[USER] == {APP, NOTIFY, WEB}
    assert rig.state.watermark(APP) == NOW
    assert "exchange sign-out refused: mismatched account binding" in caplog.text


def test_no_binding_and_no_account_is_done(rig):
    rig.server.bound = None
    rig.server.accounts.clear()
    assert rig.sign_out() == {"status": "done"}
    # Read-only: without a binding nothing is deleted, only confirmed absent.
    assert [c.operation for c in remote(rig)] == ["device", "device", "pushers"]


@pytest.mark.parametrize(
    "error", [EngineError("synapse answered 500"), SynapseUnavailableError("synapse refused")]
)
def test_a_failed_binding_lookup_is_unavailable_without_any_deletion(rig, error):
    rig.server.fail["other"] = error
    assert rig.sign_out() == {"status": "unavailable"}
    assert remote(rig) == []
    assert rig.state.watermark(APP) == NOW


# -- durable ordering -----------------------------------------------------------------------------


def test_a_failed_jti_write_keeps_the_cutoff_and_the_same_request_retries(rig, monkeypatch):
    real, failing = state_module._write_durable, [True]

    def write(path, value, **hook):
        if failing[0] and path.name == "jti.json":
            raise OSError(errno.ENOSPC, "No space left on device")
        real(path, value, **hook)

    monkeypatch.setattr("tenant_agent.state._write_durable", write)
    request = {"sub": SUB, "jti": "private-jti-retry", "exp": NOW + 300, "device_ids": [APP]}
    assert rig.service.sign_out(**request) == {"status": "unavailable"}
    assert rig.calls == []
    failing[0] = False
    reopened = Exchange(State(rig.config.state_dir), rig.synapse, rig.signer, "test-ledger")
    # The cutoff landed: a token issued before it is refused after a restart ...
    assert reopened.admit(
        sub=SUB, jti="private-jti-earlier", exp=NOW + 300, iat=NOW, device_id=APP
    ) == {"status": "signed-out", "watermark": NOW}
    # ... and the `jti` did not, so the client's retry of the same request completes.
    assert reopened.sign_out(**request) == {"status": "done"}
    assert reopened.sign_out(**request) == {"status": "replayed"}


def test_a_replayed_cutoff_writes_nothing(rig):
    assert rig.state.record_sign_out_cutoff("private-jti-x", NOW + 300, [APP], now=NOW)
    exchange_dir = rig.config.state_dir / "exchange"
    before = {name: (exchange_dir / name).read_bytes() for name in ("jti.json", "watermarks.json")}
    later = NOW + 10
    assert not rig.state.record_sign_out_cutoff("private-jti-x", NOW + 300, [NOTIFY], now=later)
    assert before == {name: (exchange_dir / name).read_bytes() for name in before}
    with pytest.raises(ValueError):
        rig.state.record_sign_out_cutoff("private-jti-y", NOW + 300, [], now=NOW)
    with pytest.raises(ValueError):
        rig.state.record_sign_out_cutoff("private-jti-y", NOW + 300, [WEB], now=NOW)


def test_a_directory_sync_io_error_is_unavailable_and_calls_no_synapse(rig, monkeypatch):
    real, failing = os.fsync, [True]

    def fsync(fd):
        if failing[0] and stat.S_ISDIR(os.fstat(fd).st_mode):
            raise OSError(errno.EIO, "I/O error")
        return real(fd)

    monkeypatch.setattr(os, "fsync", fsync)
    request = {"sub": SUB, "jti": "private-jti-eio", "exp": NOW + 300, "device_ids": [APP]}
    assert rig.service.sign_out(**request) == {"status": "unavailable"}
    assert rig.calls == []
    failing[0] = False
    assert rig.service.sign_out(**request) == {"status": "done"}


@pytest.mark.parametrize(
    "code, raised",
    [
        (errno.EINVAL, False),
        (errno.ENOTSUP, False),
        (errno.EOPNOTSUPP, False),
        (errno.EBADF, False),
        (errno.EROFS, False),
        (errno.EIO, True),
        (errno.ENOSPC, True),
    ],
)
def test_only_an_unsupported_directory_sync_is_ignored(tmp_path, monkeypatch, code, raised):
    monkeypatch.setattr(os, "fsync", Mock(side_effect=OSError(code, os.strerror(code))))
    if raised:
        with pytest.raises(OSError):
            state_module._fsync_directory(tmp_path)
    else:
        state_module._fsync_directory(tmp_path)


# -- the member gate's wait and the worker cap ----------------------------------------------------


def test_a_held_member_gate_is_answered_inside_the_deadline_without_writes(rig):
    rig.service.sign_out_deadline = 1.5  # scaled: 0.5 s before the answer margin
    gate, held, release = rig.state.member_gate(), threading.Event(), threading.Event()

    def sweep():
        with gate:
            held.set()
            release.wait(10)

    holder = threading.Thread(target=sweep)
    holder.start()
    held.wait(5)
    started = time.monotonic()
    try:
        answer = rig.sign_out()
        elapsed = time.monotonic() - started
    finally:
        release.set()
        holder.join()
    assert answer == {"status": "unavailable"}
    assert 0.4 <= elapsed < rig.service.sign_out_deadline
    assert rig.calls == [] and nothing_written(rig)


def test_a_gate_acquired_after_the_deadline_writes_nothing(rig, monkeypatch):
    clock = [0.0]
    monkeypatch.setattr("tenant_agent.exchange.monotonic", lambda: clock[0])
    monkeypatch.setattr("tenant_agent.state.monotonic", lambda: clock[0])
    gate = rig.state.member_gate()

    class Late:
        def acquire(self, timeout=-1):
            clock[0] = 100.0  # the wait took the whole budget
            return gate.acquire(timeout=1)

        def release(self):
            gate.release()

    monkeypatch.setattr(rig.state, "member_gate", Late)
    assert rig.sign_out() == {"status": "unavailable"}
    wait_for_workers()
    assert rig.calls == [] and nothing_written(rig)


def test_abandoned_workers_are_capped_and_the_cap_recovers(rig):
    service = Exchange(rig.state, rig.synapse, rig.signer, "test-ledger", max_sign_out_workers=2)
    service.sign_out_deadline = 1.5  # scaled: 0.5 s before the answer margin
    stall = threading.Event()

    def before(operation):
        if operation == "delete":
            stall.wait(30)

    rig.server.before = before
    try:
        for n in range(2):
            assert service.sign_out(SUB, f"private-jti-cap-{n}", NOW + 300, [APP]) == {
                "status": "unavailable"
            }
        assert len(sign_out_workers()) == 2
        made = len(rig.calls)
        jti_before = exchange_file(rig, "jti.json")
        assert service.sign_out(SUB, "private-jti-cap-2", NOW + 300, [APP]) == {
            "status": "unavailable"
        }
        # Refused before anything else: no new worker, no call, nothing written. Its `jti` is
        # not burnt, so the same request succeeds once the cap recovers.
        assert len(sign_out_workers()) == 2 and len(rig.calls) == made
        assert exchange_file(rig, "jti.json") == jti_before
    finally:
        stall.set()
    wait_for_workers()
    rig.server.before = None
    assert service.sign_out(SUB, "private-jti-cap-2", NOW + 300, [APP]) == {"status": "done"}


def test_a_worker_that_cannot_start_releases_its_slot(rig, monkeypatch):
    service = Exchange(rig.state, rig.synapse, rig.signer, "test-ledger", max_sign_out_workers=1)
    real_start, refused = threading.Thread.start, []

    def start(thread):
        if thread.name == "exchange-sign-out" and not refused:
            refused.append(thread)
            raise RuntimeError("can't start new thread")
        real_start(thread)

    monkeypatch.setattr(threading.Thread, "start", start)
    assert service.sign_out(SUB, "private-jti-start-0", NOW + 300, [APP]) == {
        "status": "unavailable"
    }
    assert len(refused) == 1 and remote(rig) == []
    # The only slot was given back: the next sign-out starts its worker and completes.
    assert service.sign_out(SUB, "private-jti-start-1", NOW + 300, [APP]) == {"status": "done"}


# -- the Synapse layer: pusher totals and reserved accounts --------------------------------------


@pytest.mark.parametrize("total", [1, True, "0", None, -1])
def test_a_pusher_total_that_contradicts_the_listing_is_unreadable(rig, total):
    rig.server.answers["pushers"] = {"pushers": [], "total": total}
    with pytest.raises(EngineError, match="unreadable"):
        rig.synapse.pushers(USER, timeout=1)
    assert rig.sign_out() == {"status": "unavailable"}


@pytest.mark.parametrize("localpart", ["kodera-agent", "kodera-rooms"])
def test_synapse_layer_never_names_a_reserved_account(rig, localpart):
    user = f"@{localpart}:tenant.test"
    for call in (
        lambda: rig.synapse.delete_device(user, APP, timeout=1),
        lambda: rig.synapse.device(user, APP, timeout=1),
        lambda: rig.synapse.pushers(user, timeout=1),
    ):
        with pytest.raises(ValueError, match="reserved"):
            call()
    assert rig.calls == []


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


def test_no_secret_reaches_the_agent_logs(rig, serving, caplog, capfd):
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
    # The deadline-exhausted path, with a worker left behind and then released.
    rig.server.fail, rig.server.keep_pushers = {}, False
    rig.server.devices[USER] = {APP, NOTIFY}
    stall = threading.Event()
    rig.server.before = lambda operation: stall.wait(10) if operation == "delete" else None
    rig.service.sign_out_deadline = 1.3
    try:
        assert rig.sign_out(jti="private-jti-leak-8") == {"status": "unavailable"}
    finally:
        stall.set()
    wait_for_workers()
    rig.server.before = None
    # A gate held past the deadline.
    with rig.state.member_gate():
        waiting = threading.Thread(target=lambda: rig.sign_out(jti="private-jti-leak-9"))
        waiting.start()
        waiting.join(5)
    # Through the socket handler, refused and served.
    assert rpc(rig, frame(jti="private-jti-leak-10", installation_id="installation-leak")) == {
        "status": "unavailable"
    }
    rig.server.devices[USER] = {APP, NOTIFY}
    assert rpc(rig, frame(jti="private-jti-leak-11")) == {"status": "done"}
    captured = caplog.text + "".join(capfd.readouterr())
    assert "exchange sign-out" in caplog.text
    assert "exchange sign-out unavailable: deadline exhausted" in caplog.text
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


# -- r3: the sign-out's binding lookup fails closed --------------------------------------------


@pytest.mark.parametrize(
    "answer",
    [
        (404, {"errcode": "M_UNRECOGNIZED", "error": "Unrecognized request"}),
        (404, {}),
        (404, []),
        (200, {"user": USER}),
        (200, []),
    ],
)
def test_an_inconclusive_binding_lookup_deletes_nothing(rig, caplog, answer):
    rig.server.bound = answer
    assert rig.sign_out() == {"status": "unavailable"}
    assert remote(rig) == []
    assert rig.server.devices[USER] == {APP, NOTIFY, WEB}
    assert rig.state.watermark(APP) == NOW
    assert "exchange sign-out unavailable: administrator call failed" in caplog.text


@pytest.mark.parametrize("providers", [[], ["oidc-realm", "oidc-other"]])
def test_no_single_sign_in_provider_deletes_nothing(rig, caplog, providers):
    rig.server.providers = providers
    assert rig.sign_out() == {"status": "unavailable"}
    assert remote(rig) == []
    assert rig.server.devices[USER] == {APP, NOTIFY, WEB}
    assert "exchange sign-out unavailable: no single sign-in provider" in caplog.text
    assert rig.synapse.sso_provider(timeout=1, fresh=True) is None
    with pytest.raises(EngineError, match="no single sign-in provider"):
        rig.synapse.bound_user_strict(SUB, "", timeout=1)
    # `admit`'s lookup keeps its contract: no provider, no binding.
    assert rig.synapse.bound_user(SUB) is None


def test_a_confirmed_missing_binding_with_nothing_left_is_done_without_any_deletion(rig):
    rig.server.bound = None
    rig.server.devices[USER] = {WEB}
    rig.server.pushers[USER] = [{"device_id": WEB, "pushkey": "web-push"}]
    assert rig.sign_out() == {"status": "done"}
    assert [c.operation for c in remote(rig)] == ["device", "device", "pushers"]
    assert rig.server.devices[USER] == {WEB}
    assert rig.state.watermark(APP) == NOW


@pytest.mark.parametrize("survivor", ["device", "pusher"])
def test_a_confirmed_missing_binding_of_a_listed_target_deletes_nothing(rig, caplog, survivor):
    """The account exists and still holds a listed device (or its pusher), but the subject's
    binding is gone: ownership is unproven, so nothing is deleted and nothing is `done`."""
    rig.server.bound = None
    if survivor == "pusher":
        rig.server.devices[USER] = {WEB}
    before = (set(rig.server.devices[USER]), list(rig.server.pushers[USER]))
    assert rig.sign_out() == {"status": "unavailable"}
    assert "delete" not in [c.operation for c in remote(rig)]
    assert (rig.server.devices[USER], rig.server.pushers[USER]) == before
    assert rig.state.watermark(APP) == NOW
    assert "exchange sign-out unavailable: a target remains without a binding" in caplog.text


def test_a_provider_added_after_a_warm_lookup_fails_closed(rig, caplog):
    assert rig.admit()["status"] == "ready"  # warms the provider cached for `admit`
    assert rig.synapse._sso_provider == "oidc-realm"
    rig.server.providers = ["oidc-realm", "oidc-other"]
    rig.calls.clear()
    assert rig.sign_out() == {"status": "unavailable"}
    assert remote(rig) == []
    assert not any("/auth_providers/" in c.path for c in rig.calls)
    assert rig.server.devices[USER] == {APP, NOTIFY, WEB}
    assert "exchange sign-out unavailable: no single sign-in provider" in caplog.text
    # The fresh read leaves `admit`'s cache alone.
    assert rig.synapse._sso_provider == "oidc-realm"


@pytest.mark.parametrize("providers", [["oidc-new"], [""]])
def test_each_sign_out_reads_the_provider_afresh(rig, providers):
    rig.synapse._sso_provider = "oidc-realm"
    rig.server.providers = providers
    answer = rig.sign_out()
    bindings = [c.path for c in rig.calls if "/auth_providers/" in c.path]
    if providers == [""]:
        assert answer == {"status": "unavailable"} and bindings == [] and remote(rig) == []
        assert rig.synapse.sso_provider(timeout=1, fresh=True) is None
    else:
        assert answer == {"status": "done"}
        assert bindings == [f"/_synapse/admin/v1/auth_providers/oidc-new/users/{SUB}"]
    # Neither read replaces the value cached for `admit`.
    assert rig.synapse._sso_provider == "oidc-realm"


def test_admit_keeps_reading_any_404_binding_answer_as_unbound(rig):
    rig.server.bound = (404, {"errcode": "M_UNRECOGNIZED"})
    assert rig.synapse.bound_user(SUB) is None
    with pytest.raises(EngineError, match="unrecognised 404"):
        rig.synapse.bound_user_strict(SUB, "oidc-realm", timeout=1)
    rig.server.bound = (404, NOT_FOUND)
    assert rig.synapse.bound_user_strict(SUB, "oidc-realm", timeout=1) is None
    rig.server.bound = (200, {"user_id": USER})
    assert rig.synapse.bound_user_strict(SUB, "oidc-realm", timeout=1) == USER


# -- r3: an accepted error status is status-only unless the caller decodes it -------------------


def _error_opener(synapse, monkeypatch, body, status=404):
    reads, closed = [], []

    class Body(io.BytesIO):
        def read(self, *args):
            reads.append(args)
            return super().read(*args)

        def read1(self, *args):
            reads.append(args)
            return super().read1(*args)

    class Error(urllib.error.HTTPError):
        def close(self):
            closed.append(self.code)
            super().close()

    def open_(request, timeout=None):
        raise Error(request.full_url, status, "Not Found", {}, Body(body))

    monkeypatch.setattr(synapse._opener, "open", open_)
    return reads, closed


@pytest.mark.parametrize("timeout", [None, 1.0])
def test_an_accepted_404_is_neither_waited_for_nor_decoded_by_default(monkeypatch, timeout):
    synapse = Synapse("http://synapse.test", "admin-secret-token", "tenant.test")
    reads, closed = _error_opener(synapse, monkeypatch, b"<html>a slow proxy page</html>")
    assert synapse._request("GET", "/x", ok=(200, 404), timeout=timeout) == (404, {})
    assert reads == [] and closed == [404]
    # The live callers keep their status-only 404, an HTML one included.
    assert synapse.resolve("channel") is None
    assert synapse.state("!room:tenant.test", "m.room.name") is None
    assert synapse.join("!room:tenant.test", USER) is False
    assert synapse.account(USER) is None
    assert synapse.set_deactivated(USER, True) is False
    synapse.erase(USER)
    synapse._sso_provider = "oidc-realm"
    assert synapse.bound_user(SUB) is None
    assert synapse.erasure_request("GET", "/x", ok=(200, 404), timeout=1.0) == (404, {})
    assert reads == []
    assert closed == [404] * 9


def test_the_sign_out_lookups_decode_their_404_and_refuse_an_html_one(monkeypatch):
    synapse = Synapse("http://synapse.test", "admin-secret-token", "tenant.test")
    reads, closed = _error_opener(synapse, monkeypatch, b"<html>not found</html>")
    for call in (
        lambda: synapse.bound_user_strict(SUB, "oidc-realm", timeout=1.0),
        lambda: synapse.delete_device(USER, APP, timeout=1.0),
        lambda: synapse.device(USER, APP, timeout=1.0),
        lambda: synapse.pushers(USER, timeout=1.0),
    ):
        with pytest.raises(EngineError, match="unreadable"):
            call()
    assert reads and closed == [404] * 4


# -- r3: the status whitelist holds for every answer ---------------------------------------------


@pytest.mark.parametrize(
    "lookup, timeout",
    [
        ("device", 1.0),
        ("pushers", 1.0),
        ("delete_device", 1.0),
        ("bound_user_strict", 1.0),
        ("sso_provider", 1.0),
        ("sso_provider", None),
        ("bound_user", None),
    ],
)
def test_an_unexpected_2xx_status_is_refused(monkeypatch, lookup, timeout):
    synapse = Synapse("http://synapse.test", "admin-secret-token", "tenant.test")
    if lookup == "bound_user":
        synapse._sso_provider = "oidc-realm"
    body = {
        "device_id": APP,
        "pushers": [],
        "total": 0,
        "user_id": USER,
        "flows": [{"type": "m.login.sso", "identity_providers": [{"id": "oidc-realm"}]}],
    }

    def open_(request, timeout=None):
        response = io.BytesIO(json.dumps(body).encode())
        response.status = 206
        return response

    monkeypatch.setattr(synapse._opener, "open", open_)
    arguments = {
        "device": (USER, APP),
        "delete_device": (USER, APP),
        "pushers": (USER,),
        "sso_provider": (),
        "bound_user_strict": (SUB, "oidc-realm"),
        "bound_user": (SUB,),
    }[lookup]
    timed = {} if lookup == "bound_user" else {"timeout": timeout}
    with pytest.raises(EngineError, match="answered 206"):
        getattr(synapse, lookup)(*arguments, **timed)


def test_a_partial_pusher_listing_is_never_confirmation(rig):
    rig.server.answers["pushers"] = (206, {"pushers": [], "total": 0})
    assert rig.sign_out() == {"status": "unavailable"}
    assert rig.state.watermark(APP) == NOW


# -- r3: one answer deadline over the local phase too ---------------------------------------------


def test_a_held_state_lock_is_answered_at_the_budget_without_writes_or_calls(rig):
    rig.service.sign_out_deadline = 1.10  # a 0.10 s budget once the answer margin is taken
    held, released = threading.Event(), threading.Event()

    def writer():
        with rig.state._lock:
            held.set()
            time.sleep(2.0)
        released.set()

    holder = threading.Thread(target=writer)
    holder.start()
    held.wait(5)
    started = time.monotonic()
    answer = rig.sign_out()
    elapsed = time.monotonic() - started
    answered_while_held = not released.is_set()
    # The worker stops waiting for the lock at the deadline too (it holds the member gate
    # meanwhile), long before the writer lets go.
    while sign_out_workers() and not released.is_set():
        time.sleep(0.01)
    worker_gone_while_held = not released.is_set()
    holder.join()
    wait_for_workers()
    assert answer == {"status": "unavailable"}
    assert answered_while_held and elapsed >= 0.09
    assert worker_gone_while_held
    # The worker gave up on the lock at the deadline: nothing published, nothing called.
    assert rig.calls == [] and nothing_written(rig)


@pytest.mark.parametrize(
    "late_during, published",
    [
        ("watermarks.json", ["watermarks.json"]),
        ("sign_out_inflight.json", ["watermarks.json", "sign_out_inflight.json"]),
        ("jti.json", ["watermarks.json", "sign_out_inflight.json", "jti.json"]),
    ],
)
def test_a_budget_spent_during_the_cutoff_publishes_and_calls_nothing_further(
    rig, monkeypatch, late_during, published
):
    clock = [0.0]
    monkeypatch.setattr("tenant_agent.exchange.monotonic", lambda: clock[0])
    monkeypatch.setattr("tenant_agent.state.monotonic", lambda: clock[0])
    real, order = state_module._write_durable, []

    def write(path, value, **hook):
        real(path, value, **hook)
        order.append(path.name)
        if path.name == late_during:
            clock[0] = 100.0

    monkeypatch.setattr("tenant_agent.state._write_durable", write)
    assert rig.sign_out() == {"status": "unavailable"}
    wait_for_workers()
    assert order == published
    assert rig.calls == []
    assert rig.state.watermark(APP) == NOW


def test_the_caller_cancels_its_worker_when_it_stops_waiting(rig, monkeypatch):
    """The worker's clock is frozen short of the deadline: only the caller's cancellation can
    stop it once the stalled deletion returns."""
    frozen = time.monotonic()

    def clock():
        return (
            frozen if threading.current_thread().name == "exchange-sign-out" else time.monotonic()
        )

    monkeypatch.setattr("tenant_agent.exchange.monotonic", clock)
    monkeypatch.setattr("tenant_agent.state.monotonic", clock)
    rig.service.sign_out_deadline = 1.3
    stall = threading.Event()
    rig.server.before = lambda operation: stall.wait(10) if operation == "delete" else None
    try:
        assert rig.sign_out() == {"status": "unavailable"}
    finally:
        stall.set()
    wait_for_workers()
    assert [c.operation for c in remote(rig)] == ["delete"]


def test_a_cancelled_or_expired_cutoff_writes_nothing(rig):
    cancelled = threading.Event()
    cancelled.set()
    with pytest.raises(CutoffDeadlineError):
        rig.state.record_sign_out_cutoff(
            "private-jti-c", NOW + 300, [APP], sub=SUB, now=NOW, cancelled=cancelled
        )
    with pytest.raises(CutoffDeadlineError):
        rig.state.record_sign_out_cutoff(
            "private-jti-c", NOW + 300, [APP], sub=SUB, now=NOW, deadline=time.monotonic() - 1
        )
    assert nothing_written(rig)


def test_a_listener_reload_shares_the_sign_out_worker_cap(rig, monkeypatch, tmp_path):
    monkeypatch.setattr(exchange_socket, "SIGN_OUT_MAX_WORKERS", 1)
    supervisor = SocketSupervisor(
        rig.state, rig.synapse, credentials=lambda _: os.geteuid(), frame_timeout=0.5
    )
    supervisor.reconcile(rig.config)
    stall = threading.Event()
    rig.server.before = lambda operation: stall.wait(30) if operation == "delete" else None
    try:
        first = supervisor._server.exchange
        first.sign_out_deadline = 1.5
        assert first.sign_out(SUB, "private-jti-reload-0", NOW + 300, [APP]) == {
            "status": "unavailable"
        }
        assert len(sign_out_workers()) == 1
        marker = tmp_path / "marker-reloaded"
        marker.write_text("test-ledger")
        supervisor.reconcile(dataclasses.replace(rig.config, exchange_ledger_marker=marker))
        second = supervisor._server.exchange
        assert second is not first
        made = len(rig.calls)
        # The stalled worker of the first listener still counts against the second.
        assert second.sign_out(SUB, "private-jti-reload-1", NOW + 300, [APP]) == {
            "status": "unavailable"
        }
        assert len(sign_out_workers()) == 1 and len(rig.calls) == made
        stall.set()
        wait_for_workers()
        rig.server.before = None
        assert second.sign_out(SUB, "private-jti-reload-1", NOW + 300, [APP]) == {"status": "done"}
    finally:
        stall.set()
        supervisor.stop()


# -- r3: a cutoff interrupted after its `jti` landed resumes --------------------------------------


def _fail_jti_directory_sync(monkeypatch, failing):
    real_write, real_sync = state_module._write_durable, state_module._fsync_directory

    def write(path, value, **hook):
        if failing[0] and path.name == "jti.json":

            def sync(directory):
                raise OSError(errno.EIO, "I/O error")

            monkeypatch.setattr(state_module, "_fsync_directory", sync)
            try:
                real_write(path, value, **hook)
            finally:
                monkeypatch.setattr(state_module, "_fsync_directory", real_sync)
        else:
            real_write(path, value, **hook)

    monkeypatch.setattr("tenant_agent.state._write_durable", write)


def test_an_io_error_after_the_jti_rename_resumes_on_an_identical_retry(rig, monkeypatch):
    failing = [True]
    _fail_jti_directory_sync(monkeypatch, failing)
    request = {"sub": SUB, "jti": "private-jti-torn", "exp": NOW + 300, "device_ids": [APP]}
    assert rig.service.sign_out(**request) == {"status": "unavailable"}
    assert rig.calls == []
    # The rename happened: the `jti` is in place, the request is in flight, the cutoff durable.
    key = state_module._jti_key("private-jti-torn")
    assert key in exchange_file(rig, "jti.json")
    assert exchange_file(rig, "sign_out_inflight.json")[key]["devices"] == [APP]
    assert set(exchange_file(rig, "jti.json").values()) == {float(NOW + 360)}
    failing[0] = False
    reopened = Exchange(State(rig.config.state_dir), rig.synapse, rig.signer, "test-ledger")
    # `admit` is barred by the landed `jti` ...
    assert reopened.admit(
        sub=SUB, jti="private-jti-torn", exp=NOW + 300, iat=NOW + 100, device_id=APP
    ) == {"status": "replayed"}
    # ... a different request under the same `jti` is a replay ...
    assert reopened.sign_out(**(request | {"device_ids": [NOTIFY]})) == {"status": "replayed"}
    assert reopened.sign_out(**(request | {"device_ids": [APP, NOTIFY]})) == {"status": "replayed"}
    assert rig.calls == []
    # ... and the identical retry completes, once.
    assert reopened.sign_out(**request) == {"status": "done"}
    assert APP not in rig.server.devices[USER]
    assert exchange_file(rig, "sign_out_inflight.json") == {}
    assert reopened.sign_out(**request) == {"status": "replayed"}


def test_a_failed_resume_stays_resumable(rig, monkeypatch):
    failing = [True]
    _fail_jti_directory_sync(monkeypatch, failing)
    request = {"sub": SUB, "jti": "private-jti-torn-2", "exp": NOW + 300, "device_ids": [APP]}
    assert rig.service.sign_out(**request) == {"status": "unavailable"}
    failing[0] = False
    real_sync = state_module._fsync_directory
    monkeypatch.setattr(
        state_module, "_fsync_directory", Mock(side_effect=OSError(errno.EIO, "I/O error"))
    )
    # The resume fails too (its directory syncs): still in flight, still resumable.
    assert rig.service.sign_out(**request) == {"status": "unavailable"}
    assert rig.calls == []
    assert state_module._jti_key("private-jti-torn-2") in exchange_file(
        rig, "sign_out_inflight.json"
    )
    monkeypatch.setattr(state_module, "_fsync_directory", real_sync)
    assert rig.service.sign_out(**request) == {"status": "done"}


# -- r3b: an in-flight record reserves its `jti`, and every interruption stays resumable ---------


def _exchange_syncs_fail_from(monkeypatch, rig, first):
    """Every sync of the `exchange/` directory from the `first`-th on (1-based, counted from now)
    raises `EIO` while `failing[0]`: a fresh sign-out syncs it after its watermarks (1), its
    in-flight record (2), its `jti` (3) and the record's removal (4)."""
    real_sync, count, failing = state_module._fsync_directory, [0], [True]
    exchange_dir = rig.config.state_dir / "exchange"

    def sync(directory):
        if Path(directory) == exchange_dir:
            count[0] += 1
            if failing[0] and count[0] >= first:
                raise OSError(errno.EIO, "I/O error")
        real_sync(directory)

    monkeypatch.setattr(state_module, "_fsync_directory", sync)
    return count, failing


def test_an_in_flight_sign_out_reserves_its_jti_before_jti_json_lands(rig, monkeypatch):
    real, failing = state_module._write_durable, [True]

    def write(path, value, **hook):
        if failing[0] and path.name == "jti.json":
            raise OSError(errno.EIO, "I/O error")
        real(path, value, **hook)

    monkeypatch.setattr("tenant_agent.state._write_durable", write)
    request = {"sub": SUB, "jti": "private-jti-pending", "exp": NOW + 300, "device_ids": [APP]}
    assert rig.service.sign_out(**request) == {"status": "unavailable"}
    key = state_module._jti_key("private-jti-pending")
    assert exchange_file(rig, "jti.json") is None
    intent = (rig.config.state_dir / "exchange" / "sign_out_inflight.json").read_bytes()
    assert key in json.loads(intent)
    failing[0] = False
    reopened = Exchange(State(rig.config.state_dir), rig.synapse, rig.signer, "test-ledger")
    # `admit` cannot take the `jti` the pending sign-out holds ...
    assert reopened.admit(
        sub=SUB, jti="private-jti-pending", exp=NOW + 300, iat=NOW + 100, device_id=NOTIFY
    ) == {"status": "replayed"}
    assert exchange_file(rig, "jti.json") is None
    # ... a sign-out naming other devices cannot overwrite the pending record ...
    assert reopened.sign_out(**(request | {"device_ids": [NOTIFY]})) == {"status": "replayed"}
    assert reopened.sign_out(**(request | {"sub": "another-sub"})) == {"status": "unavailable"}
    assert (rig.config.state_dir / "exchange" / "sign_out_inflight.json").read_bytes() == intent
    assert rig.calls == []
    # ... and the identical sign-out completes it, once.
    assert reopened.sign_out(**request) == {"status": "done"}
    assert key in exchange_file(rig, "jti.json")
    assert exchange_file(rig, "sign_out_inflight.json") == {}
    assert reopened.sign_out(**request) == {"status": "replayed"}


@pytest.mark.parametrize(
    "content",
    [
        b"[]",
        b'"text"',
        b"{",
        b'{"k": 1}',
        b'{"k": {"sub": "x"}}',
        b'{"k": {"sub": "x", "devices": "KDR", "exp": 1e12}}',
        b'{"k": {"sub": "x", "devices": [1], "exp": 1e12}}',
        b'{"k": {"sub": "x", "devices": [], "exp": "later"}}',
        b'{"k": {"sub": "x", "devices": [], "exp": true}}',
        b'{"k": {"sub": "x", "devices": [], "exp": NaN}}',
    ],
)
def test_an_unreadable_in_flight_record_is_read_as_none(rig, content):
    exchange_dir = rig.config.state_dir / "exchange"
    (exchange_dir / "sign_out_inflight.json").write_bytes(content)
    assert rig.sign_out() == {"status": "done"}
    assert exchange_file(rig, "sign_out_inflight.json") == {}
    assert rig.admit(iat=NOW + 31)["status"] == "ready"


@pytest.mark.parametrize(
    "bad_exp",
    [
        "9" * 309,
        "1" + "0" * 401,
        "1" + "0" * 4301,
    ],
)
def test_an_overflowing_in_flight_expiry_leaves_valid_reservations_intact(rig, bad_exp):
    exchange_dir = rig.config.state_dir / "exchange"
    reserved_key = state_module._jti_key("reserved-valid-jti")
    payload = (
        f'{{"overflow-jti": {{"sub": "x", "devices": [], "exp": {bad_exp}}}, '
        f'"{reserved_key}": {{"sub": "{SUB}", "devices": ["{APP}"], "exp": {NOW + 600}}}}}'
    ).encode()
    (exchange_dir / "sign_out_inflight.json").write_bytes(payload)
    assert rig.admit(
        sub=SUB, jti="reserved-valid-jti", exp=NOW + 300, iat=NOW + 100, device_id=APP
    ) == {"status": "replayed"}
    assert rig.admit(jti="fresh-after-overflow", iat=NOW + 31)["status"] == "ready"
    assert rig.sign_out(jti="sign-out-after-overflow") == {"status": "done"}
    assert reserved_key in exchange_file(rig, "sign_out_inflight.json")


@pytest.mark.parametrize(
    "cancelled_at, landed",
    [
        (1, set()),  # the watermarks' temporary file
        (2, {"watermarks.json"}),  # the in-flight record's
        (3, {"watermarks.json", "sign_out_inflight.json"}),  # the `jti`'s
        (4, {"watermarks.json", "sign_out_inflight.json", "jti.json"}),  # the removal's
    ],
)
def test_a_cancellation_during_a_stalled_fsync_renames_nothing(
    rig, monkeypatch, cancelled_at, landed
):
    """The caller stops waiting while the worker's `fsync` of a temporary file stalls: once it
    returns, the file is dropped, never renamed, and the cutoff stays resumable."""
    real_fsync, files, cancelled = os.fsync, [0], threading.Event()

    def fsync(fd):
        if stat.S_ISREG(os.fstat(fd).st_mode):
            files[0] += 1
            if files[0] == cancelled_at:
                cancelled.set()
        return real_fsync(fd)

    monkeypatch.setattr(os, "fsync", fsync)
    exchange_dir = rig.config.state_dir / "exchange"
    before = {name: exchange_file(rig, name) for name in EXCHANGE_FILES}
    with pytest.raises(CutoffDeadlineError):
        rig.state.record_sign_out_cutoff(
            "private-jti-stall", NOW + 300, [APP], sub=SUB, now=NOW, cancelled=cancelled
        )
    monkeypatch.setattr(os, "fsync", real_fsync)
    assert {n for n in EXCHANGE_FILES if exchange_file(rig, n) != before[n]} == landed
    assert not [path.name for path in exchange_dir.iterdir() if path.name.endswith(".tmp")]
    key = state_module._jti_key("private-jti-stall")
    if cancelled_at >= 3:
        # In flight: `admit` and a different request are refused, the identical one resumes.
        assert key in exchange_file(rig, "sign_out_inflight.json")
        assert not rig.state.consume_jti("private-jti-stall", NOW + 300, now=NOW)
        assert not rig.state.record_sign_out_cutoff(
            "private-jti-stall", NOW + 300, [NOTIFY], sub=SUB, now=NOW
        )
    assert rig.state.record_sign_out_cutoff("private-jti-stall", NOW + 300, [APP], sub=SUB, now=NOW)
    assert key in exchange_file(rig, "jti.json")
    assert exchange_file(rig, "sign_out_inflight.json") == {}
    assert not rig.state.record_sign_out_cutoff(
        "private-jti-stall", NOW + 300, [APP], sub=SUB, now=NOW
    )


def test_an_io_error_after_the_in_flight_record_is_removed_keeps_it(rig, monkeypatch):
    """`EIO` on the fourth directory sync, after the removal's rename (the write-back's own sync
    fails too): the record is put back, so nothing is burnt."""
    count, failing = _exchange_syncs_fail_from(monkeypatch, rig, 4)
    request = {"sub": SUB, "jti": "private-jti-clear", "exp": NOW + 300, "device_ids": [APP]}
    assert rig.service.sign_out(**request) == {"status": "unavailable"}
    assert rig.calls == [] and count[0] == 5
    key = state_module._jti_key("private-jti-clear")
    assert key in exchange_file(rig, "jti.json")
    assert exchange_file(rig, "sign_out_inflight.json")[key]["devices"] == [APP]
    failing[0] = False
    reopened = Exchange(State(rig.config.state_dir), rig.synapse, rig.signer, "test-ledger")
    assert reopened.admit(
        sub=SUB, jti="private-jti-clear", exp=NOW + 300, iat=NOW + 100, device_id=APP
    ) == {"status": "replayed"}
    assert reopened.sign_out(**(request | {"device_ids": [NOTIFY]})) == {"status": "replayed"}
    assert rig.calls == []
    assert reopened.sign_out(**request) == {"status": "done"}
    assert exchange_file(rig, "sign_out_inflight.json") == {}
    assert reopened.sign_out(**request) == {"status": "replayed"}


def test_a_caller_timeout_during_the_fourth_directory_sync_restores_the_intent(rig, monkeypatch):
    """If the caller hits its deadline while the fourth directory sync stalls and that sync later
    succeeds, the worker restores the saved intent before releasing the lock."""
    real_sync, count = state_module._fsync_directory, [0]
    exchange_dir = rig.config.state_dir / "exchange"
    reached, release = threading.Event(), threading.Event()

    def sync(directory):
        if Path(directory) == exchange_dir:
            count[0] += 1
            if count[0] == 4:
                reached.set()
                assert release.wait(10)
        real_sync(directory)

    monkeypatch.setattr(state_module, "_fsync_directory", sync)
    rig.service.admin_call_timeout, rig.service.sign_out_deadline = 1.0, 2.0
    request = {"sub": SUB, "jti": "private-jti-late-sync", "exp": NOW + 300, "device_ids": [APP]}
    try:
        assert rig.service.sign_out(**request) == {"status": "unavailable"}
        assert reached.is_set()
    finally:
        release.set()
        wait_for_workers()
        monkeypatch.setattr(state_module, "_fsync_directory", real_sync)
    assert rig.calls == [] and count[0] == 5
    key = state_module._jti_key("private-jti-late-sync")
    assert key in exchange_file(rig, "jti.json")
    assert exchange_file(rig, "sign_out_inflight.json")[key]["devices"] == [APP]
    rig.service.admin_call_timeout, rig.service.sign_out_deadline = 10.0, 20.0
    assert rig.service.sign_out(**request) == {"status": "done"}
    assert len(rig.calls) > 0
    assert exchange_file(rig, "sign_out_inflight.json") == {}
    assert rig.service.sign_out(**request) == {"status": "replayed"}


def test_an_io_error_on_a_resumes_last_sync_keeps_it_resumable(rig, monkeypatch):
    request = {"sub": SUB, "jti": "private-jti-resume", "exp": NOW + 300, "device_ids": [APP]}
    count, failing = _exchange_syncs_fail_from(monkeypatch, rig, 3)  # the `jti`'s
    assert rig.service.sign_out(**request) == {"status": "unavailable"}
    # A resume syncs after its watermarks (1), for the landed `jti` (2), after the removal (3).
    count[0] = 0
    assert rig.service.sign_out(**request) == {"status": "unavailable"}
    assert rig.calls == [] and count[0] == 4
    key = state_module._jti_key("private-jti-resume")
    assert key in exchange_file(rig, "sign_out_inflight.json")
    failing[0] = False
    assert rig.service.sign_out(**request) == {"status": "done"}
    assert rig.service.sign_out(**request) == {"status": "replayed"}


def test_a_directory_that_cannot_be_opened_for_sync_fails_closed(rig, monkeypatch):
    real_open = os.open

    def open_(path, flags, *args, **kwargs):
        if os.path.isdir(path):
            raise OSError(errno.EACCES, "Permission denied")
        return real_open(path, flags, *args, **kwargs)

    monkeypatch.setattr(os, "open", open_)
    with pytest.raises(OSError):
        state_module._fsync_directory(rig.config.state_dir)
    request = {"sub": SUB, "jti": "private-jti-eacces", "exp": NOW + 300, "device_ids": [APP]}
    assert rig.service.sign_out(**request) == {"status": "unavailable"}
    assert rig.calls == []
    monkeypatch.setattr(os, "open", real_open)
    assert rig.service.sign_out(**request) == {"status": "done"}


# -- r3: an absolute call deadline on a real connection ------------------------------------------


def _self_signed(tmp_path):
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "127.0.0.1")])
    now = datetime.datetime.now(datetime.UTC)
    cert = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(minutes=5))
        .not_valid_after(now + datetime.timedelta(days=1))
        .add_extension(
            x509.SubjectAlternativeName([x509.IPAddress(ipaddress.ip_address("127.0.0.1"))]),
            critical=False,
        )
        .add_extension(x509.BasicConstraints(ca=True, path_length=None), critical=True)
        .add_extension(x509.SubjectKeyIdentifier.from_public_key(key.public_key()), critical=False)
        .add_extension(
            x509.AuthorityKeyIdentifier.from_issuer_public_key(key.public_key()), critical=False
        )
        .sign(key, hashes.SHA256())
    )
    cert_pem = cert.public_bytes(serialization.Encoding.PEM)
    (tmp_path / "tls.crt").write_bytes(cert_pem)
    (tmp_path / "tls.key").write_bytes(
        key.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        )
    )
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(tmp_path / "tls.crt", tmp_path / "tls.key")
    return context, cert_pem.decode()


# The receive that the deadline bounds times out, or the next one is refused before it starts.
CUT_OFF = "timed out|time limit"


@pytest.fixture
def raw_homeserver():
    """A loopback homeserver writing raw HTTP, so a test can trickle any part of an answer:
    `answer(conn, method, path)` is set per test. `seen` records each request line."""
    stop = threading.Event()
    listener = socket.socket()
    listener.bind(("127.0.0.1", 0))
    listener.listen(16)
    listener.settimeout(0.05)
    port = listener.getsockname()[1]
    home = SimpleNamespace(port=port, url=f"http://127.0.0.1:{port}", seen=[], tls=None)

    def trickle(conn, payload, interval=0.05):
        for index in range(len(payload)):
            if stop.is_set():
                return
            conn.sendall(payload[index : index + 1])
            stop.wait(interval)

    def answer_json(conn, status, body):
        encoded = json.dumps(body).encode()
        conn.sendall(
            f"HTTP/1.1 {status} X\r\nContent-Type: application/json\r\n"
            f"Content-Length: {len(encoded)}\r\nConnection: close\r\n\r\n".encode()
            + encoded
        )

    home.trickle, home.answer_json, home.stop = trickle, answer_json, stop

    def handle(conn):
        try:
            conn.settimeout(5)
            if home.tls is not None:
                conn = home.tls.wrap_socket(conn, server_side=True)
            data = b""
            while b"\r\n\r\n" not in data:
                chunk = conn.recv(4096)
                if not chunk:
                    return
                data += chunk
            method, path, _ = data.split(b"\r\n", 1)[0].decode().split(" ", 2)
            home.seen.append((method, path))
            home.answer(conn, method, path)
        except (OSError, ssl.SSLError):
            pass
        finally:
            conn.close()

    def serve():
        while not stop.is_set():
            try:
                conn, _ = listener.accept()
            except OSError:
                continue
            threading.Thread(target=handle, args=(conn,), daemon=True).start()

    server = threading.Thread(target=serve, daemon=True)
    server.start()
    try:
        yield home
    finally:
        stop.set()
        server.join(5)
        listener.close()


def test_a_trickled_status_line_and_headers_are_cut_at_the_call_limit(raw_homeserver):
    raw_homeserver.answer = lambda conn, method, path: raw_homeserver.trickle(
        conn, b"HTTP/1.1 200 OK\r\nX-Padding: " + b"a" * 400 + b"\r\n\r\n"
    )
    synapse = Synapse(raw_homeserver.url, "admin-secret-token", "tenant.test")
    started = time.monotonic()
    with pytest.raises(SynapseUnavailableError, match=CUT_OFF):
        synapse.pushers(USER, timeout=0.3)
    assert time.monotonic() - started < 5.0


def test_trickled_chunk_framing_is_cut_at_the_call_limit(raw_homeserver):
    def answer(conn, method, path):
        conn.sendall(
            b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
            b"Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
        )
        # Each byte of the chunk-size line (an extension) arrives well inside any receive timeout.
        raw_homeserver.trickle(conn, b"2;" + b"x" * 400 + b"\r\n{}\r\n0\r\n\r\n")

    raw_homeserver.answer = answer
    synapse = Synapse(raw_homeserver.url, "admin-secret-token", "tenant.test")
    started = time.monotonic()
    with pytest.raises(SynapseUnavailableError, match=CUT_OFF):
        synapse.pushers(USER, timeout=0.3)
    assert time.monotonic() - started < 5.0


def test_a_prompt_chunked_answer_is_read_whole(raw_homeserver):
    def answer(conn, method, path):
        conn.sendall(
            b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
            b"Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
            b"10\r\n" + b'{"pushers": [], ' + b"\r\n0d\r\n" + b'"total": 0}  ' + b"\r\n0\r\n\r\n"
        )

    raw_homeserver.answer = answer
    synapse = Synapse(raw_homeserver.url, "admin-secret-token", "tenant.test")
    assert synapse.pushers(USER, timeout=2.0) == []


def test_tls_handshake_headers_and_body_share_the_call_limit(raw_homeserver, tmp_path):
    raw_homeserver.tls, trusted = _self_signed(tmp_path)

    def answer(conn, method, path):
        if path.endswith("/pushers"):
            raw_homeserver.answer_json(conn, 200, {"pushers": [], "total": 0})
        else:
            raw_homeserver.trickle(conn, b"HTTP/1.1 200 OK\r\nX-Padding: " + b"a" * 400)

    raw_homeserver.answer = answer
    synapse = Synapse(
        f"https://127.0.0.1:{raw_homeserver.port}", "admin-secret-token", "tenant.test"
    )
    [handler] = [h for h in synapse._opener.handlers if isinstance(h, _HTTPSHandler)]
    handler._context.load_verify_locations(cadata=trusted)
    assert synapse.pushers(USER, timeout=2.0) == []
    started = time.monotonic()
    with pytest.raises(SynapseUnavailableError, match=CUT_OFF):
        synapse.device(USER, APP, timeout=0.3)
    assert time.monotonic() - started < 5.0


@pytest.fixture
def stalled_resolver(monkeypatch):
    """Name resolution that answers loopback only once released, counting what it resolved."""
    real, release, resolved = socket.getaddrinfo, threading.Event(), []

    def getaddrinfo(host, port, *args):
        if host != "127.0.0.1":
            release.wait(10)
        resolved.append(host)
        return real("127.0.0.1", port, *args)

    monkeypatch.setattr("tenant_agent.synapse._getaddrinfo", getaddrinfo)
    yield SimpleNamespace(release=release, resolved=resolved)
    release.set()


def test_a_late_name_resolution_never_sends_the_deletion(raw_homeserver, stalled_resolver):
    raw_homeserver.answer = lambda conn, method, path: raw_homeserver.answer_json(conn, 200, {})
    synapse = Synapse(
        f"http://homeserver.test:{raw_homeserver.port}", "admin-secret-token", "tenant.test"
    )
    started = time.monotonic()
    with pytest.raises(SynapseUnavailableError, match="time limit"):
        synapse.delete_device(USER, APP, timeout=0.3)
    assert time.monotonic() - started < 5.0
    cancelled = threading.Event()
    threading.Timer(0.1, cancelled.set).start()
    started = time.monotonic()
    with pytest.raises(SynapseUnavailableError, match="cancelled"):
        synapse.delete_device(USER, APP, timeout=8.0, cancelled=cancelled)
    assert time.monotonic() - started < 5.0
    stalled_resolver.release.set()
    stop = time.monotonic() + 5
    while len(stalled_resolver.resolved) < 2 and time.monotonic() < stop:
        time.sleep(0.01)
    time.sleep(0.2)
    assert len(stalled_resolver.resolved) == 2
    assert raw_homeserver.seen == []


def test_a_sign_out_stalled_in_name_resolution_sends_no_late_deletion(
    rig, raw_homeserver, stalled_resolver, monkeypatch
):
    def answer(conn, method, path):
        if path == "/_matrix/client/v3/login":
            flows = [{"type": "m.login.sso", "identity_providers": [{"id": "oidc-realm"}]}]
            return raw_homeserver.answer_json(conn, 200, {"flows": flows})
        if "/auth_providers/" in path:
            return raw_homeserver.answer_json(conn, 200, {"user_id": USER})
        return raw_homeserver.answer_json(conn, 200, {})

    raw_homeserver.answer = answer
    lookups, stalling = [], synapse_module._getaddrinfo

    def third_lookup_stalls(host, port, *args):
        lookups.append(host)
        if len(lookups) == 3:  # the deletion's lookup, after the login and binding lookups
            return stalling(host, port, *args)
        return socket.getaddrinfo("127.0.0.1", port, *args)

    monkeypatch.setattr("tenant_agent.synapse._getaddrinfo", third_lookup_stalls)
    synapse = Synapse(
        f"http://homeserver.test:{raw_homeserver.port}", "admin-secret-token", "tenant.test"
    )
    service = Exchange(rig.state, synapse, rig.signer, "test-ledger")
    service.admin_call_timeout, service.sign_out_deadline = 0.3, 10.0
    started = time.monotonic()
    assert service.sign_out(SUB, "private-jti-dns", NOW + 300, [APP]) == {"status": "unavailable"}
    # Cut at the deletion's own call limit, well before the 9 s join would have answered.
    assert time.monotonic() - started < 5.0
    stalled_resolver.release.set()
    wait_for_workers()
    stop = time.monotonic() + 5
    while len(stalled_resolver.resolved) < 1 and time.monotonic() < stop:
        time.sleep(0.01)
    time.sleep(0.2)
    assert [method for method, _ in raw_homeserver.seen] == ["GET", "GET"]
    assert rig.state.watermark(APP) == NOW
