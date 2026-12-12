"""ADR-0027 A4: the per-pass exchange-status report and the `run`-only socket (release floor)."""

import errno
import io
import json
import logging
import os
import socket
import stat
import threading
import time
import urllib.error
from dataclasses import replace
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock

import jsonschema_rs
import pytest
import yaml
from test_tenant_agent_exchange_admit import DEVICE, NOW, SUB, USER, connect, rig, rpc  # noqa: F401

from tenant_agent import __main__ as entry, core_api, exchange_socket, state as state_mod
from tenant_agent.agent import (
    TRANSIENT_RETRY_S,
    UNSUPPORTED_BACKOFF_S,
    VISIBILITY_TIMEOUT_S,
    Agent,
    ExchangeStatusReporter,
    sweep_instant,
)
from tenant_agent.core_api import (
    EXCHANGE_STATUS_PATH,
    EXCHANGE_STATUS_TIMEOUT_S,
    CoreApi,
    CoreUnavailableError,
    ExchangeStatusUnsupportedError,
)
from tenant_agent.exchange_socket import SocketSupervisor
from tenant_agent.guard import RosterGuard
from tenant_agent.handlers import MEMBER_KIND, Handlers, Outcome
from tenant_agent.state import MemberSet, State

SECRETS = ("test-token", "private-bearer", "private-jti", "private-assertion", "private-install")
LEAKY = CoreUnavailableError(" ".join(SECRETS))
FIELDS = ("exchange_socket", "exchange_signing_key", "exchange_peer_uid")


class Answer:
    """What the opener returns as a context manager."""

    def __init__(self, body=b"", status=204):
        self.body, self.status = body, status

    def __enter__(self):
        return SimpleNamespace(read=lambda: self.body, status=self.status)

    def __exit__(self, *args):
        return False


def opener(sent, *, status=204, body=b""):
    """A stand-in for `CoreApi._opener` that records each request and answers with `status`."""

    def open_(request, timeout):
        sent.append(SimpleNamespace(request=request, timeout=timeout))
        if status >= 300:
            raise urllib.error.HTTPError(request.full_url, status, "no", {}, io.BytesIO(b""))
        return Answer(body, status)

    return SimpleNamespace(open=open_)


class Clock:
    """Wall-clock seconds that a test moves by hand, shared by every process it builds."""

    def __init__(self, at=float(NOW)):
        self.t = at

    def __call__(self):
        return self.t


@pytest.fixture
def api():
    return CoreApi("https://core.test", "private-bearer", boot_id="b00t")


@pytest.fixture
def clock(monkeypatch):
    now = Clock()
    monkeypatch.setattr("tenant_agent.exchange.wall_time", now)
    monkeypatch.setattr("tenant_agent.state.time", SimpleNamespace(time=now))
    # One hand-moved clock for both: a test that needs them apart injects its own.
    monkeypatch.setattr("tenant_agent.agent.time", SimpleNamespace(time=now, monotonic=now))
    return now


# --- CoreApi.report_exchange_status ---------------------------------------------------------


def test_report_posts_exactly_the_contract_body(api, monkeypatch):
    sent = []
    monkeypatch.setattr(api, "_opener", opener(sent))
    api.report_exchange_status(
        socket_serving=True, sweep_failing=False, last_sweep_at="2026-12-12T00:00:01.250Z"
    )
    (call,) = sent
    assert call.request.get_method() == "POST"
    assert call.request.full_url == "https://core.test/agent/v1/exchange-status"
    assert call.request.get_header("Authorization") == "Bearer private-bearer"
    assert call.request.get_header("Content-type") == "application/json"
    assert call.timeout == EXCHANGE_STATUS_TIMEOUT_S
    body = json.loads(call.request.data)
    assert body == {
        "socket_serving": True,
        "sweep_failing": False,
        "last_sweep_at": "2026-12-12T00:00:01.250Z",
    }
    assert type(body["socket_serving"]) is bool and type(body["sweep_failing"]) is bool
    assert call.request.deadline is not None  # the whole call is bounded, not each receive


def test_404_is_unsupported_and_other_failures_are_transient(api, monkeypatch):
    args = {"socket_serving": False, "sweep_failing": True, "last_sweep_at": sweep_instant()}
    monkeypatch.setattr(api, "_opener", opener([], status=404))
    with pytest.raises(ExchangeStatusUnsupportedError):
        api.report_exchange_status(**args)
    for status in (400, 401, 403, 500, 503):
        monkeypatch.setattr(api, "_opener", opener([], status=status))
        with pytest.raises(CoreUnavailableError):
            api.report_exchange_status(**args)
    monkeypatch.setattr(
        api, "_opener", SimpleNamespace(open=Mock(side_effect=urllib.error.URLError("refused")))
    )
    with pytest.raises(CoreUnavailableError):
        api.report_exchange_status(**args)
    # A 404 on the command routes keeps its old meaning: Core is unavailable, not pre-C3.
    monkeypatch.setattr(api, "_opener", opener([], status=404))
    with pytest.raises(CoreUnavailableError):
        api.commands(("engine_set_member_subjects",), 0)


@pytest.mark.parametrize("status", [200, 201, 202, 203, 205, 206])
def test_only_an_exact_204_is_acceptance(api, monkeypatch, status):
    monkeypatch.setattr(api, "_opener", opener([], status=status, body=b'{"ok": true}'))
    with pytest.raises(CoreUnavailableError, match=f"answered {status}"):
        api.report_exchange_status(
            socket_serving=False, sweep_failing=False, last_sweep_at=sweep_instant()
        )


@pytest.mark.parametrize(
    "overrides",
    [
        {"socket_serving": 1},
        {"sweep_failing": 0},
        {"socket_serving": None},
        {"last_sweep_at": "2026-12-12T00:00:01+01:00"},
        {"last_sweep_at": "2026-12-12T00:00:01"},
        {"last_sweep_at": "2026-12-12"},
        {"last_sweep_at": "2026-13-12T00:00:01Z"},
        {"last_sweep_at": "2026-12-12 00:00:01Z"},
        {"last_sweep_at": 1_800_000_000},
    ],
)
def test_malformed_reports_are_refused_before_any_request(api, monkeypatch, overrides):
    sent = []
    monkeypatch.setattr(api, "_opener", opener(sent))
    args = {"socket_serving": False, "sweep_failing": False, "last_sweep_at": sweep_instant()}
    with pytest.raises((TypeError, ValueError)):
        api.report_exchange_status(**(args | overrides))
    assert sent == []


@pytest.fixture(scope="module")
def schema():
    contract = Path(__file__).resolve().parents[1] / "contracts" / "agent-api.openapi.yaml"
    spec = yaml.safe_load(contract.read_bytes())
    assert spec["paths"][EXCHANGE_STATUS_PATH]["post"]["requestBody"]["content"][
        "application/json"
    ]["schema"] == {"$ref": "#/components/schemas/ExchangeStatus"}
    return spec["components"]["schemas"]["ExchangeStatus"]


@pytest.mark.parametrize("serving", [True, False])
@pytest.mark.parametrize("failing", [True, False])
def test_contract_parity_with_the_openapi_schema(api, monkeypatch, schema, serving, failing):
    sent = []
    monkeypatch.setattr(api, "_opener", opener(sent))
    api.report_exchange_status(
        socket_serving=serving, sweep_failing=failing, last_sweep_at=sweep_instant()
    )
    body = json.loads(sent[0].request.data)
    assert set(body) == set(schema["required"]) == set(schema["properties"])
    assert schema["additionalProperties"] is False
    jsonschema_rs.Draft202012Validator(schema, validate_formats=True).validate(body)


@pytest.mark.urls("config.customer_urls")
def test_contract_parity_with_the_core_view(db, monkeypatch):
    """The agent's own request, unmodified, through C3's Django view in the test database."""
    from django.test import Client
    from test_matrix_exchange_eligibility import tenant
    from test_reserved_tenant_platform_labels import organisation

    from apps.engine_intents.services import issue_credential

    row = tenant(organisation(), "alpine")
    _, token = issue_credential(organisation_id=row.organisation_id, tenant_ref=row.pk)

    def through_django(request, timeout):
        assert request.full_url.startswith("https://core.test/")
        response = Client().generic(
            request.get_method(),
            request.full_url.removeprefix("https://core.test"),
            request.data,
            content_type=request.get_header("Content-type"),
            HTTP_AUTHORIZATION=request.get_header("Authorization"),
        )
        if response.status_code >= 400:
            raise urllib.error.HTTPError(
                request.full_url, response.status_code, "", {}, io.BytesIO(response.content)
            )
        assert response.status_code == 204 and response.content == b""
        return Answer(response.content, response.status_code)

    agent_api = CoreApi("https://core.test", token, boot_id="b00t")
    monkeypatch.setattr(agent_api, "_opener", SimpleNamespace(open=through_django))
    for serving, failing in ((False, True), (True, False)):
        swept_at = sweep_instant()
        agent_api.report_exchange_status(
            socket_serving=serving, sweep_failing=failing, last_sweep_at=swept_at
        )
        row.refresh_from_db()
        assert row.matrix_session_exchange_socket_serving is serving
        assert row.matrix_session_exchange_sweep_failing is failing
        assert (
            row.matrix_session_exchange_last_sweep_at.isoformat(timespec="milliseconds").replace(
                "+00:00", "Z"
            )
            == swept_at
        )
    # The same bridge is strict: a body outside the contract is refused by the view.
    with pytest.raises(CoreUnavailableError, match="answered 400"):
        agent_api._request("POST", EXCHANGE_STATUS_PATH, {"socket_serving": False})


# --- Strict pages, no redirect, bounded answers ----------------------------------------------


@pytest.mark.parametrize(
    ("status", "body"),
    [
        (204, b""),
        (200, b""),
        (200, b"{}"),
        (200, b"null"),
        (200, b"[]"),
        (200, b'{"commands": "bad"}'),
        (200, b'{"commands": null}'),
        (200, b'{"commands": {}}'),
        (200, b'{"commands": ["bad"]}'),
        (200, b'{"commands": [{}, 1]}'),
        (200, b"{not json"),
        (202, b'{"commands": []}'),
    ],
)
def test_a_page_outside_the_contract_raises_and_never_refreshes_the_pull(
    rig,  # noqa: F811
    clock,
    monkeypatch,
    status,
    body,
):
    api = CoreApi("https://core.test", "private-bearer", boot_id="b00t")
    monkeypatch.setattr(api, "_opener", opener([], status=status, body=body))
    with pytest.raises(CoreUnavailableError):
        api.commands((MEMBER_KIND,), 0)
    rig.state.record_pull(now=NOW - 601)
    agent = Agent(api, SimpleNamespace(kinds=(MEMBER_KIND,)), rig.state, rig.config)
    for _ in range(2):
        with pytest.raises(CoreUnavailableError):
            agent.poll_once()
        assert rig.state.last_pull() == NOW - 601
        assert rig.admit()["status"] == "unavailable"
    # The answer may have hidden what Core delivered: a valid empty page waits out the window.
    monkeypatch.setattr(api, "_opener", opener([], status=200, body=b'{"commands": []}'))
    agent.poll_once()
    assert rig.state.last_pull() == NOW - 601
    clock.t = NOW + VISIBILITY_TIMEOUT_S
    agent.poll_once()
    assert rig.state.last_pull() == NOW + VISIBILITY_TIMEOUT_S


def test_a_valid_page_is_returned_with_its_poll_hint(api, monkeypatch):
    page = {"commands": [{"command_id": "x"}], "poll_after_s": 7}
    monkeypatch.setattr(api, "_opener", opener([], status=200, body=json.dumps(page).encode()))
    assert api.commands((MEMBER_KIND,), 0) == [{"command_id": "x"}]
    assert api.poll_after_s == 7


@pytest.fixture
def loopback(monkeypatch):
    """Real HTTP servers on 127.0.0.1, reached without any proxy."""
    for name in ("http_proxy", "https_proxy", "all_proxy"):
        monkeypatch.delenv(name, raising=False)
        monkeypatch.delenv(name.upper(), raising=False)
    monkeypatch.setenv("no_proxy", "*")
    servers = []

    def start(respond):
        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_GET(self):  # noqa: N802 - http.server's naming
                self.server.seen.append(
                    (self.command, self.path, self.headers.get("Authorization"))
                )
                try:
                    respond(self)
                except OSError:
                    pass  # the client stopped reading: exactly what some tests expect

            do_POST = do_GET  # noqa: N815

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        server.daemon_threads = True
        server.seen = []
        server.url = f"http://127.0.0.1:{server.server_address[1]}"
        threading.Thread(target=server.serve_forever, daemon=True).start()
        servers.append(server)
        return server

    yield start
    for server in servers:
        server.shutdown()
        server.server_close()


def raw(handler, data):
    handler.wfile.write(data)
    handler.wfile.flush()


@pytest.mark.parametrize("code", [301, 302, 303, 307, 308])
def test_redirects_are_refused_and_the_bearer_never_leaves_core(loopback, code):
    target = loopback(lambda h: raw(h, b"HTTP/1.1 204 No Content\r\n\r\n"))

    def redirect(handler):
        location = f"{target.url}{handler.path}".encode()
        raw(
            handler,
            b"HTTP/1.1 %d Moved\r\nLocation: %s\r\nContent-Length: 0\r\n\r\n" % (code, location),
        )

    origin = loopback(redirect)
    api = CoreApi(origin.url, "private-bearer", boot_id="b00t")
    with pytest.raises(CoreUnavailableError, match=f"answered {code}"):
        api.report_exchange_status(
            socket_serving=True, sweep_failing=False, last_sweep_at=sweep_instant()
        )
    with pytest.raises(CoreUnavailableError, match=f"answered {code}"):
        api.commands((MEMBER_KIND,), 0)
    with pytest.raises(CoreUnavailableError, match=f"answered {code}"):
        api.ack("c0ffee00-1111-4222-8333-000000000001")
    assert [seen[2] for seen in origin.seen] == ["Bearer private-bearer"] * 3
    assert target.seen == []  # no request, so no bearer, ever reached the other origin


