"""Both exchange routes over a loopback listener with in-process upstream fakes."""

import base64
import hashlib
import json
import logging
import re
import threading
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from functools import partial
from http.client import HTTPConnection
from unittest.mock import Mock
from uuid import UUID

import pytest

from matrix_session.device import DeviceLocks, device_id
from matrix_session.id_token import VerifiedIdToken
from matrix_session.limits import Limits
from matrix_session.problems import ProblemError
from matrix_session.server import PATH, Ready, Session, make_server
from service_http import GrantLimiter

HOST = "tenant.example"
ISSUER = "https://id.example/realms/example"
SUB = "00000000-0000-4000-8000-000000000001"
INSTALL = base64.urlsafe_b64encode(b"example-installation").decode().rstrip("=")
BODY = json.dumps({"installation_id": INSTALL, "role": "app"}).encode()
OUT = json.dumps({"installation_id": INSTALL}).encode()
HEADERS = {
    "Authorization": "Bearer example-credential",
    "Content-Type": "application/json",
    "X-Forwarded-For": "192.0.2.1",
    "X-Request-Id": "example-request",
    "Origin": "https://example.test",
}


class Upstreams:
    def __init__(self):
        self.now = 0.0
        self.limits = Limits(clock=lambda: self.now)
        self.claims = VerifiedIdToken(ISSUER, SUB, "kodera-ios", "example-jti", 100, 400)
        self.verify = Mock(return_value=self.claims)
        self.agent = Mock()
        self.agent.sign_out.return_value = True
        self.agent.admit.return_value = Ready(f"@{SUB}:{HOST}", "example-assertion")
        self.login = Mock(
            side_effect=lambda ready, device, *_: Session(
                ready.user_id, device, "example-access", "example-refresh", 300000
            )
        )

    @contextmanager
    def listen(self, edges=frozenset({"127.0.0.1"})):
        with make_server(
            ("127.0.0.1", 0),
            server_name=HOST,
            trusted_edges=edges,
            verify=self.verify,
            agent=self.agent,
            login=self.login,
            limits=self.limits,
        ) as server:
            thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.01})
            thread.start()
            try:
                yield server.server_port
            finally:
                server.shutdown()
                thread.join()


@pytest.fixture
def endpoint():
    upstreams = Upstreams()
    with upstreams.listen() as port:
        yield upstreams, port


def request(port, body=BODY, *, path=PATH, method="POST", headers=None, extra=()):
    fields = {**HEADERS, "Content-Length": str(len(body)), **(headers or {})}
    conn = HTTPConnection("127.0.0.1", port, timeout=4)
    try:
        conn.putrequest(method, path)
        for key, value in [*fields.items(), *extra]:
            if value is not None:
                conn.putheader(key, value)
        conn.endheaders(body)
        response = conn.getresponse()
        data = response.read()
        status, received = response.status, response.headers
    finally:
        conn.close()
    assert received["Cache-Control"] == "no-store"
    assert re.fullmatch(r"[A-Za-z0-9_-]{8,62}", received["X-Request-Id"])
    assert not any(name.lower().startswith("access-control-") for name in received)
    doc = json.loads(data) if data else None
    if status >= 400:
        assert received["Content-Type"] == "application/problem+json"
        assert doc["status"] == status and doc["request_id"] == received["X-Request-Id"]
        assert doc["type"].startswith("https://kodera.io/problems/") and doc["title"]
    if status in {409, 429, 503}:
        assert int(received["Retry-After"]) == doc["retry_after_s"] >= 1
    return status, doc, received


@pytest.mark.parametrize(
    ("changes", "status"),
    [
        ({"body": BODY.ljust(2049)}, 413),
        ({"headers": {"Content-Type": "text/plain"}}, 415),
        ({"body": b'{"a":"\xff"}'}, 400),
        ({"body": b"{"}, 400),
        ({"body": b"[]"}, 400),
        ({"body": BODY[:-1] + b', "role":"app"}'}, 400),
        ({"body": BODY[:-1] + b', "unexpected":true}'}, 400),
        ({"body": BODY[:-1] + b', "initial_device_display_name":null}'}, 400),
        ({"body": b""}, 400),
        ({"extra": [("Content-Length", "1")]}, 400),
        ({"headers": {"Transfer-Encoding": "chunked"}}, 400),
        ({"headers": {"Authorization": "Bearer " + "a" * 8186}}, 431),
        ({"headers": {"Authorization": "Bearer a b"}}, 401),
        ({"extra": [("Authorization", "Bearer other")]}, 401),
        ({"method": "OPTIONS"}, 405),
        ({"method": "PATCH"}, 405),
        ({"path": PATH + "?bad"}, 404),
        ({"path": "/" + PATH}, 404),
        ({"path": PATH + "/sign-out"}, 400),
    ],
)
def test_shape_refused_before_verification(endpoint, changes, status):
    upstreams, port = endpoint
    result, doc, _ = request(port, **changes)
    assert result == status
    if status == 431:
        assert doc["type"].endswith("/header-too-large")
    upstreams.verify.assert_not_called()


