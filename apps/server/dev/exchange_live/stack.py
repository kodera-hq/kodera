"""Lifecycle for the loopback-only exchange proof stack."""

from __future__ import annotations

import json
import os
import secrets
import shlex
import socket
import subprocess
import time
from pathlib import Path
from uuid import uuid4

import httpx
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec

from tenant_agent.assertion import ISSUER, Signer

HERE = Path(__file__).resolve().parent
SERVER = "exchange.test"
REALM = "/realms/exchange-live"
INTERNAL_IDP = "http://keycloak:8080" + REALM
CLIENT = "/_matrix/client/v3"
SUBJECT = "10000000-0000-4000-8000-000000000001"
SECOND_SUBJECT = "10000000-0000-4000-8000-000000000007"
NATIVE = "kodera-ios"
WEB = "exchange-web"
USERNAME = "exchange-member"
SECOND_USERNAME = "exchange-second"


def require(condition: object, message: str) -> None:
    if not condition:
        raise RuntimeError(message)


def evidence(message: str) -> None:
    print(message, flush=True)


def expect(response: httpx.Response, status: int, proof: str) -> dict:
    if response.status_code != status:
        try:
            code = response.json().get("errcode", "")
        except (ValueError, AttributeError):
            code = ""
        raise RuntimeError(f"{proof}: expected HTTP {status}, got {response.status_code} {code}")
    return response.json() if response.content else {}


_DOCKER_ENV_KEYS = (
    "PATH",
    "HOME",
    "USER",
    "LOGNAME",
    "TMPDIR",
    "DOCKER_HOST",
    "DOCKER_CONFIG",
    "DOCKER_CONTEXT",
    "DOCKER_TLS_VERIFY",
    "DOCKER_CERT_PATH",
    "XDG_RUNTIME_DIR",
    "HTTP_PROXY",
    "HTTPS_PROXY",
    "NO_PROXY",
    "http_proxy",
    "https_proxy",
    "no_proxy",
)


