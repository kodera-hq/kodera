"""M3 end to end over real sockets: an HTTP client, `make_server`, `AgentClient` on the tenant
agent's own AF_UNIX transport, and `SynapseLogin` against a loopback Synapse fake."""

import base64
import json
import logging
import os
import shutil
import socket
import struct
import tempfile
import threading
import time
from contextlib import contextmanager
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import Mock

import pytest

import matrix_session.__main__ as entrypoint
from matrix_session.agent_client import MAX_PAYLOAD, AgentClient
from matrix_session.config import Config
from matrix_session.device import device_id
from matrix_session.id_token import VerifiedIdToken
from matrix_session.limits import Limits
from matrix_session.problems import ProblemError
from matrix_session.server import PATH, make_server
from matrix_session.synapse_login import LOGIN_PATH, LOGIN_TIMEOUT_S, SynapseLogin
from tenant_agent.exchange import _ENVELOPES
from tenant_agent.exchange_socket import _Server

HOST = "tenant.example"
ISSUER = "https://id.example/realms/example"
SUB = "00000000-0000-4000-8000-000000000001"
USER = f"@{SUB}:{HOST}"
JTI = "jti-MARKER-4c1d"
IAT, EXP = 1_000_000, 1_000_300
BEARER = "bearer-MARKER-9e2b"
ASSERTION = "assertionMARKERhdr.assertionMARKERpay.assertionMARKERsig"
ACCESS = "access-MARKER-7f3a"
REFRESH = "refresh-MARKER-2d8c"
UPSTREAM_SECRET = "upstream-MARKER-body-5a5a"
INSTALL = base64.urlsafe_b64encode(b"example-installation").decode().rstrip("=")
APP = device_id(HOST, ISSUER, SUB, INSTALL, "app")
NOTIFICATIONS = device_id(HOST, ISSUER, SUB, INSTALL, "notifications")
CLAIMS = VerifiedIdToken(ISSUER, SUB, "kodera-ios", JTI, IAT, EXP)
READY = {"status": "ready", "user_id": USER, "assertion": ASSERTION}
SESSION = {
    "user_id": USER,
    "device_id": APP,
    "access_token": ACCESS,
    "refresh_token": REFRESH,
    "expires_in_ms": 300000,
    "home_server": HOST,
}


# ---------------------------------------------------------------- the tenant agent ----


class FakeExchange:
    """Stands in for `tenant_agent.exchange.Exchange` behind the agent's real socket server."""

    enabled = True

    def __init__(self):
        self.requests = []
        self.answers = {"admit": READY, "sign_out": {"status": "done"}}

    def dispatch(self, request):
        self.requests.append(request)
        return self.answers[request["op"]]


@pytest.fixture
def socket_dir():
    # sun_path is short: a pytest tmp_path can exceed it on macOS.
    path = Path(tempfile.mkdtemp(prefix="ms", dir="/tmp"))
    try:
        yield path
    finally:
        shutil.rmtree(path)


@contextmanager
def agent_socket(path, exchange):
    uid = os.geteuid()
    server = _Server(Path(path), exchange, uid, lambda peer: uid, 2.0)
    server.server_bind()
    server.server_activate()
    thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.02})
    thread.start()
    try:
        yield exchange
    finally:
        server.shutdown()
        server.server_close()
        thread.join()


@contextmanager
def raw_agent(path, behave):
    """A misbehaving peer: `behave(connection)` writes whatever it likes, then the socket closes."""
    listener = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    listener.bind(str(path))
    listener.listen(8)
    listener.settimeout(0.05)
    stop = threading.Event()
    received = []

    def serve():
        while not stop.is_set():
            try:
                peer, _ = listener.accept()
            except TimeoutError:
                continue
            with peer:
                peer.settimeout(2)
                size = struct.unpack("!I", peer.recv(4, socket.MSG_WAITALL))[0]
                received.append(json.loads(peer.recv(size, socket.MSG_WAITALL)))
                behave(peer)

    thread = threading.Thread(target=serve)
    thread.start()
    try:
        yield received
    finally:
        stop.set()
        thread.join()
        listener.close()


# ---------------------------------------------------------------------- Synapse ----


