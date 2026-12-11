"""`python -m matrix_session`: the exchange listener and its internal health listener.

Exactly one issuer, else the process exits with status 2 before it listens (ADR-0027). It reads
no signing key and no administrator token: its configuration has none (`config.py`).
"""

from __future__ import annotations

import json
import logging
import os
import signal
import sys
import threading
from collections.abc import Mapping
from functools import partial
from http.server import BaseHTTPRequestHandler
from types import FrameType

from service_http import READ_TIMEOUT_S, BoundedServer

from .agent_client import AgentClient
from .config import Config, ConfigError
from .id_token import verify_id_token
from .jwks import JwksCache
from .server import make_server
from .synapse_login import SynapseLogin

HEALTH_PATH = "/health"
HEALTH_BODY = json.dumps({"status": "ok"}).encode()

log = logging.getLogger("matrix_session")


class _HealthHandler(BaseHTTPRequestHandler):
    """`GET /health` only: `200 {"status": "ok"}` while the process serves. Nothing else."""

    default_request_version = "HTTP/1.0"
    timeout = READ_TIMEOUT_S

    def version_string(self) -> str:
        return "kodera"

    def log_message(self, format: str, *args: object) -> None:
        pass  # The default access line contains the untrusted request target.

    def send_error(self, code: int, message: str | None = None, explain: str | None = None) -> None:
        self._send({501: 405}.get(code, code), None)

    def do_GET(self) -> None:  # noqa: N802
        if self.path == HEALTH_PATH:
            self._send(200, HEALTH_BODY)
        else:
            self._send(404, None)

    def _send(self, status: int, body: bytes | None) -> None:
        try:
            self.send_response(status)
            self.send_header("Cache-Control", "no-store")
            if status == 405:
                self.send_header("Allow", "GET")
            if body is not None:
                self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body or b"")))
            self.end_headers()
            if body:
                self.wfile.write(body)
        except OSError:
            self.close_connection = True


class _HealthServer(BoundedServer):
    def handle_error(self, request: object, client_address: object) -> None:
        pass  # Never print a traceback.


def make_health_server(address: tuple[str, int]) -> BoundedServer:
    return _HealthServer(address, _HealthHandler, workers=4)


def build(config: Config) -> list[BoundedServer]:
    """The exchange listener first, then the health listener; both bound, neither serving."""
    cache = JwksCache(config.issuer)
    exchange = make_server(
        (config.bind, config.port),
        server_name=config.server_name,
        trusted_edges=config.trusted_edges,
        verify=partial(verify_id_token, cache=cache),
        agent=AgentClient(config.agent_socket),
        login=SynapseLogin(config.synapse_url),
    )
    try:
        health = make_health_server((config.health_bind, config.health_port))
    except BaseException:
        exchange.server_close()
        raise
    return [exchange, health]


def main(env: Mapping[str, str] | None = None) -> int:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(name)s %(levelname)s %(message)s")
    try:
        config = Config.from_env(os.environ if env is None else env)
    except ConfigError as exc:
        print(f"matrix_session: {exc}", file=sys.stderr)
        return 2
    try:
        servers = build(config)
    except OSError:
        print("matrix_session: a listener could not be bound", file=sys.stderr)
        return 1
    stop = threading.Event()

    def request_stop(signum: int, frame: FrameType | None) -> None:
        stop.set()

    signal.signal(signal.SIGTERM, request_stop)
    signal.signal(signal.SIGINT, request_stop)
    threads = [
        threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.2}, daemon=True)
        for server in servers
    ]
    for thread in threads:
        thread.start()
    log.info(json.dumps({"event": "started", "issuer_host": config.issuer.split("/")[2]}))
    while not stop.wait(0.5):
        pass
    for server in servers:
        server.shutdown()
        server.server_close()
    log.info(json.dumps({"event": "stopped"}))
    return 0


if __name__ == "__main__":
    sys.exit(main())
