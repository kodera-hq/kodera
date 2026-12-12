"""`python -m tenant_agent run` (the loop, the LiveKit webhook, the 15-minute re-application, the
5-minute guard sweep, the 30-second join of members who signed in, and the session exchange socket
with its per-pass status report), `once` (one poll, for cron), `reapply` (after a restore), or
`repair-legacy-rooms` (operator-only pre-v12 room repair). Only `run` ever starts the socket;
`run` and `once` both report exchange status (`once` always as not serving)."""

import contextlib
import fcntl
import json
import logging
import os
import secrets
import sys
import tempfile
import threading
import time
from collections.abc import Iterator
from pathlib import Path

from .agent import Agent, ExchangeStatusReporter, sweep_instant
from .channels import Channels
from .config import APPS, Config, ConfigError
from .core_api import CoreApi, CoreUnavailableError
from .docker_exec import DockerExec, ExecError
from .engines import Docs, LiveKit, Meet
from .exchange_socket import SocketSupervisor
from .guard import RosterGuard
from .handlers import Handlers
from .state import State
from .synapse import Synapse
from .webhook import make_server

REAPPLY_S = 15 * 60  # ADR-0016: the set in force is re-applied every 15 minutes
SWEEP_S = 5 * 60  # and the roster guard sweeps every 5 minutes, webhook delivery being best effort
# A member's Synapse account exists only after their first sign-in to Espace, so the application
# that names them cannot join them yet. While anyone waits, the agent checks this often whether
# they have signed in, and joins them then: their channels open within a minute of first opening
# Espace, not at the next re-application.
JOIN_RETRY_S = 30


def refuse_unlisted_apps(runner: DockerExec, config: Config) -> None:
    """An app the tenant runs but KODERA_APPS omits would keep its accounts through every
    revocation while each member set reports success. Its container is enough to refuse."""
    services = {"docs": config.docs_service, "meet": config.meet_service}
    try:
        unlisted = sorted(
            a for a in (APPS - {"matrix"}) - config.apps if runner.exists(services[a])
        )
    except ExecError as exc:
        raise ConfigError(f"cannot check which apps the tenant runs: {exc}") from exc
    if unlisted:
        raise ConfigError(f"the tenant runs {unlisted}, which KODERA_APPS does not list")


def build(config: Config, *, reconcile: bool = True) -> tuple[Agent, RosterGuard, CoreApi]:
    runner = DockerExec(config.docker_socket, config.compose_project)
    if config.apps != frozenset({"matrix"}):
        refuse_unlisted_apps(runner, config)
    state = State(config.state_dir)
    meet = Meet(runner, config.meet_service) if "meet" in config.apps else None
    docs = Docs(runner, config.docs_service) if "docs" in config.apps else None
    livekit = LiveKit(config.livekit_url, config.livekit_key, config.livekit_secret)
    synapse = (
        Synapse(
            config.synapse_url,
            config.synapse_token,
            config.matrix_server_name,
            config.room_access_user or None,
        )
        if config.synapse_url and config.synapse_token and config.matrix_server_name
        else None
    )
    guard = RosterGuard(livekit, meet, state, synapse)
    channels = (
        Channels(synapse, livekit, state, partner_channels=config.partner_channels)
        if synapse is not None
        else None
    )
    handlers = Handlers(docs, meet, guard, state, synapse, channels, reconcile_on_init=reconcile)
    api = CoreApi(config.core_url, config.token, boot_id=secrets.token_hex(8))
    if reconcile:
        state.prune()
    agent = Agent(api, handlers, state, config)
    agent.exchange_synapse = synapse
    return agent, guard, api


