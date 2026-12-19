"""run_operator_schedule: docs/specs/OPERATOR_SCHEDULE.md §4."""

import re
from io import StringIO

import pytest
from django.core.management import call_command
from django.core.management.base import CommandError

from apps.orgs.management.commands import run_operator_schedule as schedule

NAMES = [name for name, _ in schedule.RUNS]


@pytest.fixture(autouse=True)
def closed(monkeypatch):
    """No database here: the connection hygiene between runs is counted, not run."""
    count = []
    monkeypatch.setattr(schedule, "close_old_connections", lambda: count.append(1))
    return count


class Never:
    requested = False


def runner(outcomes, calls):
    def run(name, *args, stdout, stderr):
        calls.append((name, args))
        outcome = outcomes.get(name)
        if isinstance(outcome, Exception):
            raise outcome
        stdout.write(f"{name} counts=1\n")

    return run


def command():
    return schedule.Command(stdout=StringIO(), stderr=StringIO())


def test_a_pass_runs_the_revocation_first_and_the_mail_within_its_budget(closed):
    calls = []
    report = command().run_pass(Never(), runner({}, calls))
    assert calls == [
        ("run_realm_deliveries", ("--once",)),
        ("send_invitations", ("--once",)),
        ("send_support_tickets", ("--once",)),
        ("reap_inactive_freemium_workspaces", ("--once", "--budget-s", "10")),
        ("run_ops_webhooks", ("--once", "--budget-s", "10")),
        ("run_deliveries", ("--once", "--budget-s", "20")),
        ("dispatch_reminders", ("--once", "--budget-s", "10")),
        ("dispatch_scheduled_messages", ("--once", "--budget-s", "10", "--skip-unconfigured")),
        ("purge_idempotency", ("--once",)),
        ("converge_vip_entitlement_windows", ()),
        ("converge_sovereign_warm_pool", ()),
    ]
    assert (report.ok, report.failed) == (11, 0)
    # A connection one run broke never fails the next.
    assert len(closed) == 11


def test_a_refused_run_does_not_hold_back_the_next(caplog):
    calls = []
    outcomes = {"send_invitations": CommandError("no contact seal key")}
    report = command().run_pass(Never(), runner(outcomes, calls))
    assert [name for name, _ in calls] == NAMES
    assert (report.ok, report.failed) == (10, 1)
    assert "send_invitations refused: no contact seal key" in caplog.text


def test_a_deployment_without_a_support_mailbox_still_delivers_the_other_mails(caplog):
    calls = []
    refused = CommandError("support ticket mails refused: no support mailbox")
    report = command().run_pass(Never(), runner({"send_support_tickets": refused}, calls))
    assert [name for name, _ in calls] == NAMES
    assert ("run_deliveries", ("--once", "--budget-s", "20")) in calls
    assert calls[-1] == ("converge_sovereign_warm_pool", ())
    assert (report.ok, report.failed) == (10, 1)
    assert "send_support_tickets refused: support ticket mails refused" in caplog.text


def test_dispatch_scheduled_messages_command_error_does_not_block_remaining_steps(caplog):
    calls = []
    refused = CommandError("no Matrix replay transport configured")
    report = command().run_pass(Never(), runner({"dispatch_scheduled_messages": refused}, calls))
    assert [name for name, _ in calls] == NAMES
    assert calls[-3:] == [
        ("purge_idempotency", ("--once",)),
        ("converge_vip_entitlement_windows", ()),
        ("converge_sovereign_warm_pool", ()),
    ]
    assert (report.ok, report.failed) == (10, 1)
    assert "dispatch_scheduled_messages refused: no Matrix replay transport configured" in caplog.text


def test_dispatch_scheduled_messages_skip_unconfigured_behavior(settings):
    settings.KODERA_MATRIX_REPLAY_TRANSPORT_FACTORY = None
    settings.KODERA_SYNAPSE_URL = ""
    settings.KODERA_SYNAPSE_ADMIN_TOKEN = ""

    out = StringIO()
    call_command("dispatch_scheduled_messages", "--once", "--skip-unconfigured", stdout=out)
    assert out.getvalue().strip() == "dispatch_scheduled_messages skipped=unconfigured"

    with pytest.raises(CommandError, match="no Matrix replay transport configured"):
        call_command("dispatch_scheduled_messages", "--once")

    settings.KODERA_MATRIX_REPLAY_TRANSPORT_FACTORY = "not_a_dotted_path"
    with pytest.raises(CommandError, match="dotted Python path"):
        call_command("dispatch_scheduled_messages", "--once", "--skip-unconfigured")


def test_a_crash_is_logged_by_its_class_only(caplog):
    outcomes = {"send_invitations": RuntimeError("postgres://user:secret@db")}
    report = command().run_pass(Never(), runner(outcomes, []))
    assert report.failed == 1
    assert "send_invitations failed: RuntimeError" in caplog.text
    assert "secret" not in caplog.text


def test_each_run_s_line_is_printed_under_its_name():
    cmd = command()
    cmd.run_pass(Never(), runner({}, []))
    assert cmd.stdout._out.getvalue().splitlines() == [f"{name}: {name} counts=1" for name in NAMES]


def test_a_stop_ends_the_pass_before_the_next_run():
    class StopAfterFirst:
        requested = False

    stop, calls = StopAfterFirst(), []

    def run(name, *args, stdout, stderr):
        calls.append(name)
        stop.requested = True

    command().run_pass(stop, run)
    assert calls == NAMES[:1]


@pytest.mark.parametrize(
    ("arguments", "message"),
    [
        (["--interval", "9"], "--interval must be 10 to 3600 seconds"),
        (["--interval", "3601"], "--interval must be 10 to 3600 seconds"),
        (["--passes", "-1"], "--passes must be 0 or more"),
    ],
)
def test_bounds_are_refused(arguments, message, settings):
    with pytest.raises(CommandError, match=message):
        call_command("run_operator_schedule", *arguments)


def test_passes_bounds_the_loop(monkeypatch):
    seen = []
    monkeypatch.setattr(
        schedule.Command, "run_pass", lambda self, stop: seen.append(1) or schedule.PassReport(3)
    )
    monkeypatch.setattr(schedule._Stop, "wait", lambda self, seconds: None)
    out = StringIO()
    call_command("run_operator_schedule", "--passes", "2", "--interval", "10", stdout=out)
    assert len(seen) == 2
    lines = out.getvalue().splitlines()
    assert [re.sub(r" at=\S+$", "", line) for line in lines] == [
        "pass 1 ok=3 failed=0",
        "pass 2 ok=3 failed=0",
    ]
    # Each pass line carries the time it ended, which a staleness alert reads.
    assert all(re.search(r" at=\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$", line) for line in lines)


def test_vip_schedule_dispatches_a_bounded_reconciliation(monkeypatch):
    from apps.billing import vip_connect

    limits = []
    monkeypatch.setattr(
        vip_connect,
        "reconcile_vip_entitlement_expirations",
        lambda **kw: limits.append(kw["limit"]) or 2,
    )
    output = StringIO()
    schedule._run_scheduled_step("converge_vip_entitlement_windows", stdout=output, stderr=output)
    assert limits == [100]
    assert output.getvalue() == "reconciled=2\n"
