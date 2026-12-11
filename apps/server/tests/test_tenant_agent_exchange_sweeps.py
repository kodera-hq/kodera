"""ADR-0027 A3: cleanup and durable failure holds, run every pass beside A4's socket."""

import errno
import json
import logging
import threading
import urllib.parse
from concurrent.futures import ThreadPoolExecutor
from dataclasses import replace
from types import SimpleNamespace
from unittest.mock import Mock

import pytest
from test_tenant_agent_exchange_admit import DEVICE, NOW, SUB, USER, rig  # noqa: F401

from tenant_agent import __main__ as entry
from tenant_agent.agent import Agent
from tenant_agent.docker_exec import ExecError
from tenant_agent.engines import EngineError
from tenant_agent.exchange import DEVICE_LIFETIME_S, ExchangeSweeps
from tenant_agent.exchange_socket import SocketSupervisor
from tenant_agent.handlers import Handlers
from tenant_agent.state import MemberSet, State

OTHER = "11111111-1111-4111-8111-111111111111"
OTHER_USER = f"@{OTHER}:tenant.test"
NOTIFY = "KDR" + "B" * 26
WEB = "WEBDEVICE"
NON_MATCHING = [WEB, "KDR", DEVICE + "A", DEVICE + "\n", "KDR" + "a" * 26, "KDR" + "0" * 26]


@pytest.fixture
def swept(rig, monkeypatch):  # noqa: F811 - registers the shared fixture
    devices = {USER: set(), OTHER_USER: set()}
    pushers = {USER: set(), OTHER_USER: set()}
    accounts = {USER: False, OTHER_USER: True}
    locked = set()
    calls = []
    control = SimpleNamespace(
        now=NOW, broken=False, keep_device=False, keep_pusher=False, hook=None, lost_answer=False
    )

    def call(method, path, body=None, *, ok=(200,), timeout=None):
        calls.append((method, path, timeout))
        if control.broken:
            raise EngineError(
                "private-admin-token private-assertion private-installation private-jti"
            )
        parts = [urllib.parse.unquote(p) for p in path.partition("?")[0].split("/")]
        unsupported = (405, {"errcode": "M_UNRECOGNIZED"})
        if method == "GET" and path == "/_matrix/client/v3/login":
            return 200, {"flows": [{"type": "m.login.sso", "identity_providers": [{"id": "oidc"}]}]}
        if method == "GET" and parts == [
            "",
            "_synapse",
            "admin",
            "v1",
            "auth_providers",
            "oidc",
            "users",
            SUB,
        ]:
            return 200, {"user_id": USER}
        users = ["", "_synapse", "admin", "v2", "users"]
        if method == "GET" and parts == users:
            query = urllib.parse.parse_qs(path.partition("?")[2])
            cursor = int(query.get("from", ["0"])[0])
            names = sorted(accounts)
            if query.get("locked") != ["true"]:
                names = [u for u in names if u not in locked]
            if query.get("deactivated") == ["false"]:
                names = [u for u in names if accounts[u] is False]
            page = names[cursor : cursor + 25]
            result = {"users": [{"name": u, "locked": u in locked} for u in page]}
            if cursor + 25 < len(names):
                result["next_token"] = str(cursor + 25)
            return 200, result
        if len(parts) < 6 or not parts[5].startswith("@"):
            return unsupported
        user, suffix = parts[5], parts[6:]
        if (
            parts[:5] == ["", "_synapse", "admin", "v1", "users"]
            and suffix == ["pushers"]
            and method == "GET"
        ):
            return 200, {"pushers": [{"device_id": d} for d in sorted(pushers.get(user, set()))]}
        erase = (
            parts[:5] == ["", "_synapse", "admin", "v1", "deactivate"]
            and not suffix
            and method == "POST"
        )
        if parts[:5] != users and not erase:
            return unsupported
        single = len(suffix) == 2 and suffix[0] == "devices" and bool(suffix[1])
        if (method == "POST" and suffix == ["delete_devices"]) or (method == "DELETE" and single):
            targets = body["devices"] if method == "POST" else [suffix[1]]
            intents = rig.state.sweep_work()["targets"]
            assert rig.state.sweep_blocked()
            assert any(t["user"] == user and set(targets) <= set(t["devices"]) for t in intents)
            if control.hook:
                control.hook()
            for device in targets:
                if not control.keep_device:
                    devices.setdefault(user, set()).discard(device)
                if not control.keep_pusher and device != getattr(
                    control, "persistent_pusher", None
                ):
                    pushers.setdefault(user, set()).discard(device)
            return 200, {}
        if method == "GET" and suffix == ["devices"]:
            return 200, {"devices": [{"device_id": d} for d in sorted(devices.get(user, set()))]}
        if method == "GET" and single:
            device = suffix[1]
            return (
                (200, {"device_id": device})
                if device in devices.get(user, set())
                else (404, {"errcode": "M_NOT_FOUND"})
            )
        if not suffix and (method == "PUT" or erase):
            if body.get("deactivated", True):
                assert user in rig.state.pending_resweeps()
                devices.setdefault(user, set()).clear()
                pushers.setdefault(user, set()).clear()
            accounts[user] = body.get("deactivated", True)
            if control.lost_answer:
                raise EngineError("private-admin-token lost deactivation answer")
            return 200, {}
        if method == "GET" and not suffix:
            return (
                (200, {"deactivated": accounts[user]})
                if user in accounts
                else (404, {"errcode": "M_NOT_FOUND"})
            )
        return unsupported

    monkeypatch.setattr(rig.synapse, "_call", call)
    monkeypatch.setattr("tenant_agent.exchange.wall_time", lambda: control.now)
    monkeypatch.setattr("tenant_agent.state.time", SimpleNamespace(time=lambda: control.now))
    runner = ExchangeSweeps(rig.state, rig.synapse, "test-ledger", rig.signer.fingerprint)

    def seed(device=DEVICE, user=USER, age=0):
        devices.setdefault(user, set()).add(device)
        pushers.setdefault(user, set()).add(device)
        rig.state.record_exchanged_device(
            device,
            user,
            marker=runner.marker,
            key_fingerprint=runner.key_fingerprint,
            now=control.now - age,
        )

    def fresh_admit(**kwargs):
        rig.state.record_pull(now=control.now)
        return rig.admit(exp=int(control.now) + 300, iat=int(control.now), **kwargs)

    def restart():
        rig.state = State(rig.config.state_dir)
        rig.service.state = rig.state
        runner.state = rig.state

    return SimpleNamespace(**locals())


@pytest.mark.parametrize("enabled", [True, False])
def test_24_hour_device_and_pusher_cleanup_and_23_hour_keep(swept, enabled):
    s = swept
    s.seed(age=DEVICE_LIFETIME_S)
    s.seed(NOTIFY, age=23 * 3600)
    s.rig.service.enabled = enabled
    if not enabled:
        s.runner.key_fingerprint = None  # rollback removes the key, retains ledger history
    assert s.runner.run()
    assert s.devices[USER] == s.pushers[USER] == {NOTIFY}
    ledger = s.rig.state.exchanged_devices("test-ledger", s.rig.signer.fingerprint)
    assert set(ledger) == {NOTIFY}
    s.rig.service.enabled = True
    assert s.fresh_admit(device_id=NOTIFY)["status"] == "ready"
    s.control.now += 3600
    assert s.runner.run()
    assert s.devices[USER] == {NOTIFY}
    assert all(0 < timeout <= 10 for _, _, timeout in s.calls if timeout is not None)


def test_admit_waits_for_inflight_deletion_and_its_new_login_survives(swept):
    s = swept
    s.seed(age=DEVICE_LIFETIME_S)
    entered, release = threading.Event(), threading.Event()

    def block():
        entered.set()
        assert release.wait(5)

    s.control.hook = block
    with ThreadPoolExecutor(2) as pool:
        sweep = pool.submit(s.runner.run)
        assert entered.wait(2)
        waiting = threading.Event()

        def login():
            waiting.set()
            answer = s.rig.admit()
            if answer["status"] == "ready":
                s.devices[USER].add(DEVICE)
                s.pushers[USER].add(DEVICE)
            return answer

        admission = pool.submit(login)
        try:
            assert waiting.wait(2)
            assert not admission.done()
        finally:
            release.set()
        assert sweep.result(timeout=3)
        assert admission.result(timeout=3)["status"] == "ready"
    assert s.runner.run()
    assert s.devices[USER] == s.pushers[USER] == {DEVICE}
    assert (
        s.rig.state.exchanged_devices("test-ledger", s.runner.key_fingerprint)[DEVICE].admitted_at
        == NOW
    )


@pytest.mark.parametrize("enabled", [True, False])
@pytest.mark.parametrize("loss", ["absent", "marker", "key"])
def test_recovery_full_pattern_before_ready_and_restart(swept, enabled, loss):
    s = swept
    s.devices[USER].update([DEVICE, *NON_MATCHING])
    s.devices[OTHER_USER].add(NOTIFY)  # deactivated accounts are included in the scan
    s.pushers[USER].add(DEVICE)
    s.pushers[OTHER_USER].add(NOTIFY)
    if loss == "absent":
        (s.rig.config.state_dir / "exchange/devices.json").unlink()
    else:
        s.rig.state.bind_exchanged_devices(
            "another-marker" if loss == "marker" else "test-ledger",
            "another-key" if loss == "key" else s.rig.signer.fingerprint,
        )
    s.rig.service.enabled = enabled
    if not enabled and loss != "key":
        s.runner.key_fingerprint = None
    assert s.fresh_admit()["status"] == "unavailable"
    s.runner.max_calls = 4
    passes = 0
    while True:
        before = len(s.calls)
        complete = s.runner.run()
        assert len(s.calls) - before <= 4
        passes += 1
        if complete:
            break
        assert s.fresh_admit()["status"] == "unavailable"
        s.restart()
        assert passes < 8
    assert passes > 1
    assert s.devices[USER] == set(NON_MATCHING)
    assert not s.devices[OTHER_USER]
    assert not s.pushers[USER] and not s.pushers[OTHER_USER]
    # Re-enabling with the original key after a marker-only recovery requires a key-bound scan.
    s.rig.service.enabled = True
    s.runner.key_fingerprint = s.rig.signer.fingerprint
    assert s.runner.run()
    assert s.fresh_admit()["status"] == "ready"