def test_a_real_204_is_accepted_and_202_is_refused(loopback):
    answers = iter(
        [b"HTTP/1.1 204 No Content\r\n\r\n", b"HTTP/1.1 202 Accepted\r\nContent-Length: 0\r\n\r\n"]
    )
    server = loopback(lambda h: raw(h, next(answers)))
    api = CoreApi(server.url, "private-bearer", boot_id="b00t")
    args = {"socket_serving": True, "sweep_failing": False, "last_sweep_at": sweep_instant()}
    api.report_exchange_status(**args)
    with pytest.raises(CoreUnavailableError, match="answered 202"):
        api.report_exchange_status(**args)
    assert [seen[:2] for seen in server.seen] == [("POST", EXCHANGE_STATUS_PATH)] * 2


def test_a_202_never_resets_the_404_back_off(loopback):
    answers = iter(
        [
            b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n",
            b"HTTP/1.1 202 Accepted\r\nContent-Length: 0\r\n\r\n",
            b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n",
        ]
    )
    server = loopback(lambda h: raw(h, next(answers)))
    now = Clock(0.0)
    reporter = ExchangeStatusReporter(
        CoreApi(server.url, "private-bearer", boot_id="b00t"), clock=now
    )
    assert report(reporter) is False
    assert reporter.not_before == UNSUPPORTED_BACKOFF_S[0]
    now.t = reporter.not_before
    assert report(reporter) is False  # the 202: refused as transient, never as acceptance
    assert reporter.not_before == now.t + TRANSIENT_RETRY_S
    now.t = reporter.not_before
    assert report(reporter) is False
    # The schedule continued at its second step: the 202 did not reset it to 60 s.
    assert reporter.not_before == now.t + UNSUPPORTED_BACKOFF_S[1]
    assert len(server.seen) == 3


def test_a_trickling_answer_is_cut_at_the_time_limit(loopback, monkeypatch):
    stop = threading.Event()

    def trickle(handler):
        raw(handler, b"HTTP/1.1 204 No Content\r\n")
        while not stop.wait(0.05):
            raw(handler, b"X")  # one header byte at a time: each receive succeeds

    server = loopback(trickle)
    monkeypatch.setattr(core_api, "EXCHANGE_STATUS_TIMEOUT_S", 0.5)
    api = CoreApi(server.url, "private-bearer", boot_id="b00t")
    started = time.monotonic()
    try:
        with pytest.raises(CoreUnavailableError):
            api.report_exchange_status(
                socket_serving=False, sweep_failing=False, last_sweep_at=sweep_instant()
            )
    finally:
        stop.set()
    assert time.monotonic() - started < 0.5 + 1.0


def test_an_oversized_answer_is_never_read(loopback):
    sent = []
    stop = threading.Event()

    def flood(handler):
        raw(handler, b"HTTP/1.1 200 OK\r\nContent-Length: 1073741824\r\n\r\n")
        chunk = b"x" * 65536
        while not stop.is_set() and sum(sent) < 1073741824:
            handler.wfile.write(chunk)
            sent.append(len(chunk))

    server = loopback(flood)
    api = CoreApi(server.url, "private-bearer", boot_id="b00t")
    started = time.monotonic()
    try:
        with pytest.raises(CoreUnavailableError, match="answered 200"):
            api.report_exchange_status(
                socket_serving=False, sweep_failing=False, last_sweep_at=sweep_instant()
            )
    finally:
        stop.set()
    assert time.monotonic() - started < 2.0
    # The client closed instead of draining: the server could push at most socket buffers.
    assert sum(sent) < 64 * 1024 * 1024


def test_a_report_slower_than_its_limit_is_refused_even_if_it_answers(api, monkeypatch):
    monotonic = iter([100.0, 100.0 + EXCHANGE_STATUS_TIMEOUT_S + 0.001])
    monkeypatch.setattr(core_api, "time", SimpleNamespace(monotonic=lambda: next(monotonic)))
    monkeypatch.setattr(api, "_opener", opener([], status=204))
    with pytest.raises(CoreUnavailableError, match="time limit"):
        api.report_exchange_status(
            socket_serving=False, sweep_failing=False, last_sweep_at=sweep_instant()
        )


# --- The reporter's back-off, latch and durability ------------------------------------------


def report(reporter, *, serving=False, failing=False, at="2026-12-12T00:00:00.000Z"):
    return reporter.report(socket_serving=serving, sweep_failing=failing, last_sweep_at=at)


def test_404_logs_once_and_backs_off_60_300_900_capped_then_resets(caplog):
    caplog.set_level(logging.INFO)
    core = Mock()
    core.report_exchange_status.side_effect = ExchangeStatusUnsupportedError("pre-C3")
    now = Clock(0.0)
    reporter = ExchangeStatusReporter(core, clock=now)
    assert UNSUPPORTED_BACKOFF_S == (60.0, 300.0, 900.0)
    attempts = []
    # One pass per second for over an hour: only the back-off schedule reaches Core.
    while now.t < 3700:
        before = core.report_exchange_status.call_count
        assert report(reporter) is False
        if core.report_exchange_status.call_count > before:
            attempts.append(now.t)
        now.t += 1
    assert attempts[:5] == [0, 60, 360, 1260, 2160]
    assert all(b - a <= 900 for a, b in zip(attempts, attempts[1:], strict=False))
    assert len(attempts) == 6
    assert caplog.text.count("unsupported by Core") == 1
    core.report_exchange_status.side_effect = None
    now.t = reporter.not_before
    assert report(reporter) is True
    assert "exchange status report accepted" in caplog.text
    assert reporter.not_before is None
    core.report_exchange_status.side_effect = ExchangeStatusUnsupportedError("rolled back")
    now.t = 10_000
    assert report(reporter) is False
    assert reporter.not_before == 10_000 + 60  # the schedule restarts at its first step
    assert caplog.text.count("unsupported by Core") == 2


def test_transient_failures_log_once_per_streak_and_are_spaced(caplog):
    core = Mock()
    core.report_exchange_status.side_effect = LEAKY
    now = Clock(0.0)
    reporter = ExchangeStatusReporter(core, clock=now)
    for second in range(60):
        now.t = float(second)
        assert report(reporter) is False
    assert core.report_exchange_status.call_count == 60 // int(TRANSIENT_RETRY_S)
    assert caplog.text.count("exchange status report unavailable") == 1
    core.report_exchange_status.side_effect = RuntimeError("anything else")
    now.t = 1000.0
    assert report(reporter) is False  # never raises, whatever the cause
    core.report_exchange_status.side_effect = None
    now.t = 2000.0
    assert report(reporter) is True
    now.t = 2000.5
    assert report(reporter) is True  # once accepted, every pass reports again
    for secret in SECRETS:
        assert secret not in caplog.text


def test_the_retry_deadline_runs_from_the_end_of_the_failed_attempt():
    now = Clock(0.0)
    core = Mock()

    def slow_failure(**_):
        now.t += 7.0  # the attempt itself takes 7 s before failing
        raise LEAKY

    core.report_exchange_status.side_effect = slow_failure
    reporter = ExchangeStatusReporter(core, clock=now)
    now.t = 20.0  # a 20 s sweep ran before this pass's report
    assert report(reporter) is False
    assert now.t == 27.0 and reporter.not_before == 27.0 + TRANSIENT_RETRY_S
    now.t = 27.0 + TRANSIENT_RETRY_S - 0.001
    assert report(reporter) is False
    assert core.report_exchange_status.call_count == 1
    core.report_exchange_status.side_effect = None
    now.t = 27.0 + TRANSIENT_RETRY_S
    assert report(reporter) is True


def test_an_unreported_failure_is_latched_durably_across_back_off(rig):  # noqa: F811
    """Reporting passes at 0 s, 3 s, 6 s and 15 s: the failure at 0 s is never lost."""
    core = Mock()
    core.report_exchange_status.side_effect = LEAKY
    now = Clock(0.0)
    reporter = ExchangeStatusReporter(core, rig.state, clock=now)
    assert report(reporter, serving=False, failing=True, at="2026-12-12T00:00:00.000Z") is False
    latch = rig.config.state_dir / "exchange" / "sweep_failure_latch.json"
    assert stat.S_IMODE(latch.stat().st_mode) == 0o600
    core.report_exchange_status.side_effect = None
    for second, at in ((3.0, "2026-12-12T00:00:03.000Z"), (6.0, "2026-12-12T00:00:06.000Z")):
        now.t = second
        assert report(reporter, serving=True, failing=False, at=at) is False  # backing off
    assert core.report_exchange_status.call_count == 1
    # A restart in between: a brand-new reporter over a brand-new State still has both.
    reporter = ExchangeStatusReporter(core, State(rig.config.state_dir), clock=now)
    now.t = 15.0
    assert report(reporter, serving=True, failing=False, at="2026-12-12T00:00:15.000Z") is True
    assert core.report_exchange_status.call_args.kwargs == {
        "socket_serving": True,  # the live value, not the latched pass's
        "sweep_failing": True,
        "last_sweep_at": "2026-12-12T00:00:00.000Z",  # the failing sweep's instant
    }
    assert not latch.exists()
    now.t = 16.0
    assert report(reporter, serving=True, failing=False, at="2026-12-12T00:00:16.000Z") is True
    assert core.report_exchange_status.call_args.kwargs == {
        "socket_serving": True,
        "sweep_failing": False,  # recovery, on the pass after the latch cleared
        "last_sweep_at": "2026-12-12T00:00:16.000Z",
    }


def test_a_newer_failure_replaces_the_latched_instant(rig):  # noqa: F811
    core = Mock()
    core.report_exchange_status.side_effect = LEAKY
    now = Clock(0.0)
    reporter = ExchangeStatusReporter(core, rig.state, clock=now)
    report(reporter, failing=True, at="2026-12-12T00:00:00.000Z")
    now.t = 5.0
    report(reporter, failing=True, at="2026-12-12T00:00:05.000Z")
    assert rig.state.sweep_failure_latch() == "2026-12-12T00:00:05.000Z"
    core.report_exchange_status.side_effect = None
    now.t = 15.0
    report(reporter, failing=False, at="2026-12-12T00:00:15.000Z")
    assert core.report_exchange_status.call_args.kwargs["last_sweep_at"] == (
        "2026-12-12T00:00:05.000Z"
    )
    assert rig.state.sweep_failure_latch() is None


@pytest.mark.parametrize("corrupt", ["{bad", "[]", '{"last_sweep_at": 1}'])
def test_an_unreadable_latch_reports_failing_until_accepted(rig, corrupt):  # noqa: F811
    latch = rig.config.state_dir / "exchange" / "sweep_failure_latch.json"
    latch.write_text(corrupt)
    core = Mock()
    reporter = ExchangeStatusReporter(core, rig.state, clock=Clock(0.0))
    assert report(reporter, failing=False, at="2026-12-12T00:00:01.000Z") is True
    assert core.report_exchange_status.call_args.kwargs["sweep_failing"] is True
    assert not latch.exists()
    assert report(reporter, failing=False, at="2026-12-12T00:00:02.000Z") is True
    assert core.report_exchange_status.call_args.kwargs["sweep_failing"] is False


def test_the_schedule_is_durable_owner_only_and_clamped_after_a_clock_jump(rig):  # noqa: F811
    core = Mock()
    core.report_exchange_status.side_effect = ExchangeStatusUnsupportedError()
    now = Clock(1000.0)
    ExchangeStatusReporter(core, rig.state, clock=now).report(
        socket_serving=False, sweep_failing=False, last_sweep_at=sweep_instant()
    )
    path = rig.config.state_dir / "exchange" / "status_report.json"
    assert json.loads(path.read_text()) == {
        "not_before": 1060.0,
        "unsupported": 1,
        "failing": False,
    }
    assert stat.S_IMODE(path.stat().st_mode) == 0o600
    now.t = -10_000.0  # the clock was set back by hours: the wait stays bounded
    reporter = ExchangeStatusReporter(core, State(rig.config.state_dir), clock=now)
    assert report(reporter) is False
    assert reporter.not_before == -10_000.0 + UNSUPPORTED_BACKOFF_S[-1]


# --- One pass: sweep, socket, report -------------------------------------------------------


def process(rig, core, clock, *, state=None, handle=None):  # noqa: F811
    """One `run` process over the state directory: its own `State`, `Agent`, supervisor and
    reporter, as a restart builds them. Core's API is `core`; the sweep is mocked."""
    state = State(rig.config.state_dir) if state is None else state
    supervisor = SocketSupervisor(state, rig.synapse, credentials=lambda _: os.geteuid())
    handlers = SimpleNamespace(
        kinds=(MEMBER_KIND,), waiting=False, handle=Mock() if handle is None else handle
    )
    agent = Agent(core, handlers, state, rig.config, wall_time=clock)
    agent.exchange_synapse = rig.synapse
    sweeps = Mock(return_value=True)
    agent.sweep_exchange = sweeps
    guard = Mock()
    periodic = entry.Periodic(
        agent,
        guard,
        0,
        supervisor=supervisor,
        reporter=ExchangeStatusReporter(core, state, clock=clock),
    )
    periodic.next_reapply = periodic.next_sweep = periodic.next_join = 10**9
    return SimpleNamespace(
        rig=rig,
        core=core,
        clock=clock,
        state=state,
        agent=agent,
        sweeps=sweeps,
        guard=guard,
        supervisor=supervisor,
        periodic=periodic,
        handlers=handlers,
    )


@pytest.fixture
def lifecycle(rig, clock):  # noqa: F811 - registers the shared fixture
    """A `run` pass over the real state and supervisor, Core's API mocked."""
    core = Mock()
    core.commands.return_value = []
    lc = process(rig, core, clock, state=rig.state)
    try:
        yield lc
    finally:
        lc.supervisor.stop()


def fresh_pull(lc):
    """Activation arms Core's visibility window: wait it out, then pull an empty page."""
    lc.clock.t += VISIBILITY_TIMEOUT_S
    lc.core.commands.return_value = []
    lc.agent.poll_once()
    assert lc.state.last_pull() == lc.clock.t


def admit(lc, jti):
    return rpc(lc.rig, jti=jti, iat=int(lc.clock.t), exp=int(lc.clock.t) + 300)["status"]


def last_report(lc):
    return lc.core.report_exchange_status.call_args.kwargs