def test_inclusive_bounds_and_response_fields(endpoint):
    upstreams, port = endpoint
    result, doc, received = request(
        port, BODY.ljust(2048), headers={"Authorization": "Bearer " + "a" * 8185}
    )
    assert result == 200 and received["X-Request-Id"] == HEADERS["X-Request-Id"]
    assert doc == dict(
        user_id=f"@{SUB}:{HOST}",
        device_id=device_id(HOST, ISSUER, SUB, INSTALL, "app"),
        access_token="example-access",
        refresh_token="example-refresh",
        expires_in_ms=300000,
    )
    assert upstreams.verify.call_args.args == ("a" * 8185,)
    result, doc, received = request(
        port, OUT, path=PATH + "/sign-out", headers={"X-Request-Id": "bad id"}
    )
    assert result == 204 and doc is None and UUID(received["X-Request-Id"])


def test_office_address_budget_precedes_verification(endpoint):
    upstreams, port = endpoint
    upstreams.agent.admit.side_effect = lambda claims, *_: Ready(
        f"@{claims.subject}:{HOST}", "example-assertion"
    )
    for i in range(40):
        upstreams.verify.return_value = VerifiedIdToken(ISSUER, str(i), "kodera-ios", str(i), 1, 2)
        assert request(port)[0] == 200
    status, _, headers = request(port, headers={"X-Forwarded-For": "::ffff:192.0.2.1"})
    assert status == 429 and headers["Retry-After"] == "60"
    assert upstreams.verify.call_count == 40
    assert request(port, headers={"X-Forwarded-For": "192.0.2.2"})[0] == 200
    upstreams.now = 60
    assert request(port)[0] == 200


def test_only_configured_edge_can_supply_a_single_address(endpoint):
    upstreams, port = endpoint
    for spoof in (None, "garbage", "192.0.2.2, 192.0.2.1", "fe80::1%spoof"):
        assert request(port, headers={"X-Forwarded-For": spoof})[0] == 400
    assert request(port, extra=[("X-Forwarded-For", "192.0.2.2")])[0] == 400
    with upstreams.listen(edges=frozenset({"127.0.0.2"})) as direct:
        for i in range(42):
            assert request(direct, headers={"X-Forwarded-For": f"192.0.2.{i}"})[0] == 400
    upstreams.verify.assert_not_called()
    assert request(port)[0] == 200


def test_new_keys_cannot_bypass_limits_at_capacity(monkeypatch):
    monkeypatch.setattr("matrix_session.limits.GrantLimiter", partial(GrantLimiter, max_keys=2))
    monkeypatch.setattr("matrix_session.limits.GRANT_KEYS", 2)
    now = 0.0
    limits = Limits(clock=lambda: now)
    for charge, expected in [(limits.subject, 60), (limits.login, 1200)]:
        charge("a")
        charge("a")
        charge("b")
        charge("b")
        with pytest.raises(ProblemError) as full:
            charge("c")
        assert full.value.retry_after == expected
        now += expected
        charge("c")


def test_subject_limit_across_addresses_and_routes(endpoint):
    upstreams, port = endpoint
    upstreams.agent.admit.side_effect = ProblemError(409)
    for _ in range(30):
        assert request(port)[0] == 409
    status, _, headers = request(
        port, OUT, path=PATH + "/sign-out", headers={"X-Forwarded-For": "192.0.2.2"}
    )
    assert status == 429 and headers["Retry-After"] == "60"
    upstreams.agent.sign_out.assert_not_called()


def test_only_login_attempts_consume_refilling_slots(endpoint):
    upstreams, port = endpoint
    upstreams.agent.admit.side_effect = ProblemError(409)
    for _ in range(5):
        status, _, headers = request(port)
        assert status == 409 and headers["Retry-After"] == "30"
    upstreams.agent.admit.side_effect = None
    for _ in range(3):
        assert request(port)[0] == 200
    upstreams.login.side_effect = TimeoutError()
    assert request(port)[0] == 503
    for now, expected_wait in [(0, 600), (599.5, 1)]:
        upstreams.now = now
        status, _, headers = request(port)
        assert status == 429 and int(headers["Retry-After"]) == expected_wait
    assert upstreams.login.call_count == 4
    upstreams.now = 600
    assert request(port)[0] == 503
    assert request(port)[0] == 429


def test_stable_length_prefixed_derivation():
    args = (HOST, ISSUER, SUB, INSTALL, "app")
    expected = device_id(*args)
    assert expected == "KDRZ3PV3TE3YQBIDRUQ3MDWOAWON7"
    for i, other in enumerate(
        ("other.example", ISSUER + "2", SUB + "2", "A" * 43, "notifications")
    ):
        assert device_id(*args[:i], other, *args[i + 1 :]) != expected
    assert device_id("ab", "c", *args[2:]) != device_id("a", "bc", *args[2:])