def test_first_start_without_exchanged_devices_only_lists_once(swept):
    s = swept
    (s.rig.config.state_dir / "exchange/devices.json").unlink()
    s.devices[USER].update(NON_MATCHING)
    assert s.runner.run()
    listings = [path for _, path, _ in s.calls if path.endswith("/devices")]
    assert len(listings) == len(s.accounts)
    assert not any(method == "DELETE" for method, _, _ in s.calls)
    s.calls.clear()
    assert s.runner.run()
    assert s.calls == []


@pytest.mark.parametrize("mode", ["active", "already-deactivated", "erase", "lost-answer"])
def test_deactivation_resweep_waits_170_seconds_and_survives_restart(swept, mode):
    s = swept
    s.rig.state.keep(MemberSet(2, frozenset(), frozenset({SUB}), frozenset()))
    s.accounts[USER] = mode == "already-deactivated"
    s.control.lost_answer = mode == "lost-answer"
    kwargs = {"inactive": [SUB], "released": [], "full": False, "done": s.rig.state}
    if mode == "erase":
        kwargs["inactive"], kwargs["erased"] = [], [SUB]
    if mode == "lost-answer":
        with pytest.raises(EngineError):
            s.rig.synapse.converge(**kwargs)
        assert s.rig.state.pending_resweeps()[USER].deactivated_at is None
    else:
        s.rig.synapse.converge(**kwargs)
        assert s.rig.state.pending_resweeps()[USER].deactivated_at == NOW
    s.restart()
    s.control.lost_answer = False
    assert s.runner.run()  # stamps a lost answer without sending another deactivation
    assert s.rig.state.pending_resweeps()[USER].deactivated_at == NOW
    s.seed(age=0)
    s.devices[USER].add(WEB)  # ADR-0027: this re-sweep removes every account device
    s.pushers[USER].add(WEB)
    s.control.now += 169
    assert s.runner.run()
    assert s.devices[USER] == {DEVICE, WEB}
    # Repeated convergence cannot postpone the first sighting's stamp.
    s.rig.synapse.converge(inactive=[SUB], released=[], full=True, done=s.rig.state)
    s.restart()
    s.control.now += 1
    assert s.runner.run()
    assert not s.devices[USER] and not s.pushers[USER]
    assert USER not in s.rig.state.pending_resweeps()
    assert DEVICE in s.rig.state.exchanged_devices("test-ledger", s.runner.key_fingerprint)
    s.rig.synapse.converge(inactive=[SUB], released=[], full=True, done=s.rig.state)
    assert USER not in s.rig.state.pending_resweeps()  # stable inactive set never re-arms it
    s.devices[USER].add(DEVICE)
    s.control.now = NOW + DEVICE_LIFETIME_S
    assert s.runner.run()
    assert not s.devices[USER]


@pytest.mark.parametrize("failure", ["api", "device", "pusher"])
def test_failed_sweep_blocks_ready_through_24_hours_of_refresh_and_restart(swept, failure):
    s = swept
    # Recovery also catches an untracked live refresh chain well before its 24-hour limit.
    (s.rig.config.state_dir / "exchange/devices.json").unlink()
    s.devices[USER].add(DEVICE)
    s.pushers[USER].add(DEVICE)
    setattr(
        s.control,
        {"api": "broken", "device": "keep_device", "pusher": "keep_pusher"}[failure],
        True,
    )
    for age in (0, 3600, DEVICE_LIFETIME_S - 1, DEVICE_LIFETIME_S, DEVICE_LIFETIME_S + 1):
        s.control.now = NOW + age
        assert not s.runner.run()
        s.control.broken = False  # account/admission lookups recover independently of deletion
        assert s.fresh_admit()["status"] == "unavailable"
        s.restart()
        assert s.fresh_admit()["status"] == "unavailable"
        if failure == "api":
            s.control.broken = True
    s.control.broken = s.control.keep_device = s.control.keep_pusher = False
    assert s.runner.run()  # first recovered pass deletes and confirms, no extra pass needed
    assert not s.devices[USER] and not s.pushers[USER]
    assert s.fresh_admit()["status"] == "ready"


def test_pusher_failure_after_delete_keeps_durable_target_even_when_device_is_absent(swept):
    s = swept
    s.seed(age=DEVICE_LIFETIME_S)
    s.control.keep_pusher = True
    assert not s.runner.run()
    assert not s.devices[USER] and s.pushers[USER] == {DEVICE}
    assert s.rig.state.exchanged_devices("test-ledger", s.runner.key_fingerprint)
    s.restart()
    assert not s.runner.run()
    assert s.fresh_admit()["status"] == "unavailable"
    s.control.keep_pusher = False
    assert s.runner.run()
    assert s.fresh_admit()["status"] == "ready"


def test_log_capture_does_not_leak_provider_exception_or_request_material(swept, caplog):
    s = swept
    s.seed(age=DEVICE_LIFETIME_S)
    s.control.broken = True
    with caplog.at_level(logging.WARNING):
        assert not s.runner.run()
        assert s.fresh_admit()["status"] == "unavailable"
    assert "exchange sweep unavailable" in caplog.text
    for secret in (
        "private-admin-token",
        "private-assertion",
        "private-installation",
        "private-jti",
        s.rig.signer.fingerprint,
        "test-ledger",
        SUB,
        USER,
        DEVICE,
    ):
        assert secret not in caplog.text


@pytest.mark.parametrize("flag", [True, False])
def test_built_periodic_runs_cleanup_every_pass_and_binds_only_with_the_flag(
    swept, monkeypatch, flag
):
    s = swept
    config = replace(
        s.rig.config,
        synapse_url="http://synapse.test",
        synapse_token="private-admin-token",
        exchange_socket=s.rig.config.exchange_socket if flag else None,
        exchange_signing_key=s.rig.config.exchange_signing_key if flag else None,
        exchange_peer_uid=s.rig.config.exchange_peer_uid if flag else None,
    )
    monkeypatch.setattr(entry, "Synapse", Mock(return_value=s.rig.synapse))
    monkeypatch.setattr(entry.Handlers, "reapply", lambda _: None)
    s.seed(age=DEVICE_LIFETIME_S)
    agent, guard, api = entry.build(config)
    supervisor = SocketSupervisor(agent.exchange_state, s.rig.synapse)
    reports = Mock()
    monkeypatch.setattr(api, "report_exchange_status", reports)
    periodic = entry.Periodic(
        agent, guard, 0, supervisor=supervisor, reporter=entry.ExchangeStatusReporter(api)
    )
    periodic.next_reapply = periodic.next_sweep = 1000
    try:
        periodic.run(1)
        assert not s.devices[USER] and not s.pushers[USER]
        # No timer gates exchange cleanup: the next pass removes a newly due device immediately.
        s.seed(NOTIFY, age=DEVICE_LIFETIME_S)
        periodic.run(2)
        assert not s.devices[USER]
        assert supervisor.serving is flag
        assert s.rig.config.exchange_socket.exists() is flag
        assert [c.kwargs["socket_serving"] for c in reports.call_args_list] == [flag, flag]
        assert [c.kwargs["sweep_failing"] for c in reports.call_args_list] == [False, False]
    finally:
        supervisor.stop()
    assert not s.rig.config.exchange_socket.exists()


def test_administrator_calls_share_one_elapsed_time_deadline(swept, monkeypatch):
    s = swept
    s.seed(age=DEVICE_LIFETIME_S)
    clock = [0.0]
    monkeypatch.setattr("tenant_agent.exchange.monotonic", lambda: clock[0])
    original = s.call

    def delayed(*args, **kwargs):
        answer = original(*args, **kwargs)
        clock[0] += 0.6
        return answer

    monkeypatch.setattr(s.rig.synapse, "_call", delayed)
    s.runner.deadline_s = 1.0
    assert not s.runner.run()
    assert len(s.calls) == 2  # no pusher call after the single deadline
    assert s.calls[0][2] == 1.0
    assert s.calls[1][2] == pytest.approx(0.4)
    assert s.rig.state.sweep_blocked()


def test_bounded_recovery_pages_progress_through_many_accounts(swept):
    s = swept
    (s.rig.config.state_dir / "exchange/devices.json").unlink()
    for index in range(60):
        s.accounts[f"@{index:08x}-1111-4111-8111-111111111111:tenant.test"] = False
    # Never inspect reserved, noncanonical or remote accounts.
    for name in (
        "@kodera-agent:tenant.test",
        "@kodera-rooms:tenant.test",
        "@web:tenant.test",
        f"@{SUB}:remote.test",
    ):
        s.accounts[name] = False
        s.devices[name] = {DEVICE}
    s.runner.max_calls = 8
    passes = 0
    while True:
        before = len(s.calls)
        complete = s.runner.run()
        assert len(s.calls) - before <= 8
        passes += 1
        if complete:
            break
        s.restart()
        assert passes < 20
    assert passes > 1
    listings = [path for method, path, _ in s.calls if path.endswith("/devices")]
    assert len(listings) == 62
    assert len(set(listings)) == 62
    assert s.devices["@kodera-agent:tenant.test"] == {DEVICE}


@pytest.mark.parametrize(
    "payload",
    [
        None,
        [],
        {},
        {"devices": None},
        {"devices": [{}]},
        {"devices": [{"device_id": WEB}], "total": 2},
    ],
)
def test_unreadable_device_listing_fails_closed(swept, monkeypatch, payload):
    s = swept
    monkeypatch.setattr(s.rig.synapse, "_call", lambda *args, **kwargs: (200, payload))
    with pytest.raises(EngineError):
        s.rig.synapse.devices(USER, timeout=1)


def test_corrupt_sweep_record_cannot_clear_failure(swept):
    s = swept
    path = s.rig.config.state_dir / "exchange/sweep.json"
    path.write_text(json.dumps({"blocked": False, "recovery": None, "targets": [{}]}))
    assert not s.runner.run()
    assert s.fresh_admit()["status"] == "unavailable"


def test_a_second_deactivation_starts_a_new_170_second_window(swept):
    s = swept
    s.rig.synapse.converge(inactive=[SUB], released=[], full=False, done=s.rig.state)
    assert s.rig.state.pending_resweeps()[USER].deactivated_at == NOW
    s.control.now += 100
    s.rig.synapse.converge(inactive=[], released=[SUB], full=False, done=s.rig.state)
    assert not s.accounts[USER]
    s.rig.synapse.converge(inactive=[SUB], released=[], full=False, done=s.rig.state)
    assert s.rig.state.pending_resweeps()[USER].deactivated_at == NOW + 100
    s.devices[USER].add(DEVICE)
    s.control.now = NOW + 170
    assert s.runner.run()
    assert s.devices[USER] == {DEVICE}
    s.control.now = NOW + 270
    assert s.runner.run()
    assert not s.devices[USER]