def test_a_failing_sweep_is_reported_within_one_pass_and_recovery_on_the_next(lifecycle):
    lc = lifecycle
    lc.sweeps.return_value = False
    lc.periodic.run(1)
    assert lc.core.report_exchange_status.call_count == 1
    assert last_report(lc)["sweep_failing"] is True
    lc.sweeps.return_value = True
    lc.periodic.run(2)
    assert lc.core.report_exchange_status.call_count == 2
    assert last_report(lc)["sweep_failing"] is False


def test_a_durable_hold_reports_failing_until_released(lifecycle):
    lc = lifecycle
    lc.rig.state.hold_sweep()
    lc.periodic.run(1)
    assert last_report(lc)["sweep_failing"] is True
    lc.rig.state.finish_sweep()
    lc.periodic.run(2)
    assert last_report(lc)["sweep_failing"] is False


def test_a_raising_sweep_or_unreadable_state_reports_failing(lifecycle, monkeypatch):
    lc = lifecycle
    lc.sweeps.side_effect = RuntimeError("boom")
    lc.periodic.run(1)
    assert last_report(lc)["sweep_failing"] is True
    lc.sweeps.side_effect = None
    monkeypatch.setattr(lc.rig.state, "sweep_blocked", Mock(side_effect=OSError("disk")))
    lc.periodic.run(2)
    assert last_report(lc)["sweep_failing"] is True


def test_last_sweep_at_is_this_pass_in_utc(lifecycle, schema):
    lc = lifecycle
    lc.periodic.run(1)
    sent = last_report(lc)
    assert sent["last_sweep_at"].endswith("Z")
    jsonschema_rs.Draft202012Validator(schema, validate_formats=True).validate(sent)


def test_socket_serving_is_reported_as_it_is(lifecycle):
    lc = lifecycle
    assert lc.supervisor.serving is False
    lc.periodic.run(1)
    assert lc.supervisor.serving is True and lc.rig.config.exchange_socket.exists()
    assert last_report(lc)["socket_serving"] is True
    lc.supervisor.stop()
    assert lc.supervisor.serving is False
    lc.agent.exchange_config = replace(lc.rig.config, exchange_socket=None)
    lc.periodic.run(2)
    assert lc.supervisor.serving is False
    assert last_report(lc)["socket_serving"] is False


@pytest.mark.parametrize("missing", FIELDS)
def test_any_missing_setting_keeps_the_socket_down_and_stops_a_live_one(lifecycle, missing):
    lc = lifecycle
    off = replace(lc.rig.config, **{missing: None})
    lc.agent.exchange_config = off
    lc.periodic.run(1)
    assert not lc.supervisor.serving and not lc.rig.config.exchange_socket.exists()
    assert last_report(lc)["socket_serving"] is False  # IC-2's signal, flag off
    lc.agent.exchange_config = lc.rig.config
    lc.periodic.run(2)
    assert lc.supervisor.serving and last_report(lc)["socket_serving"] is True
    lc.agent.exchange_config = off  # FL2 withdraws a setting
    lc.periodic.run(3)
    assert not lc.supervisor.serving and not lc.rig.config.exchange_socket.exists()
    assert last_report(lc)["socket_serving"] is False


def test_a_bind_error_reports_not_serving_logs_once_and_retries(lifecycle, monkeypatch, caplog):
    caplog.set_level(logging.INFO)
    lc = lifecycle
    bind = SocketSupervisor.reconcile
    failing = Mock(side_effect=OSError(" ".join(SECRETS)))
    monkeypatch.setattr(SocketSupervisor, "reconcile", failing)
    for now in (1, 2, 3):
        lc.periodic.run(now)
        assert last_report(lc)["socket_serving"] is False
    assert failing.call_count == 3
    assert caplog.text.count("exchange socket unavailable") == 1
    lc.guard.enforce.assert_not_called()  # untouched timers: the pass ran its normal course
    monkeypatch.setattr(SocketSupervisor, "reconcile", bind)
    lc.periodic.run(4)
    assert last_report(lc)["socket_serving"] is True
    assert "exchange socket serving" in caplog.text
    for secret in SECRETS:
        assert secret not in caplog.text


def test_a_dead_listener_is_reported_down_then_rebound(lifecycle):
    lc = lifecycle
    lc.periodic.run(1)
    server = lc.supervisor._server
    server.shutdown()
    lc.supervisor._thread.join()
    assert lc.supervisor.serving is False
    lc.periodic.run(2)
    assert lc.supervisor.serving is True and lc.supervisor._server is not server
    assert last_report(lc)["socket_serving"] is True


def test_report_failures_never_stall_sweeps_convergence_or_polling(lifecycle, caplog):
    lc = lifecycle
    lc.core.report_exchange_status.side_effect = LEAKY
    lc.periodic.next_reapply = 10**9
    lc.periodic.next_sweep = 0
    lc.periodic.run(1)
    lc.guard.enforce.assert_called_once()
    assert lc.agent.poll_once() == 0  # the command loop is untouched
    lc.periodic.next_sweep = 0
    lc.periodic.run(2)  # within the transient floor: no second request
    assert lc.sweeps.call_count == 2 and lc.guard.enforce.call_count == 2
    assert lc.core.report_exchange_status.call_count == 1
    lc.core.report_exchange_status.side_effect = ExchangeStatusUnsupportedError()
    lc.clock.t += TRANSIENT_RETRY_S
    lc.periodic.run(3)
    lc.clock.t += 1
    lc.periodic.run(4)
    assert lc.core.report_exchange_status.call_count == 2
    assert lc.sweeps.call_count == 4
    for secret in SECRETS:
        assert secret not in caplog.text


def test_a_slow_sweep_never_shortens_the_retry_wait(lifecycle):
    lc = lifecycle

    def slow_sweep():
        lc.clock.t += 20.0
        return True

    lc.sweeps.side_effect = slow_sweep
    lc.core.report_exchange_status.side_effect = LEAKY
    started = lc.clock.t
    lc.periodic.run(0)
    failed_at = started + 20.0
    assert lc.core.report_exchange_status.call_count == 1
    lc.sweeps.side_effect = None
    lc.clock.t = failed_at + TRANSIENT_RETRY_S - 0.001
    lc.periodic.run(1)
    assert lc.core.report_exchange_status.call_count == 1  # >= 15 s after the failed attempt
    lc.core.report_exchange_status.side_effect = None
    lc.clock.t = failed_at + TRANSIENT_RETRY_S
    lc.periodic.run(2)
    assert lc.core.report_exchange_status.call_count == 2


def test_an_unlinked_socket_leaf_is_not_serving_and_is_rebound(lifecycle):
    lc = lifecycle
    lc.periodic.run(1)
    path = lc.rig.config.exchange_socket
    first = lc.supervisor._thread
    assert lc.supervisor.serving
    path.unlink()  # the accept thread is still alive, but no client can reach it
    assert first.is_alive()
    assert lc.supervisor.serving is False
    lc.periodic.run(2)
    assert last_report(lc)["socket_serving"] is True
    assert lc.supervisor.serving and lc.supervisor._thread is not first
    assert stat.S_ISSOCK(os.lstat(path).st_mode)
    assert admit(lc, "private-jti-leaf") == "unavailable"  # connected: an answer came back


def test_a_replaced_socket_leaf_is_not_serving(lifecycle):
    lc = lifecycle
    lc.periodic.run(1)
    path = lc.rig.config.exchange_socket
    path.unlink()
    impostor = socket.socket(socket.AF_UNIX)
    try:
        impostor.bind(str(path))  # another socket, a different inode, at the same path
        assert lc.supervisor.serving is False
        lc.periodic.run(2)  # the owned stale leaf is reclaimed and the listener rebound
        assert lc.supervisor.serving
        assert admit(lc, "private-jti-replaced") == "unavailable"
    finally:
        impostor.close()


def test_a_periodic_without_a_lifecycle_owner_never_reports_or_binds(rig, monkeypatch):  # noqa: F811
    periodic = entry.Periodic(Mock(waiting=False), Mock(), 0)
    periodic.run(1)
    assert periodic.socket_serving is False
    assert not rig.config.exchange_socket.exists()


# --- No Synapse admin: nothing can sweep ---------------------------------------------------


@pytest.mark.parametrize("missing", ["synapse", "config"])
def test_outstanding_cleanup_without_a_sweeper_reports_failing(rig, clock, missing):  # noqa: F811
    core = Mock()
    agent = Agent(core, SimpleNamespace(kinds=()), rig.state, rig.config)
    agent.exchange_synapse = None if missing == "synapse" else rig.synapse
    if missing == "config":
        agent.exchange_config = None
    assert agent.sweep_exchange() is True  # a bound ledger with no device: nothing to do
    # A device admitted two days ago is overdue for its 24-hour sweep, and nothing can run it.
    rig.state.record_exchanged_device(
        DEVICE, USER, marker="test-ledger", key_fingerprint=rig.signer.fingerprint, now=NOW - 172800
    )
    assert agent.sweep_exchange() is False
    assert agent.exchange_sweep_failing(False) is True
    reporter = ExchangeStatusReporter(core, rig.state, clock=clock)
    periodic = entry.Periodic(agent, Mock(), 0, reporter=reporter)
    periodic.next_reapply = periodic.next_sweep = periodic.next_join = 10**9
    periodic.run(1)
    assert core.report_exchange_status.call_args.kwargs["sweep_failing"] is True
    assert core.report_exchange_status.call_args.kwargs["socket_serving"] is False


@pytest.mark.parametrize("work", ["hold", "resweep", "sweep-work", "lost-ledger", "unreadable"])
def test_any_outstanding_exchange_state_without_a_sweeper_is_failing(rig, work):  # noqa: F811
    agent = Agent(Mock(), SimpleNamespace(kinds=()), rig.state, rig.config)
    exchange = rig.config.state_dir / "exchange"
    if work == "hold":
        rig.state.hold_sweep()
    elif work == "resweep":
        rig.state.record_resweep(USER, now=NOW)
    elif work == "sweep-work":
        rig.state.keep_sweep_work({"blocked": True, "recovery": None, "targets": []})
    elif work == "lost-ledger":
        (exchange / "devices.json").write_text("{torn")
    else:
        (exchange / "sweep.json").write_text("{torn")
    assert agent.sweep_exchange() is False
    assert agent.exchange_sweep_failing(False) is True


# --- Off -> on and restarts: no stale member set is admitted ---------------------------------


def member_command(revision, suffix, *, active=False):
    return {
        "command_id": f"c0ffee00-1111-4222-8333-{suffix:012d}",
        "kind": MEMBER_KIND,
        "expires_at": "2099-01-01T00:00:00Z",
        "payload": {"revision": revision, "active": active},
    }


def applying(current):
    """A member-set handler over whichever process is current (a restart replaces it)."""

    def handle(kind, payload):
        active = frozenset({SUB}) if payload["active"] else frozenset()
        inactive = frozenset() if payload["active"] else frozenset({SUB})
        kept = current.state.keep(MemberSet(payload["revision"], active, inactive, frozenset()))
        return Outcome(
            "succeeded",
            artefacts={"revision_applied": kept.in_force.revision},
            applied_new=kept.applied_new,
        )

    return handle


def test_off_to_on_waits_for_the_window_and_a_fresh_pull_despite_an_earlier_one(lifecycle):
    lc = lifecycle
    assert lc.rig.admit()["status"] == "ready"  # an earlier process recorded a pull at NOW
    lc.periodic.run(1)
    assert lc.supervisor.serving
    assert lc.state.last_pull() is None
    barrier = lc.rig.config.state_dir / "exchange" / "visibility_barrier.json"
    assert json.loads(barrier.read_text()) == {"until": NOW + VISIBILITY_TIMEOUT_S}
    assert stat.S_IMODE(barrier.stat().st_mode) == 0o600
    assert admit(lc, "private-jti-1") == "unavailable"
    lc.clock.t = NOW + VISIBILITY_TIMEOUT_S - 1
    lc.agent.poll_once()  # an empty page inside the window proves nothing
    assert lc.state.last_pull() is None
    assert admit(lc, "private-jti-2") == "unavailable"
    lc.clock.t = NOW + VISIBILITY_TIMEOUT_S
    lc.agent.poll_once()  # this process's own pull, once the window has passed
    assert lc.state.last_pull() == NOW + VISIBILITY_TIMEOUT_S
    assert admit(lc, "private-jti-3") == "ready"
    lc.periodic.run(2)  # serving already: the pull is not discarded again
    assert lc.state.last_pull() == NOW + VISIBILITY_TIMEOUT_S


def test_a_revocation_whose_result_report_fails_is_applied_never_stale(lifecycle):
    lc = lifecycle
    lc.periodic.run(1)
    fresh_pull(lc)
    lc.handlers.handle.side_effect = applying(lc)
    lc.core.commands.return_value = [member_command(2, 1)]
    lc.core.ack.return_value = {"cancelled": False}
    lc.core.result.side_effect = CoreUnavailableError("private-bearer")
    with pytest.raises(CoreUnavailableError):
        lc.agent.poll_once()
    # Recorded before its report: the revocation is in force and its hold is released.
    assert lc.state.member_set().revision == 2
    assert lc.state.member_sync_hold() is None
    assert admit(lc, "private-jti-4") == "ended"


def test_an_unapplied_command_keeps_admission_closed_after_activation(lifecycle):
    lc = lifecycle
    lc.periodic.run(1)
    fresh_pull(lc)
    lc.core.commands.return_value = [member_command(2, 2), member_command(3, 3)]
    lc.core.ack.return_value = {"cancelled": False}
    lc.handlers.handle.side_effect = OSError("disk full")
    with pytest.raises(OSError):
        lc.agent.poll_once()
    assert lc.state.member_sync_hold() == 3  # retained before the first command ran
    assert admit(lc, "private-jti-5") == "unavailable"  # at once, not when the pull ages
    lc.core.commands.return_value = []  # Core hides both until their visibility timeout
    pulled = lc.state.last_pull()
    lc.clock.t += 2 * VISIBILITY_TIMEOUT_S
    lc.agent.poll_once()
    assert lc.state.last_pull() == pulled
    assert admit(lc, "private-jti-6") == "unavailable"