class Stack:
    def __init__(self, runtime: Path, compose: str) -> None:
        self.runtime = runtime
        self.config = runtime / "config"
        self.config.mkdir()
        with socket.socket() as matrix, socket.socket() as keycloak:
            matrix.bind(("127.0.0.1", 0))
            keycloak.bind(("127.0.0.1", 0))
            matrix_port, keycloak_port = matrix.getsockname()[1], keycloak.getsockname()[1]
        self.matrix = f"http://127.0.0.1:{matrix_port}"
        self.keycloak_base = f"http://127.0.0.1:{keycloak_port}"
        self.issuer = self.keycloak_base + REALM
        self.kc_admin_password = secrets.token_urlsafe(24)
        self.password = secrets.token_urlsafe(24)
        self.register_secret = secrets.token_urlsafe(24)
        self.admin_password = secrets.token_urlsafe(24)
        base_env = {key: os.environ[key] for key in _DOCKER_ENV_KEYS if key in os.environ}
        self.env = {
            **base_env,
            "EXCHANGE_CONFIG_DIR": str(self.config),
            "EXCHANGE_SYNAPSE_PORT": str(matrix_port),
            "EXCHANGE_KEYCLOAK_PORT": str(keycloak_port),
            "EXCHANGE_KC_ADMIN_PASSWORD": self.kc_admin_password,
            "EXCHANGE_REG_SHARED_SECRET": self.register_secret,
            "EXCHANGE_OIDC_CLIENT_SECRET": "",
        }
        self.command = [
            *shlex.split(compose),
            "--env-file",
            "/dev/null",
            "-p",
            f"kodera-exchange-live-{uuid4().hex[:12]}",
            "-f",
            str(HERE / "compose.yaml"),
        ]
        self.key = ec.generate_private_key(ec.SECP256R1())
        self.signer = Signer(self.key, SERVER)

    def compose(self, *args: str, capture: bool = False) -> str:
        result = subprocess.run(  # noqa: S603 - fixed Compose command and local arguments
            [*self.command, *args],
            env=self.env,
            check=True,
            text=True,
            stdout=subprocess.PIPE if capture else None,
            timeout=300,
        )
        return result.stdout or ""

    def wait(self, url: str) -> None:
        deadline = time.monotonic() + 120
        with httpx.Client(trust_env=False, timeout=2) as client:
            while time.monotonic() < deadline:
                try:
                    if client.get(url).status_code == 200:
                        return
                except httpx.TransportError:
                    pass
                time.sleep(0.25)
        self.compose("ps")
        raise RuntimeError("local service did not become ready")

    def start_identity(self) -> None:
        realm = {
            "realm": "exchange-live",
            "enabled": True,
            "sslRequired": "none",
            "users": [
                {
                    "id": SUBJECT,
                    "username": USERNAME,
                    "email": "exchange-member@example.test",
                    "emailVerified": True,
                    "firstName": "Exchange",
                    "lastName": "Member",
                    "enabled": True,
                    "realmRoles": ["offline_access"],
                },
                {
                    "id": SECOND_SUBJECT,
                    "username": SECOND_USERNAME,
                    "email": "exchange-second@example.test",
                    "emailVerified": True,
                    "firstName": "Exchange",
                    "lastName": "Second",
                    "enabled": True,
                    "realmRoles": ["offline_access"],
                },
            ],
            "clients": [
                {
                    "clientId": NATIVE,
                    "publicClient": True,
                    "directAccessGrantsEnabled": True,
                    "attributes": {"backchannel.logout.url": "http://receiver:8080/logout"},
                },
                {
                    "clientId": WEB,
                    "publicClient": False,
                    "standardFlowEnabled": True,
                    "redirectUris": [self.matrix + "/_synapse/client/oidc/callback"],
                },
            ],
        }
        (self.config / "realm.json").write_text(json.dumps(realm), encoding="utf-8")
        self.compose("up", "-d", "keycloak", "receiver")
        self.wait(self.issuer + "/.well-known/openid-configuration")
        with httpx.Client(trust_env=False, timeout=15) as client:
            admin_token = expect(
                client.post(
                    f"{self.keycloak_base}/realms/master/protocol/openid-connect/token",
                    data={
                        "client_id": "admin-cli",
                        "grant_type": "password",
                        "username": "exchange-bootstrap",
                        "password": self.kc_admin_password,
                    },
                ),
                200,
                "Keycloak bootstrap admin token",
            )["access_token"]
            headers = {"Authorization": f"Bearer {admin_token}"}
            for subject in (SUBJECT, SECOND_SUBJECT):
                expect(
                    client.put(
                        f"{self.keycloak_base}/admin/realms/exchange-live/users/{subject}/reset-password",
                        headers=headers,
                        json={"type": "password", "value": self.password, "temporary": False},
                    ),
                    204,
                    f"Keycloak reset password for {subject}",
                )
            clients_res = client.get(
                f"{self.keycloak_base}/admin/realms/exchange-live/clients",
                headers=headers,
                params={"clientId": WEB},
            )
            require(
                clients_res.status_code == 200,
                f"Keycloak list clients: expected HTTP 200, got {clients_res.status_code}",
            )
            clients = clients_res.json()
            require(
                isinstance(clients, list) and len(clients) == 1 and isinstance(clients[0], dict),
                "Keycloak web client lookup mismatch",
            )
            client_uuid = clients[0]["id"]
            secret_payload = expect(
                client.get(
                    f"{self.keycloak_base}/admin/realms/exchange-live/clients/{client_uuid}/client-secret",
                    headers=headers,
                ),
                200,
                "Keycloak read web client secret",
            )
            secret = secret_payload.get("value", "")
            require(isinstance(secret, str) and bool(secret), "Keycloak web client secret empty")
            self.env["EXCHANGE_OIDC_CLIENT_SECRET"] = secret

    def start_matrix(self, jwt_form: str) -> None:
        pem = self.key.public_key().public_bytes(
            serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo
        )
        (self.config / "jwt-public.pem").write_bytes(pem)
        oidc = "/protocol/openid-connect"
        config = {
            "server_name": SERVER,
            "public_baseurl": self.matrix + "/",
            "report_stats": False,
            "pid_file": "/data/homeserver.pid",
            "signing_key_path": "/data/homeserver.signing.key",
            "registration_shared_secret_path": "/run/exchange/reg-secret",
            "trusted_key_servers": [],
            "federation_domain_whitelist": [],
            "enable_registration": False,
            "serve_server_wellknown": False,
            "enable_media_repo": False,
            "database": {"name": "sqlite3", "args": {"database": "/data/homeserver.db"}},
            "listeners": [
                {
                    "port": 8008,
                    "type": "http",
                    "x_forwarded": True,
                    "resources": [{"names": ["client"], "compress": False}],
                }
            ],
            "oidc_providers": [
                {
                    "idp_id": "exchange",
                    "idp_name": "Exchange Live",
                    "issuer": self.issuer,
                    "client_id": WEB,
                    "client_secret_path": "/run/exchange/oidc-secret",
                    "discover": False,
                    "authorization_endpoint": self.issuer + oidc + "/auth",
                    "token_endpoint": INTERNAL_IDP + oidc + "/token",
                    "jwks_uri": INTERNAL_IDP + oidc + "/certs",
                    # The local realm intentionally serves HTTP on the disposable network.
                    "skip_verification": True,
                    "scopes": ["openid"],
                }
            ],
            "sso": {"client_whitelist": ["http://127.0.0.1/"]},
            "refreshable_access_token_lifetime": "5m",
            "refresh_token_lifetime": "24h",
            "rc_login": {
                "address": {"per_second": 0.001, "burst_count": 5},
                "account": {"per_second": 0.003, "burst_count": 20},
                "failed_attempts": {"per_second": 0.01, "burst_count": 10},
            },
            "rc_message": {"per_second": 100, "burst_count": 100},
            # Disposable loopback harness only; never use this module or skip_verification in production.
            "modules": [{"module": "overlap_gate.OverlapGate", "config": {"gate_dir": "/data"}}],
        }
        if jwt_form != "off":
            config["jwt_config"] = {
                "enabled": True,
                "algorithm": "ES256",
                "issuer": ISSUER,
                "audiences": [self.signer.audience],
                "subject_claim": "sub",
                "secret": "/config/jwt-public.pem" if jwt_form == "file" else pem.decode("ascii"),
            }
        (self.config / "homeserver.json").write_text(json.dumps(config), encoding="utf-8")
        self.compose("up", "-d", "--force-recreate", "synapse")
        self.wait(self.matrix + "/_matrix/client/versions")

    def close(self) -> None:
        self.compose("down", "--volumes", "--remove-orphans")
