"""A2b and A3 against the real Synapse administrator and client APIs."""

from __future__ import annotations

import multiprocessing
import secrets
import signal
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager, suppress
from dataclasses import replace
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from unittest.mock import patch
from urllib.parse import quote

from cryptography.hazmat.primitives import serialization

from tenant_agent.__main__ import build
from tenant_agent.assertion import Signer
from tenant_agent.config import Config
from tenant_agent.exchange import Exchange
from tenant_agent.handlers import MEMBER_KIND
from tenant_agent.state import MemberSet, State

from .matrix import ADMIN, Matrix, installation, user
from .stack import SERVER, evidence, expect, require

ADR_RESWEEP_DELAY_S = 170
ADR_DEVICE_LIFETIME_S = 24 * 60 * 60
STALE = "10000000-0000-4000-8000-000000000005"
CRASH = "10000000-0000-4000-8000-000000000006"
MARKER = "exchange-live-ledger"


@contextmanager
def held_reply(matrix: Matrix, method: str, path: str):
    """Hold one completed upstream response before the caller can receive it."""
    committed, release = threading.Event(), threading.Event()

    class Relay(BaseHTTPRequestHandler):
        def do_GET(self) -> None:
            self.relay()

        do_PUT = do_POST = do_GET  # noqa: N815 - HTTP server API

        def relay(self) -> None:
            length = int(self.headers.get("Content-Length", "0"))
            headers = {
                name: self.headers[name]
                for name in ("Authorization", "Content-Type")
                if name in self.headers
            }
            response = matrix.client.request(
                self.command,
                matrix.stack.matrix + self.path,
                headers=headers,
                content=self.rfile.read(length) if length else b"",
            )
            if self.command == method and self.path == path and response.status_code == 200:
                committed.set()
                if not release.wait(25):
                    self.send_error(504)
                    return
            with suppress(BrokenPipeError, ConnectionResetError):
                self.send_response(response.status_code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(response.content)))
                self.end_headers()
                self.wfile.write(response.content)

        def log_message(self, format: str, *args: object) -> None:  # noqa: A002 - HTTP server API
            pass

    with ThreadingHTTPServer(("127.0.0.1", 0), Relay) as relay:
        thread = threading.Thread(target=relay.serve_forever)
        thread.start()
        try:
            yield f"http://127.0.0.1:{relay.server_port}", committed, release
        finally:
            release.set()
            relay.shutdown()
            thread.join()


def configure_agent(matrix: Matrix) -> Config:
    root = matrix.stack.runtime
    key_path = root / "agent.pem"
    key = matrix.stack.key.private_bytes(
        serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()
    )
    with key_path.open("xb") as file:
        key_path.chmod(0o600)
        file.write(key)
    marker = root / "ledger"
    marker.write_text(MARKER)
    return Config(
        core_url="http://127.0.0.1:1",
        token=secrets.token_urlsafe(),
        state_dir=root / "agent",
        compose_project="exchange-live",
        livekit_url="http://127.0.0.1:1",
        livekit_key="",
        livekit_secret="",
        apps=frozenset({"matrix"}),
        synapse_url=matrix.stack.matrix,
        synapse_token=matrix.token,
        matrix_server_name=SERVER,
        exchange_ledger_marker=marker,
        exchange_signing_key=key_path,
    )


def deactivate_in_child(config: Config) -> None:
    agent, _, _ = build(config, reconcile=False)
    # This calls the production handler's production Synapse adapter and durable State.
    outcome = agent._handlers.handle(
        MEMBER_KIND,
        {
            "revision": 2,
            "active_subjects": [STALE],
            "inactive_subjects": [CRASH],
            "released_subjects": [],
        },
    )
    raise RuntimeError(f"agent unexpectedly consumed the deactivation answer ({outcome.status})")


def admit(exchange: Exchange, subject: str, device: str) -> str:
    now = int(time.time())
    response = exchange.admit(subject, secrets.token_urlsafe(), now + 300, now, device)
    require(response["status"] == "ready", f"agent admission returned {response['status']}")
    return response["assertion"]


def install_order_observer(matrix: Matrix) -> None:
    matrix.storage("CREATE TABLE proof_deactivation_order (user_id TEXT, event TEXT)", write=True)
    matrix.storage(
        "CREATE TRIGGER proof_device_deleted AFTER DELETE ON devices BEGIN "
        "INSERT INTO proof_deactivation_order VALUES (old.user_id, 'device'); END",
        write=True,
    )
    matrix.storage(
        "CREATE TRIGGER proof_flag_set AFTER UPDATE OF deactivated ON users "
        "WHEN new.deactivated = 1 AND old.deactivated = 0 BEGIN "
        "INSERT INTO proof_deactivation_order VALUES (new.name, 'flag'); END",
        write=True,
    )