def restart(old, rig, core, clock, current):  # noqa: F811
    """The process stops (its listener with it) and a brand-new one starts and activates."""
    old.supervisor.stop()
    new = process(rig, core, clock, handle=applying(current))
    current.state = new.state
    new.periodic.run(0)
    assert new.supervisor.serving
    return new


@pytest.fixture
def restarts(rig, clock):  # noqa: F811
    core = Mock()
    core.commands.return_value = []
    core.ack.return_value = {"cancelled": False}
    current = SimpleNamespace(state=None)
    first = process(rig, core, clock, handle=applying(current))
    current.state = first.state
    first.periodic.run(0)
    fresh_pull(first)
    assert admit(first, "private-jti-before") == "ready"
    procs = [first]
    try:
        yield SimpleNamespace(rig=rig, core=core, clock=clock, current=current, procs=procs)
    finally:
        for proc in procs:
            proc.supervisor.stop()


def empty_polls_stay_unavailable(proc, until):
    proc.core.commands.return_value = []
    while proc.clock.t < until:
        proc.agent.poll_once()
        assert proc.state.last_pull() is None
        assert admit(proc, f"private-jti-{proc.clock.t}") == "unavailable"
        proc.clock.t += 60


@pytest.mark.parametrize("stays_active", [False, True])
def test_restart_after_a_failed_result_report_waits_for_the_rest_of_the_page(
    restarts, stays_active
):
    """(a) `[rev=2, rev=3]`: rev 2 applies and its result report fails before rev 3 runs."""
    r = restarts
    first = r.procs[0]
    r.core.commands.return_value = [
        member_command(2, 2, active=True),
        member_command(3, 3, active=stays_active),
    ]
    r.core.result.side_effect = CoreUnavailableError("private-bearer")
    with pytest.raises(CoreUnavailableError):
        first.agent.poll_once()
    assert first.state.member_set().revision == 2
    assert first.state.member_sync_hold() == 3
    r.core.result.side_effect = None
    restarted_at = r.clock.t = r.clock.t + 10  # well before Core's 300 s
    second = restart(first, r.rig, r.core, r.clock, r.current)
    r.procs.append(second)
    empty_polls_stay_unavailable(second, restarted_at + VISIBILITY_TIMEOUT_S + 120)
    # The window has passed, but rev 3 is still awaited: no empty page reopens admission.
    assert second.state.member_sync_hold() == 3
    r.core.commands.return_value = [member_command(3, 3, active=stays_active)]
    second.agent.poll_once()
    assert second.state.member_sync_hold() is None
    r.core.commands.return_value = []
    second.agent.poll_once()
    assert second.state.last_pull() == r.clock.t
    assert admit(second, "private-jti-after") == ("ready" if stays_active else "ended")


def test_restart_after_a_failed_ack_waits_for_the_revocation(restarts):
    """(b) The ack fails before restart: the revocation was never applied."""
    r = restarts
    first = r.procs[0]
    r.core.commands.return_value = [member_command(2, 2)]
    r.core.ack.side_effect = CoreUnavailableError("private-bearer")
    with pytest.raises(CoreUnavailableError):
        first.agent.poll_once()
    assert first.state.member_set().revision == 1
    assert first.state.member_sync_hold() == 2
    assert admit(first, "private-jti-acked") == "unavailable"
    r.core.ack.side_effect = None
    restarted_at = r.clock.t = r.clock.t + 10
    second = restart(first, r.rig, r.core, r.clock, r.current)
    r.procs.append(second)
    empty_polls_stay_unavailable(second, restarted_at + VISIBILITY_TIMEOUT_S + 120)
    r.core.commands.return_value = [member_command(2, 2)]  # redelivered after its timeout
    second.agent.poll_once()
    r.core.commands.return_value = []
    second.agent.poll_once()
    assert second.state.last_pull() == r.clock.t
    assert admit(second, "private-jti-revoked") == "ended"


def test_restart_after_a_lost_pull_answer_waits_out_the_window(restarts):
    """(c) The pull reached Core and its answer was lost: the window is durable."""
    r = restarts
    first = r.procs[0]
    lost_at = r.clock.t
    r.core.commands.side_effect = CoreUnavailableError("private-bearer")
    with pytest.raises(CoreUnavailableError):
        first.agent.poll_once()
    assert State(r.rig.config.state_dir).visibility_barrier() == lost_at + VISIBILITY_TIMEOUT_S
    r.core.commands.side_effect = None
    restarted_at = r.clock.t = lost_at + 10
    second = restart(first, r.rig, r.core, r.clock, r.current)
    r.procs.append(second)
    empty_polls_stay_unavailable(second, restarted_at + VISIBILITY_TIMEOUT_S)
    r.clock.t = restarted_at + VISIBILITY_TIMEOUT_S
    second.agent.poll_once()
    assert second.state.last_pull() == r.clock.t
    assert admit(second, "private-jti-window") == "ready"


def test_a_lost_pull_answer_holds_a_new_process_that_does_not_activate(rig, clock):  # noqa: F811
    """The barrier itself is durable: a later process that never binds (`once`) honours it."""
    core = Mock()
    core.commands.side_effect = CoreUnavailableError("private-bearer")
    agent = Agent(
        core, SimpleNamespace(kinds=(MEMBER_KIND,)), rig.state, rig.config, wall_time=clock
    )
    with pytest.raises(CoreUnavailableError):
        agent.poll_once()
    core.commands.side_effect = None
    core.commands.return_value = []
    clock.t = NOW + 100
    later = Agent(
        core,
        SimpleNamespace(kinds=(MEMBER_KIND,)),
        State(rig.config.state_dir),
        rig.config,
        wall_time=clock,
    )
    later.poll_once()
    assert rig.state.last_pull() == NOW  # the pull recorded before the lost answer
    clock.t = NOW + VISIBILITY_TIMEOUT_S
    later.poll_once()
    assert rig.state.last_pull() == NOW + VISIBILITY_TIMEOUT_S


@pytest.mark.parametrize("corrupt", ["{bad", "[]", '{"until": "soon"}', '{"until": 1e999}'])
def test_an_unreadable_barrier_is_a_full_window(rig, clock, corrupt):  # noqa: F811
    (rig.config.state_dir / "exchange" / "visibility_barrier.json").write_text(corrupt)
    core = Mock()
    core.commands.return_value = []
    agent = Agent(
        core, SimpleNamespace(kinds=(MEMBER_KIND,)), rig.state, rig.config, wall_time=clock
    )
    rig.state.record_pull(now=NOW - 601)
    agent.poll_once()
    assert rig.state.last_pull() == NOW - 601
    assert rig.state.visibility_barrier() == NOW + VISIBILITY_TIMEOUT_S
    clock.t = NOW + VISIBILITY_TIMEOUT_S
    agent.poll_once()
    assert rig.state.last_pull() == NOW + VISIBILITY_TIMEOUT_S


def test_a_barrier_set_by_a_clock_now_behind_is_clamped(rig, clock):  # noqa: F811
    rig.state.keep_visibility_barrier(NOW + 10 * 86400)
    core = Mock()
    core.commands.return_value = []
    agent = Agent(
        core, SimpleNamespace(kinds=(MEMBER_KIND,)), rig.state, rig.config, wall_time=clock
    )
    agent.poll_once()
    assert rig.state.visibility_barrier() == NOW + VISIBILITY_TIMEOUT_S
    clock.t = NOW + VISIBILITY_TIMEOUT_S
    agent.poll_once()
    assert rig.state.last_pull() == NOW + VISIBILITY_TIMEOUT_S


def test_the_window_is_injectable(rig, clock):  # noqa: F811
    core = Mock()
    core.commands.return_value = []
    agent = Agent(
        core,
        SimpleNamespace(kinds=(MEMBER_KIND,)),
        rig.state,
        rig.config,
        visibility_timeout_s=5.0,
        wall_time=clock,
    )
    agent.forget_pull()
    agent.poll_once()
    assert rig.state.last_pull() is None
    clock.t = NOW + 5.0
    agent.poll_once()
    assert rig.state.last_pull() == NOW + 5.0


# --- The built `__main__`: release floor ----------------------------------------------------


@pytest.fixture
def built(rig, monkeypatch):  # noqa: F811 - registers the shared fixture
    config = replace(rig.config, synapse_url="http://synapse.test", synapse_token="private-admin")
    monkeypatch.setattr(entry.Config, "from_env", lambda _: config)
    monkeypatch.setattr(entry, "Synapse", Mock(return_value=rig.synapse))
    monkeypatch.setattr(entry.Handlers, "reapply", lambda _: None)
    monkeypatch.setattr(
        entry.Handlers, "repair_legacy_rooms", lambda *a, **k: Outcome("succeeded", artefacts={})
    )
    monkeypatch.setattr(entry.Agent, "poll_once", lambda *args, **kwargs: 0)
    monkeypatch.setattr(entry.Agent, "sweep_exchange", lambda _: True)
    monkeypatch.setattr(
        entry, "make_server", lambda *args: SimpleNamespace(serve_forever=lambda: None)
    )
    reports = []

    def record(api, **body):
        reports.append(body | {"socket_exists": config.exchange_socket.exists()})

    monkeypatch.setattr(CoreApi, "report_exchange_status", record)
    passes = []

    def sleep(_):
        passes.append(config.exchange_socket.exists())
        if len(passes) >= 2:
            raise KeyboardInterrupt

    monkeypatch.setattr(entry.time, "sleep", sleep)
    return SimpleNamespace(config=config, reports=reports, passes=passes, rig=rig)


def test_run_starts_the_socket_with_all_three_settings_and_stops_it_on_exit(built):
    with pytest.raises(KeyboardInterrupt):
        entry.main(["tenant_agent", "run"])
    assert built.passes == [True, True]
    assert [r["socket_serving"] for r in built.reports] == [True, True]
    assert all(r["socket_exists"] and r["sweep_failing"] is False for r in built.reports)
    assert not built.config.exchange_socket.exists()  # `finally: supervisor.stop()`


@pytest.mark.parametrize("missing", FIELDS)
def test_run_without_all_three_settings_reports_and_never_binds(built, monkeypatch, missing):
    config = replace(built.config, **{missing: None})
    monkeypatch.setattr(entry.Config, "from_env", lambda _: config)
    bind = Mock(side_effect=AssertionError("socket started without its settings"))
    monkeypatch.setattr(exchange_socket._Server, "server_bind", bind)
    with pytest.raises(KeyboardInterrupt):
        entry.main(["tenant_agent", "run"])
    bind.assert_not_called()
    assert built.passes == [False, False]
    assert [r["socket_serving"] for r in built.reports] == [False, False]
    assert not built.rig.config.exchange_socket.exists()


@pytest.mark.parametrize(
    "argv", [["reapply"], ["repair-legacy-rooms"], ["repair-legacy-rooms", "--dry-run"]]
)
def test_other_modes_never_start_the_socket_or_report(built, monkeypatch, argv):
    start = Mock(side_effect=AssertionError("socket started outside run"))
    monkeypatch.setattr(SocketSupervisor, "reconcile", start)
    assert entry.main(["tenant_agent", *argv]) == 0
    start.assert_not_called()
    assert built.reports == []
    assert not built.config.exchange_socket.exists()


def once(built):
    return entry.main(["tenant_agent", "once"])


@pytest.fixture
def once_clock(built, monkeypatch):
    """Wall-clock seconds for separate `once` invocations (each a fresh process's objects)."""
    now = Clock(0.0)
    # One hand-moved clock for both: a test that needs them apart injects its own.
    monkeypatch.setattr("tenant_agent.agent.time", SimpleNamespace(time=now, monotonic=now))
    bind = Mock(side_effect=AssertionError("once bound the socket"))
    monkeypatch.setattr(exchange_socket._Server, "server_bind", bind)
    monkeypatch.setattr(SocketSupervisor, "reconcile", bind)
    yield now
    bind.assert_not_called()
    assert not built.config.exchange_socket.exists()


def test_once_reports_not_serving_and_never_binds(built, once_clock):
    assert once(built) == 0
    (sent,) = built.reports
    assert sent["socket_serving"] is False and sent["sweep_failing"] is False
    assert sent["last_sweep_at"].endswith("Z")


@pytest.mark.parametrize(
    ("error", "schedule"),
    [
        (
            ExchangeStatusUnsupportedError,
            [
                (0, True),
                (59, False),
                (60, True),
                (359, False),
                (360, True),
                (1259, False),
                (1260, True),
            ],
        ),
        (CoreUnavailableError, [(0, True), (14, False), (15, True), (29, False), (30, True)]),
    ],
)
def test_once_keeps_the_retry_spacing_across_invocations(
    built, once_clock, monkeypatch, error, schedule
):
    attempts = Mock(side_effect=error("private-bearer"))
    monkeypatch.setattr(CoreApi, "report_exchange_status", attempts)
    for at, expected in schedule:
        once_clock.t = float(at)
        before = attempts.call_count
        assert once(built) == 0
        assert (attempts.call_count > before) is expected, at
    path = built.config.state_dir / "exchange" / "status_report.json"
    assert stat.S_IMODE(path.stat().st_mode) == 0o600
    attempts.side_effect = None
    once_clock.t += UNSUPPORTED_BACKOFF_S[-1]
    assert once(built) == 0
    assert json.loads(path.read_text()) == {"not_before": None, "unsupported": 0, "failing": False}


def test_once_latches_an_unreported_failure_across_invocations(built, once_clock, monkeypatch):
    sent = []
    failing = Mock(side_effect=CoreUnavailableError("private-bearer"))
    monkeypatch.setattr(CoreApi, "report_exchange_status", failing)
    monkeypatch.setattr(entry.Agent, "sweep_exchange", lambda _: False)
    assert once(built) == 0
    latched = failing.call_args.kwargs["last_sweep_at"]
    monkeypatch.setattr(entry.Agent, "sweep_exchange", lambda _: True)
    monkeypatch.setattr(CoreApi, "report_exchange_status", lambda api, **body: sent.append(body))
    once_clock.t = TRANSIENT_RETRY_S
    assert once(built) == 0
    assert sent[-1] == {"socket_serving": False, "sweep_failing": True, "last_sweep_at": latched}
    once_clock.t += 1
    assert once(built) == 0
    assert sent[-1]["sweep_failing"] is False and sent[-1]["last_sweep_at"] != latched


