"""M3: `python -m matrix_session`, its configuration and its internal health listener."""

import ast
import dataclasses
import json
import os
import re
import signal
import socket
import subprocess
import sys
import threading
import time
from collections.abc import Mapping
from http.client import HTTPConnection
from pathlib import Path

import pytest

import matrix_session.__main__ as entrypoint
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
        ("MATRIX_SESSION_SERVER_NAME", "chat-.example"),
        ("MATRIX_SESSION_SERVER_NAME", "a.-invalid"),
        ("MATRIX_SESSION_SERVER_NAME", "-tenant.example"),
        ("MATRIX_SESSION_SERVER_NAME", "tenant.example."),
        ("MATRIX_SESSION_SERVER_NAME", "tenant.example:0"),
        ("MATRIX_SESSION_SERVER_NAME", "tenant.example:99999"),
        ("MATRIX_SESSION_SERVER_NAME", "tenant.example:65536"),
        ("MATRIX_SESSION_SERVER_NAME", "tenant.example:08448"),
        ("MATRIX_SESSION_SERVER_NAME", "tenant.example:"),
        ("MATRIX_SESSION_SERVER_NAME", "a" * 64 + ".example"),
        ("MATRIX_SESSION_SERVER_NAME", ".".join(["a" * 63] * 4) + ".example"),
        ("MATRIX_SESSION_SYNAPSE_URL", "ftp://synapse:8008"),
        ("MATRIX_SESSION_SYNAPSE_URL", "http://admin:pw@synapse:8008"),
        ("MATRIX_SESSION_SYNAPSE_URL", "http://synapse:8008/_matrix"),
        ("MATRIX_SESSION_SYNAPSE_URL", "http://synapse:8008?x=1"),
        ("MATRIX_SESSION_SYNAPSE_URL", "http://synapse:70000"),
        ("MATRIX_SESSION_SYNAPSE_URL", "http://synapse:0"),
        ("MATRIX_SESSION_SYNAPSE_URL", "http://synapse:8008/"),
        ("MATRIX_SESSION_SYNAPSE_URL", "http://synapse/"),
        # Off the VM: a public name or address would carry the assertion and the client's
        # address away from it.
        ("MATRIX_SESSION_SYNAPSE_URL", "https://external.example.org"),
        ("MATRIX_SESSION_SYNAPSE_URL", "http://matrix.tenant.example:8008"),
        ("MATRIX_SESSION_SYNAPSE_URL", "http://synapse.internal.example.org:8008"),
        ("MATRIX_SESSION_SYNAPSE_URL", "http://8.8.8.8:8008"),
        ("MATRIX_SESSION_SYNAPSE_URL", "http://192.0.2.10:8008"),
        ("MATRIX_SESSION_SYNAPSE_URL", "http://100.64.0.1:8008"),
        ("MATRIX_SESSION_SYNAPSE_URL", "http://169.254.169.254"),
        ("MATRIX_SESSION_SYNAPSE_URL", "http://0.0.0.0:8008"),
        ("MATRIX_SESSION_SYNAPSE_URL", "http://224.0.0.1:8008"),
        ("MATRIX_SESSION_SYNAPSE_URL", "http://134744072:8008"),  # 8.8.8.8, numerically
        ("MATRIX_SESSION_SYNAPSE_URL", "http://0x7f.1:8008"),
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
        ("MATRIX_SESSION_BIND", "0.0.0.0"),  # noqa: S104 - the refused case
        ("MATRIX_SESSION_BIND", "::"),
        ("MATRIX_SESSION_BIND", "::ffff:0.0.0.0"),
        ("MATRIX_SESSION_BIND", "2001:4860::1"),
        ("MATRIX_SESSION_PORT", "0"),
        ("MATRIX_SESSION_PORT", "65536"),
        ("MATRIX_SESSION_PORT", "08097"),
        ("MATRIX_SESSION_HEALTH_BIND", "0.0.0.0"),  # noqa: S104 - the refused case
        ("MATRIX_SESSION_HEALTH_BIND", "1.1.1.1"),
        ("MATRIX_SESSION_HEALTH_BIND", "::"),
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
    "url",
    [
        "http://synapse:8008",
        "http://localhost:8008",
        "http://127.0.0.1:8008",
        "http://10.0.0.7:8008",
        "http://172.18.0.4:8008",
        "http://192.168.1.4",
        "https://synapse.internal",
        "http://matrix.tenant.internal:8008",
        "http://synapse.local:8008",
        "http://synapse.localhost:8008",
    ],
)
def test_a_synapse_on_the_vm_is_accepted(url):
    assert Config.from_env({**BASE, "MATRIX_SESSION_SYNAPSE_URL": url}).synapse_url == url


@pytest.mark.parametrize("name", ["tenant.example", "a", "chat-1.tenant.example:8448", "x:65535"])
def test_a_well_formed_server_name_is_accepted(name):
    assert Config.from_env({**BASE, "MATRIX_SESSION_SERVER_NAME": name}).server_name == name


@pytest.mark.parametrize(
    ("bind", "canonical"),
    [
        ("10.0.0.4", "10.0.0.4"),
        ("::1", "::1"),
        ("fd00::4", "fd00::4"),
        ("::ffff:10.0.0.4", "10.0.0.4"),
    ],
)
def test_one_internal_address_is_bound_in_its_canonical_form(bind, canonical):
    config = Config.from_env(
        {**BASE, "MATRIX_SESSION_BIND": bind, "MATRIX_SESSION_HEALTH_BIND": bind}
    )
    assert (config.bind, config.health_bind) == (canonical, canonical)


