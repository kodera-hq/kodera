"""M3: `python -m matrix_session`, its configuration and its internal health listener."""

import ast
import json
import os
import re
import signal
import socket
import subprocess
import sys
import time
from collections.abc import Mapping
from http.client import HTTPConnection
from pathlib import Path

import pytest

from matrix_session.config import SETTINGS, Config, ConfigError
from matrix_session.server import PATH

ROOT = Path(__file__).resolve().parents[1]
ISSUER = "https://id.example/realms/example"
BASE = {
    "MATRIX_SESSION_ISSUER": ISSUER,
    "MATRIX_SESSION_SERVER_NAME": "tenant.example",
    "MATRIX_SESSION_SYNAPSE_URL": "http://synapse:8008",
    "MATRIX_SESSION_AGENT_SOCKET": "/run/kodera-exchange/agent.sock",
    "MATRIX_SESSION_TRUSTED_EDGES": "10.0.0.2, ::ffff:10.0.0.3",
}


class Recording(Mapping):
    """An environment that remembers which values were read."""

    def __init__(self, values):
        self.values, self.read = dict(values), set()

    def __getitem__(self, name):
        self.read.add(name)
        return self.values[name]

    def __iter__(self):
        return iter(self.values)

    def __len__(self):
        return len(self.values)


def test_a_complete_configuration_and_its_internal_defaults():
    config = Config.from_env(BASE)
    assert config == Config(
        issuer=ISSUER,
        server_name="tenant.example",
        synapse_url="http://synapse:8008",
        agent_socket="/run/kodera-exchange/agent.sock",
        trusted_edges=frozenset({"10.0.0.2", "10.0.0.3"}),
        bind="127.0.0.1",
        port=8097,
        health_bind="127.0.0.1",
        health_port=8098,
    )


@pytest.mark.parametrize(
    "issuers",
    [
        "",
        " , ",
        ISSUER + " https://id.example/realms/other",
        ISSUER + "," + ISSUER,
        ISSUER + ",https://id.example/realms/staff",
    ],
)
def test_zero_or_several_issuers_are_refused(issuers):
    with pytest.raises(ConfigError, match="names exactly one issuer"):
        Config.from_env({**BASE, "MATRIX_SESSION_ISSUER": issuers})


@pytest.mark.parametrize(
    ("name", "value"),
    [
        ("MATRIX_SESSION_ISSUER", "http://id.example/realms/example"),
        ("MATRIX_SESSION_ISSUER", "https://192.0.2.1/realms/example"),
        ("MATRIX_SESSION_ISSUER", "https://id.example/realms/../staff"),
        ("MATRIX_SESSION_SERVER_NAME", ""),
        ("MATRIX_SESSION_SERVER_NAME", "Tenant.Example"),
        ("MATRIX_SESSION_SERVER_NAME", "tenant..example"),
        ("MATRIX_SESSION_SYNAPSE_URL", "ftp://synapse:8008"),
        ("MATRIX_SESSION_SYNAPSE_URL", "http://admin:pw@synapse:8008"),
        ("MATRIX_SESSION_SYNAPSE_URL", "http://synapse:8008/_matrix"),
        ("MATRIX_SESSION_SYNAPSE_URL", "http://synapse:8008?x=1"),
        ("MATRIX_SESSION_SYNAPSE_URL", "http://synapse:70000"),
        ("MATRIX_SESSION_AGENT_SOCKET", "run/agent.sock"),
        ("MATRIX_SESSION_AGENT_SOCKET", "/run/../agent.sock"),
        ("MATRIX_SESSION_AGENT_SOCKET", "/run//agent.sock"),
        ("MATRIX_SESSION_AGENT_SOCKET", "/run/agent.sock/"),
        ("MATRIX_SESSION_AGENT_SOCKET", "/" + "a" * 107),
        ("MATRIX_SESSION_TRUSTED_EDGES", " , "),
        ("MATRIX_SESSION_TRUSTED_EDGES", "edge.internal"),
        ("MATRIX_SESSION_TRUSTED_EDGES", "10.0.0.0/8"),
        ("MATRIX_SESSION_BIND", "9.9.9.9"),
        ("MATRIX_SESSION_BIND", "169.254.0.1"),
        ("MATRIX_SESSION_BIND", "localhost"),
        ("MATRIX_SESSION_PORT", "0"),
        ("MATRIX_SESSION_PORT", "65536"),
        ("MATRIX_SESSION_PORT", "08097"),
        ("MATRIX_SESSION_HEALTH_BIND", "0.0.0.0"),  # noqa: S104 - the refused case
        ("MATRIX_SESSION_HEALTH_BIND", "1.1.1.1"),
        ("MATRIX_SESSION_HEALTH_PORT", "8097"),
    ],
)
def test_each_invalid_setting_stops_the_process_without_echoing_it(name, value):
    with pytest.raises(ConfigError) as refused:
        Config.from_env({**BASE, name: value})
    assert name in str(refused.value)
    if len(value) > 4:
        assert value not in str(refused.value)


@pytest.mark.parametrize(
    "name",
    [
        "MATRIX_SESSION_SIGNING_KEY",
        "MATRIX_SESSION_ADMIN_TOKEN",
        "MATRIX_SESSION_ISSUER_2",
        "MATRIX_SESSION_KEY_FILE",
    ],
)
def test_a_setting_outside_the_list_is_refused_never_ignored(name):
    with pytest.raises(ConfigError, match="the service holds no credential") as refused:
        Config.from_env({**BASE, name: "synthetic-decoy-value"})
    assert "synthetic-decoy-value" not in str(refused.value)