def test_resweep_pusher_failure_retries_durable_batch_after_restart(swept):
    s = swept
    s.rig.synapse.converge(inactive=[SUB], released=[], full=False, done=s.rig.state)
    s.devices[USER].add(WEB)
    s.pushers[USER].add(WEB)
    s.control.now += 170
    s.control.keep_pusher = True
    assert not s.runner.run()
    assert not s.devices[USER] and s.pushers[USER] == {WEB}
    assert USER in s.rig.state.pending_resweeps()
    s.restart()
    assert not s.runner.run()
    assert s.fresh_admit()["status"] == "unavailable"
    s.control.keep_pusher = False
    assert s.runner.run()
    assert USER not in s.rig.state.pending_resweeps()
    assert not s.pushers[USER]


def test_resweep_supports_existing_non_uuid_member_accounts(swept):
    s = swept
    user = "@legacy-subject:tenant.test"
    s.accounts[user] = True
    s.devices[user] = {WEB}
    s.pushers[user] = {WEB}
    s.rig.synapse.converge(inactive=["legacy-subject"], released=[], full=False, done=s.rig.state)
    s.control.now += 170
    assert s.runner.run()
    assert not s.devices[user] and not s.pushers[user]


def test_due_resweep_is_not_starved_by_a_large_upgrade_recovery(swept):
    s = swept
    s.rig.synapse.converge(inactive=[SUB], released=[], full=False, done=s.rig.state)
    (s.rig.config.state_dir / "exchange/devices.json").unlink()
    for index in range(60):
        s.accounts[f"@{index:08x}-1111-4111-8111-111111111111:tenant.test"] = False
    s.devices[USER].add(DEVICE)
    s.control.now += 170
    s.runner.max_calls = 8
    assert not s.runner.run()
    assert not s.devices[USER]
    assert USER not in s.rig.state.pending_resweeps()


def test_deletion_intent_write_failure_prevents_all_remote_deletions(swept, monkeypatch):
    s = swept
    s.seed(age=DEVICE_LIFETIME_S)
    write = s.rig.state._write_exchange

    def fail_intent(name, value, **kwargs):
        if name == "sweep.json" and value["targets"]:
            raise OSError("private-admin-token disk full")
        return write(name, value, **kwargs)

    monkeypatch.setattr(s.rig.state, "_write_exchange", fail_intent)
    assert not s.runner.run()
    assert not s.calls
    assert s.fresh_admit()["status"] == "unavailable"
    s.restart()
    assert s.fresh_admit()["status"] == "unavailable"
    assert s.runner.run()
    assert not s.devices[USER]


def test_unconfirmed_stale_device_cannot_be_readmitted_while_refresh_chain_is_live(swept):
    s = swept
    s.seed(age=DEVICE_LIFETIME_S)
    for age in (0, 3600, DEVICE_LIFETIME_S, DEVICE_LIFETIME_S + 1):
        s.control.now = NOW + age
        s.control.keep_device = True
        assert not s.runner.run()
        assert s.fresh_admit()["status"] == "unavailable"
        # A Matrix refresh changes neither the admission timestamp nor this pending deletion.
        assert s.devices[USER] == {DEVICE}
        assert (
            s.rig.state.exchanged_devices("test-ledger", s.runner.key_fingerprint)[
                DEVICE
            ].admitted_at
            == NOW - DEVICE_LIFETIME_S
        )
        s.restart()
    s.control.keep_device = False
    assert s.runner.run()
    assert not s.devices[USER]
    assert s.fresh_admit()["status"] == "ready"


def test_failure_hold_is_checked_again_after_remote_admission_lookup(swept, monkeypatch):
    s = swept

    def fail_during_lookup(user):
        work = s.rig.state.sweep_work()
        work["blocked"] = True
        s.rig.state.keep_sweep_work(work)
        return {"deactivated": False}

    monkeypatch.setattr(s.rig.synapse, "account", fail_during_lookup)
    assert s.fresh_admit()["status"] == "unavailable"
    assert not s.rig.state.exchanged_devices("test-ledger", s.runner.key_fingerprint)


@pytest.mark.parametrize("which", ["devices", "managed_accounts"])
def test_sweep_listings_refuse_oversized_answers(swept, monkeypatch, which):
    s = swept
    payload = {"devices": [], "users": [], "padding": "x" * (1024 * 1024)}
    monkeypatch.setattr(s.rig.synapse, "_call", lambda *args, **kwargs: (200, payload))
    with pytest.raises(EngineError, match="size limit"):
        getattr(s.rig.synapse, which)(0 if which == "managed_accounts" else USER, timeout=1)


@pytest.mark.parametrize("cursor", [-1, 0, "not-a-cursor", True, 10**20])
def test_recovery_refuses_nonprogressing_or_unbounded_admin_cursor(swept, monkeypatch, cursor):
    s = swept
    monkeypatch.setattr(
        s.rig.synapse, "_call", lambda *args, **kwargs: (200, {"users": [], "next_token": cursor})
    )
    with pytest.raises(EngineError, match="invalid cursor"):
        s.rig.synapse.managed_accounts(0, timeout=1)


@pytest.mark.parametrize(
    "payload",
    [
        "null",
        "[]",
        '{"blocked":false,"blocked":true,"recovery":null,"targets":[]}',
        '{"blocked":false,"recovery":{"marker":"m","key":null,"cursor":'
        + "9" * 5000
        + ',"accounts":[],"end":false},"targets":[]}',
        "[" * 2000 + "]" * 2000,
    ],
)
def test_corrupt_or_unbounded_sweep_json_fails_closed(swept, payload):
    s = swept
    (s.rig.config.state_dir / "exchange/sweep.json").write_text(payload)
    assert not s.runner.run()
    assert s.fresh_admit()["status"] == "unavailable"


@pytest.mark.parametrize("stamp", ["NaN", "Infinity", "true", "9" * 5000])
def test_corrupt_resweep_stamp_cannot_silently_hide_due_work(swept, stamp):
    s = swept
    payload = '{"' + USER + '":{"recorded_at":1,"deactivated_at":' + stamp + "}}"
    (s.rig.config.state_dir / "exchange/resweeps.json").write_text(payload)
    assert not s.runner.run()
    assert s.fresh_admit()["status"] == "unavailable"


def test_incomplete_managed_account_page_cannot_finish_recovery(swept, monkeypatch):
    s = swept
    monkeypatch.setattr(
        s.rig.synapse, "_call", lambda *args, **kwargs: (200, {"users": [], "total": 1})
    )
    with pytest.raises(EngineError, match="incomplete answer"):
        s.rig.synapse.managed_accounts(0, timeout=1)


def test_resweep_device_batches_are_bounded_and_resume_after_restart(swept):
    s = swept
    s.rig.synapse.converge(inactive=[SUB], released=[], full=False, done=s.rig.state)
    s.devices[USER] = {f"WEB{i}" for i in range(40)}
    s.pushers[USER] = set(s.devices[USER])
    s.control.now += 170
    s.runner.max_calls = 4
    for remaining in (40, 24, 8, 0):
        before = len(s.calls)
        assert s.runner.run() is (remaining == 0)
        assert len(s.calls) - before <= 4
        assert len(s.devices[USER]) == remaining
        if remaining:
            assert USER in s.rig.state.pending_resweeps()
            s.restart()
    assert not s.pushers[USER]


def test_configuration_failure_holds_admission_and_periodic_work_continues(
    swept, monkeypatch, caplog
):
    s = swept
    config = replace(s.rig.config, exchange_signing_key=s.rig.tmp_path / "absent-key")
    agent = Agent(Mock(), Mock(waiting=False), s.rig.state, config)
    agent.exchange_synapse = s.rig.synapse
    periodic = entry.Periodic(agent, Mock(), 0)
    periodic.run(1)
    assert "exchange sweep unavailable" in caplog.text
    agent._handlers.reapply.assert_called_once()
    assert s.fresh_admit()["status"] == "unavailable"
    s.restart()
    assert s.fresh_admit()["status"] == "unavailable"
    agent.exchange_config = s.rig.config
    agent._state = s.rig.state
    assert agent.sweep_exchange()
    assert s.fresh_admit()["status"] == "ready"


def test_old_failed_resweep_batch_cannot_complete_a_new_deactivation(swept):
    s = swept
    s.rig.synapse.converge(inactive=[SUB], released=[], full=False, done=s.rig.state)
    s.control.now = NOW + 170
    s.devices[USER].add(WEB)
    s.pushers[USER].add(WEB)
    s.control.keep_pusher = True
    assert not s.runner.run()
    s.control.now = NOW + 180
    s.control.keep_pusher = False  # release retries the outstanding cleanup before activation
    s.rig.synapse.converge(inactive=[], released=[SUB], full=False, done=s.rig.state)
    s.control.now = NOW + 200
    s.rig.synapse.converge(inactive=[SUB], released=[], full=False, done=s.rig.state)
    s.devices[USER].add("LATELOGIN")
    s.control.keep_pusher = False
    s.restart()
    assert s.runner.run()
    assert s.devices[USER] == {"LATELOGIN"}
    assert s.rig.state.pending_resweeps()[USER].deactivated_at == NOW + 200
    s.control.now = NOW + 370
    assert s.runner.run()
    assert not s.devices[USER]
    assert USER not in s.rig.state.pending_resweeps()


@pytest.mark.parametrize(
    "status,code,complete",
    [(405, "M_UNRECOGNIZED", False), (404, "M_UNRECOGNIZED", False), (404, "M_NOT_FOUND", True)],
)
def test_resweep_pins_batch_route_and_only_tolerates_absence(
    swept, monkeypatch, status, code, complete
):
    s = swept
    s.rig.synapse.converge([SUB], [], full=False, done=s.rig.state)
    s.devices[USER].add(WEB)
    s.control.now += 170
    user_path = f"/_synapse/admin/v2/users/{urllib.parse.quote(USER, safe='')}"
    batch = []

    def refused(method, path, body=None, **kwargs):
        if path == user_path + "/delete_devices":
            batch.append((method, path, body))
            if complete:
                s.devices[USER].clear()  # account disappeared between lookup and deletion
            return status, {"errcode": code}
        return s.call(method, path, body, **kwargs)

    assert s.call("DELETE", user_path + "/devices") == (405, {"errcode": "M_UNRECOGNIZED"})
    monkeypatch.setattr(s.rig.synapse, "_call", refused)
    assert s.runner.run() is complete
    assert batch == [("POST", user_path + "/delete_devices", {"devices": [WEB]})]
    assert s.rig.state.sweep_blocked() is (not complete)