@pytest.mark.parametrize(
    "name",
    [
        "KODERA_SYNAPSE_TOKEN",
        "KODERA_SYNAPSE_ADMIN_TOKEN",
        "KODERA_EXCHANGE_SIGNING_KEY",
        "KODERA_EE_AUDIT_SIGNING_SEED",
        "KODERA_AGENT_TOKEN",
        "KODERA_API_DATABASE_PASSWORD",
        "KODERA_COLLAB_TICKET_KEY",
        "KODERA_OIDC_CLIENT_SECRET",
        "KODERA_SSO_CREDENTIALS",
        "KODERA_CREDENTIAL_FILE",
        "KODERA_SIGNING_KEY_FILE",
        "kodera_synapse_token",
        "SYNAPSE_ADMIN_TOKEN",
        "SYNAPSE_REGISTRATION_SHARED_SECRET",
        "LIVEKIT_API_SECRET",
        "KODERA_PUSH_VAPID_PRIVATE_KEY",
        # A connection string carries its password inline.
        "KODERA_API_DATABASE_URL",
        "KODERA_COLLAB_DATABASE_URL",
        "kodera_api_database_url",
        "SYNAPSE_DATABASE_URL",
        "KODERA_SENTRY_DSN",
        "LIVEKIT_REDIS_DSN",
        "DATABASE_URL",
    ],
)
def test_an_adjacent_services_credential_is_refused_without_echoing_it(name):
    with pytest.raises(ConfigError, match="the service holds no credential") as refused:
        Config.from_env({**BASE, name: "synthetic-decoy-value"})
    assert name in str(refused.value)
    assert "synthetic-decoy-value" not in str(refused.value)


def test_adjacent_settings_that_are_not_credentials_are_left_alone():
    env = Recording(
        {
            **BASE,
            "KODERA_DOMAIN": "tenant.example",
            "KODERA_EDITION": "community",
            "KODERA_MATRIX_SESSION_EXCHANGE": "1",
            "KODERA_MATRIX_SERVER_NAME": "tenant.example",
            "KODERA_KEYCLOAK_URL": "https://id.example",
            # The Web Push public key is published to every browser: not a credential.
            "KODERA_PUSH_VAPID_PUBLIC_KEY": "BPublicDiscoveryValue",
            "PATH": "/usr/bin",
            "HOME": "/home/matrix-session",
            "PYTHONUNBUFFERED": "1",
        }
    )
    Config.from_env(env)
    assert env.read <= SETTINGS


def test_only_the_named_public_key_is_exempt():
    Config.from_env({**BASE, "KODERA_PUSH_VAPID_PUBLIC_KEY": "BPublicDiscoveryValue"})
    for name in (
        "KODERA_EE_AUDIT_SIGNING_SEED",
        "KODERA_PUSH_VAPID_PRIVATE_KEY",
        "KODERA_EXCHANGE_SIGNING_KEY",
        "KODERA_OTHER_PUBLIC_KEY_SECRET",
    ):
        with pytest.raises(ConfigError, match="the service holds no credential"):
            Config.from_env(
                {**BASE, "KODERA_PUSH_VAPID_PUBLIC_KEY": "BPublicDiscoveryValue", name: "x"}
            )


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
    env = Recording({**BASE, "UNRELATED_TOKEN": "synthetic-decoy"})
    Config.from_env(env)
    assert env.read <= SETTINGS
    for credential in ("KODERA_AGENT_TOKEN", "KODERA_EXCHANGE_SIGNING_KEY"):
        env = Recording({**BASE, credential: "synthetic-decoy"})
        with pytest.raises(ConfigError):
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
        {"KODERA_SYNAPSE_ADMIN_TOKEN": "synthetic-decoy-value"},
        {"KODERA_API_DATABASE_URL": "postgresql://kodera_api:synthetic-decoy-value@db/kodera"},
        {"KODERA_COLLAB_DATABASE_URL": "postgresql://kodera_collab:synthetic-decoy-value@db/k"},
        {"MATRIX_SESSION_BIND": "0.0.0.0"},  # noqa: S104 - the refused case
        {"MATRIX_SESSION_SYNAPSE_URL": "https://external.example.org"},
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
    assert "synthetic-decoy-value" not in result.stderr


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


@pytest.mark.skipif(not socket.has_ipv6, reason="no IPv6 on this host")
def test_both_listeners_serve_on_an_internal_ipv6_address():
    """`::1` passes the configuration and is bound as IPv6, never a resolver failure (exit 1)."""
    try:
        with socket.socket(socket.AF_INET6) as probe:
            probe.bind(("::1", 0))
    except OSError:
        pytest.skip("no IPv6 loopback on this host")
    config = Config.from_env(
        {
            **BASE,
            "MATRIX_SESSION_BIND": "::1",
            "MATRIX_SESSION_HEALTH_BIND": "::1",
        }
    )
    servers = entrypoint.build(dataclasses.replace(config, port=0, health_port=0))
    try:
        assert [server.socket.family for server in servers] == [socket.AF_INET6] * 2
        health = servers[1]
        thread = threading.Thread(target=health.serve_forever, kwargs={"poll_interval": 0.05})
        thread.start()
        try:
            conn = HTTPConnection("::1", health.server_address[1], timeout=5)
            try:
                conn.request("GET", "/health")
                assert conn.getresponse().status == 200
            finally:
                conn.close()
        finally:
            health.shutdown()
            thread.join()
    finally:
        for server in servers:
            server.server_close()