@pytest.mark.parametrize(
    "bad", [None, "", "A" * 21, "A" * 44, "A" * 23 + "=", "A" * 25, "A" * 21 + "B", "../" * 8]
)
def test_malformed_installation_never_derived(endpoint, bad):
    with pytest.raises(ValueError):
        device_id(HOST, ISSUER, SUB, bad, "app")
    upstreams, port = endpoint
    assert request(port, json.dumps({"role": "app", "installation_id": bad}).encode())[0] == 400
    upstreams.verify.assert_not_called()


@pytest.mark.parametrize("out_first", [False, True])
@pytest.mark.parametrize("role", ["app", "notifications"])
def test_admit_and_sign_out_do_not_interleave(endpoint, out_first, role):
    upstreams, port = endpoint
    signout = dict(body=OUT, path=PATH + "/sign-out")
    exchange = dict(body=BODY.replace(b'"app"', json.dumps(role).encode()))
    entered, release, contender = threading.Event(), threading.Event(), threading.Event()
    first, second = (signout, exchange) if out_first else (exchange, signout)
    first_call = upstreams.agent.sign_out if out_first else upstreams.login
    other_call = upstreams.agent.admit if out_first else upstreams.agent.sign_out
    normal = first_call.side_effect

    def blocking(*args):
        entered.set()
        assert release.wait(3)
        return normal(*args) if normal else True

    first_call.side_effect = blocking
    with ThreadPoolExecutor(2) as pool:
        a = pool.submit(request, port, **first)
        assert entered.wait(2)
        upstreams.verify.side_effect = lambda _: (contender.set(), upstreams.claims)[1]
        b = pool.submit(request, port, **second)
        try:
            assert contender.wait(2)
            with pytest.raises(TimeoutError):
                b.result(timeout=0.05)
            other_call.assert_not_called()
        finally:
            release.set()
        assert [a.result(timeout=2)[0], b.result(timeout=2)[0]] == (
            [204, 200] if out_first else [200, 204]
        )
    assert set(upstreams.agent.sign_out.call_args.args[1]) == {
        device_id(HOST, ISSUER, SUB, INSTALL, r) for r in ("app", "notifications")
    }


def test_dual_locks_take_same_order_even_with_reversed_inputs():
    locks = DeviceLocks()
    a, b = Mock(), Mock()
    order = []
    for name, lock in [("a", a), ("b", b)]:
        lock.__enter__ = Mock(side_effect=lambda *_, n=name: order.append(n))
        lock.__exit__ = Mock(return_value=False)
        locks._locks[name] = lock
    for pair in [("b", "a"), ("a", "b")]:
        with locks.hold(*pair):
            pass
    assert order == ["a", "b", "a", "b"]


def test_all_emitted_lines_exclude_sensitive_input(endpoint, caplog, capfd):
    upstreams, port = endpoint
    caplog.set_level(logging.INFO)
    markers = (
        "example-credential",
        "example-assertion",
        "example-access",
        "example-refresh",
        "example-jti",
        INSTALL,
        "example-password",
        "Authorization",
        "Bearer",
    )
    assert request(port)[0] == 200
    upstreams.agent.admit.side_effect = ProblemError(409)
    assert request(port)[0] == 409
    upstreams.agent.sign_out.return_value = False
    assert request(port, OUT, path=PATH + "/sign-out")[0] == 503
    upstreams.agent.sign_out.side_effect = RuntimeError(" ".join(markers))
    status, doc, headers = request(port, OUT, path=PATH + "/sign-out")
    assert status == 503 and headers["Retry-After"] == "15"
    assert request(port, path="/example-password", method="GET")[0] == 405
    assert request(port, body=b'{"password":"example-password"}')[0] == 400
    upstreams.verify.side_effect = ProblemError(401)
    assert request(port)[0] == 401
    lines = caplog.messages
    assert len(lines) == 7
    records = [json.loads(line) for line in lines]
    assert [r["outcome"] for r in records] == [
        "ready",
        "account-not-ready",
        "exchange-unavailable",
        "exchange-unavailable",
        "malformed-request",
        "malformed-request",
        "unauthenticated",
    ]
    assert "user_id" not in records[0] and records[1]["user_id"] == f"@{SUB}:{HOST}"
    assert records[0]["issuer_host"] == "id.example"
    assert records[0]["jti_hash"] == hashlib.sha256(b"example-jti").hexdigest()[:12]
    assert records[0]["device_ids"] == records[2]["device_ids"][:1]
    out, err = capfd.readouterr()
    assert not any(marker in caplog.text + out + err + json.dumps(doc) for marker in markers)