def test_once_confirms_the_stop_after_run_and_honours_runs_back_off(built, monkeypatch):
    now = Clock(0.0)
    # One hand-moved clock for both: a test that needs them apart injects its own.
    monkeypatch.setattr("tenant_agent.agent.time", SimpleNamespace(time=now, monotonic=now))
    with pytest.raises(KeyboardInterrupt):
        entry.main(["tenant_agent", "run"])
    assert [r["socket_serving"] for r in built.reports] == [True, True]
    # `run` was stopped right after a report failed: its spacing outlives the process.
    monkeypatch.setattr(
        CoreApi, "report_exchange_status", Mock(side_effect=CoreUnavailableError("down"))
    )
    built.passes.clear()
    with pytest.raises(KeyboardInterrupt):
        entry.main(["tenant_agent", "run"])
    reports = built.reports
    monkeypatch.setattr(
        CoreApi,
        "report_exchange_status",
        lambda api, **body: reports.append(body | {"socket_exists": False}),
    )
    bind = Mock(side_effect=AssertionError("once bound the socket"))
    monkeypatch.setattr(SocketSupervisor, "reconcile", bind)
    count = len(reports)
    now.t = TRANSIENT_RETRY_S - 1
    assert entry.main(["tenant_agent", "once"]) == 0
    assert len(reports) == count  # still inside `run`'s transient wait
    now.t = TRANSIENT_RETRY_S
    assert entry.main(["tenant_agent", "once"]) == 0
    assert reports[-1]["socket_serving"] is False  # IC-2: the stop, confirmed by `once`
    bind.assert_not_called()


def test_once_still_sweeps_and_reports_when_its_poll_fails(built, once_clock, monkeypatch):
    swept = Mock(return_value=True)
    monkeypatch.setattr(entry.Agent, "sweep_exchange", lambda _: swept())
    monkeypatch.setattr(
        entry.Agent, "poll_once", Mock(side_effect=CoreUnavailableError("private-bearer"))
    )
    assert once(built) == 1  # the failure is the exit status, after the sweep and report
    swept.assert_called_once()
    assert built.reports[-1]["socket_serving"] is False


def test_run_logs_no_secret_through_report_and_socket_failures(built, monkeypatch, caplog):
    caplog.set_level(logging.DEBUG)
    monkeypatch.setattr(CoreApi, "report_exchange_status", Mock(side_effect=LEAKY))
    monkeypatch.setattr(SocketSupervisor, "reconcile", Mock(side_effect=ValueError(str(LEAKY))))
    with pytest.raises(KeyboardInterrupt):
        entry.main(["tenant_agent", "run"])
    assert "exchange status report unavailable" in caplog.text
    assert "exchange socket unavailable" in caplog.text
    for secret in SECRETS:
        assert secret not in caplog.text


# --- The visibility window is measured when the page is requested ---------------------------


def test_a_page_requested_inside_the_window_never_refreshes_the_pull(rig, clock):  # noqa: F811
    """Core selects the page when the request arrives: one requested at 299 s and answered
    empty at 301 s proves nothing, and the next request, made at 301 s, does."""
    core = Mock()
    agent = Agent(
        core, SimpleNamespace(kinds=(MEMBER_KIND,)), rig.state, rig.config, wall_time=clock
    )
    agent.forget_pull()  # armed at NOW on both clocks

    def answered_late(kinds, wait_s):
        clock.t = NOW + VISIBILITY_TIMEOUT_S + 1
        return []

    clock.t = NOW + VISIBILITY_TIMEOUT_S - 1
    core.commands.side_effect = answered_late
    agent.poll_once()
    assert rig.state.last_pull() is None
    core.commands.side_effect = None
    core.commands.return_value = []
    agent.poll_once()  # requested at 301 s
    assert rig.state.last_pull() == NOW + VISIBILITY_TIMEOUT_S + 1


def test_a_forward_wall_clock_step_never_ends_the_window_early(rig, clock):  # noqa: F811
    elapsed = Clock(0.0)
    core = Mock()
    core.commands.return_value = []
    agent = Agent(
        core,
        SimpleNamespace(kinds=(MEMBER_KIND,)),
        rig.state,
        rig.config,
        wall_time=clock,
        monotonic=elapsed,
    )
    agent.forget_pull()
    clock.t, elapsed.t = NOW + 400, 10.0  # the wall clock jumps; only 10 s have passed
    agent.poll_once()
    assert rig.state.last_pull() is None
    elapsed.t = VISIBILITY_TIMEOUT_S - 1
    agent.poll_once()
    assert rig.state.last_pull() is None
    elapsed.t = VISIBILITY_TIMEOUT_S
    agent.poll_once()
    assert rig.state.last_pull() == NOW + 400


# --- The member sync hold: in memory, on replay, and only after a durable record -------------


def test_a_failed_hold_write_closes_admission_while_the_pull_is_fresh(rig, monkeypatch):  # noqa: F811
    """A revocation arrives, its hold cannot be written, and its ack fails: the pull is
    seconds old, yet admission closes at once."""
    core = Mock()
    core.commands.return_value = [member_command(2, 41)]
    core.ack.side_effect = CoreUnavailableError("private-bearer")
    handlers = SimpleNamespace(kinds=(MEMBER_KIND,), handle=Mock())
    agent = Agent(core, handlers, rig.state, rig.config)
    assert rig.admit()["status"] == "ready"
    write = rig.state._write_exchange

    def failing(name, value, **kwargs):
        if name == "member_sync_hold.json":
            raise OSError("disk full")
        return write(name, value, **kwargs)

    monkeypatch.setattr(rig.state, "_write_exchange", failing)
    with pytest.raises(CoreUnavailableError):
        agent.poll_once()
    handlers.handle.assert_not_called()
    assert not (rig.config.state_dir / "exchange" / "member_sync_hold.json").exists()
    assert rig.state.last_pull() == NOW  # fresh: well inside PULL_MAX_AGE_S
    assert rig.state.member_sync_hold() == 2  # held in memory
    assert rig.admit()["status"] == "unavailable"


class ProcessExit(BaseException):
    """The process stops here: nothing after it runs, and no handler catches it."""


@pytest.mark.parametrize("higher", [False, True])
def test_a_result_recorded_before_a_crash_releases_its_hold_on_replay(
    rig,  # noqa: F811
    clock,
    monkeypatch,
    higher,
):
    """The process records rev 2's result and stops before releasing the hold. Core accepts
    the replayed result and never sends rev 2 again: the replay itself releases the hold, but
    never a hold on rev 3 that is still awaited."""
    core = Mock()
    core.ack.return_value = {"cancelled": False}
    current = SimpleNamespace(state=rig.state)
    handlers = SimpleNamespace(kinds=(MEMBER_KIND,), handle=applying(current))
    rev2, rev3 = member_command(2, 51), member_command(3, 52)
    core.commands.return_value = [rev2, rev3] if higher else [rev2]
    agent = Agent(core, handlers, rig.state, rig.config, wall_time=clock)
    monkeypatch.setattr(rig.state, "clear_member_sync_hold", Mock(side_effect=ProcessExit()))
    with pytest.raises(ProcessExit):
        agent.poll_once()
    assert rig.state.result(rev2["command_id"])["status"] == "succeeded"
    assert rig.state.member_set().revision == 2
    assert rig.state.member_sync_hold() == (3 if higher else 2)
    core.result.assert_not_called()

    clock.t = NOW + 10
    state = State(rig.config.state_dir)  # restart
    current.state = rig.service.state = state
    agent = Agent(core, handlers, state, rig.config, wall_time=clock)
    core.commands.return_value = [rev2]  # redelivered; rev 3 is still hidden
    assert agent.poll_once() == 1
    assert core.ack.call_count == 1  # replayed, never executed twice
    replayed_id, replayed = core.result.call_args.args
    assert replayed_id == rev2["command_id"] and replayed["status"] == "succeeded"
    assert state.member_set().revision == 2
    assert state.member_sync_hold() == (3 if higher else None)
    assert State(rig.config.state_dir).member_sync_hold() == (3 if higher else None)
    core.commands.return_value = []
    agent.poll_once()
    assert state.last_pull() == (NOW if higher else NOW + 10)
    assert rig.admit(iat=NOW + 10)["status"] == ("unavailable" if higher else "ended")


@pytest.mark.parametrize(
    "status", ["expired", "invalid_payload", "internal_error", "service_unhealthy"]
)
def test_a_replayed_failure_never_releases_a_hold(rig, clock, status):  # noqa: F811
    """Even a hold the set in force would satisfy: only an applied result releases one."""
    command = member_command(2, 53)
    rig.state.keep(MemberSet(2, frozenset({SUB}), frozenset(), frozenset()))
    rig.state.record(command["command_id"], Outcome("failed", status).as_dict())
    rig.state.hold_member_sync(2)
    core = Mock()
    core.commands.return_value = [command]
    agent = Agent(
        core, SimpleNamespace(kinds=(MEMBER_KIND,)), rig.state, rig.config, wall_time=clock
    )
    assert agent.poll_once() == 1
    assert rig.state.member_sync_hold() == 2


def test_a_hold_of_unknown_revision_is_released_only_by_a_newly_applied_set(rig, clock):  # noqa: F811
    """A replay proves only what was applied before; a hold whose revision could not be read
    waits for a set applied now."""
    core = Mock()
    core.ack.return_value = {"cancelled": False}
    current = SimpleNamespace(state=rig.state)
    handlers = SimpleNamespace(kinds=(MEMBER_KIND,), handle=applying(current))
    agent = Agent(core, handlers, rig.state, rig.config, wall_time=clock)
    replayed = member_command(2, 57)
    rig.state.keep(MemberSet(2, frozenset(), frozenset({SUB}), frozenset()))
    rig.state.record(replayed["command_id"], Outcome("succeeded").as_dict())
    rig.state.hold_member_sync_in_memory(None)
    core.commands.return_value = [replayed]
    agent.poll_once()
    assert rig.state.member_sync_hold() is not None
    core.commands.return_value = [member_command(3, 58)]
    agent.poll_once()
    assert rig.state.member_set().revision == 3
    assert rig.state.member_sync_hold() is None


def test_a_result_that_cannot_be_recorded_never_releases_the_hold(rig, clock, monkeypatch):  # noqa: F811
    """Ordering: the hold is released only after `State.record` succeeds."""
    core = Mock()
    core.ack.return_value = {"cancelled": False}
    current = SimpleNamespace(state=rig.state)
    handlers = SimpleNamespace(kinds=(MEMBER_KIND,), handle=applying(current))
    core.commands.return_value = [member_command(2, 54)]
    agent = Agent(core, handlers, rig.state, rig.config, wall_time=clock)
    monkeypatch.setattr(rig.state, "record", Mock(side_effect=OSError("disk full")))
    with pytest.raises(OSError):
        agent.poll_once()
    assert rig.state.member_set().revision == 2  # applied, but its result is not recorded
    assert rig.state.member_sync_hold() == 2
    assert State(rig.config.state_dir).member_sync_hold() == 2
    core.result.assert_not_called()
    core.commands.return_value = []
    clock.t = NOW + 10
    agent.poll_once()
    assert rig.state.last_pull() == NOW
    assert rig.admit(iat=NOW + 10)["status"] == "unavailable"


def test_the_member_set_and_result_are_flushed_before_the_hold_is_released(
    rig,  # noqa: F811
    clock,
    monkeypatch,
):
    """Power loss, not only a crash: the set in force and its result are flushed (file, then
    rename, then directory) before the hold that protects them is released."""
    core = Mock()
    core.ack.return_value = {"cancelled": False}
    current = SimpleNamespace(state=rig.state)
    handlers = SimpleNamespace(kinds=(MEMBER_KIND,), handle=applying(current))
    command = member_command(2, 55)
    core.commands.return_value = [command]
    agent = Agent(core, handlers, rig.state, rig.config, wall_time=clock)
    events, paths = [], {}
    real_open, real_fsync, real_replace = os.open, os.fsync, os.replace

    def open_(path, *args, **kwargs):
        fd = real_open(path, *args, **kwargs)
        paths[fd] = Path(path)
        return fd

    def fsync(fd):
        events.append(("fsync", paths.get(fd)))
        return real_fsync(fd)

    def replace_(source, target):
        events.append(("replace", Path(target)))
        return real_replace(source, target)

    clear = rig.state.clear_member_sync_hold

    def clear_(*args, **kwargs):
        events.append(("clear", None))
        return clear(*args, **kwargs)

    monkeypatch.setattr(os, "open", open_)
    monkeypatch.setattr(os, "fsync", fsync)
    monkeypatch.setattr(os, "replace", replace_)
    monkeypatch.setattr(rig.state, "clear_member_sync_hold", clear_)
    agent.poll_once()
    assert rig.state.member_sync_hold() is None
    released = events.index(("clear", None))
    state_dir = rig.config.state_dir
    ledger = state_dir / "ledger"
    for target in (state_dir / "member_set.json", ledger / f"{command['command_id']}.json"):
        renamed = max(i for i, e in enumerate(events) if e == ("replace", target))
        flushed = max(
            i
            for i, e in enumerate(events[:renamed])
            if e == ("fsync", target.with_name(f".{target.name}.tmp"))
        )
        directory = events.index(("fsync", target.parent), renamed)
        assert flushed < renamed < directory < released, target.name


# --- The report: a clamped deadline is stored, a latch must meet the contract ---------------


def test_a_clamped_deadline_is_stored_for_every_later_reporter(rig, api, monkeypatch):  # noqa: F811
    """A deadline left by a clock now behind is shortened once, to 900 s, for good: fresh
    reporters (each `once`) keep that deadline instead of starting their own 900 s."""
    rig.state.keep_status_report({"not_before": 10060.0, "unsupported": 3, "failing": False})
    path = rig.config.state_dir / "exchange" / "status_report.json"
    sent = []
    monkeypatch.setattr(api, "_opener", opener(sent))
    now = Clock(1000.0)
    assert report(ExchangeStatusReporter(api, State(rig.config.state_dir), clock=now)) is False
    assert json.loads(path.read_text())["not_before"] == 1000.0 + UNSUPPORTED_BACKOFF_S[-1]
    now.t = 1899.0
    assert report(ExchangeStatusReporter(api, State(rig.config.state_dir), clock=now)) is False
    assert json.loads(path.read_text())["not_before"] == 1900.0
    assert sent == []
    now.t = 1900.0
    assert report(ExchangeStatusReporter(api, State(rig.config.state_dir), clock=now)) is True
    assert len(sent) == 1
    assert json.loads(path.read_text()) == {"not_before": None, "unsupported": 0, "failing": False}