def late_device_row(matrix: Matrix, mxid: str, device: str) -> None:
    # Seed only a device record to model delayed registration. No credentials are inserted.
    matrix.storage(
        "INSERT INTO devices (user_id, device_id, hidden) VALUES (?, ?, 0)",
        (mxid, device),
        write=True,
    )


def agent_proofs(matrix: Matrix) -> None:
    for subject in (STALE, CRASH):
        matrix.account(subject)
    config = configure_agent(matrix)
    agent, _, _ = build(config, reconcile=False)
    state = agent.exchange_state
    require(agent.sweep_exchange(), "agent did not initialise the ledger")
    state.keep(MemberSet(1, frozenset({STALE, CRASH}), frozenset(), frozenset()))
    state.record_pull()
    key_path = config.exchange_signing_key
    if key_path is None:
        raise RuntimeError("agent key not configured")
    exchange = Exchange(state, matrix.agent, Signer.load(key_path, SERVER), MARKER)

    member_install, other_install = installation(), installation()
    member_device = matrix.derive(STALE, member_install)
    other_device = matrix.derive(STALE, other_install)
    member = matrix.exchange(STALE, member_device, admit(exchange, STALE, member_device))
    other = matrix.exchange(STALE, other_device, admit(exchange, STALE, other_device))
    matrix.push(member, "member-pushkey")
    matrix.push(other, "independent-installation-pushkey")
    require(matrix.pushers(other.user) == {member_device, other_device}, "sign-out precondition")
    sign_out = exchange.sign_out(
        STALE, secrets.token_urlsafe(), int(time.time()) + 300, [member_device]
    )
    require(sign_out["status"] == "done", "member's own sign-out failed")
    matrix.gone(member)
    expect(matrix.whoami(other), 200, "separate installation after member sign-out")
    require(matrix.pushers(other.user) == {other_device}, "own sign-out touched other pusher")

    install_order_observer(matrix)
    device, overlap_device = (matrix.derive(CRASH, installation()) for _ in range(2))
    first = matrix.exchange(CRASH, device, admit(exchange, CRASH, device))
    matrix.push(first, "deactivation-pushkey")
    assertion = admit(exchange, CRASH, overlap_device)
    deactivate = f"{ADMIN}/v2/users/{quote(user(CRASH), safe='')}"

    def gate_arm(target: str) -> None:
        matrix.stack.compose(
            "exec",
            "-T",
            "synapse",
            "python",
            "-c",
            "from pathlib import Path; import sys; d = Path('/data'); "
            "(d / 'login-held').unlink(missing_ok=True); "
            "(d / 'release-login').unlink(missing_ok=True); "
            "(d / 'hold-login').write_text(sys.argv[1], encoding='utf-8')",
            target,
        )

    def gate_wait(target: str) -> None:
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline:
            held = matrix.stack.compose(
                "exec",
                "-T",
                "synapse",
                "python",
                "-c",
                "from pathlib import Path; p = Path('/data/login-held'); "
                "print(p.read_text(encoding='utf-8') if p.exists() else '')",
                capture=True,
            ).strip()
            if held == target:
                return
            time.sleep(0.05)
        raise RuntimeError("overlapping JWT login did not reach Synapse overlap gate")

    def gate_release() -> None:
        matrix.stack.compose(
            "exec",
            "-T",
            "synapse",
            "python",
            "-c",
            "from pathlib import Path; Path('/data/release-login').write_text('go', encoding='utf-8')",
        )

    def gate_clear() -> None:
        matrix.stack.compose(
            "exec",
            "-T",
            "synapse",
            "python",
            "-c",
            "from pathlib import Path; d = Path('/data'); "
            "[((d / n).unlink(missing_ok=True)) for n in ('hold-login', 'login-held', 'release-login')]",
        )

    gate_arm(overlap_device)
    try:
        with ThreadPoolExecutor(max_workers=1) as pool:
            future = pool.submit(matrix.exchange, CRASH, overlap_device, assertion)
            try:
                gate_wait(overlap_device)
                require(matrix.devices(first.user) == {device}, "overlap pre-deactivation devices")
                with held_reply(matrix, "PUT", deactivate) as (admin_url, committed, _):
                    child = multiprocessing.get_context("spawn").Process(
                        target=deactivate_in_child, args=(replace(config, synapse_url=admin_url),)
                    )
                    child.start()
                    try:
                        require(committed.wait(8), "Synapse did not commit deactivation")
                        account = matrix.agent.account(first.user)
                        require(
                            account and account["deactivated"] is True, "deactivated flag absent"
                        )
                        require(not matrix.devices(first.user), "devices survived deactivation")
                        pending = State(config.state_dir).pending_resweeps()[first.user]
                        require(pending.deactivated_at is None, "agent saw the withheld reply")
                    finally:
                        if child.is_alive():
                            child.kill()
                        child.join(timeout=5)
                    require(child.exitcode == -signal.SIGKILL, "agent was not killed mid-request")
            finally:
                gate_release()
            overlap = future.result(timeout=12)
    finally:
        gate_clear()

    order = matrix.storage(
        "SELECT event FROM proof_deactivation_order WHERE user_id = ? ORDER BY rowid",
        (first.user,),
    )
    require(order == [["device"], ["flag"]], "unexpected Synapse deactivation ordering")
    expect(matrix.jwt_login(CRASH), 403, "deactivated account JWT login")
    require(matrix.devices(first.user) == {overlap_device}, "overlap device was not created")
    expect(matrix.whoami(overlap), 200, "overlapping JWT access token live before re-sweep")
    overlap_counts = matrix.counts(overlap)
    require(
        overlap_counts["access_tokens"] > 0 and overlap_counts["refresh_tokens"] > 0,
        "overlapping login did not mint live tokens",
    )
    overlap_rotated = expect(
        matrix.refresh(overlap), 200, "overlapping JWT refresh token live before re-sweep"
    )
    overlap_refreshed = replace(
        overlap,
        access=overlap_rotated["access_token"],
        refresh=overlap_rotated["refresh_token"],
    )
    expect(
        matrix.whoami(overlap_refreshed),
        200,
        "rotated overlapping access token live before re-sweep",
    )
    matrix.gone(first)
    evidence(
        "PASS deactivation: existing device deleted before flag; JWT 403 after flag; first tokens/pusher gone"
    )

    agent, _, _ = build(config, reconcile=False)
    state = agent.exchange_state
    require(agent.sweep_exchange(), "restarted agent could not recover the lost reply")
    stamp = state.pending_resweeps()[first.user].deactivated_at
    if stamp is None:
        raise RuntimeError("restarted agent did not stamp the durable re-sweep")
    with patch("tenant_agent.exchange.wall_time", return_value=stamp + ADR_RESWEEP_DELAY_S - 1):
        require(agent.sweep_exchange(), "pre-deadline sweep failed")
    require(matrix.devices(first.user) == {overlap_device}, "re-sweep ran before 170s")
    expect(matrix.whoami(overlap_refreshed), 200, "overlap token expired prematurely")
    with patch("tenant_agent.exchange.wall_time", return_value=stamp + ADR_RESWEEP_DELAY_S):
        require(agent.sweep_exchange(), "170s re-sweep pass failed")
    require(first.user not in state.pending_resweeps(), "170s re-sweep did not finish")
    matrix.gone(first)
    matrix.gone(overlap)
    matrix.gone(overlap_refreshed)
    evidence(
        "PASS IC-14: committed reply withheld, agent SIGKILL, restart stamped, 170s pass left zero tokens"
    )
    evidence(
        "PASS overlap: live JWT access and refresh tokens minted mid-deactivation; both refused after 170s re-sweep"
    )

    late_device_row(matrix, first.user, overlap_device)
    require(matrix.devices(first.user) == {overlap_device}, "post-resweep fixture missing")
    ledger = state.exchanged_devices(MARKER, matrix.stack.signer.fingerprint)
    if ledger is None:
        raise RuntimeError("agent lost the admitted-device ledger")
    first_admit = min(ledger[other_device].admitted_at, ledger[overlap_device].admitted_at)
    last_admit = max(ledger[other_device].admitted_at, ledger[overlap_device].admitted_at)
    with patch(
        "tenant_agent.exchange.wall_time", return_value=first_admit + ADR_DEVICE_LIFETIME_S - 1
    ):
        require(agent.sweep_exchange(), "pre-24h staleness pass failed")
    require(overlap_device in matrix.devices(first.user), "post-resweep device swept before 24h")
    expect(matrix.whoami(other), 200, "other installation swept before 24h")
    with patch(
        "tenant_agent.exchange.wall_time", return_value=last_admit + ADR_DEVICE_LIFETIME_S + 1
    ):
        require(agent.sweep_exchange(), "24h staleness pass failed")
    matrix.gone(overlap)
    matrix.gone(other)
    evidence("PASS IC-14: post-resweep device record deleted by 24h staleness pass")
    evidence(
        "PASS IC-5: own sign-out spared other installation; 24h+1s sweep removed device/pusher"
    )