class FakeSynapse:
    def __init__(self):
        self.requests = []
        self.release = threading.Event()
        self.respond = lambda request: (200, {}, json.dumps(SESSION).encode())

    @contextmanager
    def listen(self):
        fake = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):  # noqa: N802
                body = self.rfile.read(int(self.headers["Content-Length"]))
                request = {
                    "method": "POST",
                    "path": self.path,
                    "headers": [(name.lower(), value) for name, value in self.headers.items()],
                    "body": json.loads(body),
                }
                fake.requests.append(request)
                answer = fake.respond(request)
                if callable(answer):
                    answer(self)
                    return
                status, headers, data = answer
                self.send_response(status)
                for name, value in {"Content-Length": str(len(data)), **headers}.items():
                    self.send_header(name, value)
                self.end_headers()
                self.wfile.write(data)

        class Quiet(ThreadingHTTPServer):
            def handle_error(self, request, client_address):
                pass  # A reply to a login the service abandoned meets a closed socket.

        server = Quiet(("127.0.0.1", 0), Handler)
        server.daemon_threads = True
        thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.02})
        thread.start()
        try:
            yield f"http://127.0.0.1:{server.server_port}"
        finally:
            self.release.set()
            server.shutdown()
            server.server_close()
            thread.join()


# ---------------------------------------------------------------------- service ----


@contextmanager
def service(path, synapse_url, *, edges=frozenset({"127.0.0.1"}), clock=None, **timeouts):
    agent = AgentClient(
        str(path),
        clock=clock or time.time,
        **{k: v for k, v in timeouts.items() if k == "answer_timeout_s"},
    )
    login = SynapseLogin(synapse_url, **{k: v for k, v in timeouts.items() if k == "timeout_s"})
    with make_server(
        ("127.0.0.1", 0),
        server_name=HOST,
        trusted_edges=edges,
        verify=Mock(return_value=CLAIMS),
        agent=agent,
        login=login,
        limits=Limits(),
    ) as server:
        server.daemon_threads = False
        thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.01})
        thread.start()
        try:
            yield server.server_port
        finally:
            server.shutdown()
            thread.join()


def exchange(port, *, sign_out=False, name=None, headers=(), forwarded=("192.0.2.1",)):
    body = {"installation_id": INSTALL} if sign_out else {"installation_id": INSTALL, "role": "app"}
    if name is not None:
        body["initial_device_display_name"] = name
    data = json.dumps(body).encode()
    conn = HTTPConnection("127.0.0.1", port, timeout=10)
    try:
        conn.putrequest("POST", PATH + "/sign-out" if sign_out else PATH)
        for key, value in (
            ("Authorization", "Bearer " + BEARER),
            ("Content-Type", "application/json"),
            ("Content-Length", str(len(data))),
            ("X-Request-Id", "example-request"),
            *(("X-Forwarded-For", value) for value in forwarded),
            *headers,
        ):
            conn.putheader(key, value)
        conn.endheaders(data)
        response = conn.getresponse()
        raw = response.read()
        status, received = response.status, response.headers
    finally:
        conn.close()
    assert received["Cache-Control"] == "no-store"
    assert received["X-Request-Id"] == "c-example-request"
    doc = json.loads(raw) if raw else None
    if status >= 400:
        assert received["Content-Type"] == "application/problem+json"
        assert doc["status"] == status and doc["request_id"] == "c-example-request"
    if status in (409, 429, 503):
        assert int(received["Retry-After"]) == doc["retry_after_s"] >= 1
    else:
        assert "Retry-After" not in received
    for marker in (ASSERTION, ACCESS, REFRESH, UPSTREAM_SECRET, JTI) if status != 200 else ():
        assert marker not in raw.decode()
    return status, doc, received


@pytest.fixture
def stack(socket_dir):
    synapse = FakeSynapse()
    path = socket_dir / "agent.sock"
    with synapse.listen() as url, agent_socket(path, FakeExchange()) as agent:
        with service(path, url) as port:
            yield port, agent, synapse


# ------------------------------------------------------------------- the ready path ----


