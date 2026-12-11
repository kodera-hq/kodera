"""ADR-0027 A4: the per-pass exchange-status report and the `run`-only socket (release floor)."""

import io
import json
import logging
import os
import urllib.error
from dataclasses import replace
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock

import jsonschema_rs
import pytest
import yaml
from test_tenant_agent_exchange_admit import NOW, SUB, connect, rig, rpc  # noqa: F401

from tenant_agent import __main__ as entry, exchange_socket
from tenant_agent.agent import (
    TRANSIENT_RETRY_S,
    UNSUPPORTED_BACKOFF_S,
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
from tenant_agent.handlers import MEMBER_KIND, Outcome
from tenant_agent.state import MemberSet

SECRETS = ("test-token", "private-bearer", "private-jti", "private-assertion", "private-install")
LEAKY = CoreUnavailableError(" ".join(SECRETS))
FIELDS = ("exchange_socket", "exchange_signing_key", "exchange_peer_uid")


class Answer:
    """What `urlopen` returns as a context manager."""

    def __init__(self, body=b""):
        self.body = body

    def __enter__(self):
        return SimpleNamespace(read=lambda: self.body)

    def __exit__(self, *args):
        return False


def opener(sent, *, status=204):
    """A stand-in for `urlopen` that records each request and answers with `status`."""

    def urlopen(request, timeout):
        sent.append(SimpleNamespace(request=request, timeout=timeout))
        if status >= 400:
            raise urllib.error.HTTPError(request.full_url, status, "no", {}, io.BytesIO(b""))
        return Answer()

    return urlopen


@pytest.fixture
def api():
    return CoreApi("https://core.test", "private-bearer", boot_id="b00t")


# --- CoreApi.report_exchange_status ---------------------------------------------------------


def test_report_posts_exactly_the_contract_body(api, monkeypatch):
    sent = []
    monkeypatch.setattr("urllib.request.urlopen", opener(sent))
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


def test_404_is_unsupported_and_other_failures_are_transient(api, monkeypatch):
    args = {"socket_serving": False, "sweep_failing": True, "last_sweep_at": sweep_instant()}
    monkeypatch.setattr("urllib.request.urlopen", opener([], status=404))
    with pytest.raises(ExchangeStatusUnsupportedError):
        api.report_exchange_status(**args)
    for status in (400, 401, 403, 500, 503):
        monkeypatch.setattr("urllib.request.urlopen", opener([], status=status))
        with pytest.raises(CoreUnavailableError):
            api.report_exchange_status(**args)
    monkeypatch.setattr(
        "urllib.request.urlopen", Mock(side_effect=urllib.error.URLError("refused"))
    )
    with pytest.raises(CoreUnavailableError):
        api.report_exchange_status(**args)
    # A 404 on the command routes keeps its old meaning: Core is unavailable, not pre-C3.
    monkeypatch.setattr("urllib.request.urlopen", opener([], status=404))
    with pytest.raises(CoreUnavailableError):
        api.commands(("engine_set_member_subjects",), 0)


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
    monkeypatch.setattr("urllib.request.urlopen", opener(sent))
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
    monkeypatch.setattr("urllib.request.urlopen", opener(sent))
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
        return Answer(response.content)

    monkeypatch.setattr("urllib.request.urlopen", through_django)
    agent_api = CoreApi("https://core.test", token, boot_id="b00t")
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


# --- The reporter's back-off ---------------------------------------------------------------


def report(reporter, now, **flags):
    return reporter.report(
        now,
        socket_serving=flags.get("serving", False),
        sweep_failing=flags.get("failing", False),
        last_sweep_at="2026-12-12T00:00:00.000Z",
    )


def test_404_logs_once_and_backs_off_60_300_900_capped_then_resets(caplog):
    caplog.set_level(logging.INFO)
    core = Mock()
    core.report_exchange_status.side_effect = ExchangeStatusUnsupportedError("pre-C3")
    reporter = ExchangeStatusReporter(core)
    assert UNSUPPORTED_BACKOFF_S == (60.0, 300.0, 900.0)
    now, attempts = 0.0, []
    # One pass per second for over an hour: only the back-off schedule reaches Core.
    while now < 3700:
        before = core.report_exchange_status.call_count
        assert report(reporter, now) is False
        if core.report_exchange_status.call_count > before:
            attempts.append(now)
        now += 1
    assert attempts[:5] == [0, 60, 360, 1260, 2160]
    assert all(b - a <= 900 for a, b in zip(attempts, attempts[1:], strict=False))
    assert len(attempts) == 6
    assert caplog.text.count("unsupported by Core") == 1
    core.report_exchange_status.side_effect = None
    assert report(reporter, reporter.not_before) is True
    assert "exchange status report accepted" in caplog.text
    assert reporter.not_before is None
    core.report_exchange_status.side_effect = ExchangeStatusUnsupportedError("rolled back")
    assert report(reporter, 10_000) is False
    assert reporter.not_before == 10_000 + 60  # the schedule restarts at its first step
    assert caplog.text.count("unsupported by Core") == 2


def test_transient_failures_log_once_per_streak_and_are_spaced(caplog):
    core = Mock()
    core.report_exchange_status.side_effect = LEAKY
    reporter = ExchangeStatusReporter(core)
    for second in range(60):
        assert report(reporter, float(second)) is False
    assert core.report_exchange_status.call_count == 60 // int(TRANSIENT_RETRY_S)
    assert caplog.text.count("exchange status report unavailable") == 1
    core.report_exchange_status.side_effect = RuntimeError("anything else")
    assert report(reporter, 1000.0) is False  # never raises, whatever the cause
    core.report_exchange_status.side_effect = None
    assert report(reporter, 2000.0) is True
    assert report(reporter, 2000.5) is True  # once accepted, every pass reports again
    for secret in SECRETS:
        assert secret not in caplog.text


# --- One pass: sweep, socket, report -------------------------------------------------------


@pytest.fixture
def lifecycle(rig, monkeypatch):  # noqa: F811 - registers the shared fixture
    """A `run` pass over the real state and supervisor, Core's API mocked."""
    core = Mock()
    core.commands.return_value = []
    supervisor = SocketSupervisor(rig.state, rig.synapse, credentials=lambda _: os.geteuid())
    handlers = SimpleNamespace(kinds=(MEMBER_KIND,), waiting=False, handle=Mock())
    agent = Agent(core, handlers, rig.state, rig.config)
    agent.exchange_synapse = rig.synapse
    sweeps = Mock(return_value=True)
    monkeypatch.setattr(agent, "sweep_exchange", sweeps)
    guard = Mock()
    periodic = entry.Periodic(
        agent, guard, 0, supervisor=supervisor, reporter=ExchangeStatusReporter(core)
    )
    periodic.next_reapply = periodic.next_sweep = periodic.next_join = 10**9
    try:
        yield SimpleNamespace(
            rig=rig,
            core=core,
            agent=agent,
            sweeps=sweeps,
            guard=guard,
            supervisor=supervisor,
            periodic=periodic,
            handlers=handlers,
        )
    finally:
        supervisor.stop()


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
    lc.periodic.run(1 + TRANSIENT_RETRY_S)
    lc.periodic.run(2 + TRANSIENT_RETRY_S)
    assert lc.core.report_exchange_status.call_count == 2
    assert lc.sweeps.call_count == 4
    for secret in SECRETS:
        assert secret not in caplog.text


def test_a_periodic_without_a_lifecycle_owner_never_reports_or_binds(rig, monkeypatch):  # noqa: F811
    periodic = entry.Periodic(Mock(waiting=False), Mock(), 0)
    periodic.run(1)
    assert periodic.socket_serving is False
    assert not rig.config.exchange_socket.exists()


# --- Off -> on: no stale member set is admitted ---------------------------------------------


def member_command(revision, suffix):
    return {
        "command_id": f"c0ffee00-1111-4222-8333-{suffix:012d}",
        "kind": MEMBER_KIND,
        "expires_at": "2099-01-01T00:00:00Z",
        "payload": {"revision": revision},
    }


def test_off_to_on_waits_for_a_fresh_pull_despite_an_earlier_one(lifecycle):
    lc = lifecycle
    assert lc.rig.admit()["status"] == "ready"  # an earlier process recorded a pull at NOW
    lc.periodic.run(1)
    assert lc.supervisor.serving
    assert lc.rig.state.last_pull() is None
    assert rpc(lc.rig, jti="private-jti-1")["status"] == "unavailable"
    lc.agent.poll_once()  # an empty page, nothing pending: this process's own pull
    assert lc.rig.state.last_pull() == NOW
    assert rpc(lc.rig, jti="private-jti-2")["status"] == "ready"
    lc.periodic.run(2)  # serving already: the pull is not discarded again
    assert lc.rig.state.last_pull() == NOW


def test_a_revocation_whose_result_report_fails_is_applied_never_stale(lifecycle):
    lc = lifecycle
    lc.periodic.run(1)
    command = member_command(2, 1)

    def revoke(*args):
        lc.rig.state.keep(MemberSet(2, frozenset(), frozenset({SUB}), frozenset()))
        return Outcome("succeeded")

    lc.handlers.handle.side_effect = revoke
    lc.core.commands.return_value = [command]
    lc.core.ack.return_value = {"cancelled": False}
    lc.core.result.side_effect = CoreUnavailableError("private-bearer")
    with pytest.raises(CoreUnavailableError):
        lc.agent.poll_once()
    assert lc.rig.state.last_pull() is None
    assert rpc(lc.rig, jti="private-jti-3")["status"] == "unavailable"
    lc.core.commands.return_value = []
    lc.agent.poll_once()
    # The recorded result made the revocation durable before its report: the pull is fresh
    # and the admitted set is the new one.
    assert rpc(lc.rig, jti="private-jti-4")["status"] == "ended"


def test_an_unapplied_command_keeps_admission_closed_after_activation(lifecycle):
    lc = lifecycle
    lc.periodic.run(1)
    lc.core.commands.return_value = [member_command(2, 2), member_command(3, 3)]
    lc.core.ack.return_value = {"cancelled": False}
    lc.handlers.handle.side_effect = OSError("disk full")
    with pytest.raises(OSError):
        lc.agent.poll_once()
    lc.core.commands.return_value = []  # Core hides both until their visibility timeout
    lc.agent.poll_once()
    assert lc.rig.state.last_pull() is None
    assert rpc(lc.rig, jti="private-jti-5")["status"] == "unavailable"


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
    "argv", [["once"], ["reapply"], ["repair-legacy-rooms"], ["repair-legacy-rooms", "--dry-run"]]
)
def test_other_modes_never_start_the_socket_or_report(built, monkeypatch, argv):
    start = Mock(side_effect=AssertionError("socket started outside run"))
    monkeypatch.setattr(SocketSupervisor, "reconcile", start)
    assert entry.main(["tenant_agent", *argv]) == 0
    start.assert_not_called()
    assert built.reports == []
    assert not built.config.exchange_socket.exists()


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