def test_recovery_finds_locked_and_unlocked_accounts(swept):
    s = swept
    s.locked.add(USER)
    (s.rig.config.state_dir / "exchange/devices.json").unlink()
    s.devices[USER].add(DEVICE)
    s.devices[OTHER_USER].add(NOTIFY)
    assert s.runner.run()
    assert not s.devices[USER] and not s.devices[OTHER_USER]


def test_recovery_overlap_survives_purge_before_cursor(swept):
    s = swept
    (s.rig.config.state_dir / "exchange/devices.json").unlink()
    for i in range(40):
        s.accounts[f"@{i:08x}-1111-4111-8111-111111111111:tenant.test"] = False
    ordered = sorted(s.accounts)
    s.devices[ordered[25]] = {DEVICE}
    s.runner.max_calls = 26
    assert not s.runner.run()
    progress = s.rig.state.sweep_work()["recovery"]
    assert progress["tail"] == ordered[20:25] and progress["cursor"] == 20
    del s.accounts[ordered[0]]
    s.restart()
    assert s.runner.run()
    assert not s.devices[ordered[25]]
    listings = [
        path for method, path, _ in s.calls if method == "GET" and path.endswith("/devices")
    ]
    assert len(set(listings)) == len(listings) == len(ordered)


@pytest.mark.parametrize("outage", [False, True])
def test_ordinary_expiry_drains_22_devices_in_one_pass(swept, monkeypatch, outage):
    s = swept
    s.control.broken = outage
    for letter in "ABCDEFGHIJKLMNOPQRSTUV":
        s.seed("KDR" + letter * 26, age=DEVICE_LIFETIME_S)
        if outage:
            assert not s.runner.run()
            s.control.now += 1
    if outage:
        # Older agents persisted one intent per pass during this outage.
        work = s.rig.state.sweep_work()
        queued = [d for t in work["targets"] for d in t["devices"]]
        assert len(queued) == len(set(queued)) == 22
        work["targets"] = [{"kind": "stale", "user": USER, "devices": [d]} for d in queued]
        s.rig.state.keep_sweep_work(work)
        # The persisted intent must suffice even if a ledger entry is gone on restart.
        s.rig.state.forget_known_stale_devices({queued[0]}, USER, s.control.now - DEVICE_LIFETIME_S)
        s.restart()
        s.control.broken = False
        s.calls.clear()
    clock = [0.0]
    batches = []

    def delayed(method, path, body=None, **kwargs):
        clock[0] += 0.32
        if method == "POST":
            batches.append(body["devices"])
        return s.call(method, path, body, **kwargs)

    monkeypatch.setattr("tenant_agent.exchange.monotonic", lambda: clock[0])
    monkeypatch.setattr(s.rig.synapse, "_call", delayed)
    assert s.runner.max_calls == 64
    assert s.runner.run()
    assert list(map(len, batches)) == [16, 6]
    assert len(s.calls) == 6 and clock[0] < s.runner.deadline_s == 20
    assert not s.devices[USER] and not s.pushers[USER]
    assert s.rig.state.exchanged_devices("test-ledger", s.runner.key_fingerprint) == {}


def test_persistent_target_allows_new_stale_and_resweep_revocations(swept):
    s = swept
    s.seed(age=DEVICE_LIFETIME_S)
    s.control.persistent_pusher = DEVICE
    assert not s.runner.run()
    s.rig.synapse.converge([OTHER], [], full=False, done=s.rig.state)
    s.devices[OTHER_USER].add(WEB)
    s.pushers[OTHER_USER].add(WEB)
    s.control.now += 170
    s.seed(NOTIFY, age=DEVICE_LIFETIME_S)
    assert not s.runner.run()
    assert not s.devices[USER] and not s.devices[OTHER_USER]
    assert s.pushers[USER] == {DEVICE} and not s.pushers[OTHER_USER]
    assert not s.rig.state.pending_resweeps()
    assert s.rig.state.sweep_work()["targets"] == [
        {"kind": "stale", "user": USER, "devices": [DEVICE]}
    ]
    assert s.fresh_admit()["status"] == "unavailable"


def test_release_cleans_old_session_before_new_sso_login(swept):
    s = swept
    s.rig.synapse.converge([SUB], [], full=False, done=s.rig.state)
    s.devices[USER].add(WEB)
    s.pushers[USER].add(WEB)
    s.control.keep_pusher = True
    with pytest.raises(EngineError):
        s.rig.synapse.converge([], [SUB], full=False, done=s.rig.state)
    assert s.accounts[USER] is True and USER in s.rig.state.pending_resweeps()
    s.control.keep_pusher = False
    s.rig.synapse.converge([], [SUB], full=False, done=s.rig.state)
    assert s.accounts[USER] is False and not s.devices[USER] and not s.pushers[USER]
    s.devices[USER].add("NEWSSO")
    s.control.now += 170
    s.restart()
    assert s.runner.run() and s.devices[USER] == {"NEWSSO"}


def test_resumed_batch_cancels_when_account_is_already_active(swept):
    s = swept
    s.rig.synapse.converge([SUB], [], full=False, done=s.rig.state)
    s.devices[USER].add(WEB)
    s.control.now += 170
    s.control.keep_device = True
    assert not s.runner.run()
    s.control.keep_device = False
    s.accounts[USER] = False
    s.restart()
    assert s.runner.run()
    assert s.devices[USER] == {WEB}
    assert not s.rig.state.pending_resweeps() and not s.rig.state.sweep_work()["targets"]


@pytest.mark.parametrize("erase", [True, False])
def test_success_starts_deadline_without_another_account_lookup(swept, monkeypatch, erase):
    s = swept
    with monkeypatch.context() as m:
        unavailable = Mock(side_effect=EngineError("account unavailable"))
        m.setattr(s.rig.synapse, "account", unavailable)
        s.rig.synapse.converge(
            [] if erase else [SUB], [], erased=[SUB] if erase else [], full=False, done=s.rig.state
        )
        s.rig.synapse.converge([SUB], [], full=True, done=s.rig.state)
        unavailable.assert_not_called()
    s.devices[USER].add(WEB)
    s.control.now += 170
    assert s.rig.state.due_resweeps() == [USER]
    assert s.runner.run() and not s.devices[USER]


@pytest.mark.parametrize("setting", ["exchange_signing_key", "exchange_ledger_marker"])
def test_configuration_outage_drains_local_expiry_without_rebinding(swept, setting):
    s = swept
    config = replace(s.rig.config, **{setting: s.rig.tmp_path / "absent"})
    s.seed(age=DEVICE_LIFETIME_S)
    s.seed(NOTIFY)
    agent = Agent(Mock(), Mock(), s.rig.state, config)
    agent.exchange_synapse = s.rig.synapse
    assert not agent.sweep_exchange()
    assert s.devices[USER] == s.pushers[USER] == {NOTIFY}
    assert set(s.rig.state.exchanged_devices("test-ledger", s.runner.key_fingerprint)) == {NOTIFY}
    assert s.rig.state.sweep_work()["recovery"] is None
    s.restart()
    assert s.fresh_admit()["status"] == "unavailable"


@pytest.mark.parametrize("writable", [True, False])
def test_corrupt_work_returns_agent_failure(swept, monkeypatch, writable):
    s = swept
    (s.rig.config.state_dir / "exchange/sweep.json").write_text("{")
    if not writable:
        monkeypatch.setattr(
            s.rig.state, "_write_exchange", Mock(side_effect=OSError(errno.EIO, "sync failed"))
        )
    agent = Agent(Mock(), Mock(), s.rig.state, s.rig.config)
    agent.exchange_synapse = s.rig.synapse
    assert not agent.sweep_exchange() and s.rig.state.sweep_blocked()


def test_non_sweep_gate_contention_persists_hold_across_restart(swept):
    s = swept
    s.seed(age=DEVICE_LIFETIME_S)
    s.runner.deadline_s = 0.05
    with ThreadPoolExecutor(1) as pool:
        with s.rig.state.member_gate():
            assert not pool.submit(s.runner.run).result(timeout=2)
    assert s.fresh_admit()["status"] == "unavailable"
    s.restart()
    assert s.fresh_admit()["status"] == "unavailable"
    s.runner.deadline_s = 20
    assert s.runner.run() and not s.devices[USER]
    assert s.fresh_admit()["status"] == "ready"


def test_parent_directory_sync_retries_after_eio(tmp_path, monkeypatch):
    from tenant_agent import state as state_module

    state = State(tmp_path)
    calls = []
    sync = state_module._fsync_directory

    def flaky(path):
        calls.append(path)
        if path == tmp_path:
            assert not (tmp_path / "exchange/resweeps.json").exists()
        if len(calls) == 1:
            raise OSError(errno.EIO, "directory sync failed")
        sync(path)

    monkeypatch.setattr(state_module, "_fsync_directory", flaky)
    with pytest.raises(OSError):
        state.record_resweep(USER)
    assert calls == [tmp_path]
    assert not (tmp_path / "exchange/resweeps.json").exists()
    state.record_resweep(USER)
    assert calls == [tmp_path, tmp_path, tmp_path / "exchange"]


def test_recovery_key_cannot_decode_oversized_integer_as_null(swept):
    s = swept
    path = s.rig.config.state_dir / "exchange/sweep.json"
    path.write_text(
        '{"blocked":true,"recovery":{"marker":"m","key":'
        + "9" * 5000
        + ',"cursor":2,"accounts":[],"end":true,"tail":[]},"targets":[]}'
    )
    with pytest.raises(ValueError, match="unbounded"):
        s.rig.state.sweep_work()


def test_idle_pass_avoids_durable_writes(swept, monkeypatch):
    s = swept
    s.seed(age=DEVICE_LIFETIME_S)
    assert s.runner.run()
    write = Mock(wraps=s.rig.state._write_exchange)
    monkeypatch.setattr(s.rig.state, "_write_exchange", write)
    assert s.runner.run() and s.runner.run()
    write.assert_not_called()