def test_ready_logs_in_with_the_assertion_the_derived_device_and_the_edge_address(stack):
    port, agent, synapse = stack
    status, doc, headers = exchange(
        port,
        name="Phone",
        headers=[("Forwarded", "for=203.0.113.9"), ("X-Real-IP", "203.0.113.9")],
    )
    assert status == 200 and headers["Content-Type"] == "application/json"
    assert doc == {
        "user_id": USER,
        "device_id": APP,
        "access_token": ACCESS,
        "refresh_token": REFRESH,
        "expires_in_ms": 300000,
    }
    (sent,) = agent.requests
    assert sent == {"op": "admit", "sub": SUB, "jti": JTI, "exp": EXP, "iat": IAT, "device_id": APP}
    assert set(sent) == _ENVELOPES["admit"]
    (login,) = synapse.requests
    assert login["path"] == LOGIN_PATH
    assert login["body"] == {
        "type": "org.matrix.login.jwt",
        "token": ASSERTION,
        "device_id": APP,
        "refresh_token": True,
        "initial_device_display_name": "Phone",
    }
    # Only these headers reach Synapse: the edge's address, never the client's own claims.
    assert sorted(name for name, _ in login["headers"]) == [
        "accept",
        "content-length",
        "content-type",
        "host",
        "x-forwarded-for",
    ]
    assert dict(login["headers"])["x-forwarded-for"] == "192.0.2.1"
    assert dict(login["headers"])["content-type"] == "application/json"


def test_no_display_name_sends_none_and_a_mapped_address_is_forwarded_canonical(stack):
    port, _, synapse = stack
    assert exchange(port, forwarded=("::ffff:192.0.2.7",))[0] == 200
    (login,) = synapse.requests
    assert "initial_device_display_name" not in login["body"]
    assert dict(login["headers"])["x-forwarded-for"] == "192.0.2.7"


@pytest.mark.parametrize(
    "forwarded", [(), ("192.0.2.1", "203.0.113.9"), ("203.0.113.9, 192.0.2.1",), ("unknown",)]
)
def test_a_client_supplied_forwarded_address_never_reaches_synapse(stack, forwarded):
    port, agent, synapse = stack
    assert exchange(port, forwarded=forwarded)[0] == 400
    assert agent.requests == [] and synapse.requests == []


def test_a_peer_that_is_not_the_edge_cannot_supply_the_address(socket_dir):
    synapse = FakeSynapse()
    path = socket_dir / "agent.sock"
    with synapse.listen() as url, agent_socket(path, FakeExchange()) as agent:
        with service(path, url, edges=frozenset({"192.0.2.254"})) as port:
            assert exchange(port)[0] == 400
    assert agent.requests == [] and synapse.requests == []


# ------------------------------------------------------------ the agent's outcomes ----


@pytest.mark.parametrize(
    ("answer", "status", "problem", "retry"),
    [
        ({"status": "not-ready"}, 409, "account-not-ready", "30"),
        ({"status": "ended"}, 403, "access-ended", None),
        ({"status": "replayed"}, 401, "unauthenticated", None),
        ({"status": "unavailable"}, 503, "exchange-unavailable", "15"),
    ],
)
def test_each_agent_outcome_maps_to_its_answer_and_never_logs_in(
    stack, answer, status, problem, retry
):
    port, agent, synapse = stack
    agent.answers["admit"] = answer
    code, doc, headers = exchange(port)
    assert (code, doc["type"], headers["Retry-After"]) == (
        status,
        "https://kodera.io/problems/" + problem,
        retry,
    )
    if status == 401:
        assert headers["WWW-Authenticate"] == "Bearer"
    assert synapse.requests == []


@pytest.mark.parametrize(
    "answer",
    [
        {**READY, "user_id": ""},
        {**READY, "user_id": "not-a-user"},
        {**READY, "assertion": ""},
        {**READY, "assertion": "one-segment"},
        {**READY, "assertion": 7},
        {**READY, "extra": True},
        {"status": "ready", "user_id": USER},
        {"status": "done"},
        {"status": "READY"},
        {"status": ["ready"]},
        {"status": "not-ready", "watermark": 1.0},
        {"status": "signed-out"},
        {"status": "signed-out", "watermark": "999999"},
        {"status": "signed-out", "watermark": True},
        {"status": "signed-out", "watermark": None},
        {"status": "signed-out", "watermark": float("nan")},
        {"status": "signed-out", "watermark": float("inf")},
        {"status": "signed-out", "watermark": -1},
        {},
    ],
)
def test_an_answer_outside_the_agents_vocabulary_is_unavailable(stack, answer):
    port, agent, synapse = stack
    agent.answers["admit"] = answer
    status, doc, headers = exchange(port)
    assert (status, headers["Retry-After"]) == (503, "15")
    assert synapse.requests == []