def test_the_service_reads_no_credential():
    """It reads no signing key and no administrator token: there is no setting for one, it reads
    no value outside its own settings, and no module opens a file or reads the environment."""
    assert not [name for name in SETTINGS if re.search(r"KEY|TOKEN|SECRET|PASSWORD|CRED", name)]
    env = Recording(
        {
            **BASE,
            "KODERA_AGENT_TOKEN": "synthetic-decoy",
            "SYNAPSE_ADMIN_TOKEN": "synthetic-decoy",
            "KODERA_EXCHANGE_SIGNING_KEY": "/run/agent-key/private.pem",
        }
    )
    Config.from_env(env)
    assert env.read <= SETTINGS
    for path in sorted((ROOT / "matrix_session").glob("*.py")):
        tree = ast.parse(path.read_text())
        names = {node.id for node in ast.walk(tree) if isinstance(node, ast.Name)}
        attributes = {node.attr for node in ast.walk(tree) if isinstance(node, ast.Attribute)}
        used = names | attributes
        assert not used & {"open", "getenv", "read_text", "read_bytes", "load_pem_private_key"}, (
            path.name
        )
        if path.name != "__main__.py":
            assert "environ" not in used, path.name


# --------------------------------------------------------------- the process ----


def _free_port():
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]


def _environment(**settings):
    return {
        "PATH": os.environ.get("PATH", ""),
        "PYTHONDONTWRITEBYTECODE": "1",
        **settings,
    }


def _run(environment):
    return subprocess.run(  # noqa: S603 - a fixed interpreter and module
        [sys.executable, "-m", "matrix_session"],
        cwd=ROOT,
        env=environment,
        capture_output=True,
        text=True,
        timeout=30,
        check=False,
    )


@pytest.mark.parametrize(
    "settings",
    [
        {},
        {"MATRIX_SESSION_ISSUER": ""},
        {"MATRIX_SESSION_ISSUER": ISSUER + " https://id.example/realms/other"},
        {"MATRIX_SESSION_SIGNING_KEY": "/run/agent-key/private.pem"},
    ],
)
def test_the_process_stops_with_status_2_on_a_refused_configuration(settings):
    environment = {**BASE, **settings}
    if not settings:
        del environment["MATRIX_SESSION_ISSUER"]
    result = _run(_environment(**environment))
    assert result.returncode == 2
    assert result.stdout == ""
    assert result.stderr.startswith("matrix_session: ") and "Traceback" not in result.stderr
    assert "/run/agent-key" not in result.stderr


def _get(port, path, method="GET"):
    conn = HTTPConnection("127.0.0.1", port, timeout=5)
    try:
        conn.request(method, path)
        response = conn.getresponse()
        return response.status, response.headers, response.read()
    finally:
        conn.close()


def _wait_for_health(port, process):
    deadline = time.monotonic() + 20
    while time.monotonic() < deadline:
        assert process.poll() is None, process.communicate()
        try:
            return _get(port, "/health")
        except OSError:
            time.sleep(0.1)
    raise AssertionError("the health listener never answered")


def test_one_issuer_serves_health_and_the_exchange_then_stops_on_sigterm():
    api, health = _free_port(), _free_port()
    process = subprocess.Popen(  # noqa: S603 - a fixed interpreter and module
        [sys.executable, "-m", "matrix_session"],
        cwd=ROOT,
        env=_environment(
            **{
                **BASE,
                "MATRIX_SESSION_TRUSTED_EDGES": "127.0.0.1",
                "MATRIX_SESSION_PORT": str(api),
                "MATRIX_SESSION_HEALTH_PORT": str(health),
            }
        ),
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    try:
        status, headers, body = _wait_for_health(health, process)
        assert (status, json.loads(body)) == (200, {"status": "ok"})
        assert headers["Cache-Control"] == "no-store"
        assert headers["Content-Type"] == "application/json"
        assert not any(name.lower().startswith("access-control-") for name in headers)
        assert _get(health, "/health", "POST")[0] == 405
        assert _get(health, PATH)[0] == 404
        assert _get(health, "/health?verbose=1")[0] == 404
        # The exchange listener is the edge's alone, and serves no health route.
        assert _get(api, "/health")[0] == 405
        data = json.dumps({"installation_id": "A" * 22, "role": "app"}).encode()
        conn = HTTPConnection("127.0.0.1", api, timeout=5)
        try:
            conn.request(
                "POST",
                PATH,
                body=data,
                headers={
                    "Authorization": "Bearer not-an-id-token",
                    "Content-Type": "application/json",
                    "X-Forwarded-For": "192.0.2.1",
                },
            )
            response = conn.getresponse()
            problem = json.loads(response.read())
        finally:
            conn.close()
        assert response.status == 401
        assert problem["type"] == "https://kodera.io/problems/unauthenticated"
    finally:
        process.send_signal(signal.SIGTERM)
        out, err = process.communicate(timeout=15)
    assert process.returncode == 0
    assert "Traceback" not in out + err
    assert "not-an-id-token" not in out + err
    events = [
        json.loads(line.split(" INFO ", 1)[1]) for line in err.splitlines() if " INFO " in line
    ]
    assert {"event": "started", "issuer_host": "id.example"} in events
    assert {"event": "stopped"} in events


def test_a_port_already_taken_stops_the_process_without_a_traceback():
    with socket.socket() as taken:
        taken.bind(("127.0.0.1", 0))
        taken.listen(1)
        result = _run(
            _environment(
                **BASE,
                MATRIX_SESSION_HEALTH_PORT=str(taken.getsockname()[1]),
                MATRIX_SESSION_PORT=str(_free_port()),
            )
        )
    assert result.returncode == 1
    assert result.stderr.strip().endswith("matrix_session: a listener could not be bound")
    assert "Traceback" not in result.stderr