def test_release_overtaking_listing_cannot_rearm_old_target(swept, monkeypatch):
    s = swept
    s.rig.synapse.converge([SUB], [], full=False, done=s.rig.state)
    s.control.now += 170
    s.devices[USER].add(WEB)
    listing, resume = threading.Event(), threading.Event()
    real = s.rig.synapse.devices

    def listed(*args, **kwargs):
        answer = real(*args, **kwargs)
        if not listing.is_set():
            listing.set()
            assert resume.wait(3)
        return answer

    monkeypatch.setattr(s.rig.synapse, "devices", listed)
    with ThreadPoolExecutor(2) as pool:
        sweep = pool.submit(s.runner.run)
        try:
            assert listing.wait(2)
            release = pool.submit(s.rig.synapse.converge, [], [SUB], full=False, done=s.rig.state)
            assert release.result(timeout=2)["reactivated"] == 1
            s.devices[USER].add(WEB)  # SSO reuses the device ID seen by the delayed listing
        finally:
            resume.set()
        assert sweep.result(timeout=2)
    assert s.devices[USER] == {WEB} and not s.rig.state.sweep_blocked()


def test_key_outage_preserves_recovery_cursor_while_draining_queued_target(swept):
    s = swept
    (s.rig.config.state_dir / "exchange/devices.json").unlink()
    s.devices[USER].add(DEVICE)
    s.runner.max_calls = 2
    assert not s.runner.run()
    before = s.rig.state.sweep_work()
    assert before["recovery"] and before["targets"]
    config = replace(s.rig.config, exchange_signing_key=s.rig.tmp_path / "absent-key")
    agent = Agent(Mock(), Mock(), s.rig.state, config)
    agent.exchange_synapse = s.rig.synapse
    assert not agent.sweep_exchange()
    assert not s.devices[USER]
    after = s.rig.state.sweep_work()
    assert not after["targets"] and before["recovery"] == after["recovery"]
    assert s.rig.state.exchanged_devices("test-ledger", s.runner.key_fingerprint) is None


def test_release_removes_completed_resweep(swept):
    s = swept
    s.rig.synapse.converge([SUB], [], full=False, done=s.rig.state)
    s.control.now += 170
    assert s.runner.run()
    record = s.rig.config.state_dir / "exchange/resweeps_completed.json"
    assert json.loads(record.read_text()) == [USER]
    s.rig.synapse.converge([], [SUB], full=False, done=s.rig.state)
    assert json.loads(record.read_text()) == []


@pytest.mark.parametrize("tail", [None, "bad", [USER] * 6, [1]])
def test_recovery_tail_is_bounded_and_typed(swept, tail):
    s = swept
    work = {
        "blocked": True,
        "targets": [],
        "recovery": {
            "marker": "m",
            "key": None,
            "cursor": 2,
            "accounts": [],
            "end": False,
            "tail": tail,
        },
    }
    (s.rig.config.state_dir / "exchange/sweep.json").write_text(json.dumps(work))
    with pytest.raises(ValueError, match="recovery progress"):
        s.rig.state.sweep_work()


def test_failed_erasure_preserves_confirmed_deactivation_time(swept, monkeypatch):
    s = swept
    monkeypatch.setattr(s.rig.synapse, "erase", Mock(side_effect=EngineError("erase unavailable")))
    with pytest.raises(EngineError):
        s.rig.synapse.converge([SUB], [], erased=[SUB], full=False, done=s.rig.state)
    s.control.now += 170
    assert s.rig.state.due_resweeps() == [USER]


@pytest.mark.parametrize("first_budget, cursor, rewind", [(26, 20, 0), (47, 40, 15)])
def test_six_purges_force_recovery_to_rewind_before_binding(swept, first_budget, cursor, rewind):
    s = swept
    (s.rig.config.state_dir / "exchange/devices.json").unlink()
    for i in range(70):
        s.accounts[f"@{i:08x}-1111-4111-8111-111111111111:tenant.test"] = False
    ordered = sorted(s.accounts)
    s.runner.max_calls = first_budget
    boundary = ordered[cursor + 5]
    s.devices[boundary] = {DEVICE}
    s.pushers[boundary] = {DEVICE}
    assert not s.runner.run()
    assert s.rig.state.sweep_work()["recovery"]["cursor"] == cursor
    s.restart()
    for user in ordered[:6]:
        del s.accounts[user]
    s.runner.max_calls = 1
    assert not s.runner.run()
    assert s.rig.state.sweep_work()["recovery"]["cursor"] == rewind
    assert s.devices[boundary] and s.fresh_admit()["status"] == "unavailable"
    s.runner.max_calls = 12
    for _ in range(12):
        if s.runner.run():
            break
        assert s.rig.state.sweep_blocked()
        s.restart()
    assert not s.rig.state.sweep_blocked()
    assert not s.devices[boundary] and not s.pushers[boundary]
    assert s.fresh_admit()["status"] == "ready"


def test_failed_release_preserves_due_listing_for_late_login(swept, monkeypatch):
    s = swept
    s.rig.synapse.converge([SUB], [], full=False, done=s.rig.state)
    s.control.now += 3
    with monkeypatch.context() as m:
        reject = Mock(return_value=False)
        m.setattr(s.rig.synapse, "set_deactivated", reject)
        assert not s.rig.synapse.converge([], [SUB], full=False, done=s.rig.state)["reactivated"]
        reject.assert_called_once_with(USER, False)
    s.restart()
    assert s.runner.run()
    assert s.rig.state.pending_resweeps()[USER].deactivated_at == NOW
    s.devices[USER].add("LATELOGIN")
    s.control.now = NOW + 169
    assert s.runner.run() and s.devices[USER] == {"LATELOGIN"}
    s.control.now += 1
    assert s.runner.run()
    assert not s.devices[USER] and not s.rig.state.pending_resweeps()


def test_release_pusher_survives_restart_as_blocking_work(swept):
    s = swept
    s.rig.synapse.converge([SUB], [], full=False, done=s.rig.state)
    s.devices[USER].update({DEVICE, WEB})
    s.pushers[USER].update({DEVICE, WEB})
    s.control.persistent_pusher = WEB
    with pytest.raises(EngineError, match="^release cleanup failed$"):
        s.rig.synapse.converge([], [SUB], full=False, done=s.rig.state)
    s.restart()
    assert not s.devices[USER] and s.pushers[USER] == {WEB}
    assert s.rig.state.sweep_blocked()
    assert [t["devices"] for t in s.rig.state.sweep_work()["targets"]] == [[WEB]]
    s.control.persistent_pusher = None
    s.control.now += 170
    assert s.runner.run()
    assert not s.pushers[USER] and not s.rig.state.pending_resweeps()
    assert s.rig.synapse.converge([], [SUB], full=False, done=s.rig.state)["reactivated"] == 1
    assert not s.pushers[USER]


def test_due_enrollment_finds_a_pusher_without_a_device(swept):
    s = swept
    s.rig.synapse.converge([SUB], [], full=False, done=s.rig.state)
    s.pushers[USER].add(WEB)
    s.control.now += 170
    assert s.runner.run()
    assert not s.pushers[USER] and not s.rig.state.pending_resweeps()


def test_empty_persisted_resweep_confirms_pushers_before_completion(swept):
    s = swept
    s.rig.synapse.converge([SUB], [], full=False, done=s.rig.state)
    target = {"kind": "resweep", "user": USER, "devices": [], "recorded_at": NOW}
    s.rig.state.keep_sweep_work({"blocked": True, "recovery": None, "targets": [target]})
    s.pushers[USER].add(WEB)
    s.control.now += 170
    s.restart()
    assert not s.runner.run()
    s.restart()
    assert s.rig.state.sweep_blocked() and USER in s.rig.state.pending_resweeps()
    assert s.rig.state.sweep_work()["targets"] == [dict(target, devices=[WEB], offset=0)]
    assert s.runner.run()
    assert not s.pushers[USER] and USER not in s.rig.state.pending_resweeps()
    assert s.rig.synapse.converge([], [SUB], full=False, done=s.rig.state)["reactivated"] == 1
    assert not s.pushers[USER]


@pytest.mark.parametrize("vanished", [False, True])
def test_release_rechecks_account_after_listing(swept, monkeypatch, vanished):
    s = swept
    s.rig.synapse.converge([SUB], [], full=False, done=s.rig.state)
    original = s.rig.synapse.active_users

    def listed():
        users = original()
        if vanished:
            del s.accounts[USER]
        else:
            s.accounts[USER] = False
            s.devices[USER].add("NEWSSO")
        return users

    monkeypatch.setattr(s.rig.synapse, "active_users", listed)
    s.calls.clear()
    assert not s.rig.synapse.converge([], [SUB], full=False, done=s.rig.state)["reactivated"]
    assert all(method == "GET" for method, _, _ in s.calls)
    if vanished:
        assert USER not in s.accounts
    else:
        assert s.devices[USER] == {"NEWSSO"}
        assert USER not in s.rig.state.pending_resweeps()


@pytest.mark.parametrize(
    "method", ["account", "devices", "pushers", "delete_resweep_devices", "set_deactivated"]
)
@pytest.mark.parametrize("error", [EngineError, ExecError])
def test_release_transport_failure_is_redacted_in_handler_traceback(
    swept, monkeypatch, caplog, method, error
):
    s = swept
    s.rig.synapse.converge([SUB], [], full=False, done=s.rig.state)
    s.devices[USER].add(WEB)
    monkeypatch.setattr(s.rig.synapse, method, Mock(side_effect=error("private-response-material")))
    guard = Mock()
    guard.enforce.return_value.failed_rooms = 0
    handlers = Handlers(None, None, guard, s.rig.state, synapse=s.rig.synapse)
    roster = MemberSet(2, frozenset({SUB}), frozenset(), frozenset({SUB}))
    with caplog.at_level(logging.WARNING):
        assert handlers.apply(roster, received=True).status == "failed"
    assert "converging synapse to revision 2 failed" in caplog.text
    assert "EngineError: release cleanup failed" in caplog.text
    assert "private-response-material" not in caplog.text and USER not in caplog.text


def test_stale_deletion_precedes_two_timed_out_resweep_listings(swept, monkeypatch):
    s = swept
    s.rig.synapse.converge([SUB, OTHER], [], full=False, done=s.rig.state)
    s.control.now += 170
    s.seed(age=DEVICE_LIFETIME_S)
    clock = [0.0]
    attempted = []

    def timeout(user, **kwargs):
        assert not s.devices[USER] and not s.pushers[USER]
        attempted.append(user)
        clock[0] += kwargs["timeout"]
        raise EngineError("listing timed out")

    monkeypatch.setattr("tenant_agent.exchange.monotonic", lambda: clock[0])
    monkeypatch.setattr(s.rig.synapse, "devices", timeout)
    assert not s.runner.run()
    assert set(attempted) == {USER, OTHER_USER} and clock[0] == 20
    assert s.rig.state.sweep_blocked()