@pytest.mark.parametrize(
    "user_id",
    [
        "@x:]",
        "@x:[",
        "@x:[]",
        "@x:[zz::1]",
        "@x:[::1",
        "@x:-tenant.example",
        "@x:tenant-.example",
        "@x:tenant..example",
        "@x:.tenant.example",
        "@x:tenant.example.",
        "@x:tenant.example:0",
        "@x:tenant.example:08448",
        "@x:tenant.example:99999",
        "@x:tenant.example:",
        "@x:tenant_example",
        "@X:tenant.example",
        "@:tenant.example",
        "x:tenant.example",
        f"@x:{'a' * 260}",
    ],
)
def test_a_malformed_user_id_is_unavailable_before_the_login_budget_is_charged(
    stack, monkeypatch, user_id
):
    port, agent, synapse = stack
    charged = Mock()
    monkeypatch.setattr(Limits, "login", charged)
    agent.answers["admit"] = {**READY, "user_id": user_id}
    status, doc, headers = exchange(port)
    assert (status, headers["Retry-After"]) == (503, "15")
    assert synapse.requests == [] and not charged.called


@pytest.mark.parametrize(
    "user_id",
    [USER, "@x:tenant.example:8448", "@x:10.0.0.7", "@x:[::1]", "@x:[2001:db8::7]:8448", "@x:a"],
)
def test_a_well_formed_user_id_is_admitted(socket_dir, user_id):
    path = socket_dir / "agent.sock"
    exchange_ = FakeExchange()
    exchange_.answers["admit"] = {**READY, "user_id": user_id}
    with agent_socket(path, exchange_):
        assert AgentClient(str(path)).admit(CLAIMS, APP, "r").user_id == user_id


def _frame(data):
    return lambda peer: peer.sendall(struct.pack("!I", len(data)) + data)


@pytest.mark.parametrize(
    "behave",
    [
        lambda peer: None,  # closed without an answer
        lambda peer: peer.sendall(b"\x00\x00"),  # a truncated length
        lambda peer: peer.sendall(struct.pack("!I", 100) + b'{"status"'),  # a truncated frame
        lambda peer: peer.sendall(struct.pack("!I", 0)),
        lambda peer: peer.sendall(struct.pack("!I", MAX_PAYLOAD + 1) + b"{" * 64),
        _frame(b"not json"),
        _frame(b'["ready"]'),
        _frame(b'{"status":"\xff"}'),
        _frame(json.dumps(READY).encode()[:-1] + b',"status":"ready"}'),  # a duplicate key
    ],
)
def test_a_broken_frame_is_unavailable(socket_dir, behave):
    synapse = FakeSynapse()
    path = socket_dir / "agent.sock"
    with synapse.listen() as url, raw_agent(path, behave) as received:
        with service(path, url) as port:
            assert exchange(port)[0] == 503
    assert [set(request) for request in received] == [_ENVELOPES["admit"]]
    assert synapse.requests == []


def test_a_missing_socket_and_a_silent_agent_are_unavailable(socket_dir):
    synapse = FakeSynapse()
    path = socket_dir / "agent.sock"
    with synapse.listen() as url:
        with service(path, url) as port:
            assert exchange(port)[0] == 503
            assert exchange(port, sign_out=True)[0] == 503
        stalled = threading.Event()
        with raw_agent(path, lambda peer: stalled.wait(3)):
            with service(path, url, answer_timeout_s=0.4) as port:
                started = time.monotonic()
                assert exchange(port)[0] == 503
                assert time.monotonic() - started < 2
                stalled.set()
    assert synapse.requests == []


# --------------------------------------------------- the signed-out Retry-After ----