def test_once_keeps_a_clamped_deadline_across_invocations(built, once_clock):
    state = State(built.config.state_dir)
    state.keep_status_report({"not_before": 10060.0, "unsupported": 3, "failing": False})
    path = built.config.state_dir / "exchange" / "status_report.json"
    once_clock.t = 1000.0
    assert once(built) == 0
    assert built.reports == []
    assert json.loads(path.read_text())["not_before"] == 1900.0
    once_clock.t = 1899.0
    assert once(built) == 0
    assert built.reports == []
    once_clock.t = 1900.0
    assert once(built) == 0
    assert len(built.reports) == 1


def test_a_latch_with_an_impossible_date_reports_a_valid_failure(rig, api, monkeypatch):  # noqa: F811
    latch = rig.config.state_dir / "exchange" / "sweep_failure_latch.json"
    latch.write_text('{"last_sweep_at": "2026-02-31T00:00:00.000Z"}')
    with pytest.raises(ValueError):
        rig.state.sweep_failure_latch()
    sent = []
    monkeypatch.setattr(api, "_opener", opener(sent))
    reporter = ExchangeStatusReporter(api, State(rig.config.state_dir), clock=Clock(0.0))
    assert report(reporter, serving=True, at="2026-12-12T00:00:01.000Z") is True
    (call,) = sent
    assert call.request.get_method() == "POST"
    assert json.loads(call.request.data) == {
        "socket_serving": True,
        "sweep_failing": True,
        "last_sweep_at": "2026-12-12T00:00:01.000Z",
    }
    assert not latch.exists()


# --- No Synapse admin: a ledger lost after the exchange was active --------------------------


def test_a_missing_ledger_after_exchange_history_is_failing_without_a_sweeper(rig):  # noqa: F811
    rig.state.keep_sweep_work({"blocked": False, "recovery": None, "targets": []})
    (rig.config.state_dir / "exchange" / "devices.json").unlink()
    state = State(rig.config.state_dir)
    assert state.last_pull() == NOW
    agent = Agent(Mock(), SimpleNamespace(kinds=()), state, rig.config)
    agent.exchange_synapse = None
    swept = agent.sweep_exchange()
    assert swept is False
    assert agent.exchange_sweep_failing(swept) is True


def test_a_tenant_with_no_exchange_history_is_not_failing_without_a_sweeper(rig, tmp_path):  # noqa: F811
    agent = Agent(Mock(), SimpleNamespace(kinds=()), State(tmp_path / "virgin"), rig.config)
    agent.exchange_synapse = None
    swept = agent.sweep_exchange()
    assert swept is True
    assert agent.exchange_sweep_failing(swept) is False


# --- Transport ------------------------------------------------------------------------------


@pytest.mark.parametrize("route", ["commands", "report"])
def test_409_outside_a_command_ack_or_result_is_core_unavailable(api, monkeypatch, route):
    monkeypatch.setattr(api, "_opener", opener([], status=409))
    with pytest.raises(CoreUnavailableError) as raised:
        if route == "commands":
            api.commands((MEMBER_KIND,), 0)
        else:
            api.report_exchange_status(
                socket_serving=False, sweep_failing=False, last_sweep_at=sweep_instant()
            )
    assert not isinstance(raised.value, core_api.CommandGoneError)


def test_409_on_a_command_ack_or_result_is_gone(api, monkeypatch):
    monkeypatch.setattr(api, "_opener", opener([], status=409))
    command_id = "c0ffee00-1111-4222-8333-000000000056"
    with pytest.raises(core_api.CommandGoneError):
        api.ack(command_id)
    with pytest.raises(core_api.CommandGoneError):
        api.result(command_id, {"status": "succeeded"})


class TunnelSocket:
    """One end of a socket pair, standing in for the TCP connection to the proxy."""

    def __init__(self, sock):
        self._sock = sock

    def setsockopt(self, *args):
        pass

    def sendall(self, data):
        self._sock.sendall(data)

    def makefile(self, *args, **kwargs):
        return self._sock.makefile(*args, **kwargs)

    def close(self):
        self._sock.close()


@pytest.mark.parametrize("tunnelled", [True, False])
def test_tls_verifies_the_tunnel_destination_never_the_proxy(monkeypatch, tunnelled):
    from tenant_agent import synapse

    ours, proxy = socket.socketpair()
    proxy.sendall(b"HTTP/1.1 200 Connection established\r\n\r\n")
    dialled = []

    def open_within(host, port, deadline):
        dialled.append((host, port))
        return TunnelSocket(ours)

    monkeypatch.setattr(synapse, "_open_within", open_within)
    names = []

    class Context:
        def wrap_socket(self, sock, *, server_hostname, do_handshake_on_connect):
            names.append(server_hostname)
            return sock

    connection = synapse._DeadlineHTTPSConnection(
        "proxy.internal", port=3128, deadline=synapse._Deadline(5.0, None), context=Context()
    )
    if tunnelled:
        connection.set_tunnel("core.example.test", 443)
    try:
        with pytest.raises(OSError, match="not deadline-bound"):
            connection.connect()
    finally:
        ours.close()
        proxy.settimeout(1.0)
        request = proxy.recv(4096) if tunnelled else b""
        proxy.close()
    assert dialled == [("proxy.internal", 3128)]
    assert names == (["core.example.test"] if tunnelled else ["proxy.internal"])
    if tunnelled:
        assert request.startswith(b"CONNECT core.example.test:443 HTTP/1.1\r\n")


# --- A replay releases only what its own result proves, once durable ------------------------

# Captured at import, before `built` stubs the loop's poll and the report out.
_POLL_ONCE = Agent.poll_once
_REPORT = CoreApi.report_exchange_status


def reporting_failures(current, before=None):
    """Like `Handlers.handle`: a write that fails is reported as `internal_error`, not raised."""
    apply = applying(current)

    def handle(kind, payload):
        if before is not None:
            before(payload)
        try:
            return apply(kind, payload)
        except OSError:
            return Outcome("failed", "internal_error", "the agent failed unexpectedly")

    return handle


def restarted(rig, core, handlers, current, clock):  # noqa: F811
    state = State(rig.config.state_dir)
    current.state = state
    return state, Agent(core, handlers, state, rig.config, wall_time=clock)


def test_a_replay_never_releases_a_newer_set_whose_result_was_lost(rig, clock, monkeypatch):  # noqa: F811
    """rev 1's result is recorded; rev 2 is published but its result cannot be recorded. The
    replay of rev 1 proves rev 1 only: the hold on rev 2 stays."""
    core = Mock()
    core.ack.return_value = {"cancelled": False}
    current = SimpleNamespace(state=rig.state)
    handlers = SimpleNamespace(kinds=(MEMBER_KIND,), handle=applying(current))
    rev1, rev2 = member_command(1, 61), member_command(2, 62)
    agent = Agent(core, handlers, rig.state, rig.config, wall_time=clock)
    core.commands.return_value = [rev1]
    assert agent.poll_once() == 1
    assert rig.state.result(rev1["command_id"])["artefacts"] == {"revision_applied": 1}
    record = rig.state.record

    def failing(command_id, result):
        if command_id == rev2["command_id"]:
            raise OSError("disk full")
        return record(command_id, result)

    monkeypatch.setattr(rig.state, "record", failing)
    core.commands.return_value = [rev2]
    with pytest.raises(OSError):
        agent.poll_once()
    assert rig.state.member_set().revision == 2
    assert rig.state.result(rev2["command_id"]) is None
    assert rig.state.member_sync_hold() == 2

    state, agent = restarted(rig, core, handlers, current, clock)
    core.commands.return_value = [rev1]
    assert agent.poll_once() == 1
    assert state.member_sync_hold() == 2
    assert State(rig.config.state_dir).member_sync_hold() == 2


def test_a_replay_never_releases_a_set_whose_write_failed_after_its_rename(
    rig,  # noqa: F811
    clock,
    monkeypatch,
):
    """rev 2's result is recorded; rev 3's `member_set.json` is renamed into place but its
    directory flush fails (`EIO`): rev 3 fails with `internal_error` and is held. The replay
    of rev 2 proves rev 2 only: the hold on rev 3 stays."""
    core = Mock()
    core.ack.return_value = {"cancelled": False}
    current = SimpleNamespace(state=rig.state)
    state_dir = rig.config.state_dir
    armed = {"eio": False}
    flush = state_mod._fsync_directory

    def fsync_directory(path):
        if armed["eio"] and path == state_dir:
            armed["eio"] = False
            raise OSError(errno.EIO, "I/O error")
        return flush(path)

    monkeypatch.setattr(state_mod, "_fsync_directory", fsync_directory)
    arm = lambda payload: armed.update(eio=payload["revision"] == 3)  # noqa: E731
    handlers = SimpleNamespace(kinds=(MEMBER_KIND,), handle=reporting_failures(current, arm))
    rev2, rev3 = member_command(2, 63), member_command(3, 64)
    agent = Agent(core, handlers, rig.state, rig.config, wall_time=clock)
    core.commands.return_value = [rev2]
    assert agent.poll_once() == 1
    assert rig.state.member_sync_hold() is None
    core.commands.return_value = [rev3]
    assert agent.poll_once() == 1
    assert not armed["eio"]  # the flush failed, once
    assert rig.state.member_set().revision == 3  # renamed into place
    assert rig.state.result(rev3["command_id"])["error_code"] == "internal_error"
    assert rig.state.member_sync_hold() == 3

    state, agent = restarted(rig, core, handlers, current, clock)
    core.commands.return_value = [rev2]
    assert agent.poll_once() == 1
    assert core.result.call_args.args[1]["status"] == "succeeded"
    assert state.member_sync_hold() == 3
    assert State(state_dir).member_sync_hold() == 3


def real_handlers(state):
    """The production `Handlers` over `state`, with no engine and an empty LiveKit."""
    livekit = Mock()
    livekit.rooms.return_value = []
    return Handlers(None, None, RosterGuard(livekit, None, state), state)


def full_member_command(revision, suffix, *, active=False):
    """A member-set command whose payload `Handlers.handle` accepts."""
    return {
        "command_id": f"c0ffee00-1111-4222-8333-{suffix:012d}",
        "kind": MEMBER_KIND,
        "expires_at": "2099-01-01T00:00:00Z",
        "payload": {
            "revision": revision,
            "active_subjects": [SUB] if active else [],
            "inactive_subjects": [] if active else [SUB],
            "released_subjects": [],
        },
    }


def test_an_older_set_delivered_late_keeps_a_hold_of_unknown_revision(rig, clock):  # noqa: F811
    """rev 2 is in force and a hold's revision could not be read. rev 1, delivered for the
    first time to the production `Handlers.handle`, keeps rev 2 and applies nothing new: the
    hold stays."""
    rig.state.keep(MemberSet(2, frozenset(), frozenset({SUB}), frozenset()))
    rig.state.hold_member_sync_in_memory(None)
    core = Mock()
    core.ack.return_value = {"cancelled": False}
    agent = Agent(core, real_handlers(rig.state), rig.state, rig.config, wall_time=clock)
    core.commands.return_value = [full_member_command(1, 65, active=True)]
    assert agent.poll_once() == 1
    assert core.ack.call_count == 1  # a first delivery, not a replay
    reported = core.result.call_args.args[1]
    assert reported["status"] == "succeeded"
    assert reported["artefacts"]["revision_applied"] == 2
    assert rig.state.member_set().revision == 2
    assert rig.state.member_set().inactive == frozenset({SUB})
    assert rig.state.member_sync_hold() is not None
    core.commands.return_value = [full_member_command(3, 66)]
    agent.poll_once()
    assert core.result.call_args.args[1]["artefacts"]["revision_applied"] == 3
    assert rig.state.member_sync_hold() is None  # a set newly applied releases it


def test_a_replay_releases_nothing_until_its_result_is_durable(rig, clock, monkeypatch):  # noqa: F811
    """The result is renamed into `ledger/` but the directory flush fails (`EIO`) when it is
    recorded and again on the first replay: the hold stays, and the replay is not reported.
    Once a later replay flushes it, the hold clears."""
    core = Mock()
    core.ack.return_value = {"cancelled": False}
    current = SimpleNamespace(state=rig.state)
    handlers = SimpleNamespace(kinds=(MEMBER_KIND,), handle=applying(current))
    ledger = rig.config.state_dir / "ledger"
    failing = {"on": True}
    flush = state_mod._fsync_directory

    def fsync_directory(path):
        if failing["on"] and path == ledger:
            raise OSError(errno.EIO, "I/O error")
        return flush(path)

    monkeypatch.setattr(state_mod, "_fsync_directory", fsync_directory)
    command = member_command(2, 67)
    core.commands.return_value = [command]
    agent = Agent(core, handlers, rig.state, rig.config, wall_time=clock)
    with pytest.raises(OSError):
        agent.poll_once()
    assert rig.state.result(command["command_id"])["status"] == "succeeded"  # renamed
    assert State(rig.config.state_dir).member_sync_hold() == 2

    state, agent = restarted(rig, core, handlers, current, clock)
    with pytest.raises(OSError):
        agent.poll_once()
    core.result.assert_not_called()
    assert state.member_sync_hold() == 2
    assert State(rig.config.state_dir).member_sync_hold() == 2

    failing["on"] = False
    events = []
    flush_file, flush_directory = state_mod._fsync_file, state_mod._fsync_directory

    def tracing_file(path):
        events.append(("file", path))
        return flush_file(path)

    def tracing_directory(path):
        events.append(("directory", path))
        return flush_directory(path)

    clear = state.clear_member_sync_hold

    def tracing_clear(*args, **kwargs):
        events.append(("clear", None))
        return clear(*args, **kwargs)

    monkeypatch.setattr(state_mod, "_fsync_file", tracing_file)
    monkeypatch.setattr(state_mod, "_fsync_directory", tracing_directory)
    monkeypatch.setattr(state, "clear_member_sync_hold", tracing_clear)
    assert agent.poll_once() == 1
    # The result, `ledger/`, the set in force and the state directory: all four flushed
    # before the hold is released.
    assert ("clear", None) in events
    before = events[: events.index(("clear", None))]
    state_dir = rig.config.state_dir
    for flushed in (
        ("file", ledger / f"{command['command_id']}.json"),
        ("directory", ledger),
        ("file", state_dir / "member_set.json"),
        ("directory", state_dir),
    ):
        assert flushed in before, flushed
    assert core.ack.call_count == 1  # replayed, never executed twice
    assert core.result.call_args.args == (
        command["command_id"],
        state.result(command["command_id"]),
    )
    assert state.member_sync_hold() is None
    assert State(rig.config.state_dir).member_sync_hold() is None