def test_newly_due_resweep_precedes_queued_account_timeouts(swept, monkeypatch):
    s = swept
    healthy = "@healthy:tenant.test"
    s.accounts[healthy] = True
    s.devices[healthy] = {WEB}
    s.pushers[healthy] = {WEB}
    s.rig.synapse.converge([SUB, OTHER], [], full=False, done=s.rig.state)
    for user in (USER, OTHER_USER):
        s.devices[user].add(WEB)
    s.control.now += 170
    s.rig.state.record_resweep(healthy)
    s.rig.state.stamp_resweep(healthy)
    clock = [0.0]
    timeouts = []
    account = s.rig.synapse.account

    def slow_account(user, **kwargs):
        if user == healthy:
            return account(user, **kwargs)
        timeouts.append(user)
        clock[0] += kwargs["timeout"]
        raise EngineError("account timed out")

    monkeypatch.setattr("tenant_agent.exchange.monotonic", lambda: clock[0])
    monkeypatch.setattr(s.rig.synapse, "account", slow_account)
    assert not s.runner.run()
    assert {t["user"] for t in s.rig.state.sweep_work()["targets"]} == {USER, OTHER_USER}
    s.restart()
    s.control.now += 170
    s.seed(age=DEVICE_LIFETIME_S)
    s.calls.clear()
    assert not s.runner.run()
    assert s.calls[0][0] == "DELETE" and s.calls[0][1].endswith(f"/devices/{DEVICE}")
    assert DEVICE not in s.devices[USER] and DEVICE not in s.pushers[USER]
    assert not s.devices[healthy] and not s.pushers[healthy]
    assert set(s.rig.state.pending_resweeps()) == {USER, OTHER_USER}
    assert len(timeouts) == 4 and set(timeouts[2:]) == {USER, OTHER_USER}
    assert clock[0] == 40 and s.rig.state.sweep_blocked()


@pytest.mark.parametrize("count", [64, 65])
def test_failed_resweep_listings_rotate_past_call_budget_after_restart(swept, monkeypatch, count):
    s = swept
    users = [f"@member{i:02}:tenant.test" for i in range(count)]
    for user in users:
        s.accounts[user] = True
        s.rig.state.record_resweep(user)
        s.rig.state.stamp_resweep(user)
    healthy = users[-1]
    s.devices[healthy] = {WEB}
    s.pushers[healthy] = {WEB}
    s.control.now += 170
    real = s.rig.synapse.devices
    attempts = []

    def listed(user, **kwargs):
        attempts.append(user)
        if user != healthy:
            raise EngineError("listing unavailable")
        return real(user, **kwargs)

    monkeypatch.setattr(s.rig.synapse, "devices", listed)
    assert s.runner.max_calls == 64
    assert not s.runner.run()
    assert attempts == users[:63]
    s.restart()
    assert s.rig.state.sweep_work()["resweep_after"] == users[62]
    assert not s.runner.run()
    assert attempts[63:count] == users[63:]
    routes = [path.rsplit("/", 1)[-1] for _, path, _ in s.calls if "member" in path]
    assert routes[:2] == ["devices", "pushers"]
    assert not s.devices[healthy] and not s.pushers[healthy]
    assert set(s.rig.state.pending_resweeps()) == set(users[:-1])


def test_partial_bulk_expiry_forgets_only_confirmed_devices(swept):
    s = swept
    for device in [DEVICE, NOTIFY]:
        s.seed(device, age=DEVICE_LIFETIME_S)
    s.control.persistent_pusher = NOTIFY
    assert not s.runner.run()
    s.restart()
    assert s.rig.state.sweep_work()["targets"] == [
        {"kind": "stale", "user": USER, "devices": [NOTIFY]}
    ]
    assert set(s.rig.state.exchanged_devices("test-ledger", s.runner.key_fingerprint)) == {NOTIFY}
    assert s.rig.state.sweep_blocked()
    s.control.persistent_pusher = None
    assert s.runner.run() and not s.pushers[USER]


def test_locked_leaver_is_deactivated_and_stamped(swept):
    s = swept
    s.locked.add(USER)
    result = s.rig.synapse.converge([SUB], [], full=True, done=s.rig.state)
    assert result["deactivated"] == 1 and s.accounts[USER] is True
    assert s.rig.state.pending_resweeps()[USER].deactivated_at == NOW


def test_convergence_http_never_holds_the_member_gate(swept, monkeypatch):
    s = swept

    def check_gate():
        gate = s.rig.state.member_gate()
        assert gate.acquire(timeout=0.25)
        gate.release()

    with ThreadPoolExecutor(1) as pool:

        def checked(*args, **kwargs):
            pool.submit(check_gate).result(timeout=1)
            return s.call(*args, **kwargs)

        monkeypatch.setattr(s.rig.synapse, "_call", checked)
        s.rig.synapse.converge([SUB, OTHER], [], full=False, done=s.rig.state)
        s.devices[USER].update({f"WEB{i}" for i in range(17)})
        s.rig.synapse.converge([], [SUB], erased=[OTHER], full=False, done=s.rig.state)
    assert not s.accounts[USER] and not s.devices[USER] and s.accounts[OTHER_USER]


def test_full_roster_prunes_historical_completions_without_release(swept):
    s = swept
    s.rig.synapse.converge([SUB, OTHER], [], full=False, done=s.rig.state)
    s.control.now += 170
    assert s.runner.run()
    s.rig.synapse.converge([OTHER], [], full=True, done=s.rig.state)
    record = s.rig.config.state_dir / "exchange/resweeps_completed.json"
    assert json.loads(record.read_text()) == [OTHER_USER]
    assert not s.rig.state.pending_resweeps()


def test_timed_out_sweep_cannot_reblock_a_completed_pass(swept, monkeypatch):
    s = swept
    s.runner.deadline_s = 0.05
    s.seed(age=DEVICE_LIFETIME_S)
    deleting, timed_out, cleared = threading.Event(), threading.Event(), threading.Event()

    def delete():
        deleting.set()
        assert timed_out.wait(2)

    original = s.rig.state.hold_sweep

    def hold(**kwargs):
        timed_out.set()
        assert cleared.wait(2)
        original(**kwargs)

    monkeypatch.setattr(s.rig.state, "hold_sweep", hold)
    s.control.hook = delete
    winner = ExchangeSweeps(s.rig.state, s.rig.synapse, "test-ledger", s.runner.key_fingerprint)
    with ThreadPoolExecutor(2) as pool:
        success = pool.submit(winner.run)
        assert deleting.wait(2)
        timeout = pool.submit(s.runner.run)
        try:
            assert success.result(timeout=2)
        finally:
            cleared.set()
        assert not timeout.result(timeout=2)
    s.restart()
    assert not s.rig.state.sweep_blocked()


def test_release_retries_only_unconfirmed_batches_from_a_target_without_a_pending_stamp(
    swept, monkeypatch
):
    s = swept
    s.accounts[USER] = True
    ids = [f"WEB{i:02}" for i in range(18)]
    s.devices[USER] = set(ids)
    s.pushers[USER] = set(ids)
    state = s.rig.state
    state.keep_sweep_work(
        {
            "blocked": True,
            "recovery": None,
            "targets": [{"user": USER, "kind": "resweep", "devices": ids, "recorded_at": NOW}],
        }
    )
    delete = s.rig.synapse.delete_resweep_devices
    seen = []

    def interrupted(user, devices, **kwargs):
        seen.append(devices)
        assert state.sweep_work()["targets"][0]["devices"] == sorted(s.devices[USER])
        if len(seen) == 2:
            raise ExecError("batch interrupted")
        delete(user, devices, **kwargs)

    with monkeypatch.context() as m:
        m.setattr(s.rig.synapse, "delete_resweep_devices", interrupted)
        with pytest.raises(EngineError, match="^release cleanup failed$"):
            s.rig.synapse.converge([], [SUB], full=False, done=state)
    s.restart()
    assert list(map(len, seen)) == [16, 2]
    assert s.rig.state.sweep_blocked()
    assert s.rig.state.sweep_work()["targets"][0]["devices"] == ids[16:]
    assert not s.rig.state.pending_resweeps()
    assert s.rig.synapse.converge([], [SUB], full=False, done=s.rig.state)["reactivated"] == 1
    assert not s.devices[USER] and not s.pushers[USER]


def test_filtered_boundary_rows_verify_recovery_overlap(swept):
    s = swept
    (s.rig.config.state_dir / "exchange/devices.json").unlink()
    names = [f"@aaa{i:02}:tenant.test" for i in range(30)]
    for name in names:
        s.accounts[name] = False
        s.devices[name] = {DEVICE}
    s.runner.max_calls = 8
    assert s.runner.run()
    pages = [path for _, path, _ in s.calls if "limit=25" in path]
    assert len(pages) == 2
    assert all(s.devices[name] == {DEVICE} for name in names)


def test_deadline_truncated_enrollment_does_not_skip_healthy_account(swept, monkeypatch):
    s = swept
    users = ["@a00:tenant.test", "@a01:tenant.test", "@a02:tenant.test"]
    for user in users:
        s.accounts[user] = True
        s.rig.state.record_resweep(user)
        s.rig.state.stamp_resweep(user)
    healthy = users[2]
    s.devices[healthy] = {WEB}
    s.pushers[healthy] = {WEB}
    s.control.now += 170
    clock = [0.0]
    real_devices = s.rig.synapse.devices
    real_pushers = s.rig.synapse.pushers
    attempts = []

    def slow_devices(user, **kwargs):
        attempts.append(("devices", user))
        if user == users[0]:
            clock[0] += 10.0
            raise EngineError("first timeout")
        if user == users[1]:
            clock[0] += 9.75
            raise EngineError("second slow failure")
        clock[0] += 0.25
        return real_devices(user, **kwargs)

    def interrupted_pushers(user, **kwargs):
        attempts.append(("pushers", user))
        return real_pushers(user, **kwargs)

    monkeypatch.setattr("tenant_agent.exchange.monotonic", lambda: clock[0])
    monkeypatch.setattr(s.rig.synapse, "devices", slow_devices)
    monkeypatch.setattr(s.rig.synapse, "pushers", interrupted_pushers)
    assert not s.runner.run()
    assert attempts == [("devices", users[0]), ("devices", users[1]), ("devices", healthy)]
    s.restart()
    assert s.rig.state.sweep_work()["resweep_after"] == users[1]
    clock[0] = 20.0
    monkeypatch.setattr(s.rig.synapse, "pushers", real_pushers)
    attempts.clear()
    assert not s.runner.run()
    assert attempts[0] == ("devices", healthy)
    assert not s.devices[healthy] and not s.pushers[healthy]
    assert set(s.rig.state.pending_resweeps()) == {users[0], users[1]}