@pytest.mark.parametrize(("lag", "expected"), [(0, 27), (10, 37), (30, 57), (-20, 27)])
def test_signed_out_waits_until_a_fresh_token_clears_the_watermark(socket_dir, lag, expected):
    """ADR-0027: `max(1, watermark + 31 − min(now, iat))` on the VM's clock. The realm's clock
    runs `lag` seconds behind the VM's (ahead when negative)."""
    now = 2_000_000.0
    watermark = now - 4.25  # the device's sign-out, moments ago, on the VM's clock
    iat = int(now - lag)  # the refused ID token, just issued on the realm's clock
    claims = VerifiedIdToken(ISSUER, SUB, "kodera-ios", JTI, iat, iat + 300)
    path = socket_dir / "agent.sock"
    exchange_fake = FakeExchange()
    exchange_fake.answers["admit"] = {"status": "signed-out", "watermark": watermark}
    with agent_socket(path, exchange_fake):
        client = AgentClient(str(path), clock=lambda: now)
        with pytest.raises(ProblemError) as refused:
            client.admit(claims, APP, "request")
    assert (refused.value.status, refused.value.retry_after) == (409, expected)
    # The agent's own refusal: `iat <= watermark + 30`. The realm's token after the wait passes.
    assert iat <= watermark + 30
    assert int(now + expected - lag) > watermark + 30


def test_signed_out_wait_is_at_least_one_second_and_reaches_the_client(socket_dir):
    path = socket_dir / "agent.sock"
    exchange_fake = FakeExchange()
    exchange_fake.answers["admit"] = {"status": "signed-out", "watermark": IAT - 100}
    with agent_socket(path, exchange_fake):
        with pytest.raises(ProblemError) as refused:
            AgentClient(str(path), clock=lambda: IAT + 5).admit(CLAIMS, APP, "request")
        assert refused.value.retry_after == 1
        exchange_fake.answers["admit"] = {"status": "signed-out", "watermark": IAT - 4}
        synapse = FakeSynapse()
        with synapse.listen() as url, service(path, url, clock=lambda: IAT + 2.5) as port:
            status, doc, headers = exchange(port)
    assert (status, headers["Retry-After"]) == (409, "27")
    assert doc["type"] == "https://kodera.io/problems/account-not-ready"
    assert synapse.requests == []


# ------------------------------------------------------------------- the login ----


def _hold(synapse, seconds):
    def answer(handler):
        synapse.release.wait(seconds)
        data = json.dumps(SESSION).encode()
        handler.send_response(200)
        handler.send_header("Content-Length", str(len(data)))
        handler.end_headers()
        handler.wfile.write(data)

    return answer


def _drip(handler):
    data = json.dumps(SESSION).encode()
    handler.send_response(200)
    handler.send_header("Content-Length", str(len(data)))
    handler.end_headers()
    for byte in data:
        handler.wfile.write(bytes([byte]))
        handler.wfile.flush()
        time.sleep(0.05)


@pytest.mark.parametrize("slow", ["stall", "drip"])
def test_a_login_past_its_deadline_is_unavailable_and_delivers_no_token(socket_dir, slow):
    synapse = FakeSynapse()
    synapse.respond = lambda request: _hold(synapse, 5) if slow == "stall" else _drip
    path = socket_dir / "agent.sock"
    with synapse.listen() as url, agent_socket(path, FakeExchange()):
        with service(path, url, timeout_s=0.5) as port:
            started = time.monotonic()
            status, doc, headers = exchange(port)
            elapsed = time.monotonic() - started
    assert (status, headers["Retry-After"]) == (503, "15")
    assert elapsed < 2.5
    assert len(synapse.requests) == 1


def test_a_worker_that_connects_after_its_deadline_never_sends_the_login(socket_dir, monkeypatch):
    """`connect()` held past the deadline: the exchange answers `503`, and when `connect()` returns,
    the abandoned worker sends nothing, before or after a sign-out releases the device."""
    entered, release = threading.Event(), threading.Event()

    class Held(HTTPConnection):
        def connect(self):
            entered.set()
            assert release.wait(10)
            super().connect()

    def connection(login, timeout):
        return Held(login._host, login._port, timeout=timeout)

    monkeypatch.setattr(SynapseLogin, "_connection", connection)
    synapse = FakeSynapse()
    path = socket_dir / "agent.sock"
    with synapse.listen() as url, agent_socket(path, FakeExchange()):
        with service(path, url, timeout_s=0.3) as port:
            status, doc, headers = exchange(port)
            assert (status, headers["Retry-After"]) == (503, "15")
            assert entered.is_set()
            assert exchange(port, sign_out=True)[0] == 204
            release.set()
            for worker in [t for t in threading.enumerate() if t.name == "synapse-login"]:
                worker.join(5)
                assert not worker.is_alive()
            assert synapse.requests == []