@pytest.mark.parametrize("barrier", ["corrupt", "far_future"])
def test_a_repaired_barrier_also_waits_out_the_window_on_the_monotonic_clock(
    rig,  # noqa: F811
    clock,
    barrier,
):
    """A barrier replaced at wall 1000 ends no earlier than 300 monotonic seconds later, even
    when the wall clock steps to 1400 after 10."""
    path = rig.config.state_dir / "exchange" / "visibility_barrier.json"
    if barrier == "corrupt":
        path.write_text("{")
    else:
        rig.state.keep_visibility_barrier(1000.0 + 10 * 86400)
    rig.state.forget_pull()
    elapsed = Clock(0.0)
    core = Mock()
    core.commands.return_value = []
    agent = Agent(
        core,
        SimpleNamespace(kinds=(MEMBER_KIND,)),
        rig.state,
        rig.config,
        wall_time=clock,
        monotonic=elapsed,
    )
    clock.t = 1000.0
    agent.poll_once()
    assert rig.state.visibility_barrier() == 1000.0 + VISIBILITY_TIMEOUT_S
    assert rig.state.last_pull() is None
    clock.t, elapsed.t = 1400.0, 10.0  # the wall clock jumps; only 10 s have passed
    agent.poll_once()
    assert rig.state.last_pull() is None
    elapsed.t = VISIBILITY_TIMEOUT_S - 1
    agent.poll_once()
    assert rig.state.last_pull() is None
    elapsed.t = VISIBILITY_TIMEOUT_S
    agent.poll_once()
    assert rig.state.last_pull() == 1400.0


def test_a_visibility_barrier_without_a_ledger_is_exchange_history(rig, tmp_path):  # noqa: F811
    """A member-only tenant (no Synapse admin) is healthy; a barrier proves the exchange ran
    here, so a missing device ledger is then a ledger lost."""
    state = State(tmp_path / "member-only")
    state.keep(MemberSet(1, frozenset({SUB}), frozenset(), frozenset()))
    agent = Agent(Mock(), SimpleNamespace(kinds=()), state, rig.config)
    agent.exchange_synapse = None
    swept = agent.sweep_exchange()
    assert swept is True
    assert agent.exchange_sweep_failing(swept) is False
    state.keep_visibility_barrier(NOW + VISIBILITY_TIMEOUT_S)
    swept = agent.sweep_exchange()
    assert swept is False
    assert agent.exchange_sweep_failing(swept) is True


def test_the_loop_never_logs_the_reason_of_a_failed_command_pull(built, monkeypatch, caplog):
    """A proxy or Core answers `503` with a reason it chose: the loop logs the class only,
    never the chained cause."""
    marker = "private-proxy-reason"
    monkeypatch.setattr(entry.Agent, "poll_once", _POLL_ONCE)

    def open_(request, timeout):
        raise urllib.error.HTTPError(request.full_url, 503, marker, {}, io.BytesIO(marker.encode()))

    monkeypatch.setattr(
        core_api.urllib.request, "build_opener", lambda *handlers: SimpleNamespace(open=open_)
    )
    caplog.set_level(logging.DEBUG)
    with pytest.raises(KeyboardInterrupt):
        entry.main(["tenant_agent", "run"])
    assert "core unavailable (CoreUnavailableError), retrying" in caplog.text
    assert marker not in caplog.text
    for secret in SECRETS:
        assert secret not in caplog.text


# --- A replayed result proves the set in force is at least as recent as it ------------------


def test_a_partial_restore_older_than_a_replayed_result_stays_held(lifecycle):
    """rev 2 revokes the subject and its hold clears. A partial restore then brings back
    rev 1's `member_set.json`, with no hold, while rev 2's result survives in `ledger/`. Core
    delivers rev 2 again: its replay finds rev 1 in force, holds rev 2, and no empty page
    after Core's window ever readmits the subject on the stale set."""
    lc = lifecycle
    lc.handlers.handle = real_handlers(lc.state).handle
    lc.periodic.run(1)
    fresh_pull(lc)
    assert admit(lc, "private-jti-r1") == "ready"
    members = lc.rig.config.state_dir / "member_set.json"
    restored = members.read_bytes()
    revoke = full_member_command(2, 71)
    lc.core.ack.return_value = {"cancelled": False}
    lc.core.commands.return_value = [revoke]
    assert lc.agent.poll_once() == 1
    assert lc.state.member_sync_hold() is None
    assert admit(lc, "private-jti-r2") == "ended"

    members.write_bytes(restored)  # the partial restore
    assert lc.state.member_set().revision == 1
    assert State(lc.rig.config.state_dir).member_sync_hold() is None
    lc.core.commands.return_value = [revoke]  # redelivered
    assert lc.agent.poll_once() == 1
    assert lc.core.ack.call_count == 1  # a replay, never executed twice
    assert lc.core.result.call_args.args[1]["status"] == "succeeded"
    assert State(lc.rig.config.state_dir).member_sync_hold() == 2
    assert admit(lc, "private-jti-r3") == "unavailable"

    pulled = lc.state.last_pull()
    until = lc.clock.t + VISIBILITY_TIMEOUT_S + 120
    lc.core.commands.return_value = []
    while lc.clock.t < until:
        lc.clock.t += 60
        lc.agent.poll_once()
        assert lc.state.last_pull() == pulled
        assert admit(lc, f"private-jti-{lc.clock.t}") == "unavailable"


def test_an_unreadable_hold_during_a_replay_is_neither_confirmed_nor_reported(
    rig,  # noqa: F811
    clock,
    monkeypatch,
):
    """rev 2's result is renamed into `ledger/` but `ledger/`'s flush fails. After a restart,
    reading the hold fails (`EIO`) while rev 2 is replayed: nothing is confirmed, nothing is
    reported, and the hold stays. Once storage recovers, the redelivery confirms and
    releases it."""
    core = Mock()
    core.ack.return_value = {"cancelled": False}
    current = SimpleNamespace(state=rig.state)
    handlers = SimpleNamespace(kinds=(MEMBER_KIND,), handle=applying(current))
    ledger = rig.config.state_dir / "ledger"
    failing = {"ledger": True, "hold": False}
    flush = state_mod._fsync_directory

    def fsync_directory(path):
        if failing["ledger"] and path == ledger:
            raise OSError(errno.EIO, "I/O error")
        return flush(path)

    monkeypatch.setattr(state_mod, "_fsync_directory", fsync_directory)
    command = member_command(2, 72)
    core.commands.return_value = [command]
    agent = Agent(core, handlers, rig.state, rig.config, wall_time=clock)
    with pytest.raises(OSError):
        agent.poll_once()
    assert rig.state.result(command["command_id"])["status"] == "succeeded"  # renamed
    failing["ledger"] = False

    state, agent = restarted(rig, core, handlers, current, clock)
    read_hold, confirm = state.member_sync_hold, state.confirm_durable
    confirmed = []

    def member_sync_hold():
        if failing["hold"]:
            raise OSError(errno.EIO, "I/O error")
        return read_hold()

    def confirm_durable(command_id):
        confirmed.append(command_id)
        return confirm(command_id)

    monkeypatch.setattr(state, "member_sync_hold", member_sync_hold)
    monkeypatch.setattr(state, "confirm_durable", confirm_durable)
    failing["hold"] = True
    with pytest.raises(OSError):
        agent.poll_once()
    assert confirmed == []
    core.result.assert_not_called()
    assert State(rig.config.state_dir).member_sync_hold() == 2

    failing["hold"] = False
    assert agent.poll_once() == 1
    assert confirmed == [command["command_id"]]
    assert core.ack.call_count == 1  # replayed, never executed twice
    assert core.result.call_args.args == (
        command["command_id"],
        state.result(command["command_id"]),
    )
    assert State(rig.config.state_dir).member_sync_hold() is None


def test_a_matching_set_whose_result_cannot_be_flushed_is_not_reported(
    rig,  # noqa: F811
    clock,
    monkeypatch,
):
    """rev 2 is applied but its result cannot be recorded: the hold on rev 2 stays. Core
    delivers it again; `Handlers.handle` finds rev 2 already in force (`applied_new=False`)
    and the result is recorded, but flushing it fails once (`EIO`): nothing is reported and
    the hold stays. The next healthy pass confirms the result and releases the hold."""
    core = Mock()
    core.ack.return_value = {"cancelled": False}
    agent = Agent(core, real_handlers(rig.state), rig.state, rig.config, wall_time=clock)
    command = full_member_command(2, 73)
    result_path = rig.config.state_dir / "ledger" / f"{command['command_id']}.json"
    record = rig.state.record
    lost = {"on": True}

    def losing(command_id, result):
        if lost["on"]:
            raise OSError(errno.ENOSPC, "No space left on device")
        return record(command_id, result)

    monkeypatch.setattr(rig.state, "record", losing)
    core.commands.return_value = [command]
    with pytest.raises(OSError):
        agent.poll_once()
    assert rig.state.member_set().revision == 2
    assert rig.state.member_sync_hold() == 2
    lost["on"] = False

    armed = {"eio": True}
    flush_file = state_mod._fsync_file

    def fsync_file(path):
        if armed["eio"] and path == result_path:
            armed["eio"] = False
            raise OSError(errno.EIO, "I/O error")
        return flush_file(path)

    monkeypatch.setattr(state_mod, "_fsync_file", fsync_file)
    with pytest.raises(OSError):
        agent.poll_once()  # redelivered: rev 2 already matches
    assert not armed["eio"]  # the result's flush failed, once
    assert core.ack.call_count == 2  # a first delivery of its result, not a replay
    assert rig.state.result(command["command_id"])["status"] == "succeeded"
    core.result.assert_not_called()
    assert State(rig.config.state_dir).member_sync_hold() == 2

    assert agent.poll_once() == 1  # redelivered again: the stored result is replayed
    assert core.ack.call_count == 2
    assert core.result.call_args.args == (
        command["command_id"],
        rig.state.result(command["command_id"]),
    )
    assert rig.state.member_sync_hold() is None
    assert State(rig.config.state_dir).member_sync_hold() is None


def test_once_exits_non_zero_without_the_reason_of_a_failed_command_pull(
    built, monkeypatch, capsys, caplog
):
    """A proxy or Core answers the pull `503` with a reason it chose. `once` still sweeps and
    reports, then exits non-zero, printing and logging the class only: no traceback, no
    chained cause, no reason."""
    marker = "private-proxy-reason"
    monkeypatch.setattr(entry.Agent, "poll_once", _POLL_ONCE)
    monkeypatch.setattr(CoreApi, "report_exchange_status", _REPORT)
    swept = []
    monkeypatch.setattr(entry.Agent, "sweep_exchange", lambda _: swept.append(True) or True)
    sent = []

    def open_(request, timeout):
        sent.append((request.get_method(), request.full_url))
        if request.full_url.endswith(EXCHANGE_STATUS_PATH):
            return Answer(b"", 204)
        raise urllib.error.HTTPError(request.full_url, 503, marker, {}, io.BytesIO(marker.encode()))

    monkeypatch.setattr(
        core_api.urllib.request, "build_opener", lambda *handlers: SimpleNamespace(open=open_)
    )
    caplog.set_level(logging.DEBUG)
    assert entry.main(["tenant_agent", "once"]) == 1
    assert swept == [True]
    assert ("POST", f"https://core.test{EXCHANGE_STATUS_PATH}") in sent
    assert any(method == "GET" for method, _ in sent)
    out, err = capsys.readouterr()
    assert err.strip().splitlines() == ["tenant_agent: once failed (CoreUnavailableError)"]
    for text in (out, err, caplog.text):
        assert marker not in text
        assert "Traceback" not in text
        for secret in SECRETS:
            assert secret not in text


# --- Replays under failing storage, and with the exchange disabled ---------------------------


def eio():
    return OSError(errno.EIO, "I/O error")


def restored_after_rev2(rig, core, clock, current, suffix):  # noqa: F811
    """rev 2 is applied and its result recorded; a partial restore then brings back rev 1's
    `member_set.json`, with no hold, while rev 2's result survives in `ledger/`."""
    members = rig.config.state_dir / "member_set.json"
    rig.state.keep(MemberSet(1, frozenset({SUB}), frozenset(), frozenset()))
    restored = members.read_bytes()
    handlers = SimpleNamespace(kinds=(MEMBER_KIND,), handle=applying(current))
    command = member_command(2, suffix)
    core.commands.return_value = [command]
    assert Agent(core, handlers, rig.state, rig.config, wall_time=clock).poll_once() == 1
    assert rig.state.member_sync_hold() is None
    members.write_bytes(restored)
    core.result.reset_mock()
    return command, handlers


def stays_uncertified_after_activation(rig, core, clock, current):  # noqa: F811
    """A newly enabled process activates (discarding any earlier pull): an empty page after
    Core's window certifies nothing while the durable hold stands."""
    proc = process(rig, core, clock, handle=applying(current))
    current.state = proc.state
    try:
        core.commands.return_value = []
        proc.periodic.run(0)
        assert proc.supervisor.serving
        assert proc.state.last_pull() is None
        proc.clock.t += VISIBILITY_TIMEOUT_S + 1
        proc.agent.poll_once()
        assert proc.state.last_pull() is None
        assert proc.state.member_sync_hold() == 2
    finally:
        proc.supervisor.stop()