def test_queued_healthy_resweep_drains_even_with_62_failing_enrollments(swept, monkeypatch):
    s = swept
    users = [f"@member{i:02}:tenant.test" for i in range(63)]
    for user in users:
        s.accounts[user] = True
        s.rig.state.record_resweep(user)
        s.rig.state.stamp_resweep(user)
    healthy = users[-1]
    s.devices[healthy] = {WEB}
    s.pushers[healthy] = {WEB}
    s.control.now += 170
    real = s.rig.synapse.devices

    def listed(user, **kwargs):
        if user != healthy:
            raise EngineError("listing unavailable")
        return real(user, **kwargs)

    monkeypatch.setattr(s.rig.synapse, "devices", listed)
    assert s.runner.max_calls == 64
    assert not s.runner.run()
    assert any(t["user"] == healthy for t in s.rig.state.sweep_work()["targets"])
    assert s.devices[healthy] == {WEB}
    s.restart()
    s.calls.clear()
    assert not s.runner.run()
    assert not s.devices[healthy] and not s.pushers[healthy]
    assert set(s.rig.state.pending_resweeps()) == set(users[:-1])


def test_full_pass_pusher_deadline_advances_cursor_to_next_healthy_account(swept, monkeypatch):
    s = swept
    users = ["@a00:tenant.test", "@a01:tenant.test"]
    for user in users:
        s.accounts[user] = True
        s.rig.state.record_resweep(user)
        s.rig.state.stamp_resweep(user)
    healthy = users[1]
    s.devices[healthy] = {WEB}
    s.pushers[healthy] = {WEB}
    s.control.now += 170
    clock = [0.0]
    real_devices = s.rig.synapse.devices
    real_pushers = s.rig.synapse.pushers
    seen = []

    def timed_devices(user, **kwargs):
        seen.append(("devices", user))
        if user == users[0]:
            clock[0] += 10.0
        return real_devices(user, **kwargs)

    def timed_pushers(user, **kwargs):
        seen.append(("pushers", user))
        if user == users[0]:
            clock[0] += 10.0
        return real_pushers(user, **kwargs)

    monkeypatch.setattr("tenant_agent.exchange.monotonic", lambda: clock[0])
    monkeypatch.setattr(s.rig.synapse, "devices", timed_devices)
    monkeypatch.setattr(s.rig.synapse, "pushers", timed_pushers)
    assert not s.runner.run()
    assert seen == [("devices", users[0]), ("pushers", users[0])]
    s.restart()
    assert s.rig.state.sweep_work()["resweep_after"] == users[0]
    clock[0] = 0.0
    seen.clear()
    assert not s.runner.run()
    assert seen[:2] == [("devices", healthy), ("pushers", healthy)]
    assert not s.devices[healthy] and not s.pushers[healthy]
    assert set(s.rig.state.pending_resweeps()) == {users[0]}


def test_shortened_pusher_transport_timeout_does_not_skip_healthy_account(swept, monkeypatch):
    from tenant_agent.synapse import SynapseUnavailableError

    s = swept
    users = ["@a00:tenant.test", "@a01:tenant.test", "@a02:tenant.test"]
    for user in users:
        s.accounts[user] = True
        s.rig.state.record_resweep(user)
        s.rig.state.stamp_resweep(user)
    healthy = users[2]
    s.devices[healthy] = {WEB}
    s.pushers[healthy] = {WEB}
    s.control.now += 170
    clock = [0.0]
    real_devices = s.rig.synapse.devices
    real_pushers = s.rig.synapse.pushers
    attempts = []

    def timed_devices(user, **kwargs):
        attempts.append(("devices", user))
        if user == users[0]:
            clock[0] += 10.0
            raise SynapseUnavailableError("first timeout")
        if user == users[1]:
            clock[0] += 9.75
            raise SynapseUnavailableError("second timeout")
        return real_devices(user, **kwargs)

    def timed_pushers(user, **kwargs):
        attempts.append(("pushers", user))
        if user == healthy:
            raise SynapseUnavailableError("socket timed out after 0.25s")
        return real_pushers(user, **kwargs)

    monkeypatch.setattr("tenant_agent.exchange.monotonic", lambda: clock[0])
    monkeypatch.setattr(s.rig.synapse, "devices", timed_devices)
    monkeypatch.setattr(s.rig.synapse, "pushers", timed_pushers)
    assert not s.runner.run()
    assert attempts == [
        ("devices", users[0]),
        ("devices", users[1]),
        ("devices", healthy),
        ("pushers", healthy),
    ]
    s.restart()
    assert s.rig.state.sweep_work()["resweep_after"] == users[1]
    clock[0] = 0.0
    monkeypatch.setattr(s.rig.synapse, "pushers", real_pushers)
    attempts.clear()
    assert not s.runner.run()
    assert attempts[0] == ("devices", healthy)
    assert not s.devices[healthy] and not s.pushers[healthy]
    assert set(s.rig.state.pending_resweeps()) == {users[0], users[1]}


def test_pre_enrollment_drain_enforces_half_deadline_inside_batch(swept, monkeypatch):
    s = swept
    slow_user = "@a00:tenant.test"
    healthy = "@a01:tenant.test"
    for user in (slow_user, healthy):
        s.accounts[user] = True
        s.rig.state.record_resweep(user)
        s.rig.state.stamp_resweep(user)
    s.devices[slow_user] = {WEB}
    s.devices[healthy] = {WEB}
    s.pushers[healthy] = {WEB}
    s.control.now += 170
    s.rig.state.keep_sweep_work(
        {
            "blocked": True,
            "recovery": None,
            "targets": [
                {"kind": "resweep", "user": slow_user, "devices": [WEB], "recorded_at": NOW}
            ],
        }
    )
    clock = [0.0]
    real_account = s.rig.synapse.account
    real_del = s.rig.synapse.delete_resweep_devices
    timeouts = []

    def slow_account(user, **kwargs):
        if user == slow_user:
            clock[0] += 8.0
        return real_account(user, **kwargs)

    def slow_del(user, devices, **kwargs):
        if user == slow_user:
            timeouts.append(kwargs.get("timeout"))
            clock[0] += 8.0
        return real_del(user, devices, **kwargs)

    monkeypatch.setattr("tenant_agent.exchange.monotonic", lambda: clock[0])
    monkeypatch.setattr(s.rig.synapse, "account", slow_account)
    monkeypatch.setattr(s.rig.synapse, "delete_resweep_devices", slow_del)
    assert not s.runner.run()
    assert timeouts == [pytest.approx(2.0)]
    assert not s.devices[healthy] and not s.pushers[healthy]


def test_pre_enrollment_drain_enforces_half_calls_inside_batch(swept, monkeypatch):
    s = swept
    queued_user = "@b00:tenant.test"
    healthy_b = "@b01:tenant.test"
    s.accounts[queued_user] = True
    s.accounts[healthy_b] = True
    s.rig.state.record_resweep(queued_user)
    s.rig.state.record_resweep(healthy_b)
    s.rig.state.stamp_resweep(healthy_b)
    s.control.now += 170
    many = [f"DEV{i:03}" for i in range(600)]
    s.devices[queued_user] = set(many)
    s.devices[healthy_b] = {WEB}
    s.pushers[healthy_b] = {WEB}
    s.rig.state.keep_sweep_work(
        {
            "blocked": True,
            "recovery": None,
            "targets": [
                {"kind": "resweep", "user": queued_user, "devices": many, "recorded_at": NOW}
            ],
        }
    )
    pre_calls = []
    real_devices = s.rig.synapse.devices

    def track_enroll(user, **kwargs):
        if user == healthy_b:
            pre_calls.append(len(s.calls))
        return real_devices(user, **kwargs)

    monkeypatch.setattr(s.rig.synapse, "devices", track_enroll)
    assert not s.runner.run()
    assert pre_calls and pre_calls[0] <= 32
    assert not s.devices[healthy_b] and not s.pushers[healthy_b]


def test_timed_out_pre_enrollment_target_rotates_behind_next_queued_account(swept, monkeypatch):
    s = swept
    q1 = "@a00:tenant.test"
    q2 = "@a01:tenant.test"
    u3 = "@a02:tenant.test"
    for user in (q1, q2, u3):
        s.accounts[user] = True
        s.rig.state.record_resweep(user)
        s.rig.state.stamp_resweep(user)
    s.devices[q2] = {WEB}
    s.pushers[q2] = {WEB}
    s.devices[u3] = {WEB}
    s.pushers[u3] = {WEB}
    s.control.now += 170
    s.rig.state.keep_sweep_work(
        {
            "blocked": True,
            "recovery": None,
            "targets": [
                {"kind": "resweep", "user": q1, "devices": [WEB], "recorded_at": NOW},
                {"kind": "resweep", "user": q2, "devices": [WEB], "recorded_at": NOW},
            ],
        }
    )
    clock = [0.0]
    real_account = s.rig.synapse.account
    real_devices = s.rig.synapse.devices

    def timed_account(user, **kwargs):
        if user == q1:
            clock[0] += kwargs.get("timeout", 0.0)
        return real_account(user, **kwargs)

    def timed_devices(user, **kwargs):
        if user == u3:
            clock[0] += kwargs.get("timeout", 0.0)
        return real_devices(user, **kwargs)

    monkeypatch.setattr("tenant_agent.exchange.monotonic", lambda: clock[0])
    monkeypatch.setattr(s.rig.synapse, "account", timed_account)
    monkeypatch.setattr(s.rig.synapse, "devices", timed_devices)
    assert not s.runner.run()
    s.restart()
    order = [t["user"] for t in s.rig.state.sweep_work()["targets"]]
    assert order == [q2, q1]
    clock[0] = 0.0
    monkeypatch.setattr(s.rig.synapse, "devices", real_devices)
    assert not s.runner.run()
    assert not s.devices[q2] and not s.pushers[q2]