def test_the_login_deadline_is_twenty_seconds_in_the_running_process(monkeypatch):
    built = []

    def recording(*args, **kwargs):
        login = SynapseLogin(*args, **kwargs)
        built.append(login)
        return login

    monkeypatch.setattr(entrypoint, "SynapseLogin", recording)
    config = Config(
        issuer=ISSUER,
        server_name=HOST,
        synapse_url="http://synapse:8008",
        agent_socket="/run/kodera/exchange.sock",
        trusted_edges=frozenset({"127.0.0.1"}),
        port=0,
        health_port=0,
    )
    for server in entrypoint.build(config):
        server.server_close()
    assert LOGIN_TIMEOUT_S == 20.0
    assert [login._timeout for login in built] == [20.0]


@pytest.mark.parametrize(
    ("answer", "retry"),
    [
        (
            (429, {}, json.dumps({"errcode": "M_LIMIT_EXCEEDED", "retry_after_ms": 1500}).encode()),
            "2",
        ),
        ((429, {}, json.dumps({"retry_after_ms": 0, "error": UPSTREAM_SECRET}).encode()), "1"),
        ((429, {"Retry-After": "7"}, b"{}"), "7"),
        ((429, {"Retry-After": "7"}, json.dumps({"retry_after_ms": 12000}).encode()), "12"),
        # A valid wait beyond a day is honoured as given, never turned into a `503`.
        ((429, {}, json.dumps({"retry_after_ms": 90_000_000}).encode()), "90000"),
        ((429, {"Retry-After": "172800"}, b"{}"), "172800"),
        # Optional whitespace around the value is not part of it.
        ((429, {"Retry-After": " 90000 \t"}, b"{}"), "90000"),
        ((429, {"Retry-After": "\t7\t"}, b"{}"), "7"),
        ((429, {"Retry-After": "9" * 40}, b"{}"), "15"),
        ((429, {}, json.dumps({"retry_after_ms": 10**30}).encode()), str(2**31 - 1)),
        # No wait, or none this service can read: a `429` still, with the default wait.
        ((429, {}, json.dumps({"error": UPSTREAM_SECRET}).encode()), "15"),
        ((429, {}, b""), "15"),
        ((429, {}, b"not json " + UPSTREAM_SECRET.encode()), "15"),
        ((429, {"Retry-After": "Wed, 21 Oct 2026 07:28:00 GMT"}, b"{}"), "15"),
        ((429, {"Retry-After": "-5"}, json.dumps({"retry_after_ms": -1}).encode()), "15"),
        ((429, {}, json.dumps({"retry_after_ms": "1500"}).encode()), "15"),
        ((429, {}, json.dumps({"retry_after_ms": True}).encode()), "15"),
    ],
)
def test_a_synapse_rate_limit_is_passed_on_with_its_wait(stack, caplog, answer, retry):
    port, _, synapse = stack
    synapse.respond = lambda request: answer
    status, doc, headers = exchange(port)
    assert (status, headers["Retry-After"]) == (429, retry)
    assert doc["type"] == "https://kodera.io/problems/rate-limited"
    assert UPSTREAM_SECRET not in caplog.text


def _session(**changes):
    return (200, {}, json.dumps({**SESSION, **changes}).encode())


@pytest.mark.parametrize(
    "answer",
    [
        (500, {}, json.dumps({"error": UPSTREAM_SECRET}).encode()),
        (401, {}, json.dumps({"errcode": "M_UNKNOWN_TOKEN", "error": UPSTREAM_SECRET}).encode()),
        (403, {}, json.dumps({"errcode": "M_FORBIDDEN", "error": UPSTREAM_SECRET}).encode()),
        (302, {"Location": "http://127.0.0.1:9/elsewhere"}, b""),
        (200, {}, b"not json " + UPSTREAM_SECRET.encode()),
        (200, {}, json.dumps(SESSION).encode()[:-1] + b',"access_token":"other"}'),
        (200, {}, b"[]"),
        _session(user_id="@someone-else:" + HOST),
        _session(device_id="KDROTHERDEVICE"),
        _session(access_token=""),
        _session(refresh_token=None),
        _session(expires_in_ms=0),
        _session(expires_in_ms="300000"),
        _session(expires_in_ms=True),
        (200, {}, json.dumps({k: v for k, v in SESSION.items() if k != "expires_in_ms"}).encode()),
        (200, {}, json.dumps({**SESSION, "pad": "x" * 70000}).encode()),
    ],
)
def test_every_other_synapse_answer_is_unavailable_and_leaks_nothing(stack, caplog, answer):
    port, _, synapse = stack
    synapse.respond = lambda request: answer
    status, doc, headers = exchange(port)
    assert (status, headers["Retry-After"]) == (503, "15")
    assert len(synapse.requests) == 1  # never a redirect followed
    assert UPSTREAM_SECRET not in caplog.text and ACCESS not in caplog.text


