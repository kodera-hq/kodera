"""ADR-0027 A3: cleanup, durable failure holds and the dark entry-point boundary."""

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
from tenant_agent.engines import EngineError
from tenant_agent.exchange import DEVICE_LIFETIME_S, ExchangeSweeps
from tenant_agent.exchange_socket import SocketSupervisor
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
            if rig.state.sweep_work()["targets"]:
                assert rig.state.sweep_blocked()
            else:
                assert method == "POST" and accounts[user] and user in rig.state.pending_resweeps()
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
            else:
                assert user not in rig.state.pending_resweeps()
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
def test_built_periodic_runs_cleanup_every_pass_but_never_starts_socket(swept, monkeypatch, flag):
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
    supervisor = Mock(side_effect=AssertionError("socket must stay dark"))
    monkeypatch.setattr(SocketSupervisor, "reconcile", supervisor)
    s.seed(age=DEVICE_LIFETIME_S)
    agent, guard, _ = entry.build(config)
    periodic = entry.Periodic(agent, guard, 0)
    periodic.next_reapply = periodic.next_sweep = 1000
    periodic.run(1)
    assert not s.devices[USER] and not s.pushers[USER]
    # No timer gates exchange cleanup: the next pass removes a newly due device immediately.
    s.seed(NOTIFY, age=DEVICE_LIFETIME_S)
    periodic.run(2)
    assert not s.devices[USER]
    supervisor.assert_not_called()
    assert not config.exchange_socket or not config.exchange_socket.exists()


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
    for remaining in (24, 8, 0):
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


def test_ordinary_expiry_drains_22_devices_in_one_pass(swept):
    s = swept
    for letter in "ABCDEFGHIJKLMNOPQRSTUV":
        s.seed("KDR" + letter * 26, age=DEVICE_LIFETIME_S)
    assert s.runner.max_calls == 64
    assert s.runner.run()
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