def test_prep_overhead_before_pre_enrollment_still_advances_enrollment_cursor(swept, monkeypatch):
    s = swept
    queued = "@a00:tenant.test"
    bad = "@a01:tenant.test"
    healthy = "@a02:tenant.test"
    for user in (queued, bad, healthy):
        s.accounts[user] = True
        s.rig.state.record_resweep(user)
        s.rig.state.stamp_resweep(user)
    s.devices[healthy] = {WEB}
    s.pushers[healthy] = {WEB}
    s.control.now += 170
    s.rig.state.keep_sweep_work(
        {
            "blocked": True,
            "recovery": None,
            "targets": [
                {"kind": "resweep", "user": queued, "devices": [WEB], "recorded_at": NOW},
            ],
        }
    )
    clock = [0.0]
    real_account = s.rig.synapse.account
    real_devices = s.rig.synapse.devices
    prep_calls = [0]
    bad_timeouts = []

    def clocked_monotonic():
        # Simulate 20 ms preparation overhead before pre-enrollment deadline split runs.
        if prep_calls[0] == 1:
            clock[0] += 0.02
        prep_calls[0] += 1
        return clock[0]

    def timed_account(user, **kwargs):
        if user == queued:
            clock[0] += kwargs.get("timeout", 0.0)
        return real_account(user, **kwargs)

    def timed_devices(user, **kwargs):
        if user == bad:
            bad_timeouts.append(kwargs.get("timeout"))
            clock[0] += kwargs.get("timeout", 0.0)
        return real_devices(user, **kwargs)

    monkeypatch.setattr("tenant_agent.exchange.monotonic", clocked_monotonic)
    monkeypatch.setattr(s.rig.synapse, "account", timed_account)
    monkeypatch.setattr(s.rig.synapse, "devices", timed_devices)
    assert not s.runner.run()
    assert bad_timeouts == [pytest.approx(9.99)]
    s.restart()
    assert s.rig.state.sweep_work()["resweep_after"] == bad
    clock[0] = 0.0
    prep_calls[0] = 0
    monkeypatch.setattr(s.rig.synapse, "account", real_account)
    monkeypatch.setattr(s.rig.synapse, "devices", real_devices)
    assert s.runner.run()
    assert not s.devices[healthy] and not s.pushers[healthy]


def test_stale_consuming_half_pass_still_gives_queued_resweep_time(swept, monkeypatch):
    s = swept
    stale_user = USER
    queued_healthy = "@a01:tenant.test"
    bad_unenrolled = "@a02:tenant.test"
    s.accounts[stale_user] = False
    s.accounts[queued_healthy] = True
    s.accounts[bad_unenrolled] = True
    s.rig.state.record_resweep(queued_healthy)
    s.rig.state.stamp_resweep(queued_healthy)
    s.rig.state.record_resweep(bad_unenrolled)
    s.rig.state.stamp_resweep(bad_unenrolled)
    s.devices[stale_user] = {DEVICE}
    s.devices[queued_healthy] = {WEB}
    s.pushers[queued_healthy] = {WEB}
    s.control.now += 170
    s.rig.state.keep_sweep_work(
        {
            "blocked": True,
            "recovery": None,
            "targets": [
                {"kind": "stale", "user": stale_user, "devices": [DEVICE]},
                {"kind": "resweep", "user": queued_healthy, "devices": [WEB], "recorded_at": NOW},
            ],
        }
    )
    clock = [0.0]
    stale_deleted = []
    queued_timeouts = []
    real_delete = s.rig.synapse.delete_device
    real_account = s.rig.synapse.account
    real_devices = s.rig.synapse.devices

    def slow_stale(user, device, **kwargs):
        if user == stale_user:
            stale_deleted.append((user, device))
            clock[0] += 10.0
        return real_delete(user, device, **kwargs)

    def timed_account(user, **kwargs):
        if user == queued_healthy:
            queued_timeouts.append(kwargs.get("timeout"))
        return real_account(user, **kwargs)

    def slow_enroll(user, **kwargs):
        if user == bad_unenrolled:
            clock[0] += kwargs.get("timeout", 0.0)
        return real_devices(user, **kwargs)

    monkeypatch.setattr("tenant_agent.exchange.monotonic", lambda: clock[0])
    monkeypatch.setattr(s.rig.synapse, "delete_device", slow_stale)
    monkeypatch.setattr(s.rig.synapse, "account", timed_account)
    monkeypatch.setattr(s.rig.synapse, "devices", slow_enroll)
    assert not s.runner.run()
    assert stale_deleted == [(USER, DEVICE)]
    assert queued_timeouts == [pytest.approx(5.0)]
    assert not s.devices[queued_healthy] and not s.pushers[queued_healthy]


def test_partial_batch_sub_budget_rotates_under_existing_gate_without_reacquiring(
    swept, monkeypatch
):
    s = swept
    assert s.runner.max_calls == 64
    q1 = "@a00:tenant.test"
    q2 = "@a01:tenant.test"
    u3 = "@a02:tenant.test"
    for user in (q1, q2, u3):
        s.accounts[user] = True
        s.rig.state.record_resweep(user)
        s.rig.state.stamp_resweep(user)
    many = [f"DEV{i:03}" for i in range(170)]
    s.devices[q1] = set(many)
    s.devices[q2] = {WEB}
    s.pushers[q2] = {WEB}
    s.control.now += 170
    s.rig.state.keep_sweep_work(
        {
            "blocked": True,
            "recovery": None,
            "targets": [
                {"kind": "resweep", "user": q1, "devices": many, "recorded_at": NOW},
                {"kind": "resweep", "user": q2, "devices": [WEB], "recorded_at": NOW},
            ],
        }
    )
    clock = [0.0]
    acquires_before_enroll = [0]
    u3_started = [False]
    real_gate = s.rig.state.member_gate
    real_devices = s.rig.synapse.devices

    class ContendedGate:
        def __init__(self, inner):
            self._inner = inner

        def acquire(self, *args, **kwargs):
            acquired = self._inner.acquire(*args, **kwargs)
            if acquired and not u3_started[0]:
                acquires_before_enroll[0] += 1
                if acquires_before_enroll[0] > 11:
                    clock[0] = max(clock[0], 10.0)
            return acquired

        def release(self):
            return self._inner.release()

    def slow_u3_devices(user, **kwargs):
        if user == u3:
            u3_started[0] = True
            clock[0] += 20.0
        return real_devices(user, **kwargs)

    monkeypatch.setattr("tenant_agent.exchange.monotonic", lambda: clock[0])
    monkeypatch.setattr(s.rig.state, "member_gate", lambda: ContendedGate(real_gate()))
    monkeypatch.setattr(s.rig.synapse, "devices", slow_u3_devices)
    assert not s.runner.run()
    # 1 gate acquisition in prepare() + 10 for batches 1..10 (30/32 calls); 0 extra acquire.
    assert acquires_before_enroll[0] == 11
    s.restart()
    targets = s.rig.state.sweep_work()["targets"]
    assert [t["user"] for t in targets[:2]] == [q2, q1]
    assert targets[1]["offset"] == 160
    clock[0] = 0.0
    monkeypatch.setattr(s.rig.synapse, "devices", real_devices)
    assert s.runner.run()
    assert not s.devices[q2] and not s.pushers[q2]


def test_partial_batch_deadline_expiry_during_offset_write_still_rotates(swept, monkeypatch):
    s = swept
    q1 = "@a00:tenant.test"
    q2 = "@a01:tenant.test"
    u3 = "@a02:tenant.test"
    for user in (q1, q2, u3):
        s.accounts[user] = True
        s.rig.state.record_resweep(user)
        s.rig.state.stamp_resweep(user)
    many = [f"DEV{i:02}" for i in range(34)]
    s.devices[q1] = set(many)
    s.devices[q2] = {WEB}
    s.pushers[q2] = {WEB}
    s.control.now += 170
    s.rig.state.keep_sweep_work(
        {
            "blocked": True,
            "recovery": None,
            "targets": [
                {"kind": "resweep", "user": q1, "devices": many, "recorded_at": NOW},
                {"kind": "resweep", "user": q2, "devices": [WEB], "recorded_at": NOW},
            ],
        }
    )
    clock = [0.0]
    real_devices = s.rig.synapse.devices
    real_keep = s.rig.state.keep_sweep_work

    def timed_devices(user, **kwargs):
        if user == q1 and clock[0] < 9.999:
            clock[0] = 9.999
        elif user == u3:
            clock[0] += 10.0
        return real_devices(user, **kwargs)

    def delayed_keep(work):
        real_keep(work)
        if any(t.get("user") == q1 and t.get("offset") == 16 for t in work["targets"]):
            clock[0] += 0.002

    monkeypatch.setattr("tenant_agent.exchange.monotonic", lambda: clock[0])
    monkeypatch.setattr(s.rig.synapse, "devices", timed_devices)
    monkeypatch.setattr(s.rig.state, "keep_sweep_work", delayed_keep)
    assert not s.runner.run()
    s.restart()
    targets = s.rig.state.sweep_work()["targets"]
    assert [t["user"] for t in targets[:2]] == [q2, q1]
    assert targets[1]["offset"] == 16
    clock[0] = 0.0
    monkeypatch.setattr(s.rig.synapse, "devices", real_devices)
    assert s.runner.run()
    assert not s.devices[q2] and not s.pushers[q2]


@pytest.mark.parametrize(
    ("lead_remaining", "expected_cursor"),
    [
        (4.99, "@a01:tenant.test"),
        (2.5, "@a01:tenant.test"),
        (2.49, None),
    ],
)
def test_enrollment_lead_slot_cursor_threshold_distinguishes_quarter_from_half_timeout(
    swept, monkeypatch, lead_remaining, expected_cursor
):
    s = swept
    bad = "@a01:tenant.test"
    s.accounts[bad] = True
    s.rig.state.record_resweep(bad)
    s.rig.state.stamp_resweep(bad)
    s.control.now += 170
    s.runner.admin_call_timeout = 10.0
    s.runner.deadline_s = 20.0
    s.rig.state.keep_sweep_work({"blocked": True, "recovery": None, "targets": []})

    clock = [0.0]
    real_devices = s.rig.synapse.devices

    def timed_bad_devices(user, **kwargs):
        if user == bad:
            clock[0] += kwargs.get("timeout", 0.0)
        return real_devices(user, **kwargs)

    monkeypatch.setattr(s.rig.synapse, "devices", timed_bad_devices)

    def gated_monotonic():
        # Hold clock at 0 until SweepPass initializes self.deadline = 20.0, then advance to
        # leave exactly lead_remaining seconds at the start of enroll_resweeps.
        if gated_monotonic.calls >= 1 and clock[0] < 20.0 - lead_remaining:
            clock[0] = 20.0 - lead_remaining
        gated_monotonic.calls += 1
        return clock[0]

    gated_monotonic.calls = 0
    monkeypatch.setattr("tenant_agent.exchange.monotonic", gated_monotonic)
    assert not s.runner.run()
    assert s.rig.state.sweep_work().get("resweep_after") == expected_cursor