def test_the_login_ignores_proxy_settings_and_an_unreachable_synapse_is_unavailable(
    socket_dir, monkeypatch
):
    proxy = FakeSynapse()
    synapse = FakeSynapse()
    path = socket_dir / "agent.sock"
    with proxy.listen() as proxy_url, synapse.listen() as url, agent_socket(path, FakeExchange()):
        for name in ("HTTP_PROXY", "http_proxy", "HTTPS_PROXY", "https_proxy", "ALL_PROXY"):
            monkeypatch.setenv(name, proxy_url)
        with service(path, url) as port:
            assert exchange(port)[0] == 200
        closed = socket.socket()
        closed.bind(("127.0.0.1", 0))
        unreachable = f"http://127.0.0.1:{closed.getsockname()[1]}"
        closed.close()
        with service(path, unreachable) as port:
            assert exchange(port)[0] == 503
    assert proxy.requests == [] and len(synapse.requests) == 1


def _resolved_to(monkeypatch, peer):
    """Every connection reaches the local fake, but its socket reports `peer` as the address it is
    connected to: a VM name a misconfigured resolver sent elsewhere."""

    class Elsewhere(socket.socket):
        def getpeername(self):
            real = super().getpeername()
            return (peer, real[1], 0, 0) if ":" in peer else (peer, real[1])

    def create_connection(address, timeout=None, source_address=None, **kwargs):
        sock = Elsewhere(socket.AF_INET, socket.SOCK_STREAM)
        sock.settimeout(timeout)
        sock.connect(("127.0.0.1", address[1]))
        return sock

    monkeypatch.setattr(socket, "create_connection", create_connection)


@pytest.mark.parametrize(
    "peer",
    [
        "203.0.113.10",
        "::ffff:203.0.113.10",
        "100.64.0.1",  # carrier-grade NAT
        "169.254.169.254",
        "0.0.0.0",  # noqa: S104 - the refused case
        "224.0.0.1",
        "2001:db8::1",
        "fe80::1%lo0",
        "ff02::1",
        "::",
        "::ffff:100.64.0.1",
    ],
)
def test_a_vm_name_connected_to_an_address_off_the_vm_sends_no_login(
    socket_dir, monkeypatch, caplog, peer
):
    synapse = FakeSynapse()
    path = socket_dir / "agent.sock"
    with synapse.listen() as url, agent_socket(path, FakeExchange()):
        _resolved_to(monkeypatch, peer)
        internal = url.replace("127.0.0.1", "synapse.internal")
        with service(path, internal) as port:
            status, doc, headers = exchange(port)
    assert (status, headers["Retry-After"]) == (503, "15")
    assert synapse.requests == []
    assert '"failure": "off-vm peer"' in caplog.text


@pytest.mark.parametrize(
    "peer",
    ["127.0.0.1", "10.1.2.3", "172.18.0.5", "192.168.1.9", "::ffff:172.18.0.5", "::1", "fd00::5"],
)
def test_a_vm_name_connected_to_an_address_on_the_vm_logs_in(socket_dir, monkeypatch, peer):
    synapse = FakeSynapse()
    path = socket_dir / "agent.sock"
    with synapse.listen() as url, agent_socket(path, FakeExchange()):
        _resolved_to(monkeypatch, peer)
        with service(path, url.replace("127.0.0.1", "synapse")) as port:
            assert exchange(port)[0] == 200
    assert len(synapse.requests) == 1