class Periodic:
    """The loop's timed work, one tick at a time. A failure is logged and retried at its next
    tick; it never holds back the other work."""

    def __init__(
        self,
        agent: Agent,
        guard: RosterGuard,
        now: float,
        *,
        supervisor: SocketSupervisor | None = None,
        reporter: ExchangeStatusReporter | None = None,
    ) -> None:
        self._agent, self._guard = agent, guard
        self._supervisor, self._reporter = supervisor, reporter
        self._pull_forgotten = False
        self._socket_warned = False
        self.next_reapply = self.next_sweep = self.next_join = now

    @property
    def socket_serving(self) -> bool:
        return self._supervisor is not None and self._supervisor.serving

    def run(self, now: float) -> None:
        log = logging.getLogger("tenant_agent")
        swept = False
        try:
            # Every pass, independent of the flag and of convergence's longer timers.
            swept = self._agent.sweep_exchange()
        except Exception:
            log.warning("exchange sweep unavailable: cleanup remains pending")
        last_sweep_at = sweep_instant()  # when this pass's sweep attempt ended
        self._reconcile_socket(log)
        # IC-13: this pass's outcome reaches Core in this pass, before convergence's slow work.
        self._report(swept, last_sweep_at, log)
        try:
            if now >= self.next_reapply:
                self.next_reapply, self.next_sweep = now + REAPPLY_S, now + SWEEP_S
                self.next_join = now + JOIN_RETRY_S
                self._agent.reapply()
            elif now >= self.next_sweep:
                self.next_sweep = now + SWEEP_S
                self._guard.enforce()
        except Exception:  # noqa: BLE001 - the loop must outlive any one bad pass
            log.exception("periodic convergence failed, retried at the next tick")
        try:
            if now >= self.next_join and self._agent.waiting:
                self.next_join = now + JOIN_RETRY_S
                self._agent.join_waiting()
        except Exception:  # noqa: BLE001 - as above
            log.exception("joining members who signed in failed, retried at the next tick")

    def _reconcile_socket(self, log: logging.Logger) -> None:
        """Serve iff all three FL2 settings are present (release floor, §3). A failed bind or a
        dead listener is retried at the next pass; nothing here may stop the loop."""
        supervisor, config = self._supervisor, self._agent.exchange_config
        if supervisor is None:
            return
        try:
            if config is None or not config.exchange_socket_configured:
                supervisor.stop()
                return
            if supervisor.serving:
                return
            if not self._pull_forgotten:
                # Off -> on: a pull recorded before this process says nothing about the member
                # sets Core sent since. Admission waits for this process's own clean pull.
                self._agent.forget_pull()
                self._pull_forgotten = True
            supervisor.stop()  # release a dead listener's leaf and lock before binding again
            supervisor.reconcile(config)
        except Exception as exc:  # noqa: BLE001 - bounded: logged once per failure streak
            if not self._socket_warned:
                log.warning("exchange socket unavailable (%s): retried", type(exc).__name__)
            self._socket_warned = True
            return
        if self._socket_warned:
            log.info("exchange socket serving")
        self._socket_warned = False

    def _report(self, swept: bool, last_sweep_at: str, log: logging.Logger) -> None:
        # The reporter reads its own clock, before and after the attempt: a slow sweep never
        # shortens the wait it schedules after a failure.
        if self._reporter is None:
            return
        report_status(self._agent, self._reporter, swept, last_sweep_at, self.socket_serving, log)

    def sleep_s(self, poll_after_s: float) -> float:
        """Core's poll hint, cut to the join check's period while a member is waiting."""
        return min(poll_after_s, JOIN_RETRY_S) if self._agent.waiting else poll_after_s


def report_status(
    agent: Agent,
    reporter: ExchangeStatusReporter,
    swept: bool,
    last_sweep_at: str,
    socket_serving: bool,
    log: logging.Logger,
) -> None:
    try:
        reporter.report(
            socket_serving=socket_serving,
            sweep_failing=agent.exchange_sweep_failing(swept),
            last_sweep_at=last_sweep_at,
        )
    except Exception:  # noqa: BLE001 - the reporter already contains its own failures
        log.warning("exchange status report unavailable")


def run_once(agent: Agent, reporter: ExchangeStatusReporter) -> None:
    """One poll, one sweep, one report. `once` never binds the socket, so it always reports
    `socket_serving=False` (IC-2's stop confirmation after a `run`). Its retry spacing and any
    unreported failing sweep are durable, so they hold across separate invocations."""
    log = logging.getLogger("tenant_agent")
    failure: BaseException | None = None
    try:
        agent.poll_once()
    except Exception as exc:  # noqa: BLE001 - re-raised once the sweep has been reported
        failure = exc
    swept = False
    try:
        swept = agent.sweep_exchange()
    except Exception:  # noqa: BLE001 - reported as failing below
        log.warning("exchange sweep unavailable: cleanup remains pending")
    report_status(agent, reporter, swept, sweep_instant(), False, log)
    if failure is not None:
        raise failure


USAGE = (
    "usage: python -m tenant_agent "
    "[run|once|reapply [--strict]|repair-legacy-rooms [--dry-run] [--export-bindings <path>]]"
)


def _write_export_bindings(path: Path, payload: dict[str, object]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    encoded = (json.dumps(payload, indent=2, sort_keys=True) + "\n").encode("utf-8")
    tmp_path: Path | None = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="wb",
            dir=path.parent,
            prefix=f".{path.name}.",
            suffix=".tmp",
            delete=False,
        ) as handle:
            tmp_path = Path(handle.name)
            os.fchmod(handle.fileno(), 0o600)
            handle.write(encoded)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp_path, path)
    except BaseException:
        if tmp_path is not None:
            tmp_path.unlink(missing_ok=True)
        raise


@contextlib.contextmanager
def _exclusive_state_dir(state_dir: Path) -> Iterator[None]:
    state_dir.mkdir(parents=True, exist_ok=True)
    fd = os.open(state_dir, os.O_RDONLY)
    try:
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise ConfigError(
                f"state directory {state_dir} is locked by another tenant_agent process; "
                "stop the running daemon first"
            ) from None
        yield
    finally:
        os.close(fd)