@pytest.mark.parametrize("failing", ["read", "write"])
def test_a_partial_restore_whose_hold_cannot_be_made_durable_is_never_reported(
    rig,  # noqa: F811
    clock,
    monkeypatch,
    failing,
):
    """rev 1 is in force after a partial restore and rev 2's `succeeded` result is replayed.
    Reading the existing hold, or writing the new one, fails (`EIO`): the replay raises, rev 2
    is held in memory, the command stays pending and nothing is reported. The next healthy
    replay makes the hold durable, and no empty page certifies rev 1 after a restart."""
    core = Mock()
    core.ack.return_value = {"cancelled": False}
    current = SimpleNamespace(state=rig.state)
    command, handlers = restored_after_rev2(rig, core, clock, current, 81)
    state, agent = restarted(rig, core, handlers, current, clock)
    armed = {"on": True, "inside": False}
    stored_hold, write, hold = (
        state._stored_member_sync_hold,
        state._write_exchange,
        state.hold_member_sync,
    )

    def hold_member_sync(revision):
        armed["inside"] = True
        try:
            return hold(revision)
        finally:
            armed["inside"] = False

    def stored_member_sync_hold():
        if failing == "read" and armed["on"] and armed["inside"]:
            raise eio()
        return stored_hold()

    def write_exchange(name, value, **kwargs):
        if failing == "write" and armed["on"] and name == "member_sync_hold.json":
            raise eio()
        return write(name, value, **kwargs)

    monkeypatch.setattr(state, "hold_member_sync", hold_member_sync)
    monkeypatch.setattr(state, "_stored_member_sync_hold", stored_member_sync_hold)
    monkeypatch.setattr(state, "_write_exchange", write_exchange)
    with pytest.raises(OSError):
        agent.poll_once()
    core.result.assert_not_called()
    assert core.ack.call_count == 1  # a replay, never executed twice
    assert command["command_id"] in agent._pending_commands
    assert state.member_sync_hold() == 2  # in memory
    assert State(rig.config.state_dir).member_sync_hold() is None  # not durable

    armed["on"] = False
    assert agent.poll_once() == 1
    assert core.result.call_args.args == (
        command["command_id"],
        state.result(command["command_id"]),
    )
    assert command["command_id"] not in agent._pending_commands
    assert State(rig.config.state_dir).member_sync_hold() == 2
    stays_uncertified_after_activation(rig, core, clock, current)


def test_a_partial_restore_replayed_while_the_exchange_is_disabled_is_held_durably(
    rig,  # noqa: F811
    clock,
):
    """rev 1 is in force after a partial restore and rev 2's `succeeded` result is replayed by
    a process with the exchange disabled. The hold on rev 2 is durable before the result is
    reported, so a process that enables the exchange later never certifies rev 1."""
    core = Mock()
    core.ack.return_value = {"cancelled": False}
    current = SimpleNamespace(state=rig.state)
    command, handlers = restored_after_rev2(rig, core, clock, current, 82)
    state, agent = restarted(rig, core, handlers, current, clock)
    agent.exchange_config = None
    held_when_reported = []
    core.result.side_effect = lambda *_: held_when_reported.append(
        State(rig.config.state_dir).member_sync_hold()
    )
    core.commands.return_value = [command]
    assert agent.poll_once() == 1
    core.result.side_effect = None
    assert held_when_reported == [2]
    assert core.ack.call_count == 1  # a replay, never executed twice
    assert state.member_set().revision == 1
    stays_uncertified_after_activation(rig, core, clock, current)


def test_a_matching_replay_with_the_exchange_disabled_writes_nothing(rig, clock, monkeypatch):  # noqa: F811
    """rev 2 is in force with no hold and its result is replayed with the exchange disabled:
    nothing is held, confirmed or flushed."""
    core = Mock()
    core.ack.return_value = {"cancelled": False}
    current = SimpleNamespace(state=rig.state)
    handlers = SimpleNamespace(kinds=(MEMBER_KIND,), handle=applying(current))
    command = member_command(2, 83)
    core.commands.return_value = [command]
    assert Agent(core, handlers, rig.state, rig.config, wall_time=clock).poll_once() == 1
    assert rig.state.member_sync_hold() is None
    state, agent = restarted(rig, core, handlers, current, clock)
    agent.exchange_config = None
    writes = []
    for name in ("_fsync_directory", "_fsync_file", "_write_durable"):
        real = getattr(state_mod, name)
        monkeypatch.setattr(
            state_mod,
            name,
            lambda *args, _real=real, _name=name, **kwargs: (
                writes.append(_name) or _real(*args, **kwargs)
            ),
        )
    assert agent.poll_once() == 1
    assert writes == []
    assert core.result.call_args.args[1]["status"] == "succeeded"
    assert state.member_sync_hold() is None


def test_an_unreadable_member_set_during_a_replay_holds_in_memory_only(rig, clock, monkeypatch):  # noqa: F811
    """rev 2 is in force with no hold and its result is replayed after a restart; reading the
    set fails once (`EIO`). The replay raises, holds rev 2 in memory without writing a hold,
    and reports nothing. The next healthy replay confirms, releases the memory hold, reports,
    and an empty page after Core's window records the pull."""
    core = Mock()
    core.ack.return_value = {"cancelled": False}
    current = SimpleNamespace(state=rig.state)
    handlers = SimpleNamespace(kinds=(MEMBER_KIND,), handle=applying(current))
    command = member_command(2, 84)
    core.commands.return_value = [command]
    assert Agent(core, handlers, rig.state, rig.config, wall_time=clock).poll_once() == 1
    core.result.reset_mock()
    core.commands.return_value = []
    proc = process(rig, core, clock, handle=applying(current))
    current.state = proc.state
    try:
        proc.periodic.run(0)
        assert proc.supervisor.serving
        hold_path = rig.config.state_dir / "exchange" / "member_sync_hold.json"
        read_members = proc.state.member_set
        armed = {"eio": True}

        def member_set():
            if armed["eio"]:
                armed["eio"] = False
                raise eio()
            return read_members()

        monkeypatch.setattr(proc.state, "member_set", member_set)
        core.commands.return_value = [command]
        with pytest.raises(OSError):
            proc.agent.poll_once()
        assert not armed["eio"]  # failed once
        assert not hold_path.exists()
        assert proc.state.member_sync_hold() == 2  # in memory
        assert command["command_id"] in proc.agent._pending_commands
        core.result.assert_not_called()

        assert proc.agent.poll_once() == 1
        assert core.ack.call_count == 1  # a replay, never executed twice
        assert core.result.call_args.args == (
            command["command_id"],
            proc.state.result(command["command_id"]),
        )
        assert proc.state.member_sync_hold() is None
        assert not hold_path.exists()
        core.commands.return_value = []
        proc.clock.t += VISIBILITY_TIMEOUT_S + 1
        proc.agent.poll_once()
        assert proc.state.last_pull() == proc.clock.t
    finally:
        proc.supervisor.stop()


def test_a_hold_that_cannot_be_released_during_a_replay_stays_and_is_not_reported(
    rig,  # noqa: F811
    clock,
    monkeypatch,
):
    """rev 2 is in force and recorded, but the process stopped before releasing its hold on
    rev 2. Its replay reads the hold, then reading it again to release it fails (`EIO`): the
    replay raises, the command stays pending, nothing is reported and the hold stays in
    memory and on disk. The next healthy replay releases it and reports."""
    core = Mock()
    core.ack.return_value = {"cancelled": False}
    current = SimpleNamespace(state=rig.state)
    handlers = SimpleNamespace(kinds=(MEMBER_KIND,), handle=applying(current))
    command = member_command(2, 85)
    core.commands.return_value = [command]
    assert Agent(core, handlers, rig.state, rig.config, wall_time=clock).poll_once() == 1
    rig.state.hold_member_sync(2)  # the stop between recording and releasing
    core.result.reset_mock()
    state, agent = restarted(rig, core, handlers, current, clock)
    stored_hold, clear = state._stored_member_sync_hold, state.clear_member_sync_hold
    armed = {"on": True, "inside": False}

    def clear_member_sync_hold(*args, **kwargs):
        armed["inside"] = True
        try:
            return clear(*args, **kwargs)
        finally:
            armed["inside"] = False

    def stored_member_sync_hold():
        if armed["on"] and armed["inside"]:
            raise eio()
        return stored_hold()

    monkeypatch.setattr(state, "clear_member_sync_hold", clear_member_sync_hold)
    monkeypatch.setattr(state, "_stored_member_sync_hold", stored_member_sync_hold)
    with pytest.raises(OSError):
        agent.poll_once()
    core.result.assert_not_called()
    assert command["command_id"] in agent._pending_commands
    assert state._member_sync_hold_memory == 2
    assert State(rig.config.state_dir).member_sync_hold() == 2

    armed["on"] = False
    assert agent.poll_once() == 1
    assert core.ack.call_count == 1  # a replay, never executed twice
    assert core.result.call_args.args == (
        command["command_id"],
        state.result(command["command_id"]),
    )
    assert command["command_id"] not in agent._pending_commands
    assert state.member_sync_hold() is None
    assert State(rig.config.state_dir).member_sync_hold() is None


def test_a_failed_release_never_clears_the_hold_in_memory_first(rig, monkeypatch):  # noqa: F811
    """`clear_member_sync_hold` touches storage before memory: a read, unlink or flush that
    fails leaves the in-memory hold exactly as it was."""
    for target in ("_stored_member_sync_hold", "unlink", "_fsync_directory"):
        rig.state.hold_member_sync(2)
        with monkeypatch.context() as patch:
            if target == "_stored_member_sync_hold":
                patch.setattr(rig.state, target, Mock(side_effect=eio()))
            elif target == "unlink":
                patch.setattr(state_mod.Path, "unlink", Mock(side_effect=eio()))
            else:
                patch.setattr(state_mod, target, Mock(side_effect=eio()))
            with pytest.raises(OSError):
                rig.state.clear_member_sync_hold(2)
        assert rig.state._member_sync_hold_memory == 2
        assert rig.state.member_sync_hold() == 2


@pytest.mark.parametrize("exchange_disabled", [False, True])
def test_persistent_exchange_dir_flush_eio_keeps_retrying_until_flush_succeeds(
    rig,  # noqa: F811
    clock,
    monkeypatch,
    exchange_disabled,
):
    """After unlinking `member_sync_hold.json`, a directory fsync failure keeps the hold active
    even though the file is already absent on disk: subsequent replay retries keep retrying
    `_fsync_directory(exchange/)` and refuse to post `result()` until the flush succeeds."""
    core = Mock()
    core.ack.return_value = {"cancelled": False}
    current = SimpleNamespace(state=rig.state)
    handlers = SimpleNamespace(kinds=(MEMBER_KIND,), handle=applying(current))
    command = member_command(2, 86)
    core.commands.return_value = [command]
    assert Agent(core, handlers, rig.state, rig.config, wall_time=clock).poll_once() == 1
    rig.state.hold_member_sync(2)  # simulated stop between record and release
    core.result.reset_mock()

    state, agent = restarted(rig, core, handlers, current, clock)
    if exchange_disabled:
        agent.exchange_config = None
    exchange_dir = rig.config.state_dir / "exchange"
    real_fsync_dir = state_mod._fsync_directory
    dir_flush_calls = 0
    armed = {"eio": True}

    def failing_dir_fsync(directory):
        nonlocal dir_flush_calls
        if directory == exchange_dir:
            dir_flush_calls += 1
            if armed["eio"]:
                raise eio()
        return real_fsync_dir(directory)

    monkeypatch.setattr(state_mod, "_fsync_directory", failing_dir_fsync)

    # Attempt 1: unlinks hold file, hits EIO on exchange/ fsync -> keeps hold, sends 0 results.
    with pytest.raises(OSError):
        agent.poll_once()
    assert not (exchange_dir / "member_sync_hold.json").exists()
    assert dir_flush_calls == 1
    assert state.member_sync_hold() == 2
    assert command["command_id"] in agent._pending_commands
    core.result.assert_not_called()

    # Attempt 2 (file already gone on disk, EIO still active): must STILL retry exchange/ fsync!
    with pytest.raises(OSError):
        agent.poll_once()
    assert dir_flush_calls == 2
    assert state.member_sync_hold() == 2
    assert command["command_id"] in agent._pending_commands
    core.result.assert_not_called()

    # Attempt 3 (storage healthy): directory flush succeeds, hold clears, result() is posted.
    armed["eio"] = False
    assert agent.poll_once() == 1
    assert dir_flush_calls == 3
    assert state.member_sync_hold() is None
    assert command["command_id"] not in agent._pending_commands
    assert core.result.call_count == 1
    assert core.ack.call_count == 1


def test_clear_member_sync_hold_preserves_higher_unflushed_unlink_and_retries_matching(
    rig,  # noqa: F811
    monkeypatch,
):
    """Direct `State` regression: clearing rev 2 neither clears nor flushes an unflushed rev 3
    unlink, and clearing rev 3 keeps retrying directory fsync after an initial EIO until healthy."""
    exchange_dir = rig.config.state_dir / "exchange"
    real_fsync_dir = state_mod._fsync_directory
    calls = 0
    armed = {"eio": True}

    def guarded_dir_fsync(directory):
        nonlocal calls
        if directory == exchange_dir:
            calls += 1
            if armed["eio"]:
                raise eio()
        return real_fsync_dir(directory)

    rig.state.hold_member_sync(3)
    monkeypatch.setattr(state_mod, "_fsync_directory", guarded_dir_fsync)
    with pytest.raises(OSError):
        rig.state.clear_member_sync_hold(3)
    assert calls == 1
    assert rig.state.member_sync_hold() == 3

    # Lower revision does not clear or flush the higher unflushed unlink.
    rig.state.clear_member_sync_hold(2)
    assert calls == 1
    assert rig.state.member_sync_hold() == 3

    # Matching revision still fails while dir fsync fails, then clears once healthy.
    with pytest.raises(OSError):
        rig.state.clear_member_sync_hold(3)
    assert calls == 2
    assert rig.state.member_sync_hold() == 3

    armed["eio"] = False
    rig.state.clear_member_sync_hold(3)
    assert calls == 3
    assert rig.state.member_sync_hold() is None