def test_an_https_peer_off_the_vm_is_refused_before_the_handshake(socket_dir, monkeypatch):
    """Nothing reaches the peer at all, not even a TLS ClientHello carrying the name."""
    received = []
    listener = socket.socket()
    listener.bind(("127.0.0.1", 0))
    listener.listen()
    listener.settimeout(5)

    def accept():
        conn, _ = listener.accept()
        with conn:
            conn.settimeout(2)
            try:
                while data := conn.recv(4096):
                    received.append(data)
            except OSError:
                pass

    thread = threading.Thread(target=accept)
    thread.start()
    path = socket_dir / "agent.sock"
    try:
        with agent_socket(path, FakeExchange()):
            _resolved_to(monkeypatch, "203.0.113.10")
            url = f"https://synapse.internal:{listener.getsockname()[1]}"
            with service(path, url) as port:
                assert exchange(port)[0] == 503
        thread.join(5)
    finally:
        listener.close()
    assert received == []


# ---------------------------------------------------------------------- sign-out ----


def test_sign_out_answers_204_only_on_done(stack):
    port, agent, synapse = stack
    status, doc, headers = exchange(port, sign_out=True)
    assert (status, doc) == (204, None)
    (sent,) = agent.requests
    assert sent == {
        "op": "sign_out",
        "sub": SUB,
        "jti": JTI,
        "exp": EXP,
        "device_ids": [APP, NOTIFICATIONS],
    }
    assert set(sent) == _ENVELOPES["sign_out"]
    assert synapse.requests == []


@pytest.mark.parametrize(
    ("answer", "status"),
    [
        ({"status": "unavailable"}, 503),
        # The agent did not confirm the devices gone: retryable, never a `401` that ends retrying.
        ({"status": "replayed"}, 503),
        ({"status": "done", "extra": True}, 503),
        ({"status": "ready"}, 503),
        ({"status": "not-ready"}, 503),
        ({"status": "signed-out", "watermark": 1.0}, 503),
        ({"status": True}, 503),
        ({}, 503),
    ],
)
def test_sign_out_without_done_is_never_204(stack, answer, status):
    port, agent, _ = stack
    agent.answers["sign_out"] = answer
    code, doc, headers = exchange(port, sign_out=True)
    assert code == status
    if status == 503:
        assert headers["Retry-After"] == "15"


# ------------------------------------------------------------------- IC-11 ----


def test_no_line_carries_a_credential_across_the_service_and_its_upstreams(
    socket_dir, caplog, capfd
):
    caplog.set_level(logging.DEBUG)
    synapse = FakeSynapse()
    path = socket_dir / "agent.sock"
    exchange_fake = FakeExchange()
    with synapse.listen() as url, agent_socket(path, exchange_fake):
        with service(path, url, timeout_s=0.5) as port:
            assert exchange(port)[0] == 200
            exchange_fake.answers["admit"] = {"status": "signed-out", "watermark": IAT - 4}
            assert exchange(port)[0] == 409
            exchange_fake.answers["admit"] = {**READY, "assertion": ASSERTION + "!"}
            assert exchange(port)[0] == 503
            exchange_fake.answers["admit"] = READY
            synapse.respond = lambda request: (500, {}, UPSTREAM_SECRET.encode())
            assert exchange(port)[0] == 503
            synapse.respond = lambda request: (429, {}, b'{"retry_after_ms": 3000}')
            assert exchange(port)[0] == 429
            synapse.respond = lambda request: _hold(synapse, 3)
            assert exchange(port)[0] == 503
            assert exchange(port, sign_out=True)[0] == 204
            exchange_fake.answers["sign_out"] = {"status": "unavailable"}
            assert exchange(port, sign_out=True)[0] == 503
    with service(path, url) as port:  # the agent's socket is gone
        assert exchange(port)[0] == 503
    out, err = capfd.readouterr()
    emitted = caplog.text + out + err
    for marker in (BEARER, ASSERTION, ACCESS, REFRESH, UPSTREAM_SECRET, JTI, INSTALL, str(path)):
        assert marker not in emitted
    assert "Traceback" not in emitted
    assert not any(record.exc_info for record in caplog.records)
    ours = [r for r in caplog.records if r.name.startswith("matrix_session")]
    assert {r.name for r in ours} == {
        "matrix_session.server",
        "matrix_session.agent",
        "matrix_session.synapse",
    }
    for record in ours:
        assert set(json.loads(record.getMessage())) <= {
            "event",
            "op",
            "request_id",
            "outcome",
            "status",
            "failure",
            "failure_type",
            "upstream_status",
            "issuer_host",
            "jti_hash",
            "device_ids",
            "user_id",
        }