def main(argv: list[str]) -> int:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(name)s %(levelname)s %(message)s")
    args = list(argv[1:])
    mode = args.pop(0) if args else "run"
    dry_run = False
    export_bindings: Path | None = None
    if mode == "reapply":
        # `--strict` is accepted for operator runbook compatibility; `reapply` always exits 1
        # whenever member or channel convergence fails.
        while args:
            flag = args.pop(0)
            if flag != "--strict":
                print(USAGE, file=sys.stderr)
                return 2
    elif mode == "repair-legacy-rooms":
        while args:
            flag = args.pop(0)
            if flag == "--dry-run":
                dry_run = True
            elif flag == "--export-bindings":
                if not args or args[0].startswith("-"):
                    print(USAGE, file=sys.stderr)
                    return 2
                export_bindings = Path(args.pop(0))
            elif flag.startswith("--export-bindings="):
                raw_export = flag.partition("=")[2].strip()
                if not raw_export or raw_export.startswith("-"):
                    print(USAGE, file=sys.stderr)
                    return 2
                export_bindings = Path(raw_export)
            else:
                print(USAGE, file=sys.stderr)
                return 2
        if dry_run and export_bindings is not None:
            print(
                "tenant_agent: --export-bindings cannot be combined with --dry-run",
                file=sys.stderr,
            )
            return 2
    elif mode not in ("run", "once") or args:
        print(USAGE, file=sys.stderr)
        return 2
    try:
        config = Config.from_env(os.environ)
    except ConfigError as exc:
        print(f"tenant_agent: {exc}", file=sys.stderr)
        return 2
    lock_ctx = (
        contextlib.nullcontext()
        if mode == "repair-legacy-rooms" and dry_run
        else _exclusive_state_dir(config.state_dir)
    )
    try:
        with lock_ctx:
            if mode == "repair-legacy-rooms":
                agent, guard, api = build(config, reconcile=False)
            else:
                agent, guard, api = build(config)
            if mode == "once":
                try:
                    run_once(agent, ExchangeStatusReporter(api, agent.exchange_state))
                except Exception as exc:  # noqa: BLE001 - bounded: the class only, exit 1
                    # Raised after the sweep and the report. A chained cause can carry a
                    # proxy's or Core's reason: neither it nor a traceback is ever printed.
                    print(f"tenant_agent: once failed ({type(exc).__name__})", file=sys.stderr)
                    return 1
                return 0
            if mode == "reapply":
                outcome = agent.reapply()
                if outcome is not None and outcome.status != "succeeded":
                    failed_channels = (outcome.artefacts or {}).get("failed_channels", 0)
                    failed_scopes = (outcome.artefacts or {}).get("failed_scopes", 0)
                    print(
                        f"tenant_agent: reapply failed (failed_channels={failed_channels}, "
                        f"failed_scopes={failed_scopes}): {outcome.detail or outcome.error_code}",
                        file=sys.stderr,
                    )
                    return 1
                return 0
            if mode == "repair-legacy-rooms":
                outcome = agent.repair_legacy_rooms(dry_run=dry_run)
                if outcome.status != "succeeded":
                    print(
                        "tenant_agent: repair-legacy-rooms failed: "
                        f"{outcome.detail or outcome.error_code}",
                        file=sys.stderr,
                    )
                    return 1
                artefacts = dict(outcome.artefacts or {})
                if export_bindings is not None:
                    try:
                        _write_export_bindings(
                            export_bindings,
                            {"scopes": artefacts.get("scopes", {})},
                        )
                    except OSError as exc:
                        print(
                            f"tenant_agent: failed to write exported bindings {export_bindings}: {exc}",
                            file=sys.stderr,
                        )
                        return 1
                print(json.dumps(artefacts, sort_keys=True))
                return 0
            server = make_server(
                config.webhook_bind,
                config.webhook_port,
                guard,
                config.livekit_key,
                config.livekit_secret,
            )
            threading.Thread(target=server.serve_forever, daemon=True).start()
            log = logging.getLogger("tenant_agent")
            # The release floor (§3): only this mode, in a build carrying A3's sweeps and this
            # report, may serve `admit`. The first pass binds it once FL2's settings are all set.
            supervisor = (
                SocketSupervisor(agent.exchange_state, agent.exchange_synapse)
                if agent.exchange_synapse is not None
                else None
            )
            periodic = Periodic(
                agent,
                guard,
                time.monotonic(),
                supervisor=supervisor,
                reporter=ExchangeStatusReporter(api, agent.exchange_state),
            )
            try:
                while True:
                    reported = 0
                    try:
                        reported = agent.poll_once(wait_s=0)
                    except CoreUnavailableError as exc:
                        # The class only: a chained cause can carry a proxy's or Core's reason.
                        log.warning("core unavailable (%s), retrying", type(exc).__name__)
                    except Exception:  # noqa: BLE001 - the loop must outlive any one bad command
                        log.exception("the command loop failed; it continues at the next tick")
                    periodic.run(time.monotonic())
                    if not reported:
                        # Core answers at once (no long poll): wait for its hint first.
                        time.sleep(periodic.sleep_s(api.poll_after_s))
            finally:
                if supervisor is not None:
                    supervisor.stop()
    except ConfigError as exc:
        print(f"tenant_agent: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv))
