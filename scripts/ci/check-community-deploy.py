#!/usr/bin/env python3
"""Validate deploy/community self-host stack invariants and ADR-0003 secret isolation.

Both topologies are checked: `single` (docker-compose.yml, Caddyfile) and `split`
(docker-compose.yml with docker-compose.split.yml, Caddyfile.split).

With --preflight ENV_FILE it also checks an operator's own .env before `docker compose up`:
every key of .env.example is set, no CHANGE_ME_ placeholder is left, and KODERA_AUTH_TRUST
names at least one https issuer. It reports key names only, never a value.
"""

from __future__ import annotations

import argparse
import ast
import base64
import binascii
import contextlib
import copy
import io
import ipaddress
import json
import os
import re
import runpy
import stat
import ssl
import time
import subprocess
import sys
import tempfile
import types
import unittest
import urllib.parse
import uuid
from collections.abc import Callable
from dataclasses import dataclass, field
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DEFAULT_COMPOSE = ROOT / "deploy" / "community" / "docker-compose.yml"
DEFAULT_ENV_EXAMPLE = ROOT / "deploy" / "community" / ".env.example"
DEFAULT_CADDYFILE = ROOT / "deploy" / "community" / "Caddyfile"
DEFAULT_SPLIT_COMPOSE = ROOT / "deploy" / "community" / "docker-compose.split.yml"
DEFAULT_SPLIT_CADDYFILE = ROOT / "deploy" / "community" / "Caddyfile.split"

COMPOSE_VAR_RE = re.compile(r"\$\{([A-Z][A-Z0-9_]*)(?::[-?][^}]*)?\}")
ENV_LINE_RE = re.compile(r"^([A-Z][A-Z0-9_]*)=(.*)$")

SECRET_SHAPED_NAME_RE = re.compile(
    r"(?:^|_)(?:API)?KEYS?(?:_|$)|APIKEY|SECRET|PASSW(?:OR)?D|TOKEN|CREDENTIAL|PRIVATE"
    r"|(?:^|_)PAT(?:_|$)"
)

ADMITTED_SERVER_SECRET_NAMES = frozenset(
    {
        "DJANGO_SECRET_KEY",
        "KODERA_CONTACT_SEAL_KEY",
        "KODERA_OUTBOX_SEAL_KEY",
        "KODERA_MEMBERSHIP_CURSOR_KEY",
        "KODERA_DISCOVERY_HMAC_KEY",
        "KODERA_COLLAB_TICKET_KEY",
    }
)

ISOLATED_ROOM_ACCESS_SECRETS = (
    "LIVEKIT_API_SECRET",
    "LIVEKIT_API_KEY",
    "ROOM_ACCESS_MATRIX_TOKEN",
)

EXPECTED_PUBLIC_ENV_DEFAULTS = {
    "LIVEKIT_TURN_ENABLED": "false",
    "LIVEKIT_TURN_DOMAIN": "",
    "LIVEKIT_TURN_BIND_IP": "",
    "KODERA_HTTPS_BIND_IP": "",
    "KODERA_CHANNEL_GOVERNANCE_ENABLED": "false",
    "KODERA_GOVERNANCE_AUTHORITY_CONFIGURED": "false",
    "KODERA_CORE_AUTHORITY_ORIGIN": "",
    "KODERA_DOMAIN": "chat.example.org",
    "KODERA_APP_ORIGIN": "",
    "KODERA_COMMUNITY_ORIGIN": "",
    "KODERA_ACME_EMAIL": "ops@example.org",
    "DJANGO_ALLOWED_HOSTS": "chat.example.org,127.0.0.1,server",
    "KODERA_OIDC_PROVIDER_ORIGIN": "https://id.example.org",
    "KODERA_OIDC_CLIENT_ID": "console",
    "KODERA_CONSOLE_CLIENT_ID": "",
    "KODERA_IOS_APP_IDS": "",
    "KODERA_ANDROID_ASSETLINKS_SHA256": "",
    "KODERA_MEDIA_SECRETS_SOURCE": "media_secrets",
    "KODERA_ATTACHMENT_BASE": "",
    "KODERA_API_INGRESS_SUBNET": "172.30.240.0/28",
    "KODERA_CADDY_API_ADDRESS": "172.30.240.2",
    "KODERA_SERVER_API_ADDRESS": "172.30.240.3",
    "KODERA_ADMISSION_API_ADDRESS": "172.30.240.4",
    "POSTGRES_USER": "kodera",
    "POSTGRES_DB": "kodera_server",
}

REQUIRED_SECRET_ENV_KEYS = (
    "POSTGRES_PASSWORD",
    "KODERA_API_DATABASE_PASSWORD",
    "KODERA_COLLAB_DATABASE_PASSWORD",
    "SYNAPSE_POSTGRES_PASSWORD",
    "DJANGO_SECRET_KEY",
    "KODERA_CONTACT_SEAL_KEY",
    "KODERA_OUTBOX_SEAL_KEY",
    "KODERA_MEMBERSHIP_CURSOR_KEY",
    "KODERA_DISCOVERY_HMAC_KEY",
    "KODERA_COLLAB_TICKET_KEY",
    "ROOM_ACCESS_MATRIX_TOKEN",
    "LIVEKIT_API_KEY",
    "LIVEKIT_API_SECRET",
)

HEALTHCHECK_REQUIRED_SERVICES = ("db", "valkey", "server", "api-admission", "synapse", "synapse-db", "yjs-collab", "media-storage-worker")

# Public configuration that has no usable default: the operator's own identity provider.
REQUIRED_PLACEHOLDER_KEYS = (
    "KODERA_AUTH_TRUST", "KODERA_DEFAULT_COMMUNITY_ISSUER", "KODERA_DEFAULT_COMMUNITY_OWNER_USER_ID",
)
COMMUNITY_KEYS = (
    "KODERA_DEFAULT_COMMUNITY_ORG_SLUG", "KODERA_DEFAULT_COMMUNITY_ISSUER",
    "KODERA_DEFAULT_COMMUNITY_OWNER_USER_ID",
)
# Environment variable names only; credential values are never kept in these constants.
AGENT_ENV_NAMES = ("KODERA_AGENT_TOKEN", "KODERA_SYNAPSE_TOKEN")
SYNAPSE_OIDC_ENV_NAME = "KODERA_SYNAPSE_OIDC_CLIENT_SECRET"
SYNAPSE_OIDC_ISSUER_ENV_NAME = "KODERA_SYNAPSE_OIDC_ISSUER"
SYNAPSE_DB_ENV_NAME = "SYNAPSE_POSTGRES_PASSWORD"
FEDERATION_ENV_NAME = "KODERA_MATRIX_FEDERATION_ALLOWLIST"
FEDERATION_MODE_ENV_NAME = "KODERA_FEDERATION_MODE"
# `single` (the default) serves the web client and every backend on KODERA_DOMAIN. `split` serves
# the web client from its own static origin, https://<KODERA_DOMAIN>, and the backends on
# api.<KODERA_MATRIX_DOMAIN>, matrix.<KODERA_DOMAIN> and livekit.<KODERA_DOMAIN> (README.md,
# "Topologies"). The Compose override `docker-compose.split.yml` selects the second.
TOPOLOGY_ENV_NAME = "KODERA_TOPOLOGY"
COMPOSE_TOPOLOGY_ENV_NAME = "KODERA_COMPOSE_TOPOLOGY"
TOPOLOGIES = ("single", "split")
# The media ports LiveKit publishes, and the firewall must open: the reviewed livekit.yaml values.
LIVEKIT_PUBLISHED_PORTS = ('- "7881:7881"', '- "50000-50200:50000-50200/udp"')

# What Caddy may route from the internet, per upstream. Anything else is refused: the agent API
# (`/agent/*`), staff plane (`/staff/*`) and Matrix federation, key and admin routes are not
# internet-facing on the Community ingress.
MOBILE_ASSOCIATION_ROUTES: frozenset[str] = frozenset(
    {
        "/.well-known/apple-app-site-association",
        "/.well-known/assetlinks.json",
    }
)
CLOSED_INTERNAL_SERVER_ROUTES = ("/agent", "/agent/*", "/staff", "/staff/*")
ALLOWED_PUBLIC_ROUTES: dict[str, frozenset[str]] = {
    "api-admission:8080": frozenset({"/api/*", "/health/*", *MOBILE_ASSOCIATION_ROUTES}),
    "yjs-collab:8098": frozenset({"/documents/collab"}),
    "room-access:8095": frozenset({"/_kodera/rooms/token"}),
    "synapse:8008": frozenset({
        "/_matrix/client/*",
        "/_matrix/media/v3/upload",
        "/_matrix/media/v3/upload/*",
        "/_matrix/media/v1/create",
        "/_matrix/media/v3/config",
        "/_synapse/client/*",
    }),
    "livekit:7880": frozenset({"/rtc", "/rtc/*"}),
}
CATCH_ALL_UPSTREAM = "web:8080"
COMPOSE_DEFAULT_RE = re.compile(r"(?=\$\{([A-Z][A-Z0-9_]*):-([^}$]*))")
PUBLIC_SERVER_NAME_RE = re.compile(r"(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\.)+[a-z]{2,63}")
SECRET_LOOKING_VALUE_RES = (
    re.compile(r"[0-9a-fA-F]{32,}"),
    re.compile(r"(?=[A-Za-z0-9+/_=-]*[a-z])(?=[A-Za-z0-9+/_=-]*[A-Z])(?=[A-Za-z0-9+/_=-]*[0-9])[A-Za-z0-9+/_-]{40,}={0,2}"),
    re.compile(r"eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]+\..*"),
    re.compile(r".*-----BEGIN [A-Z ]*PRIVATE KEY-----.*", re.DOTALL),
)


def looks_like_secret(value: str) -> bool:
    """A committed default shaped like key material: long hex, a mixed 40+ character token,
    a JWT or a private key block. Placeholders, hostnames and short labels are not."""
    value = value.strip().strip("'\"")
    return any(pattern.fullmatch(value) for pattern in SECRET_LOOKING_VALUE_RES)

# A pulled image is pinned by tag and digest, so `docker compose pull` cannot drift.
PINNED_IMAGE_RE = re.compile(r"^[a-z0-9][a-z0-9._/-]*:[A-Za-z0-9._-]+@sha256:[0-9a-f]{64}$")
MEM_LIMIT_RE = re.compile(r"^[1-9][0-9]*[kmg]$")


@dataclass
class ServiceSpec:
    name: str
    raw_lines: list[str] = field(default_factory=list)
    restart: str | None = None
    image: str | None = None
    mem_limit: str | None = None
    dockerfile: str | None = None
    environment: dict[str, str] = field(default_factory=dict)
    depends_on_conditions: dict[str, str] = field(default_factory=dict)
    has_healthcheck: bool = False
    healthcheck_test: str | None = None


def parse_compose_services(compose_text: str) -> dict[str, ServiceSpec]:
    services: dict[str, ServiceSpec] = {}
    in_services = False
    current_service: ServiceSpec | None = None
    current_section: str | None = None
    current_dep: str | None = None

    for raw_line in compose_text.splitlines():
        code = raw_line.split("#", 1)[0].rstrip()
        if not code.strip():
            continue

        indent = len(code) - len(code.lstrip(" "))
        stripped = code.strip()

        if indent == 0:
            in_services = stripped == "services:"
            current_service = None
            current_section = None
            current_dep = None
            continue

        if not in_services:
            continue

        if indent == 2 and stripped.endswith(":"):
            svc_name = stripped[:-1].strip()
            current_service = ServiceSpec(name=svc_name)
            services[svc_name] = current_service
            current_section = None
            current_dep = None
            continue

        if current_service is None:
            continue

        current_service.raw_lines.append(code)

        if indent == 4:
            current_dep = None
            if ":" in stripped:
                key, val = stripped.split(":", 1)
                key = key.strip()
                val = val.strip()
                if not val:
                    current_section = key
                    if key == "healthcheck":
                        current_service.has_healthcheck = True
                else:
                    current_section = None
                    if key == "restart":
                        current_service.restart = val
                    elif key == "image":
                        current_service.image = val
                    elif key == "mem_limit":
                        current_service.mem_limit = val
            continue

        if indent == 6 and current_section:
            if current_section == "environment" and ":" in stripped:
                k, v = stripped.split(":", 1)
                current_service.environment[k.strip()] = v.strip()
            elif current_section == "build" and ":" in stripped:
                k, v = stripped.split(":", 1)
                if k.strip() == "dockerfile":
                    current_service.dockerfile = v.strip()
            elif current_section == "depends_on" and stripped.endswith(":"):
                current_dep = stripped[:-1].strip()
            elif current_section == "healthcheck" and ":" in stripped:
                k, v = stripped.split(":", 1)
                if k.strip() == "test" and v.strip():
                    current_service.healthcheck_test = v.strip()
            continue

        if indent == 8 and current_section == "depends_on" and current_dep:
            if ":" in stripped:
                k, v = stripped.split(":", 1)
                if k.strip() == "condition":
                    current_service.depends_on_conditions[current_dep] = v.strip()

    return services


def section_entries(service: ServiceSpec, section: str) -> list[str]:
    """The list entries of one block section of a service, as written (`- "7881:7881"`)."""
    entries: list[str] = []
    inside = False
    for line in service.raw_lines:
        indent = len(line) - len(line.lstrip(" "))
        if indent == 4:
            inside = line.strip() == section + ":"
        elif inside and indent == 6 and line.strip().startswith("- "):
            entries.append(line.strip())
    return entries


def parse_env_example(env_text: str) -> tuple[dict[str, str], list[str]]:
    env_map: dict[str, str] = {}
    errors: list[str] = []
    for idx, raw_line in enumerate(env_text.splitlines(), start=1):
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        match = ENV_LINE_RE.match(line)
        if not match:
            # The line itself is never quoted back: the same parser reads an operator's real
            # .env, where a malformed line can hold the value of a secret.
            errors.append(f".env.example line {idx}: malformed assignment (value not shown)")
            continue
        key, value = match.group(1), match.group(2).strip()
        if key in env_map:
            errors.append(f".env.example line {idx}: duplicate variable '{key}'")
        env_map[key] = value
    return env_map, errors


CONSOLE_CLIENT_EXPRESSION = "${KODERA_CONSOLE_CLIENT_ID:-${KODERA_OIDC_CLIENT_ID:-console}}"
CONSOLE_CLIENT_PATTERN = re.compile(r"[A-Za-z0-9._:-]{1,128}\Z")
MEDIA_SOCKET = "/run/kodera-media/media.sock"
MEDIA_ROOM_VERIFIER_URL = "http://room-access:8096/internal/room-member"
MEDIA_SECRETS_MOUNT = "${KODERA_MEDIA_SECRETS_SOURCE:-media_secrets}:/run/kodera-media-secrets"
REVIEWED_MEDIA_MOUNTS = frozenset({
    ("media-socket-init", MEDIA_SECRETS_MOUNT),
    ("media-storage-worker", MEDIA_SECRETS_MOUNT + ":ro"),
})
MEDIA_INIT_CODE = (
    "import os; from pathlib import Path; "
    "[(Path(p).mkdir(parents=True, exist_ok=True), os.chmod(p, 0o700), os.chown(p, 10001, 10001)) for p in ('/run/kodera-media', '/run/kodera-media-secrets')]"
)
MEDIA_WORKER_COMMAND = ["python", "-m", "apps.media.storage_worker", "--socket", MEDIA_SOCKET,
                        "--secret-directory", "/run/kodera-media-secrets"]
MEDIA_HEALTH_CODE = (
    "import socket; s=socket.socket(socket.AF_UNIX); s.settimeout(1); "
    "s.connect('/run/kodera-media/media.sock'); s.close()"
)


def console_configuration_errors(environment: dict[str, str]) -> list[str]:
    """Compose's empty-default semantics, held to the API's exact client-id grammar."""
    oidc = environment.get("KODERA_OIDC_CLIENT_ID", "").strip("'\"") or "console"
    console = environment.get("KODERA_CONSOLE_CLIENT_ID", "").strip("'\"") or oidc
    if not all(CONSOLE_CLIENT_PATTERN.fullmatch(value) for value in (oidc, console)):
        return ["Console and OIDC client identifiers must be 1 to 128 ASCII letters, digits, dot, underscore, colon or hyphen"]
    if console != oidc:
        return ["KODERA_CONSOLE_CLIENT_ID must match KODERA_OIDC_CLIENT_ID"]
    return []


SINGLE_CONSOLE_ORIGINS_EXPRESSION = "https://${KODERA_DOMAIN:-chat.example.org}"
SPLIT_CONSOLE_ORIGINS_EXPRESSION = (
    "https://${KODERA_DOMAIN:?Set KODERA_DOMAIN to the web client host}${KODERA_APP_ORIGIN:+,}${KODERA_APP_ORIGIN:-}"
)
ADMISSION_TRUSTED_EDGE_EXPRESSION = "${KODERA_CADDY_API_ADDRESS:-172.30.240.2}/32"
TRUSTED_EDGE_EXPRESSION = "${KODERA_ADMISSION_API_ADDRESS:-172.30.240.4}/32"
CADDY_API_ADDRESS_EXPRESSION = "${KODERA_CADDY_API_ADDRESS:-172.30.240.2}"
SERVER_API_ADDRESS_EXPRESSION = "${KODERA_SERVER_API_ADDRESS:-172.30.240.3}"
ADMISSION_API_ADDRESS_EXPRESSION = "${KODERA_ADMISSION_API_ADDRESS:-172.30.240.4}"
API_INGRESS_SUBNET_EXPRESSION = "${KODERA_API_INGRESS_SUBNET:-172.30.240.0/28}"
ADMISSION_COMMAND = [
    "python",
    "-m",
    "config.edge_admission",
    "--bind",
    "0.0.0.0:8080",
    "--upstream",
    "server:8000",
    "--require-trusted-edge",
]
ADMISSION_HEALTH_CODE = (
    "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8080/_admission/live', timeout=2)"
)
WEB_ATTACHMENT_ENTRYPOINT_LINE = (
    '\'if [ -n "$${KODERA_ATTACHMENT_BASE:-}" ]; then set -- "$$@" --attachment-base "$$KODERA_ATTACHMENT_BASE"; fi; '
    'exec node /app/static.mjs --root /srv/console --host 0.0.0.0 "$$@"\''
)
FRONTED_EDGE_UPSTREAMS = ("yjs-collab", "web", "room-access", "synapse", "livekit")
REVIEWED_NETWORKS_BLOCK = (
    "networks:\n"
    "  default:\n"
    "  edge:\n"
    "    driver: bridge\n"
    "  api_ingress:\n"
    "    driver: bridge\n"
    "    ipam:\n"
    "      config:\n"
    f"        - subnet: {API_INGRESS_SUBNET_EXPRESSION}"
)


def service_section_lines(service: ServiceSpec, section: str) -> list[str]:
    """Raw body lines (stripped of 6-space base indent) inside a 4-space service section."""
    lines: list[str] = []
    inside = False
    for line in service.raw_lines:
        indent = len(line) - len(line.lstrip(" "))
        if indent == 4:
            inside = line.strip() == section + ":"
        elif inside and indent >= 6:
            lines.append(line[6:])
    return lines


def edge_ingress_runtime_errors(services: dict[str, ServiceSpec], compose_text: str) -> list[str]:
    """Ensure Caddy, api-admission and server form a static three-hop chain on api_ingress."""
    errors: list[str] = []
    server = services.get("server")
    caddy = services.get("caddy")
    admission = services.get("api-admission")
    if admission is None:
        errors.append("api_ingress requires the hardened api-admission service")
    else:
        allowed_keys = {
            "mem_limit",
            "build",
            "user",
            "read_only",
            "cap_drop",
            "security_opt",
            "command",
            "restart",
            "environment",
            "depends_on",
            "healthcheck",
            "networks",
        }
        keys = [
            line.strip().split(":", 1)[0]
            for line in admission.raw_lines
            if len(line) - len(line.lstrip()) == 4
        ]
        if set(keys) != allowed_keys or len(keys) != len(set(keys)) or section_entries(admission, "volumes") or section_entries(admission, "ports"):
            errors.append("api-admission must retain only reviewed service keys with no volumes, capabilities or published ports")
        if (
            admission.mem_limit != "128m"
            or admission.restart != "unless-stopped"
            or service_scalar(admission, "user") != '"10001:10001"'
            or service_scalar(admission, "read_only") != "true"
            or service_scalar(admission, "cap_drop") != '["ALL"]'
            or service_scalar(admission, "security_opt") != '["no-new-privileges:true"]'
            or admission.dockerfile != "Dockerfile"
            or "context: ../../apps/server" not in [line.strip() for line in admission.raw_lines]
        ):
            errors.append("api-admission must retain the reviewed identity, sandbox, build and lifecycle")
        if not command_matches(admission, ADMISSION_COMMAND):
            errors.append("api-admission must run the reviewed edge_admission command with --require-trusted-edge")
        if admission.environment != {"KODERA_TRUSTED_EDGE_ADDRESSES": ADMISSION_TRUSTED_EDGE_EXPRESSION}:
            errors.append("api-admission must trust X-Forwarded-For only from KODERA_CADDY_API_ADDRESS/32")
        if admission.depends_on_conditions != {"server": "service_healthy"}:
            errors.append("api-admission must wait for healthy server")
        try:
            health = json.loads(admission.healthcheck_test or "null")
        except ValueError:
            health = None
        health_lines = [line.strip() for line in admission.raw_lines if line.startswith("      ")]
        if (
            not admission.has_healthcheck
            or health != ["CMD", "python", "-c", ADMISSION_HEALTH_CODE]
            or any(line.startswith(("disable:", "start_interval:")) for line in health_lines)
        ):
            errors.append("api-admission requires the loopback /_admission/live healthcheck")
        if service_section_lines(admission, "networks") != [
            "api_ingress:",
            f"  ipv4_address: {ADMISSION_API_ADDRESS_EXPRESSION}",
        ]:
            errors.append("api-admission must attach only to api_ingress with static KODERA_ADMISSION_API_ADDRESS")
    if caddy is None or caddy.depends_on_conditions.get("api-admission") != "service_healthy":
        errors.append("caddy must wait for healthy api-admission")
    if server is None or server.environment.get("KODERA_TRUSTED_EDGE_ADDRESSES") != TRUSTED_EDGE_EXPRESSION:
        errors.append("server must trust X-Forwarded-For only from KODERA_ADMISSION_API_ADDRESS/32")
    if caddy is None or service_section_lines(caddy, "networks") != [
        "edge:",
        "api_ingress:",
        f"  ipv4_address: {CADDY_API_ADDRESS_EXPRESSION}",
    ]:
        errors.append("caddy must attach to edge and api_ingress with static KODERA_CADDY_API_ADDRESS only")
    if server is None or service_section_lines(server, "networks") != [
        "default:",
        "api_ingress:",
        f"  ipv4_address: {SERVER_API_ADDRESS_EXPRESSION}",
    ]:
        errors.append("server must attach to default and api_ingress with static KODERA_SERVER_API_ADDRESS only")
    for name in FRONTED_EDGE_UPSTREAMS:
        svc = services.get(name)
        if svc is None or service_section_lines(svc, "networks") != ["default:", "edge:"]:
            errors.append(f"service '{name}' must attach to default and edge without api_ingress")
    for svc in services.values():
        if svc.name in {"caddy", "api-admission", "server"}:
            continue
        if any("api_ingress" in line for line in service_section_lines(svc, "networks")):
            errors.append("api_ingress may attach only caddy, api-admission and server")
    normalized_tail = "\n".join(
        line.split("#", 1)[0].rstrip()
        for line in compose_text.splitlines()
        if line.split("#", 1)[0].strip()
    )
    if not normalized_tail.endswith(REVIEWED_NETWORKS_BLOCK) or normalized_tail.count("\nnetworks:\n") != 1:
        errors.append("docker-compose.yml must declare the reviewed default, edge and api_ingress networks")
    return errors


def console_runtime_errors(services: dict[str, ServiceSpec], *, split: bool = False) -> list[str]:
    errors = []
    for name in ("server", "migrate"):
        service = services.get(name)
        if service is None or service.environment.get("KODERA_CONSOLE_CLIENT_ID") != CONSOLE_CLIENT_EXPRESSION:
            errors.append(f"service '{name}' must inherit the exact Console client from KODERA_OIDC_CLIENT_ID")
    web = services.get("web")
    if web is None or "VITE_OIDC_CLIENT_ID: ${KODERA_OIDC_CLIENT_ID:-console}" not in [line.strip() for line in web.raw_lines]:
        errors.append("web must build the same Console client from KODERA_OIDC_CLIENT_ID")
    server = services.get("server")
    expected_origins = SPLIT_CONSOLE_ORIGINS_EXPRESSION if split else SINGLE_CONSOLE_ORIGINS_EXPRESSION
    if server is None or server.environment.get("KODERA_CONSOLE_ORIGINS") != expected_origins:
        errors.append("server must set KODERA_CONSOLE_ORIGINS to the configured web origin")
    for key in ("KODERA_IOS_APP_IDS", "KODERA_ANDROID_ASSETLINKS_SHA256"):
        if server is None or server.environment.get(key) != "${" + key + ":-}":
            errors.append(f"server must pass through optional {key} for mobile association")
    return errors


def service_scalar(service: ServiceSpec, key: str) -> str | None:
    values = [line.strip().split(":", 1)[1].strip() for line in service.raw_lines
              if line.startswith("    " + key + ":")]
    return values[0] if len(values) == 1 else None


def command_matches(service: ServiceSpec, command: list[str], key: str = "command") -> bool:
    try:
        return json.loads(service_scalar(service, key) or "null") == command
    except ValueError:
        return False


def media_runtime_errors(services: dict[str, ServiceSpec]) -> list[str]:
    """No API credential mount, ambient credentials, alternate entry point or TCP listener."""
    errors: list[str] = []
    server, initializer, worker = (services.get(name) for name in ("server", "media-socket-init", "media-storage-worker"))
    if server is None or initializer is None or worker is None:
        return ["media requires the API, socket initializer and signing worker"]
    if server.environment.get("KODERA_MEDIA_GATEWAY_SOCKET") != MEDIA_SOCKET:
        errors.append("media API must select the private signing socket")
    if server.environment.get("KODERA_MEDIA_ROOM_VERIFIER_URL") != MEDIA_ROOM_VERIFIER_URL:
        errors.append("media API must wire KODERA_MEDIA_ROOM_VERIFIER_URL to room-access")
    if section_entries(server, "volumes") != ["- proximity_socket:/run/proximity:ro", "- media_socket:/run/kodera-media:ro"]:
        errors.append("media API must mount only the read-only proximity and media socket directories")
    if server.depends_on_conditions.get("media-storage-worker") != "service_healthy":
        errors.append("media API must wait for the signing worker healthcheck")
    for service in services.values():
        if service.name in {"media-socket-init", "media-storage-worker"}:
            continue
        for mount in section_entries(service, "volumes"):
            if any(part in mount for part in ("media_secrets", "KODERA_MEDIA_SECRETS_SOURCE", "/run/kodera-media-secrets")):
                errors.append("media credentials may mount only into the signing worker and initializer")
            if "media_socket:" in mount and service.name != "server":
                errors.append("media socket may mount only into the API, signing worker and initializer")
    allowed_keys = {"mem_limit", "build", "user", "read_only", "cap_drop", "security_opt", "command", "restart", "volumes"}
    for component, memory, uid, restart, extra in (
        (initializer, "64m", '"0:0"', '"no"', {"cap_add"}),
        (worker, "128m", '"10001:10001"', "unless-stopped", {"depends_on", "healthcheck"}),
    ):
        keys = [line.strip().split(":", 1)[0] for line in component.raw_lines if len(line) - len(line.lstrip()) == 4]
        if set(keys) != allowed_keys | extra or len(keys) != len(set(keys)):
            errors.append("media components must retain only reviewed service keys and no environment credentials or ports")
        if (component.mem_limit != memory or component.restart != restart or service_scalar(component, "user") != uid
                or service_scalar(component, "read_only") != "true" or service_scalar(component, "cap_drop") != '["ALL"]'
                or service_scalar(component, "security_opt") != '["no-new-privileges:true"]'
                or component.dockerfile != "Dockerfile"
                or "context: ../../apps/server" not in [line.strip() for line in component.raw_lines]):
            errors.append("media components must retain the reviewed identity, sandbox, build and lifecycle")
        expected_mounts = ["- media_socket:/run/kodera-media", "- " + MEDIA_SECRETS_MOUNT + (":ro" if component is worker else "")]
        if section_entries(component, "volumes") != expected_mounts:
            errors.append("media components must share the same socket and secrets source with worker secrets read-only")
    if service_scalar(initializer, "cap_add") != '["CHOWN", "FOWNER", "DAC_OVERRIDE"]':
        errors.append("media initializer must retain only ownership and private-directory cleanup capabilities")
    if not command_matches(initializer, ["python", "-c", MEDIA_INIT_CODE]):
        errors.append("media initializer must preserve the live socket and establish mode 0700 and owner 10001 on both directories")
    if not command_matches(worker, MEDIA_WORKER_COMMAND):
        errors.append("media worker must run the reviewed signing command")
    if worker.depends_on_conditions != {"media-socket-init": "service_completed_successfully"}:
        errors.append("media worker must wait for successful socket initialization")
    try:
        health = json.loads(worker.healthcheck_test or "null")
    except ValueError:
        health = None
    health_lines = [line.strip() for line in worker.raw_lines if line.startswith("      ")]
    if (not worker.has_healthcheck or health != ["CMD", "python", "-c", MEDIA_HEALTH_CODE]
            or any(line.startswith(("disable:", "start_interval:")) for line in health_lines)):
        errors.append("media worker requires the private Unix socket connect healthcheck")
    return errors


def effective_runtime_errors(compose: str, override: str) -> list[str]:
    """The split override inherits the same media boundary, edge trust and Console client binding."""
    services = copy.deepcopy(parse_compose_services(compose))
    for name, changed in parse_compose_services(override).items():
        if name in services:
            services[name].environment.update(changed.environment)
    return (
        console_runtime_errors(services, split=True)
        + media_runtime_errors(services)
        + edge_ingress_runtime_errors(services, compose)
    )


def replace_service_text(compose: str, name: str, old: str, new: str) -> str:
    """Mutate one named block without accidentally testing a neighbouring service."""
    pattern = re.compile(r"(?ms)^  " + re.escape(name) + r":\n.*?(?=^  [a-z][a-z0-9-]*:|^volumes:|^networks:|\Z)")
    return pattern.sub(lambda match: match.group().replace(old, new, 1), compose, count=1)


def check_media_worker_startup() -> list[str]:
    """Exercise the real worker with empty credentials; no containers or provider requests."""
    test = ROOT / "deploy/community/test_media_worker_startup.py"
    if path_problem(test) is not None:
        return ["media worker startup suite must be a regular file inside the repository"]
    try:
        result = subprocess.run(
            [sys.executable, str(test)], cwd=ROOT, capture_output=True, text=True, timeout=15,
            env={**os.environ, "PYTHONDONTWRITEBYTECODE": "1", "TMPDIR": "/tmp"},
        )
    except (OSError, subprocess.TimeoutExpired):
        return ["media worker startup suite could not complete"]
    if result.returncode:
        return ["media worker startup suite failed: " + result.stderr.strip()]
    print("OK: credential-free media worker startup and stale socket recovery, 2 runtime tests passed.")
    return []


def run_media_console_selftest(compose: str, env: str, caddy: str, split: str) -> int:
    """Each refusal is exercised through the public deploy gate, in both topologies."""
    baseline = check_community_deploy(compose, env, caddy) + effective_runtime_errors(compose, split)
    if baseline:
        print("[FAIL] media/Console baseline: " + "; ".join(baseline), file=sys.stderr)
        return 1
    cases: list[tuple[str, str, str]] = []

    def mutate(label: str, service: str, old: str, new: str, expected: str) -> None:
        cases.append((label, replace_service_text(compose, service, old, new), expected))

    for name in ("server", "migrate"):
        line = "      KODERA_CONSOLE_CLIENT_ID: " + CONSOLE_CLIENT_EXPRESSION
        for label, replacement in (("missing", ""), ("malformed", "      KODERA_CONSOLE_CLIENT_ID: ${KODERA_CONSOLE_CLIENT_ID:-console"),
                                   ("mismatched", "      KODERA_CONSOLE_CLIENT_ID: different-client")):
            mutate(f"{name} Console client {label}", name, line, replacement,
                   f"service '{name}' must inherit the exact Console client from KODERA_OIDC_CLIENT_ID")
    mutate("web client drift", "web", "VITE_OIDC_CLIENT_ID: ${KODERA_OIDC_CLIENT_ID:-console}",
           "VITE_OIDC_CLIENT_ID: other", "web must build the same Console client from KODERA_OIDC_CLIENT_ID")
    for key in ("KODERA_IOS_APP_IDS", "KODERA_ANDROID_ASSETLINKS_SHA256"):
        mutate(f"{key} removed", "server", "      " + key + ": ${" + key + ":-}", "",
               f"server must pass through optional {key} for mobile association")
    mutate("single-origin KODERA_CONSOLE_ORIGINS removed", "server",
           "      KODERA_CONSOLE_ORIGINS: " + SINGLE_CONSOLE_ORIGINS_EXPRESSION, "",
           "server must set KODERA_CONSOLE_ORIGINS to the configured web origin")
    mutate("single-origin KODERA_CONSOLE_ORIGINS wildcard", "server",
           "      KODERA_CONSOLE_ORIGINS: " + SINGLE_CONSOLE_ORIGINS_EXPRESSION,
           "      KODERA_CONSOLE_ORIGINS: '*'",
           "server must set KODERA_CONSOLE_ORIGINS to the configured web origin")
    mutate("KODERA_TRUSTED_EDGE_ADDRESSES removed", "server",
           "      KODERA_TRUSTED_EDGE_ADDRESSES: " + TRUSTED_EDGE_EXPRESSION, "",
           "server must trust X-Forwarded-For only from KODERA_ADMISSION_API_ADDRESS/32")
    mutate("KODERA_TRUSTED_EDGE_ADDRESSES widened", "server",
           "      KODERA_TRUSTED_EDGE_ADDRESSES: " + TRUSTED_EDGE_EXPRESSION,
           "      KODERA_TRUSTED_EDGE_ADDRESSES: 0.0.0.0/0",
           "server must trust X-Forwarded-For only from KODERA_ADMISSION_API_ADDRESS/32")
    mutate("server trusts caddy directly bypassing api-admission", "server",
           "      KODERA_TRUSTED_EDGE_ADDRESSES: " + TRUSTED_EDGE_EXPRESSION,
           "      KODERA_TRUSTED_EDGE_ADDRESSES: " + ADMISSION_TRUSTED_EDGE_EXPRESSION,
           "server must trust X-Forwarded-For only from KODERA_ADMISSION_API_ADDRESS/32")
    admission_block = re.search(
        r"(?ms)^  api-admission:\n.*?(?=^  [a-z][a-z0-9-]*:|^volumes:)", compose
    ).group()
    cases.append(("api-admission absent", compose.replace(admission_block, "", 1),
                  "api_ingress requires the hardened api-admission service"))
    for key, bad in (
        ("read_only", "false"),
        ("cap_drop", "[]"),
        ("security_opt", "[]"),
        ("user", '"0:0"'),
        ("mem_limit", "1g"),
        ("restart", "always"),
    ):
        original = next(line for line in admission_block.splitlines() if line.startswith("    " + key + ":"))
        mutate(f"api-admission {key} changed", "api-admission", original, "    " + key + ": " + bad,
               "api-admission must retain the reviewed identity, sandbox, build and lifecycle")
    for key, value in (
        ("ports", "\n      - 8080:8080"),
        ("volumes", "\n      - media_socket:/run/kodera-media:ro"),
        ("cap_add", '["NET_ADMIN"]'),
        ("profiles", "[optional]"),
    ):
        mutate(f"api-admission unreviewed {key}", "api-admission", "    mem_limit:",
               "    " + key + ": " + value + "\n    mem_limit:",
               "api-admission must retain only reviewed service keys with no volumes, capabilities or published ports")
    mutate("api-admission drops --require-trusted-edge", "api-admission",
           ', "--require-trusted-edge"', "",
           "api-admission must run the reviewed edge_admission command with --require-trusted-edge")
    mutate("api-admission KODERA_TRUSTED_EDGE_ADDRESSES widened", "api-admission",
           "      KODERA_TRUSTED_EDGE_ADDRESSES: " + ADMISSION_TRUSTED_EDGE_EXPRESSION,
           "      KODERA_TRUSTED_EDGE_ADDRESSES: 0.0.0.0/0",
           "api-admission must trust X-Forwarded-For only from KODERA_CADDY_API_ADDRESS/32")
    mutate("api-admission joins default network", "api-admission",
           "      api_ingress:", "      default:\n      api_ingress:",
           "api-admission must attach only to api_ingress with static KODERA_ADMISSION_API_ADDRESS")
    mutate("api-admission loses static IP", "api-admission",
           "        ipv4_address: " + ADMISSION_API_ADDRESS_EXPRESSION + "\n", "",
           "api-admission must attach only to api_ingress with static KODERA_ADMISSION_API_ADDRESS")
    mutate("api-admission server health race", "api-admission",
           "      server:\n        condition: service_healthy",
           "      server:\n        condition: service_started",
           "api-admission must wait for healthy server")
    cases.append(("api-admission healthcheck removed", drop_service_key(compose, "api-admission", "healthcheck"),
                  "api-admission requires the loopback /_admission/live healthcheck"))
    mutate("caddy skips waiting for api-admission", "caddy",
           "      api-admission:\n        condition: service_healthy\n", "",
           "caddy must wait for healthy api-admission")
    mutate("caddy shares default network", "caddy", "      edge:", "      default:\n      edge:",
           "caddy must attach to edge and api_ingress with static KODERA_CADDY_API_ADDRESS only")
    mutate("caddy loses static API ingress IP", "caddy",
           "        ipv4_address: " + CADDY_API_ADDRESS_EXPRESSION + "\n", "",
           "caddy must attach to edge and api_ingress with static KODERA_CADDY_API_ADDRESS only")
    mutate("server loses api_ingress network", "server",
           "      api_ingress:\n        ipv4_address: " + SERVER_API_ADDRESS_EXPRESSION + "\n", "",
           "server must attach to default and api_ingress with static KODERA_SERVER_API_ADDRESS only")
    mutate("server loses static API ingress IP", "server",
           "        ipv4_address: " + SERVER_API_ADDRESS_EXPRESSION + "\n", "",
           "server must attach to default and api_ingress with static KODERA_SERVER_API_ADDRESS only")
    mutate("synapse joins api_ingress network", "synapse", "      edge:", "      edge:\n      api_ingress:",
           "service 'synapse' must attach to default and edge without api_ingress")
    cases.append(("api_ingress network removed", compose.replace(REVIEWED_NETWORKS_BLOCK, "networks:\n  default:\n  edge:\n    driver: bridge", 1),
                  "docker-compose.yml must declare the reviewed default, edge and api_ingress networks"))
    mutate("web KODERA_ATTACHMENT_BASE passthrough removed", "web",
           "      KODERA_ATTACHMENT_BASE: ${KODERA_ATTACHMENT_BASE:-}", "",
           "service 'web' must pass through optional KODERA_ATTACHMENT_BASE")
    mutate("web --attachment-base entrypoint removed", "web",
           "--attachment-base", "--unused-flag",
           "service 'web' must forward optional KODERA_ATTACHMENT_BASE as --attachment-base")
    for name in ("media-socket-init", "media-storage-worker"):
        block = re.search(r"(?ms)^  " + name + r":\n.*?(?=^  [a-z][a-z0-9-]*:|^volumes:)", compose).group()
        cases.append((name + " absent", compose.replace(block, "", 1), "media requires the API, socket initializer and signing worker"))
        for key, bad in (("read_only", "false"), ("cap_drop", "[]"), ("security_opt", "[]"), ("user", '\"0:1\"'),
                         ("mem_limit", "1g"), ("restart", "always")):
            original = next(line for line in block.splitlines() if line.startswith("    " + key + ":"))
            mutate(f"{name} {key} changed", name, original, "    " + key + ": " + bad,
                   "media components must retain the reviewed identity, sandbox, build and lifecycle")
        for key, value in (("ports", "\n      - 8099:8099"), ("environment", "\n      AWS_ACCESS_KEY_ID: synthetic"),
                           ("entrypoint", '["python", "-c", "pass"]'), ("profiles", "[optional]"), ("cap_add", '["SYS_ADMIN"]')):
            if key == "cap_add" and name == "media-socket-init":
                continue
            mutate(f"{name} unreviewed {key}", name, "    mem_limit:", "    " + key + ": " + value + "\n    mem_limit:",
                   "media components must retain only reviewed service keys and no environment credentials or ports")
        mutate(f"{name} wrong secrets source", name, MEDIA_SECRETS_MOUNT, "other_secrets:/run/kodera-media-secrets",
               "media components must share the same socket and secrets source with worker secrets read-only")
    mutate("worker writable secrets", "media-storage-worker", MEDIA_SECRETS_MOUNT + ":ro", MEDIA_SECRETS_MOUNT,
           "media components must share the same socket and secrets source with worker secrets read-only")
    for old, new in ((".mkdir(parents=True, exist_ok=True)", ".exists()"), ("0o700", "0o777"), ("10001, 10001", "0, 0"),
                     ("'/run/kodera-media-secrets')", "'/run/other-secrets')")):
        mutate("initializer cleanup/ownership changed: " + old, "media-socket-init", old, new,
               "media initializer must preserve the live socket and establish mode 0700 and owner 10001 on both directories")
    mutate("initializer excess capabilities", "media-socket-init", '["CHOWN", "FOWNER", "DAC_OVERRIDE"]', '["ALL"]',
           "media initializer must retain only ownership and private-directory cleanup capabilities")
    mutate("worker command changed", "media-storage-worker", "apps.media.storage_worker", "other.worker",
           "media worker must run the reviewed signing command")
    mutate("worker init race", "media-storage-worker", "condition: service_completed_successfully", "condition: service_started",
           "media worker must wait for successful socket initialization")
    cases.append(("worker healthcheck removed", drop_service_key(compose, "media-storage-worker", "healthcheck"),
                  "media worker requires the private Unix socket connect healthcheck"))
    mutate("worker healthcheck never connects", "media-storage-worker", "s.connect('/run/kodera-media/media.sock')", "pass",
           "media worker requires the private Unix socket connect healthcheck")
    mutate("worker healthcheck disabled", "media-storage-worker", "    healthcheck:", "    healthcheck:\n      disable: true",
           "media worker requires the private Unix socket connect healthcheck")
    mutate("API socket removed", "server", "      KODERA_MEDIA_GATEWAY_SOCKET: " + MEDIA_SOCKET, "",
           "media API must select the private signing socket")
    mutate("API room verifier removed", "server", "      KODERA_MEDIA_ROOM_VERIFIER_URL: " + MEDIA_ROOM_VERIFIER_URL, "",
           "media API must wire KODERA_MEDIA_ROOM_VERIFIER_URL to room-access")
    mutate("API room verifier redirected", "server", "      KODERA_MEDIA_ROOM_VERIFIER_URL: " + MEDIA_ROOM_VERIFIER_URL,
           "      KODERA_MEDIA_ROOM_VERIFIER_URL: http://example.org/internal/room-member",
           "media API must wire KODERA_MEDIA_ROOM_VERIFIER_URL to room-access")
    mutate("API socket writable", "server", "media_socket:/run/kodera-media:ro", "media_socket:/run/kodera-media",
           "media API must mount only the read-only proximity and media socket directories")
    mutate("API worker race", "server", "      media-storage-worker:\n        condition: service_healthy",
           "      media-storage-worker:\n        condition: service_started", "media API must wait for the signing worker healthcheck")
    for name in ("server", "migrate", "web", "proximity-broker"):
        mutate(f"{name} secret exposure", name, "    mem_limit:",
               "    volumes:\n      - " + MEDIA_SECRETS_MOUNT + ":ro\n    mem_limit:",
               "media credentials may mount only into the signing worker and initializer")
    for volume in ("media_socket", "media_secrets"):
        cases.append((volume + " undeclared", compose.replace("  " + volume + ":\n", "", 1),
                      f"media requires the declared {volume} volume"))
    for label, changed, expected in cases:
        if changed == compose or expected not in check_community_deploy(changed, env, caddy):
            print(f"[FAIL] media/Console mutation '{label}' did not trigger '{expected}'", file=sys.stderr)
            return 1
        # Topology-specific runtime errors inherit every base environment mutation except single-origin KODERA_CONSOLE_ORIGINS,
        # which split explicitly overrides and checks separately.
        inherited_errors = (
            console_runtime_errors(parse_compose_services(changed))
            + media_runtime_errors(parse_compose_services(changed))
            + edge_ingress_runtime_errors(parse_compose_services(changed), changed)
        )
        if expected != "server must set KODERA_CONSOLE_ORIGINS to the configured web origin" and expected in inherited_errors:
            if expected not in effective_runtime_errors(changed, split):
                print(f"[FAIL] split runtime accepted '{label}'", file=sys.stderr)
                return 1
    for name in ("server", "migrate"):
        for value in ("", "bad client", "other-client"):
            changed = split + ("\n  migrate:\n    environment:\n" if name == "migrate" else "")
            if name == "server":
                changed = changed.replace("      KODERA_CONSOLE_ORIGINS:", "      KODERA_CONSOLE_CLIENT_ID: " + value + "\n      KODERA_CONSOLE_ORIGINS:")
            else:
                changed += "      KODERA_CONSOLE_CLIENT_ID: " + value + "\n"
            expected = f"service '{name}' must inherit the exact Console client from KODERA_OIDC_CLIENT_ID"
            if expected not in effective_runtime_errors(compose, changed):
                print(f"[FAIL] split {name} Console override escaped", file=sys.stderr)
                return 1
    for oidc, console in (("console", ""), ("custom.console:1", ""), ("custom", "custom"), ("", "")):
        if console_configuration_errors({"KODERA_OIDC_CLIENT_ID": oidc, "KODERA_CONSOLE_CLIENT_ID": console}):
            print("[FAIL] valid Console client inheritance refused", file=sys.stderr)
            return 1
    for oidc, console in (("console", "other"), ("bad client", ""), ("console", "bad client"), ("x" * 129, "")):
        environment = "KODERA_OIDC_CLIENT_ID=" + oidc + "\nKODERA_CONSOLE_CLIENT_ID=" + console
        if not any("client identifier" in error or "must match" in error for error in preflight_env(env, environment)):
            print("[FAIL] unsafe Console client configuration escaped preflight", file=sys.stderr)
            return 1
    for valid_source in ("", "media_secrets", "/secure/kodera-media-secrets", "/var/lib/kodera/media-secrets"):
        if any("KODERA_MEDIA_SECRETS_SOURCE" in error for error in preflight_env(env, "KODERA_MEDIA_SECRETS_SOURCE=" + valid_source)):
            print(f"[FAIL] valid KODERA_MEDIA_SECRETS_SOURCE '{valid_source}' refused", file=sys.stderr)
            return 1
    for unsafe_source in ("/", "/etc", "/etc/kodera", "/run/secrets", "./secrets", "other_volume", "/srv/secrets:rw", "/srv/../etc/secrets"):
        if not any("KODERA_MEDIA_SECRETS_SOURCE" in error for error in preflight_env(env, "KODERA_MEDIA_SECRETS_SOURCE=" + unsafe_source)):
            print(f"[FAIL] unsafe KODERA_MEDIA_SECRETS_SOURCE '{unsafe_source}' escaped preflight", file=sys.stderr)
            return 1
    if effective_runtime_errors(compose, split):
        print("[FAIL] baseline split media/Console runtime invalid", file=sys.stderr)
        return 1
    print(f"OK: media/Console runtime valid in both topologies, {len(cases)} base mutations, 6 split overrides and 4 preflight mutations refused.")
    return 0


def proximity_runtime_errors(services: dict[str, ServiceSpec]) -> list[str]:
    """Hold the shared RAM-only broker and its private socket boundary to their reviewed shape."""
    errors: list[str] = []
    server = services.get("server")
    broker = services.get("proximity-broker")
    initializer = services.get("proximity-socket-init")
    if server is None or broker is None or initializer is None:
        return ["proximity requires the API, shared broker and private socket initializer"]
    if server.environment.get("KODERA_PROXIMITY_BROKER_SOCKET") != "/run/proximity/broker.sock":
        errors.append("proximity API must select the private shared broker socket")
    if section_entries(server, "volumes") != ["- proximity_socket:/run/proximity:ro", "- media_socket:/run/kodera-media:ro"]:
        errors.append("proximity API must mount only its read-only private socket directory")
    if server.depends_on_conditions.get("proximity-broker") != "service_healthy":
        errors.append("proximity API must wait for the shared broker healthcheck")
    for component in (broker, initializer):
        if component.environment or section_entries(component, "ports"):
            errors.append("proximity broker components admit no environment credentials or published ports")
        if section_entries(component, "volumes") != ["- proximity_socket:/run/proximity"]:
            errors.append("proximity broker components may mount only the socket directory")
    block = "\n".join(broker.raw_lines)
    if 'command: ["python", "-m", "apps.proximity.broker_rpc", "/run/proximity/broker.sock"]' not in block or not broker.has_healthcheck:
        errors.append("proximity broker must run the reviewed socket service with a healthcheck")
    if broker.depends_on_conditions.get("proximity-socket-init") != "service_completed_successfully":
        errors.append("proximity broker must wait for private socket ownership initialization")
    init_block = "\n".join(initializer.raw_lines)
    if "os.chmod('/run/proximity', 0o700); os.chown('/run/proximity', 10001, 10001)" not in init_block or 'user: "0:0"' not in init_block or initializer.restart != '"no"':
        errors.append("proximity socket initializer must establish owner-only runtime access and exit")
    for required in ('read_only: true', 'cap_drop: ["ALL"]', 'cap_add: ["CHOWN", "FOWNER"]', 'security_opt: ["no-new-privileges:true"]'):
        if required not in init_block:
            errors.append("proximity socket initializer must retain the reviewed least-privilege sandbox")
    return errors


def run_proximity_selftest(compose_text: str) -> int:
    cases = (
        ("socket configuration removed", "KODERA_PROXIMITY_BROKER_SOCKET: /run/proximity/broker.sock", "KODERA_PROXIMITY_BROKER_SOCKET: /missing.sock", "proximity API must select the private shared broker socket"),
        ("API socket mount writable", "proximity_socket:/run/proximity:ro", "proximity_socket:/run/proximity", "proximity API must mount only its read-only private socket directory"),
        ("socket directory public", "os.chmod('/run/proximity', 0o700)", "os.chmod('/run/proximity', 0o777)", "proximity socket initializer must establish owner-only runtime access and exit"),
        ("broker command replaced", '"-m", "apps.proximity.broker_rpc"', '"-m", "unreviewed.service"', "proximity broker must run the reviewed socket service with a healthcheck"),
        ("broker publishes a port", "  proximity-broker:\n    mem_limit", "  proximity-broker:\n    ports:\n      - 8099:8099\n    mem_limit", "proximity broker components admit no environment credentials or published ports"),
        ("broker receives credentials", "  proximity-broker:\n    mem_limit", "  proximity-broker:\n    environment:\n      UNREVIEWED_SECRET: synthetic\n    mem_limit", "proximity broker components admit no environment credentials or published ports"),
    )
    cases += (
        ("initializer writable root", "    read_only: true", "    read_only: false", "proximity socket initializer must retain the reviewed least-privilege sandbox"),
        ("initializer ambient capabilities", '    cap_drop: ["ALL"]', '    cap_drop: []', "proximity socket initializer must retain the reviewed least-privilege sandbox"),
        ("initializer excess capability", '    cap_add: ["CHOWN", "FOWNER"]', '    cap_add: ["CHOWN", "FOWNER", "SYS_ADMIN"]', "proximity socket initializer must retain the reviewed least-privilege sandbox"),
        ("initializer privilege escalation", '    security_opt: ["no-new-privileges:true"]', '    security_opt: []', "proximity socket initializer must retain the reviewed least-privilege sandbox"),
    )
    for label, old, new, expected in cases:
        if old not in compose_text or expected not in proximity_runtime_errors(parse_compose_services(compose_text.replace(old, new, 1))):
            print(f"[FAIL] proximity mutation {label} did not trigger {expected}", file=sys.stderr)
            return 1
    print(f"OK: private shared proximity broker, {len(cases)} isolation mutations refused by name.")
    return 0


GOVERNANCE_WIRING = {
    "server": {
        "KODERA_SYNAPSE_SERVER_NAME": "${KODERA_DOMAIN:-chat.example.org}",
        "KODERA_CHANNEL_GOVERNANCE_ENABLED": "${KODERA_CHANNEL_GOVERNANCE_ENABLED:-false}",
        "KODERA_GOVERNANCE_AUTHORITY_CONFIGURED": "${KODERA_GOVERNANCE_AUTHORITY_CONFIGURED:-false}",
    },
    "synapse": {
        "KODERA_CHANNEL_GOVERNANCE_ENABLED": "${KODERA_CHANNEL_GOVERNANCE_ENABLED:-false}",
        "KODERA_CORE_AUTHORITY_ORIGIN": "${KODERA_CORE_AUTHORITY_ORIGIN:-}",
        "KODERA_AGENT_TOKEN": "${KODERA_AGENT_TOKEN:-}",
    },
    "room-access": {
        "ROOM_ACCESS_CHANNEL_GOVERNANCE_ENABLED": "${KODERA_CHANNEL_GOVERNANCE_ENABLED:-false}",
        "ROOM_ACCESS_CORE_AUTHORITY_ORIGIN": "${KODERA_CORE_AUTHORITY_ORIGIN:-}",
        "ROOM_ACCESS_CORE_AUTHORITY_TOKEN": "${KODERA_AGENT_TOKEN:-}",
    },
}


def check_governance_wiring(compose_text: str) -> list[str]:
    services = parse_compose_services(compose_text)
    return [
        f"governance wiring missing or changed: {service}.{key}"
        for service, expected in GOVERNANCE_WIRING.items()
        for key, value in expected.items()
        if service not in services or services[service].environment.get(key) != value
    ]


def check_community_deploy(
    compose_text: str,
    env_text: str,
    caddyfile_text: str,
) -> list[str]:
    errors: list[str] = []

    env_map, env_parse_errors = parse_env_example(env_text)
    errors.extend(env_parse_errors)
    errors.extend(check_governance_wiring(compose_text))

    # 1. Every variable referenced in docker-compose.yml is documented in .env.example,
    #    public defaults match SelfHostDeploymentPlan, and secrets use CHANGE_ME_ placeholders.
    referenced_vars = sorted(set(COMPOSE_VAR_RE.findall(compose_text)))
    if not referenced_vars:
        errors.append("no environment variables found in docker-compose.yml")

    for var in referenced_vars:
        if var not in env_map:
            errors.append(f"missing variable in .env.example: {var}")

    for pub_key, expected_val in EXPECTED_PUBLIC_ENV_DEFAULTS.items():
        actual_val = env_map.get(pub_key)
        if actual_val != expected_val:
            errors.append(
                f"public config key {pub_key} in .env.example must be '{expected_val}' (got '{actual_val}')"
            )
    if env_map.get("KODERA_DEFAULT_COMMUNITY_ORG_SLUG") != "community":
        errors.append(".env.example must opt into the canonical community workspace")

    for sec_key in REQUIRED_SECRET_ENV_KEYS:
        if sec_key not in env_map:
            errors.append(f"missing required secret key in .env.example: {sec_key}")

    for key in REQUIRED_PLACEHOLDER_KEYS:
        value = env_map.get(key, "")
        if not value.startswith("CHANGE_ME_") or len(value) <= len("CHANGE_ME_"):
            errors.append(
                f"{key} in .env.example must be a CHANGE_ME_ placeholder: it has no usable default"
            )

    # This one public selector names a mount source; its reviewed default contains no credential.
    for key, value in env_map.items():
        is_secret_key = key != "KODERA_MEDIA_SECRETS_SOURCE" and (key in REQUIRED_SECRET_ENV_KEYS or bool(
            SECRET_SHAPED_NAME_RE.search(key.upper())
        ))
        if is_secret_key:
            if not value.startswith("CHANGE_ME_") or len(value) <= len("CHANGE_ME_"):
                errors.append(
                    f"non-placeholder secret value in .env.example for {key} (must start with CHANGE_ME_)"
                )
    discovery_placeholder = env_map.get("KODERA_DISCOVERY_HMAC_KEY", "")
    if "BASE64_32" not in discovery_placeholder or "BASE64URL" in discovery_placeholder:
        errors.append(
            "KODERA_DISCOVERY_HMAC_KEY in .env.example must request 32-byte standard base64 (BASE64_32)"
        )

    # 1b. No committed default is shaped like key material, whatever its variable is called.
    for key, value in env_map.items():
        if not value.startswith("CHANGE_ME_") and looks_like_secret(value):
            errors.append(f"secret-looking default in .env.example for {key}")
    for name, default in COMPOSE_DEFAULT_RE.findall(compose_text):
        if default and (name, default) != ("KODERA_MEDIA_SECRETS_SOURCE", "media_secrets") and (SECRET_SHAPED_NAME_RE.search(name) or looks_like_secret(default)):
            errors.append(f"secret default in docker-compose.yml for {name}: use ${{{name}:?...}} or an empty default")

    # 1c. Federation is closed unless the operator opens it: the template ships no allowlist.
    if env_map.get(FEDERATION_ENV_NAME, "missing") != "":
        errors.append(
            f"federation must be closed by default: {FEDERATION_ENV_NAME} must be empty in .env.example"
        )
    if env_map.get("KODERA_MATRIX_PARTNER_CHANNELS", "missing") != "":
        errors.append("partner channels must be closed by default in .env.example")
    if env_map.get(SYNAPSE_OIDC_ISSUER_ENV_NAME, "missing") != "":
        errors.append(f"{SYNAPSE_OIDC_ISSUER_ENV_NAME} must be empty in .env.example: it has no usable default")

    services = parse_compose_services(compose_text)
    errors.extend(proximity_runtime_errors(services))
    errors.extend(console_runtime_errors(services))
    errors.extend(media_runtime_errors(services))
    errors.extend(edge_ingress_runtime_errors(services, compose_text))
    declared_volumes = compose_text.split("\nvolumes:\n")[-1].split("\nnetworks:\n")[0]
    for volume in ("media_socket", "media_secrets"):
        if not re.search(r"(?m)^  " + volume + r":$", declared_volumes):
            errors.append(f"media requires the declared {volume} volume")
    for svc in services.values():
        for env_key, env_value in svc.environment.items():
            if SECRET_SHAPED_NAME_RE.search(env_key.upper()) and "${" not in env_value:
                errors.append(
                    f"literal secret in docker-compose.yml: service '{svc.name}' sets {env_key} without a variable"
                )
    for required_service in (
        "caddy",
        "db",
        "valkey",
        "migrate",
        "server",
        "api-admission",
        "yjs-collab",
        "web",
        "room-access",
        "synapse",
        "synapse-db",
        "livekit",
    ):
        if required_service not in services:
            errors.append(f"missing required service '{required_service}' in docker-compose.yml")

    # 2. ADR-0003 secret isolation on server and migrate
    for core_svc_name in ("server", "migrate"):
        svc = services.get(core_svc_name)
        if svc is None:
            continue
        raw_block = "\n".join(svc.raw_lines)
        for forbidden in (*ISOLATED_ROOM_ACCESS_SECRETS, *AGENT_ENV_NAMES, SYNAPSE_OIDC_ENV_NAME, SYNAPSE_DB_ENV_NAME):
            if forbidden in svc.environment or forbidden in raw_block:
                errors.append(
                    f"ADR-0003 isolation violation: forbidden secret '{forbidden}' in service '{core_svc_name}'"
                )
        for env_key in svc.environment:
            if (
                SECRET_SHAPED_NAME_RE.search(env_key.upper())
                and env_key not in ADMITTED_SERVER_SECRET_NAMES
            ):
                errors.append(
                    f"ADR-0003 unadmitted secret key '{env_key}' in service '{core_svc_name}'"
                )

    room_access = services.get("room-access")
    if room_access is not None:
        for isolated_key in ISOLATED_ROOM_ACCESS_SECRETS:
            if isolated_key not in room_access.environment:
                errors.append(
                    f"service 'room-access' must consume isolated secret '{isolated_key}'"
                )

    agent = services.get("tenant-agent")
    if agent is None:
        errors.append("missing required service 'tenant-agent'")
    else:
        block = "\n".join(agent.raw_lines)
        for guard in ('profiles: [community-governance]', 'command: ["python", "-m", "tenant_agent", "run"]', '- agent_state:/state'):
            if guard not in block:
                errors.append("tenant-agent missing runtime guard: " + guard)
        if agent.environment.get("KODERA_APPS") != "matrix":
            errors.append("tenant-agent must use Matrix-only reconciliation")
        for key in AGENT_ENV_NAMES:
            if agent.environment.get(key) != "${" + key + ":-}":
                errors.append("tenant-agent must consume isolated " + key)
        for key in (FEDERATION_ENV_NAME, "KODERA_MATRIX_PARTNER_CHANNELS"):
            if agent.environment.get(key) != "${" + key + ":-}":
                errors.append("tenant-agent partner policy must consume " + key + " with an empty default")
        if "docker.sock" in block:
            errors.append("tenant-agent Matrix profile must not mount the Docker socket")
        for dependency, condition in (("server", "service_healthy"), ("synapse", "service_healthy"), ("agent-state-init", "service_completed_successfully")):
            if agent.depends_on_conditions.get(dependency) != condition:
                errors.append("tenant-agent must wait for " + dependency)

    # 3. Migration isolation: migrate uses Dockerfile.migrator with restart: "no"
    #    and server depends_on migrate with condition: service_completed_successfully
    migrate_svc = services.get("migrate")
    if migrate_svc is not None:
        block = "\n".join(migrate_svc.raw_lines)
        if "python manage.py bootstrap_community_workspace --settings config.settings.deploy" not in block:
            errors.append("service 'migrate' must bootstrap the canonical Community workspace")
        if 'if [ -n "$$KODERA_DEFAULT_COMMUNITY_ORG_SLUG" ]; then' not in block:
            errors.append("service 'migrate' must guard Community bootstrap with the configured slug")
        for key in COMMUNITY_KEYS:
            if migrate_svc.environment.get(key) != "${" + key + ":-}":
                errors.append(f"service 'migrate' must consume {key}")
        if "${KODERA_AUTH_TRUST:?" not in migrate_svc.environment.get("KODERA_AUTH_TRUST", ""):
            errors.append("service 'migrate' must require public trust for Community bootstrap")
        if migrate_svc.dockerfile != "Dockerfile.migrator":
            errors.append(
                f"service 'migrate' must build from 'Dockerfile.migrator' (got '{migrate_svc.dockerfile}')"
            )
        if migrate_svc.restart != '"no"':
            errors.append(
                f"service 'migrate' must set restart: \"no\" (got '{migrate_svc.restart}')"
            )

    server_svc = services.get("server")
    if server_svc is not None:
        for key in COMMUNITY_KEYS[:2]:
            if server_svc.environment.get(key) != "${" + key + ":-}":
                errors.append(f"service 'server' must consume {key}")
        migrate_cond = server_svc.depends_on_conditions.get("migrate")
        if migrate_cond != "service_completed_successfully":
            errors.append(
                "service 'server' must depend on 'migrate' with condition 'service_completed_successfully'"
            )

        # 4. Community mode invariants on server
        if server_svc.environment.get("KODERA_EDITION") != "community":
            errors.append("service 'server' must set KODERA_EDITION to 'community'")
        if server_svc.environment.get("KODERA_BILLING_ENABLED") != '"false"':
            errors.append('service \'server\' must set KODERA_BILLING_ENABLED to \'"false"\'')

    native = services.get("yjs-collab")
    if native is not None:
        expected = {
            "DATABASE_URL": "postgresql://kodera_collab:${KODERA_COLLAB_DATABASE_PASSWORD:?Set the isolated collaboration database password}@db:5432/${POSTGRES_DB:-kodera_server}",
            "KODERA_COLLAB_TICKET_KEY": "${KODERA_COLLAB_TICKET_KEY:?Set the application collaboration key}",
            "KODERA_COLLAB_ALLOWED_ORIGINS": "https://${KODERA_DOMAIN:-chat.example.org}",
        }
        if native.environment != expected:
            errors.append("yjs-collab must hold only its reviewed database and application settings")
        if native.dockerfile != "Dockerfile" or "context: ../../apps/server/yjs_collab" not in "\n".join(native.raw_lines):
            errors.append("yjs-collab must build its reviewed isolated native runtime")
        if native.depends_on_conditions.get("migrate") != "service_completed_successfully":
            errors.append("yjs-collab must wait for completed migrations")
        if section_entries(native, "volumes"):
            errors.append("yjs-collab must not mount files or credential directories")
    migrator = services.get("migrate")
    if migrator is not None:
        if migrator.environment.get("KODERA_API_DATABASE_URL") != "postgresql://kodera_api:${KODERA_API_DATABASE_PASSWORD:?Set the isolated API database password}@db:5432/${POSTGRES_DB:-kodera_server}" or "python manage.py configure_api_role --settings config.settings.deploy &&" not in "\n".join(migrator.raw_lines):
            errors.append("migrate must provision the isolated API login")
        if migrator.environment.get("KODERA_COLLAB_DATABASE_URL") != "postgresql://kodera_collab:${KODERA_COLLAB_DATABASE_PASSWORD:?Set the isolated collaboration database password}@db:5432/${POSTGRES_DB:-kodera_server}" or "python manage.py configure_collab_role --settings config.settings.deploy &&" not in "\n".join(migrator.raw_lines):
            errors.append("migrate must provision the isolated collaboration login")
    if server_svc is not None:
        if server_svc.environment.get("DATABASE_URL") != "postgresql://kodera_api:${KODERA_API_DATABASE_PASSWORD:?Set the isolated API database password}@db:5432/${POSTGRES_DB:-kodera_server}":
            errors.append("server must use the isolated API database login")
        if "urllib.request.urlopen('http://127.0.0.1:8000/health/ready')" not in "\n".join(server_svc.raw_lines):
            errors.append("server healthcheck must verify database readiness")
        expected = {
            "KODERA_COLLAB_TICKET_KEY": "${KODERA_COLLAB_TICKET_KEY:?Set the application collaboration key}",
            "KODERA_COLLAB_ENGINE_URL": "http://yjs-collab:8098/internal/transform",
            "KODERA_COLLAB_PUBLIC_URL": "wss://${KODERA_DOMAIN:-chat.example.org}/documents/collab",
        }
        for name, value in expected.items():
            if server_svc.environment.get(name) != value:
                errors.append("server must set reviewed collaboration setting " + name)
        if server_svc.depends_on_conditions.get("yjs-collab") != "service_healthy":
            errors.append("server must wait for healthy yjs-collab")

    if migrate_svc is not None:
        if migrate_svc.environment.get("KODERA_BILLING_ENABLED") != '"false"':
            errors.append('service \'migrate\' must set KODERA_BILLING_ENABLED to \'"false"\'')
    expected_allowed_hosts_default = "${DJANGO_ALLOWED_HOSTS:-${KODERA_DOMAIN:-chat.example.org},127.0.0.1,server}"
    for core_svc_name in ("server", "migrate"):
        svc = services.get(core_svc_name)
        if svc is not None and svc.environment.get("DJANGO_ALLOWED_HOSTS") != expected_allowed_hosts_default:
            errors.append(
                f"service '{core_svc_name}' must admit internal host 'server' in DJANGO_ALLOWED_HOSTS fallback for tenant-agent polling"
            )

    # 4b. Every pulled image is pinned by digest; every service has a memory limit.
    for svc in services.values():
        if svc.dockerfile is None and svc.image is None:
            errors.append(f"service '{svc.name}' has neither an image nor a build")
        if svc.image is not None and not PINNED_IMAGE_RE.match(svc.image):
            errors.append(
                f"service '{svc.name}' image must be pinned as name:tag@sha256:<digest> (got '{svc.image}')"
            )
        if svc.mem_limit is None or not MEM_LIMIT_RE.match(svc.mem_limit):
            errors.append(f"service '{svc.name}' must set mem_limit (got '{svc.mem_limit}')")

    # 4c. Sign-in: the stack runs no identity provider. The server trusts the issuers of
    #     KODERA_AUTH_TRUST and the web client signs in at KODERA_OIDC_PROVIDER_ORIGIN.
    if server_svc is not None and "${KODERA_AUTH_TRUST:?" not in server_svc.environment.get(
        "KODERA_AUTH_TRUST", ""
    ):
        errors.append("service 'server' must require KODERA_AUTH_TRUST (${KODERA_AUTH_TRUST:?...})")
    web_svc = services.get("web")
    if web_svc is not None:
        web_block = "\n".join(web_svc.raw_lines)
        if "VITE_KEYCLOAK_URL: ${KODERA_OIDC_PROVIDER_ORIGIN:?" not in web_block:
            errors.append("service 'web' must build VITE_KEYCLOAK_URL from KODERA_OIDC_PROVIDER_ORIGIN")
        if "VITE_MATRIX_DOMAIN: ${KODERA_MATRIX_DOMAIN:?" not in web_block:
            errors.append("service 'web' must build VITE_MATRIX_DOMAIN from the tenant base domain")
        if not re.search(
            r'"--provider-origin"\n\s*- "\$\{KODERA_OIDC_PROVIDER_ORIGIN:\?', web_block
        ):
            errors.append("service 'web' must pass --provider-origin from KODERA_OIDC_PROVIDER_ORIGIN")
        if web_svc.environment.get("KODERA_ATTACHMENT_BASE") != "${KODERA_ATTACHMENT_BASE:-}":
            errors.append("service 'web' must pass through optional KODERA_ATTACHMENT_BASE")
        if WEB_ATTACHMENT_ENTRYPOINT_LINE not in [line.strip()[2:] for line in web_svc.raw_lines if line.strip().startswith("- ")]:
            errors.append("service 'web' must forward optional KODERA_ATTACHMENT_BASE as --attachment-base")

    # The module is installed exclusively from the local, read-only tree on every start.
    synapse = services.get("synapse")
    if synapse is not None:
        for key in (*COMMUNITY_KEYS[:2], SYNAPSE_OIDC_ENV_NAME):
            if synapse.environment.get(key) != "${" + key + ":-}":
                errors.append("service 'synapse' must consume " + key)
        block = "\n".join(synapse.raw_lines)
        for guard in (
            "../../packages/synapse-policy:/opt/kodera-policy:ro",
            "python -m pip install --no-index --no-deps --no-build-isolation --target /tmp/kodera-policy /tmp/kodera-policy-src",
            "PYTHONPATH: /tmp/kodera-policy",
            "./configure_synapse.py:/opt/community/configure_synapse.py:ro",
            "python /opt/community/configure_synapse.py /data/homeserver.yaml",
        ):
            if guard not in block:
                errors.append("service 'synapse' missing room-policy guard: " + guard)

        # Synapse runs on its own PostgreSQL, never on SQLite and never on the server's database.
        if synapse.depends_on_conditions.get("synapse-db") != "service_healthy":
            errors.append("Synapse must run on PostgreSQL: service 'synapse' must wait for a healthy 'synapse-db'")
        if not synapse.environment.get("PGPASSWORD", "").startswith("${" + SYNAPSE_DB_ENV_NAME + ":?"):
            errors.append(f"Synapse must run on PostgreSQL: service 'synapse' must read PGPASSWORD from {SYNAPSE_DB_ENV_NAME}")
        if "DATABASE_URL" in block or "${POSTGRES_PASSWORD" in block:
            errors.append("Synapse must run on PostgreSQL: service 'synapse' must not hold the server's database credential")
        if synapse.environment.get(FEDERATION_ENV_NAME) != "${" + FEDERATION_ENV_NAME + ":-}":
            errors.append(f"federation must be closed by default: service 'synapse' must consume {FEDERATION_ENV_NAME} with an empty default")
        if synapse.environment.get(SYNAPSE_OIDC_ISSUER_ENV_NAME) != "${" + SYNAPSE_OIDC_ISSUER_ENV_NAME + ":-}":
            errors.append("service 'synapse' must consume " + SYNAPSE_OIDC_ISSUER_ENV_NAME)
    synapse_db = services.get("synapse-db")
    if synapse_db is not None:
        if not (synapse_db.image or "").startswith("postgres:"):
            errors.append("Synapse must run on PostgreSQL: service 'synapse-db' must be a postgres image")
        if not synapse_db.environment.get("POSTGRES_PASSWORD", "").startswith("${" + SYNAPSE_DB_ENV_NAME + ":?"):
            errors.append(f"Synapse must run on PostgreSQL: service 'synapse-db' must require {SYNAPSE_DB_ENV_NAME}")
        initdb = synapse_db.environment.get("POSTGRES_INITDB_ARGS", "")
        if "--lc-collate=C" not in initdb or "--lc-ctype=C" not in initdb:
            errors.append("Synapse must run on PostgreSQL: service 'synapse-db' must initialise the C collation Synapse requires")
    errors.extend(compose_structure_errors(compose_text))
    if "8448" in compose_text:
        errors.append("federation must be closed by default: docker-compose.yml must not publish the federation port 8448")

    # 5. Healthcheck coverage on db, valkey, server, synapse and its database
    for hc_service_name in HEALTHCHECK_REQUIRED_SERVICES:
        svc = services.get(hc_service_name)
        if svc is not None and (not svc.has_healthcheck or not svc.healthcheck_test):
            errors.append(f"service '{hc_service_name}' must define a healthcheck block")

    # 6. Public config parity with SelfHostDeploymentPlan on caddy + Caddyfile
    caddy_svc = services.get("caddy")
    if caddy_svc is not None:
        if section_entries(caddy_svc, "ports") != ['- "0.0.0.0:80:80"', '- "0.0.0.0:443:443"', '- "0.0.0.0:443:443/udp"']:
            errors.append("Caddy published ports must bind explicitly to IPv4 to preserve per-client address buckets")
        for pub_key in ("KODERA_DOMAIN", "KODERA_ACME_EMAIL"):
            if pub_key not in caddy_svc.environment or pub_key not in caddy_svc.environment[pub_key]:
                errors.append(f"service 'caddy' must consume public config key '{pub_key}'")

    if "{$KODERA_DOMAIN}" not in caddyfile_text:
        errors.append("Caddyfile must reference '{$KODERA_DOMAIN}'")
    if "{$KODERA_ACME_EMAIL}" not in caddyfile_text:
        errors.append("Caddyfile must reference '{$KODERA_ACME_EMAIL}'")
    if "reverse_proxy room-access:8095" not in caddyfile_text:
        errors.append("Caddyfile must proxy room-access token endpoint to 'room-access:8095'")
    if "reverse_proxy api-admission:8080" not in caddyfile_text:
        errors.append("Caddyfile must proxy API routes to 'api-admission:8080'")
    errors.extend(check_caddy_routes(caddyfile_text))

    # 7. Both topologies run from this file. Nothing may wait for the web client, which the split
    #    topology does not start, and Synapse learns which Compose files actually run.
    if caddy_svc is not None and "web" in caddy_svc.depends_on_conditions:
        errors.append("service 'caddy' must not wait for 'web': the split topology does not start the web client")
    if synapse is not None:
        if synapse.environment.get(TOPOLOGY_ENV_NAME) != "${" + TOPOLOGY_ENV_NAME + ":-single}":
            errors.append(f"service 'synapse' must consume {TOPOLOGY_ENV_NAME} with the default 'single'")
        if synapse.environment.get(COMPOSE_TOPOLOGY_ENV_NAME) != "single":
            errors.append(f"service 'synapse' must set {COMPOSE_TOPOLOGY_ENV_NAME}: single, which only docker-compose.split.yml changes")
    if env_map.get(TOPOLOGY_ENV_NAME) != "single":
        errors.append(f".env.example must default {TOPOLOGY_ENV_NAME} to 'single'")
    livekit = services.get("livekit")
    if livekit is not None and section_entries(livekit, "ports") != list(LIVEKIT_PUBLISHED_PORTS):
        errors.append(
            "service 'livekit' must publish exactly the media ports of livekit.yaml: "
            + ", ".join(entry[2:].strip('"') for entry in LIVEKIT_PUBLISHED_PORTS)
        )

    return errors


# What docker-compose.split.yml may change, per service and key: the Caddyfile Caddy reads and the
# base domain it names, the web client left unstarted, the console origin the API admits, the
# signalling origin room-access hands out, and the topology Synapse is told it runs in.
SPLIT_WEB_PROFILE = "profiles: [single-origin-web]"
SPLIT_OVERRIDE_KEYS: dict[str, frozenset[str]] = {
    "caddy": frozenset({"volumes", "environment"}),
    "web": frozenset({"profiles"}),
    "server": frozenset({"environment"}),
    "yjs-collab": frozenset({"environment"}),
    "room-access": frozenset({"environment"}),
    "synapse": frozenset({"environment"}),
}
SPLIT_OVERRIDE_ENVIRONMENT: dict[str, dict[str, str]] = {
    "caddy": {
        "KODERA_MATRIX_DOMAIN": "${KODERA_MATRIX_DOMAIN:?Set KODERA_MATRIX_DOMAIN to the tenant base domain}",
        "KODERA_APP_ORIGIN": "${KODERA_APP_ORIGIN:-}",
    },
    "server": {
        # Compose :- uses the Community host when the override is unset OR empty.
        "KODERA_COMMUNITY_ORIGIN": "${KODERA_COMMUNITY_ORIGIN:-https://${KODERA_DOMAIN}}",
        "KODERA_APP_ORIGIN": "${KODERA_APP_ORIGIN:-}",
        "KODERA_CONSOLE_ORIGINS": SPLIT_CONSOLE_ORIGINS_EXPRESSION,
        "KODERA_COLLAB_PUBLIC_URL": "wss://api.${KODERA_MATRIX_DOMAIN:?Set KODERA_MATRIX_DOMAIN to the tenant base domain}/documents/collab",
    },
    "yjs-collab": {"KODERA_COLLAB_ALLOWED_ORIGINS": SPLIT_CONSOLE_ORIGINS_EXPRESSION},
    "room-access": {
        "LIVEKIT_WS_URL": "wss://livekit.${KODERA_DOMAIN:?Set KODERA_DOMAIN to the web client host}",
        "ROOM_ACCESS_ALLOWED_ORIGINS": SPLIT_CONSOLE_ORIGINS_EXPRESSION,
    },
    "synapse": {COMPOSE_TOPOLOGY_ENV_NAME: "split", "KODERA_APP_ORIGIN": "${KODERA_APP_ORIGIN:-}"},
}
SPLIT_CADDY_MOUNT = "- ./Caddyfile.split:/etc/caddy/Caddyfile:ro"


def check_split_topology(override_text: str, split_caddyfile_text: str, env_text: str) -> list[str]:
    """docker-compose.split.yml and Caddyfile.split: the split topology changes only what it must."""
    errors = compose_structure_errors(override_text, "docker-compose.split.yml")
    env_map, _ = parse_env_example(env_text)
    for var in sorted(set(COMPOSE_VAR_RE.findall(override_text))):
        if var not in env_map:
            errors.append(f"missing variable in .env.example: {var} (docker-compose.split.yml)")
    for name, default in COMPOSE_DEFAULT_RE.findall(override_text):
        if default and (name, default) != ("KODERA_MEDIA_SECRETS_SOURCE", "media_secrets") and (SECRET_SHAPED_NAME_RE.search(name) or looks_like_secret(default)):
            errors.append(f"secret default in docker-compose.split.yml for {name}")
    services = parse_compose_services(override_text)
    for name, service in services.items():
        allowed = SPLIT_OVERRIDE_KEYS.get(name)
        if allowed is None:
            errors.append(f"docker-compose.split.yml changes an unreviewed service '{name}'")
            continue
        keys = {line.strip().split(":", 1)[0] for line in service.raw_lines if len(line) - len(line.lstrip(" ")) == 4}
        for key in sorted(keys - allowed):
            errors.append(f"docker-compose.split.yml changes an unreviewed key '{key}' of service '{name}'")
        expected = SPLIT_OVERRIDE_ENVIRONMENT.get(name, {})
        for key, value in service.environment.items():
            if key not in expected:
                errors.append(f"docker-compose.split.yml sets an unreviewed variable {key} on service '{name}'")
            elif value != expected[key]:
                errors.append(f"docker-compose.split.yml must set {key} on service '{name}' to {expected[key]}")
        for key in expected:
            if key not in service.environment:
                errors.append(f"docker-compose.split.yml must set {key} on service '{name}'")
    for name in SPLIT_OVERRIDE_KEYS:
        if name not in services:
            errors.append(f"docker-compose.split.yml must change service '{name}'")
    caddy = services.get("caddy")
    if caddy is not None and section_entries(caddy, "volumes") != [SPLIT_CADDY_MOUNT]:
        errors.append("docker-compose.split.yml must mount Caddyfile.split as Caddy's only configuration")
    web = services.get("web")
    if web is not None and [line.strip() for line in web.raw_lines] != [SPLIT_WEB_PROFILE]:
        errors.append(
            "docker-compose.split.yml must leave the web client unstarted "
            f"('{SPLIT_WEB_PROFILE}'): the split topology serves it from its own static origin"
        )
    server = services.get("server")
    if server is not None:
        for forbidden in (*ISOLATED_ROOM_ACCESS_SECRETS, *AGENT_ENV_NAMES, SYNAPSE_OIDC_ENV_NAME, SYNAPSE_DB_ENV_NAME):
            if forbidden in "\n".join(server.raw_lines):
                errors.append(f"ADR-0003 isolation violation: forbidden secret '{forbidden}' in service 'server' (docker-compose.split.yml)")
    errors.extend(check_split_caddy_routes(split_caddyfile_text))
    return list(dict.fromkeys(errors))


CLIENT_ADDRESS_OVERRIDE = "header_up X-Forwarded-For {remote_host}"
STRIPPED_CLIENT_HEADERS = ("header_up -X-Real-IP", "header_up -Forwarded")
PUBLISHING_SERVICES = frozenset({"caddy", "livekit"})

# The Compose file is read without a YAML library (this script runs with the system Python, on
# CI and on an operator's host), so it is held to the one shape the reader understands: block
# mappings, two-space indentation, reviewed keys. Anything else is refused, never skipped.
REVIEWED_TOP_LEVEL_KEYS = frozenset({"services", "volumes", "networks"})
REVIEWED_SERVICE_KEYS = frozenset({
    "mem_limit", "image", "build", "restart", "ports", "environment", "volumes", "depends_on",
    "healthcheck", "command", "entrypoint", "profiles", "user", "networks",
})
BLOCK_ONLY_SERVICE_KEYS = frozenset({"build", "environment", "volumes", "depends_on", "healthcheck", "ports", "networks"})
REVIEWED_BIND_MOUNTS = frozenset({
    "proximity_socket:/run/proximity:ro",
    "media_socket:/run/kodera-media:ro",
    "./Caddyfile:/etc/caddy/Caddyfile:ro",
    "./Caddyfile.split:/etc/caddy/Caddyfile:ro",
    "./livekit.yaml:/etc/livekit.yaml:ro",
    "./configure_synapse.py:/opt/community/configure_synapse.py:ro",
    "../../packages/synapse-policy:/opt/kodera-policy:ro",
})
REVIEWED_BUILD_LINES = frozenset({
    "context: ../../apps/server", "context: ../../apps/server/yjs_collab", "context: ../..",
    "dockerfile: Dockerfile", "dockerfile: Dockerfile.migrator", "dockerfile: apps/web/Dockerfile",
    "args:",
})
# livekit.yaml holds no credential (the keys arrive in LIVEKIT_KEYS) and opens no room on demand.
# It is a static file, so the gate holds its reviewed text and compares byte for byte: a setting
# cannot move under another parent, change indentation, repeat or gain a neighbour unseen.
# Changing the file means changing this text in the same commit.
REVIEWED_LIVEKIT_YAML = """\
port: 7880
rtc:
  tcp_port: 7881
  port_range_start: 50000
  port_range_end: 50200
  use_external_ip: true
room:
  auto_create: false
  empty_timeout: 30
logging:
  level: info
"""
YAML_INDIRECTION_RE = re.compile(r"(?:^|[\s\[{,])[&*][A-Za-z_][\w.-]*(?=$|[\s,\]}])|(?:^|[\s{,-])[\"']?<<[\"']?\s*:")
YAML_BLOCK_SCALAR_RE = re.compile(r"(?::|-)\s*[|>][+-]?\d?$")


def compose_structure_errors(compose_text: str, file_name: str = "docker-compose.yml") -> list[str]:
    """Refuse every Compose construct the line reader cannot follow, and every service key that
    was not reviewed. A host port or host networking is judged on the key, whatever its quoting
    or form; anchors, aliases and merge keys are refused outright."""
    errors: list[str] = []
    top: str | None = None
    service: str | None = None
    section: str | None = None
    awaiting_first_key = False
    seen_services: set[str] = set()
    scalar_indent: int | None = None

    def where(number: int) -> str:
        return f"{file_name} line {number}"

    for number, raw in enumerate(compose_text.splitlines(), start=1):
        leading = raw[: len(raw) - len(raw.lstrip())]
        if scalar_indent is not None:
            if not raw.strip() or len(leading) > scalar_indent:
                continue
            scalar_indent = None
        code = raw.split("#", 1)[0].rstrip()
        if not code.strip():
            continue
        if "\t" in leading:
            errors.append(f"{where(number)}: tab indentation is refused")
            continue
        indent = len(leading)
        stripped = code.strip()
        if YAML_INDIRECTION_RE.search(stripped):
            errors.append(f"{where(number)}: YAML anchors, aliases and merge keys are refused: the gate cannot follow them")
        if indent % 2:
            errors.append(f"{where(number)}: indentation must be a multiple of two spaces")
            continue
        if YAML_BLOCK_SCALAR_RE.search(stripped):
            scalar_indent = indent
        if indent == 0:
            key = stripped[:-1].strip("\"'") if stripped.endswith(":") else stripped
            allowed_top = REVIEWED_TOP_LEVEL_KEYS if file_name == "docker-compose.yml" else frozenset({"services", "volumes"})
            if not stripped.endswith(":") or key not in allowed_top:
                errors.append(f"{where(number)}: unreviewed top-level key '{key.split(':', 1)[0]}'")
                top = None
            else:
                top = key
            service = section = None
            continue
        if top == "volumes":
            if indent != 2 or not re.fullmatch(r"[a-z][a-z0-9_]*:", stripped):
                errors.append(f"{where(number)}: a named volume is declared as 'name:' and nothing else")
            continue
        if top == "networks":
            allowed_network_lines = {
                (2, "default:"),
                (2, "edge:"),
                (2, "api_ingress:"),
                (4, "driver: bridge"),
                (4, "ipam:"),
                (6, "config:"),
                (8, f"- subnet: {API_INGRESS_SUBNET_EXPRESSION}"),
            }
            if (indent, stripped) not in allowed_network_lines:
                errors.append(f"{where(number)}: unreviewed network declaration in {file_name}")
            continue
        if top != "services":
            continue
        if indent == 2:
            found = re.fullmatch(r"([a-z0-9][a-z0-9-]*):", stripped)
            section = None
            if not found:
                errors.append(f"{where(number)}: unsupported service definition: a service is declared as 'name:' with its keys below")
                service = None
                continue
            service = found.group(1)
            if service in seen_services:
                errors.append(f"{where(number)}: service '{service}' is defined twice")
            seen_services.add(service)
            awaiting_first_key = True
            continue
        if service is None:
            continue
        if awaiting_first_key and indent != 4:
            errors.append(f"{where(number)}: service '{service}' must indent its keys by four spaces")
        awaiting_first_key = False
        if indent == 4:
            found = re.fullmatch(r"""(["']?)([A-Za-z_][A-Za-z0-9_.-]*)\1\s*:(?:\s+(.*))?""", stripped)
            if not found:
                errors.append(f"{where(number)}: unreadable key in service '{service}'")
                section = None
                continue
            key, value = found.group(2), found.group(3) or ""
            section = key
            if key == "network_mode":
                errors.append(f"service '{service}' must not publish a port: network_mode is refused, every service stays on the stack's own network")
            elif key not in REVIEWED_SERVICE_KEYS and not (
                (service in {"proximity-socket-init", "media-socket-init", "media-storage-worker"} and key in {"read_only", "cap_drop", "cap_add", "security_opt"})
                or (service == "api-admission" and key in {"read_only", "cap_drop", "security_opt"})
            ):
                errors.append(f"service '{service}' uses an unreviewed key '{key}'")
            elif key == "ports" and service not in PUBLISHING_SERVICES:
                errors.append(
                    f"service '{service}' must not publish a port: it is reached through Caddy only"
                    + (", and its listener believes the address Caddy forwards" if service == "synapse" else "")
                )
            if value.startswith("{") or (key in BLOCK_ONLY_SERVICE_KEYS and value and not (key == "ports" and service not in PUBLISHING_SERVICES)):
                errors.append(f"service '{service}' must write '{key}' in block form, one entry per line")
            continue
        if indent == 6 and section == "build":
            if stripped not in REVIEWED_BUILD_LINES:
                errors.append(f"service '{service}' builds from an unreviewed context or Dockerfile")
        elif indent == 6 and section == "environment":
            if not re.fullmatch(r"[A-Z][A-Z0-9_]*:(?:\s.*)?", stripped):
                errors.append(f"{where(number)}: service '{service}' environment must be a mapping of NAME: value")
        elif indent == 6 and section == "volumes":
            found = re.fullmatch(r"- (\S+)", stripped)
            if not found:
                errors.append(f"{where(number)}: service '{service}' volumes must be short 'source:target' entries")
            elif not re.fullmatch(r"[a-z][a-z0-9_]*:/[A-Za-z0-9._/-]+", found.group(1)) and found.group(1) not in REVIEWED_BIND_MOUNTS and (service, found.group(1)) not in REVIEWED_MEDIA_MOUNTS:
                errors.append(f"service '{service}' has an unreviewed bind mount (only the reviewed read-only mounts are admitted)")
        elif indent == 6 and section == "ports":
            if not re.fullmatch(r"""- ["']?(?:0\.0\.0\.0:)?[0-9][0-9:/a-z-]*["']?""", stripped):
                errors.append(f"{where(number)}: service '{service}' ports must be short 'host:container' entries")
        elif indent == 6 and section == "networks":
            if stripped not in {"default:", "edge:", "api_ingress:"}:
                errors.append(f"{where(number)}: service '{service}' joins an unreviewed network")
        elif indent == 8 and section == "networks":
            if not (
                (service == "caddy" and stripped == f"ipv4_address: {CADDY_API_ADDRESS_EXPRESSION}")
                or (service == "server" and stripped == f"ipv4_address: {SERVER_API_ADDRESS_EXPRESSION}")
                or (service == "api-admission" and stripped == f"ipv4_address: {ADMISSION_API_ADDRESS_EXPRESSION}")
            ):
                errors.append(f"{where(number)}: service '{service}' has an unreviewed network option")
    return errors


def check_livekit_config(livekit_text: str) -> list[str]:
    """livekit.yaml is exactly its reviewed text. Any difference is refused, and named by the
    first line that differs: the setting found there and the one the reviewed file holds."""
    if livekit_text == REVIEWED_LIVEKIT_YAML:
        return []

    def setting(line: str | None) -> str:
        if line is None:
            return "nothing"
        return "'" + line.split(":", 1)[0].strip() + "' indented by " + str(len(line) - len(line.lstrip(" ")))

    found, reviewed = livekit_text.split("\n"), REVIEWED_LIVEKIT_YAML.split("\n")
    for number in range(max(len(found), len(reviewed))):
        here = found[number] if number < len(found) else None
        there = reviewed[number] if number < len(reviewed) else None
        if here != there:
            return [
                f"livekit.yaml differs from its reviewed text at line {number + 1}: "
                f"found {setting(here)}, the reviewed file holds {setting(there)}"
                + (" (same setting, another value or spacing)" if here is not None and there is not None and setting(here) == setting(there) else "")
            ]
    return ["livekit.yaml differs from its reviewed text"]


@dataclass
class CaddyBlock:
    header: str
    lines: list[str] = field(default_factory=list)
    blocks: list["CaddyBlock"] = field(default_factory=list)


def parse_caddyfile(caddyfile_text: str) -> tuple[CaddyBlock, list[str]]:
    """The Caddyfile as nested blocks: a line ending in `{` opens one, a lone `}` closes it."""
    root = CaddyBlock(header="")
    stack = [root]
    errors: list[str] = []
    for raw in caddyfile_text.splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        if line == "}":
            if len(stack) == 1:
                errors.append("Caddyfile closes a block that was never opened")
            else:
                stack.pop()
            continue
        if line.endswith("{"):
            block = CaddyBlock(header=line[:-1].strip())
            stack[-1].blocks.append(block)
            stack.append(block)
        else:
            stack[-1].lines.append(line)
    if len(stack) != 1:
        errors.append("Caddyfile leaves a block open")
    return root, errors


REVIEWED_CADDY_GLOBAL_OPTIONS = ("email {$KODERA_ACME_EMAIL}",)
REVIEWED_CADDY_SNIPPETS = {"client_address": (CLIENT_ADDRESS_OVERRIDE, *STRIPPED_CLIENT_HEADERS)}
REVIEWED_CADDY_SITE = "{$KODERA_DOMAIN}"
REVIEWED_CADDY_SITE_LINES = frozenset({"encode zstd gzip"})
PERMISSIONS_POLICY_VALUE = (
    "accelerometer=(), autoplay=(self), browsing-topics=(), camera=(self), display-capture=(self), "
    "encrypted-media=(), fullscreen=(self), geolocation=(), gyroscope=(), magnetometer=(), "
    "microphone=(self), midi=(), payment=(), picture-in-picture=(self), "
    "publickey-credentials-get=(self), screen-wake-lock=(self), serial=(), "
    "speaker-selection=(self), usb=(), xr-spatial-tracking=()"
)
REVIEWED_CADDY_RESPONSE_HEADERS = (
    'Strict-Transport-Security "max-age=63072000; includeSubDomains; preload"',
    "-Server",
    "defer",
)
REVIEWED_CADDY_CONDITIONAL_HEADERS = (
    'header ?X-Content-Type-Options "nosniff"',
    'header ?X-Frame-Options "DENY"',
    'header ?Referrer-Policy "strict-origin-when-cross-origin"',
    f'header ?Permissions-Policy "{PERMISSIONS_POLICY_VALUE}"',
)
REVIEWED_SCOPE_LINES = (
    "uri /_synapse/client/kodera/v1/request_scope",
    "header_up X-Original-URI {uri}",
    "header_up X-Original-Method {method}",
    "import client_address",
)
REVIEWED_CADDY_REWRITES = {"rewrite * /token": "room-access:8095"}
SINGLE_CADDY_SITES: dict[str, frozenset[str]] = {REVIEWED_CADDY_SITE: frozenset(ALLOWED_PUBLIC_ROUTES)}
# Split topology (README.md, "Topologies"): the web client is served from its own static origin,
# https://{$KODERA_DOMAIN}, and the stack publishes one origin per backend. Each upstream belongs to
# exactly one of them, so the Core API is never reachable on the Matrix origin and so on.
SPLIT_API_SITE = "api.{$KODERA_MATRIX_DOMAIN}"
SPLIT_MATRIX_SITE = "matrix.{$KODERA_DOMAIN}"
SPLIT_LIVEKIT_SITE = "livekit.{$KODERA_DOMAIN}"
SPLIT_CADDY_SITES: dict[str, frozenset[str]] = {
    SPLIT_API_SITE: frozenset({"api-admission:8080", "yjs-collab:8098"}),
    SPLIT_MATRIX_SITE: frozenset({"synapse:8008", "room-access:8095"}),
    SPLIT_LIVEKIT_SITE: frozenset({"livekit:7880"}),
}
# The single topology returns its fixed web origin. Split matches the complete Origin value
# before returning it, including on denials from the Matrix scope check.
SINGLE_SYNAPSE_CORS = 'header_down Access-Control-Allow-Origin "https://{$KODERA_DOMAIN}"'
SPLIT_STRIP_CORS = "header_down -Access-Control-Allow-Origin"
SPLIT_SCOPE_LINES = (*REVIEWED_SCOPE_LINES, SPLIT_STRIP_CORS)
SPLIT_CORS_LINES = (
    "@web_origin vars {http.request.header.Origin} https://{$KODERA_DOMAIN} {$KODERA_APP_ORIGIN}",
    "header @web_origin Access-Control-Allow-Origin {http.request.header.Origin}",
    "header +Vary Origin",
)
SYNAPSE_STRIP_SERVER = "header_down -Server"
SYNAPSE_STRIP_EXPOSED_SERVER = (
    'header_down Access-Control-Expose-Headers "(?i)(?:,\\s*server(\\s*,|$)|^\\s*server\\s*,\\s*|^\\s*server\\s*$)" "$1"'
)
SINGLE_PROXY_OPTIONS: dict[tuple[str, str], tuple[str, ...]] = {
    (REVIEWED_CADDY_SITE, "api-admission:8080"): (),
    (REVIEWED_CADDY_SITE, "synapse:8008"): (
        SINGLE_SYNAPSE_CORS,
        SYNAPSE_STRIP_SERVER,
        SYNAPSE_STRIP_EXPOSED_SERVER,
    ),
}
SPLIT_PROXY_OPTIONS: dict[tuple[str, str], tuple[str, ...]] = {
    (SPLIT_API_SITE, "api-admission:8080"): (),
    (SPLIT_MATRIX_SITE, "synapse:8008"): (
        SPLIT_STRIP_CORS,
        SYNAPSE_STRIP_SERVER,
        SYNAPSE_STRIP_EXPOSED_SERVER,
    ),
}


ANDROID_CALLBACK_HEADERS = (
    'header @android_callback >Referrer-Policy "no-referrer"',
    'header @android_callback >Cache-Control "no-store"',
)


def _directive(line: str) -> str:
    """The first word of a line: errors name the directive, never the rest of the line."""
    return line.split()[0] if line.split() else ""


def check_caddy_routes(caddyfile_text: str) -> list[str]:
    """The single-origin Caddyfile: one site block, the web client as its catch-all."""
    return _check_caddy(
        caddyfile_text,
        label="Caddyfile",
        site_upstreams=SINGLE_CADDY_SITES,
        catch_all=CATCH_ALL_UPSTREAM,
        proxy_options=SINGLE_PROXY_OPTIONS,
    )


def check_split_caddy_routes(caddyfile_text: str) -> list[str]:
    """The split-origin Caddyfile: one site block per public backend origin, no web client, and
    an explicit `respond 404` for everything a site does not route (README.md, "Topologies")."""
    return _check_caddy(caddyfile_text, label="Caddyfile.split", site_upstreams=SPLIT_CADDY_SITES, catch_all=None,
                        proxy_options=SPLIT_PROXY_OPTIONS)


def _check_caddy(
    caddyfile_text: str,
    *,
    label: str,
    site_upstreams: dict[str, frozenset[str]],
    catch_all: str | None,
    proxy_options: dict[tuple[str, str], tuple[str, ...]] | None = None,
) -> list[str]:
    """Hold a Caddyfile to its reviewed shape, and refuse everything else by name.

    One global options block, the `client_address` snippet, and exactly the reviewed site blocks.
    In each, every `handle` uses a named path matcher of that same block, and proxies one
    upstream reviewed for that site with X-Forwarded-For overwritten by the peer address. A
    handle without a matcher proxies to `catch_all`, or, when there is none, answers 404. The
    agent API and Matrix federation, key and admin routes are refused; so are `trusted_proxies`,
    an `import` of anything but a snippet of this file, and any directive that was not reviewed:
    the gate does not skip what it does not understand.
    """
    root, errors = parse_caddyfile(caddyfile_text)
    code = "\n".join(line for line in caddyfile_text.splitlines() if not line.strip().startswith("#"))
    if "trusted_proxies" in code:
        errors.append(
            f"{label} must not declare trusted_proxies: no proxy sits in front of Caddy, "
            "so a forwarded client address is never believed"
        )
    snippets = {
        block.header[1:-1]: block
        for block in root.blocks
        if block.header.startswith("(") and block.header.endswith(")")
    }

    def refuse_import(line: str) -> None:
        argument = line.split(None, 1)[1] if len(line.split(None, 1)) > 1 else ""
        errors.append(
            f"{label} import '{argument}' is not a snippet defined in this file: "
            "directives pulled from another file are never checked"
        )

    def walk(block: CaddyBlock) -> list[CaddyBlock]:
        return [block] + [found for child in block.blocks for found in walk(child)]

    for block in walk(root):
        for line in block.lines:
            if _directive(line) == "import" and line.split()[1:] not in ([name] for name in snippets):
                refuse_import(line)

    for line in root.lines:
        errors.append(f"{label} has an unreviewed directive outside every block: '{_directive(line)}'")
    if sum(block.header == "" for block in root.blocks) != 1:
        errors.append(f"{label} must set reviewed request timeouts in global options")
    sites: list[CaddyBlock] = []
    for position, block in enumerate(root.blocks):
        if block.header == "":
            if (position != 0 or tuple(block.lines) != REVIEWED_CADDY_GLOBAL_OPTIONS
                or len(block.blocks) != 1 or block.blocks[0].header != "servers"
                or block.blocks[0].lines or len(block.blocks[0].blocks) != 1
                or block.blocks[0].blocks[0].header != "timeouts"
                or block.blocks[0].blocks[0].blocks
                or block.blocks[0].blocks[0].lines != ["read_header 10s", "read_body 300s", "idle 120s"]):
                errors.append(f"{label} global options differ from the reviewed ACME contact and request timeouts")
        elif block.header.startswith("("):
            name = block.header[1:-1] if block.header.endswith(")") else block.header
            if block.blocks or sorted(block.lines) != sorted(REVIEWED_CADDY_SNIPPETS.get(name, ("",))):
                errors.append(f"{label} snippet '{name}' differs from the reviewed one")
        else:
            sites.append(block)
    if [site.header for site in sites] != list(site_upstreams):
        if len(site_upstreams) == 1:
            errors.append(f"{label} must hold exactly one site block, for {next(iter(site_upstreams))} (found {len(sites)})")
        else:
            errors.append(
                f"{label} must hold exactly the site blocks {', '.join(site_upstreams)}, in that order "
                f"(found {', '.join(site.header for site in sites) or 'none'})"
            )
    proxy_options = proxy_options or {}

    proxied = 0
    for site in sites:
        web_host = site.header == REVIEWED_CADDY_SITE
        # Matchers belong to their site block: one block never answers for another.
        matchers: dict[str, list[str]] = {}
        routed_to_upstream: dict[str, set[str]] = {}
        closed_paths: set[str] = set()
        answers_unrouted = False
        conditional_headers: list[str] = []
        header_blocks = 0
        for line in site.lines:
            if line.startswith("@"):
                found = re.fullmatch(r"@([a-z_]+)[ \t]+path[ \t]+(\S.*)", line)
                if not found:
                    errors.append(f"{label} matcher '{_directive(line)}' must be a single-line path matcher")
                elif found.group(1) in matchers:
                    errors.append(f"{label} defines the matcher '@{found.group(1)}' twice in one site block")
                else:
                    matchers[found.group(1)] = found.group(2).split()
            elif _directive(line) == "import":
                errors.append(f"{label} imports a snippet outside a reverse_proxy block, where it was not reviewed")
            elif _directive(line) == "header":
                conditional_headers.append(line)
            elif line not in REVIEWED_CADDY_SITE_LINES:
                errors.append(f"{label} has an unreviewed directive in a site block: '{_directive(line)}'")
        for block in site.blocks:
            if block.header == "header":
                header_blocks += 1
                if block.blocks or tuple(block.lines) != REVIEWED_CADDY_RESPONSE_HEADERS:
                    errors.append(f"{label} response headers differ from the reviewed set")
                continue
            if block.header.startswith("@"):
                errors.append(f"{label} matcher '{_directive(block.header)}' must be a single-line path matcher")
                continue
            handle = re.fullmatch(r"handle(?:[ \t]+@([a-z_]+))?", block.header)
            if not handle:
                errors.append(f"{label} has an unreviewed block in a site block: '{_directive(block.header)}'")
                # Still count what it proxies, so that the route is reported as unreviewed too.
            matcher = handle.group(1) if handle else None
            if handle and matcher is None and block.lines == ["respond 404"] and not block.blocks:
                answers_unrouted = True
            elif (
                handle
                and matcher is not None
                and matcher in matchers
                and block.lines == ["respond 404"]
                and not block.blocks
            ):
                closed_paths.update(matchers[matcher])
            upstreams: list[tuple[str, list[str]]] = []
            split_matrix = site.header == SPLIT_MATRIX_SITE and block.header == "handle @matrix"
            scope_lines = SPLIT_SCOPE_LINES if split_matrix else REVIEWED_SCOPE_LINES
            if split_matrix and tuple(block.lines) != SPLIT_CORS_LINES:
                errors.append(f"{label} must grant Matrix CORS only to an exact web origin and vary by Origin")
            for line in block.lines:
                if split_matrix and line in SPLIT_CORS_LINES:
                    continue
                if _directive(line) == "reverse_proxy":
                    upstreams.extend((upstream, []) for upstream in line.split()[1:])
                elif _directive(line) == "import":
                    errors.append(f"{label} imports a snippet outside a reverse_proxy block, where it was not reviewed")
                elif line not in ("respond 404", *REVIEWED_CADDY_REWRITES):
                    errors.append(f"{label} has an unreviewed directive in a handle: '{_directive(line)}'")
            for child in block.blocks:
                if child.header == "request_body":
                    if child.blocks or child.lines != ["max_size 1MiB"]:
                        errors.append(f"{label} must set the reviewed API body limit: max_size 1MiB")
                    continue
                if child.header == "forward_auth synapse:8008":
                    if child.blocks or tuple(child.lines) != scope_lines:
                        errors.append(f"{label} must retain the exact Matrix request-scope gate")
                    continue
                words = child.header.split()
                if words[:1] != ["reverse_proxy"] or len(words) != 2 or child.blocks:
                    errors.append(f"{label} has an unreviewed block in a handle: '{_directive(child.header)}'")
                    upstreams.extend((upstream, []) for upstream in words[1:] if words[:1] == ["reverse_proxy"])
                    continue
                directives: list[str] = []
                reviewed_options = proxy_options.get((site.header, words[1]), ())
                for line in child.lines:
                    if _directive(line) == "import":
                        name = line.split()[1:]
                        directives.extend(snippets[name[0]].lines if len(name) == 1 and name[0] in snippets else [])
                    elif line in (CLIENT_ADDRESS_OVERRIDE, *STRIPPED_CLIENT_HEADERS) or re.match(r"header_up[ \t]+[+-]?X-Forwarded-For\b", line, re.IGNORECASE):
                        directives.append(line)
                    elif line in reviewed_options:
                        directives.append(line)
                    else:
                        errors.append(f"{label} has an unreviewed reverse_proxy option for '{words[1]}': '{' '.join(line.split()[:2])}'")
                for option in reviewed_options:
                    if option not in directives:
                        errors.append(f"{label} must set the reviewed reverse_proxy option for '{words[1]}': '{option}'")
                upstreams.append((words[1], directives))
            scopes = [child for child in block.blocks if child.header.startswith("forward_auth")]
            if any(upstream == "synapse:8008" for upstream, _ in upstreams):
                if site.header == SPLIT_MATRIX_SITE and not split_matrix:
                    errors.append(f"{label} must route Synapse through the Matrix CORS matcher")
                if len(scopes) != 1 or scopes[0].header != "forward_auth synapse:8008" or tuple(scopes[0].lines) != scope_lines:
                    errors.append(f"{label} must retain the exact Matrix request-scope gate")
            elif scopes:
                errors.append(f"{label} must scope forward_auth to Matrix client traffic")
            body_limits = [child for child in block.blocks if child.header == "request_body"]
            if any(upstream == "api-admission:8080" for upstream, _ in upstreams):
                if len(body_limits) != 1 or body_limits[0].lines != ["max_size 1MiB"] or body_limits[0].blocks:
                    errors.append(f"{label} must set the reviewed API body limit: max_size 1MiB")
            elif body_limits:
                errors.append(f"{label} must scope max_size 1MiB to Django handles only")
            for rewrite, only_for in REVIEWED_CADDY_REWRITES.items():
                if rewrite in block.lines and [upstream for upstream, _ in upstreams] != [only_for]:
                    errors.append(f"{label} rewrites a path in a handle that is not the reviewed one ('{rewrite}' is for {only_for} only)")
            for upstream, directives in upstreams:
                proxied += 1
                forwarded = [line for line in directives if re.match(r"header_up[ \t]+[+-]?X-Forwarded-For\b", line, re.IGNORECASE)]
                if forwarded != [CLIENT_ADDRESS_OVERRIDE]:
                    errors.append(
                        f"{label} must overwrite X-Forwarded-For with the peer address for '{upstream}' "
                        f"(exactly '{CLIENT_ADDRESS_OVERRIDE}'): a client-supplied value must never reach an upstream"
                    )
                for stripped in STRIPPED_CLIENT_HEADERS:
                    if stripped not in directives:
                        errors.append(f"{label} must drop the client-supplied header for '{upstream}': '{stripped}'")
                if handle and matcher is None:
                    if catch_all is None:
                        errors.append(f"{label} catch-all must answer 404, never proxy (got '{upstream}')")
                    elif upstream != catch_all:
                        errors.append(f"{label} catch-all must proxy to '{catch_all}' only (got '{upstream}')")
                    continue
                if upstream not in site_upstreams.get(site.header, frozenset()) and upstream in ALLOWED_PUBLIC_ROUTES:
                    errors.append(f"{label} site '{site.header}' proxies to '{upstream}', which is not reviewed for that site")
                allowed = ALLOWED_PUBLIC_ROUTES.get(upstream)
                if allowed is None:
                    if upstream == "server:8000" and matcher in matchers:
                        for path in matchers[matcher]:
                            if path.startswith("/agent"):
                                errors.append(f"{label} must not expose the agent API to the internet (got '{path}')")
                            elif path == "/staff" or path.startswith("/staff/"):
                                errors.append(f"{label} must not expose the staff plane to the internet (got '{path}')")
                    errors.append(f"{label} proxies '{block.header}' to an unreviewed upstream '{upstream}'")
                    continue
                if matcher not in matchers:
                    errors.append(f"{label} handle '{block.header}' has no path matcher in its own site block")
                    continue
                for path in matchers[matcher]:
                    if path in allowed:
                        routed_to_upstream.setdefault(upstream, set()).add(path)
                        continue
                    if upstream == "api-admission:8080" and path.startswith("/agent"):
                        errors.append(f"{label} must not expose the agent API to the internet (got '{path}')")
                    elif upstream == "api-admission:8080" and (path == "/staff" or path.startswith("/staff/")):
                        errors.append(f"{label} must not expose the staff plane to the internet (got '{path}')")
                    elif upstream == "synapse:8008":
                        errors.append(
                            f"federation must be closed by default: {label} must route only the Matrix client API, "
                            f"never federation, key or admin routes (got '{path}')"
                        )
                    else:
                        errors.append(f"{label} exposes an unreviewed route to '{upstream}': '{path}'")
        expected_headers = (*REVIEWED_CADDY_CONDITIONAL_HEADERS, *ANDROID_CALLBACK_HEADERS) if web_host else REVIEWED_CADDY_CONDITIONAL_HEADERS
        if web_host and matchers.get("android_callback") != ["/espace/callback/android"]:
            errors.append(f"{label} must protect the exact Android callback path")
        if header_blocks != 1 or tuple(conditional_headers) != expected_headers:
            errors.append(f"{label} response headers differ from the reviewed set")
        if "api-admission:8080" in site_upstreams.get(site.header, frozenset()):
            server_routes = routed_to_upstream.get("api-admission:8080", set())
            for required_route in sorted(MOBILE_ASSOCIATION_ROUTES):
                if required_route not in server_routes:
                    errors.append(
                        f"{label} must proxy mobile association route '{required_route}' to 'api-admission:8080'"
                    )
            for closed_route in CLOSED_INTERNAL_SERVER_ROUTES:
                if closed_route not in closed_paths:
                    errors.append(
                        f"{label} must answer 404 on internal or staff path '{closed_route}'"
                    )
        if catch_all is None and not answers_unrouted:
            errors.append(
                f"{label} site '{site.header}' must answer 404 for every path it does not route "
                "(a 'handle' block holding 'respond 404' only)"
            )
    if proxied != len(re.findall(r"(?m)^[ \t]*reverse_proxy[ \t]", code)):
        errors.append(f"{label} has a reverse_proxy outside a reviewed handle block")
    return list(dict.fromkeys(errors))


def check_synapse_policy_source(source: str) -> list[str]:
    required = (
        'MODULE = "kodera_synapse_policy.KoderaPolicy"',
        '"room_access_user_id": f"@kodera-rooms:{server}"',
        '"agent_user_id": f"@kodera-agent:{server}"',
        'version("kodera-synapse-policy") != "0.1.8"',
        'yaml.safe_dump(configure(document, os.environ)',
        '"pkce_method": "always"',
        '"allow_existing_users": False',
        '"localpart_template": "{{ user.sub }}"',
        '"display_name_template": "{{ user.given_name }}"',
    )
    return ["Synapse configuration missing policy guard: " + guard for guard in required if guard not in source]


SYNTHETIC_CREDENTIAL = "synthetic-issued-token-for-test-only"
# The loosest rate limits the profile admits: (per_second, burst_count). They are Synapse's
# documented defaults, except rc_login.address (see deploy/community/configure_synapse.py and
# README.md, "Images and limits"). A stricter value passes; a looser one is refused.
RATE_LIMIT_CEILINGS: dict[tuple[str, ...], tuple[float, int]] = {
    ("rc_message",): (0.2, 10),
    ("rc_registration",): (0.17, 3),
    ("rc_login", "address"): (0.17, 20),
    ("rc_login", "account"): (0.003, 5),
    ("rc_login", "failed_attempts"): (0.17, 3),
    ("rc_joins", "local"): (0.1, 10),
    ("rc_joins", "remote"): (0.01, 10),
    ("rc_invites", "per_room"): (0.3, 10),
    ("rc_invites", "per_user"): (0.003, 5),
    ("rc_invites", "per_issuer"): (0.3, 10),
}
PILOT_SETTINGS = {
    "refreshable_access_token_lifetime": "5m",
    "refresh_token_lifetime": "24h",
    "forget_rooms_on_leave": True,
    "enable_authenticated_media": True,
    "encryption_enabled_by_default_for_room_type": "off",
    "require_auth_for_profile_requests": True,
    "user_directory": {"search_all_users": False},
    "allow_public_rooms_over_federation": False,
    "allow_public_rooms_without_auth": False,
}


def _generated_homeserver() -> dict:
    """What the Synapse image generates on a fresh volume: SQLite and an open federation listener."""
    return {
        "server_name": "chat.example.org",
        "listeners": [
            {
                "port": 8008, "tls": False, "type": "http", "x_forwarded": False,
                "resources": [{"names": ["client", "federation"], "compress": False}],
            },
            # An operator's own listener, which Caddy does not front.
            {"port": 9000, "tls": False, "type": "http", "x_forwarded": True, "resources": [{"names": ["client"]}]},
        ],
        "database": {"name": "sqlite3", "args": {"database": "/data/homeserver.db"}},
        "trusted_key_servers": [{"server_name": "matrix.org"}],
        "modules": [{"module": "operator.module"}],
    }


def _existing_homeserver() -> dict:
    """An existing volume can carry the unsafe values a fresh one does not: display-name edits
    off and SSO profile updates on. Configuration checks start from them, so a regression
    that merely retains a pre-existing unsafe value fails the checker by name."""
    document = _generated_homeserver()
    document["enable_set_displayname"] = False
    document["sso"] = {"update_profile_information": True}
    document["user_directory"] = {"search_all_users": True}
    return document


def _refuses(call: Callable[[], object], kind: type[Exception] = ValueError) -> bool:
    try:
        call()
    except kind:
        return True
    return False


def check_synapse_config(source: str) -> list[str]:
    """Run deploy/community/configure_synapse.py on fresh and existing homeservers and refuse a
    result that is not the hardened one. It judges what Synapse would read, not the source text."""
    module = types.ModuleType("community_configure_synapse")
    try:
        exec(compile(source, "configure_synapse.py", "exec"), module.__dict__)  # noqa: S102 - the repository's own file
        configure = module.configure
        closed = configure(_existing_homeserver(), {})
    except Exception as error:  # noqa: BLE001 - any failure to evaluate is a refusal
        return [f"configure_synapse.py could not be evaluated: {type(error).__name__}"]
    errors: list[str] = []

    def guarded(label: str, call: Callable[[], list[str]]) -> None:
        try:
            errors.extend(call())
        except Exception as error:  # noqa: BLE001
            errors.append(f"{label}: configure_synapse.py failed with {type(error).__name__}")

    def listener_names(document: dict) -> list[str]:
        return [name for listener in document.get("listeners", []) for resource in listener.get("resources", []) for name in resource.get("names", [])]

    def database() -> list[str]:
        found = closed.get("database") or {}
        args = found.get("args") or {}
        problems = []
        if found.get("name") != "psycopg2" or args.get("host") != "synapse-db":
            problems.append("Synapse must run on PostgreSQL, not SQLite")
        if any(key in args for key in ("password", "passfile")):
            problems.append("Synapse must run on PostgreSQL: its database password stays out of homeserver.yaml")
        unported = {"database": {"name": "sqlite3", "args": {"database": "/data/homeserver.db"}}}
        refuse = getattr(module, "refuse_unported_sqlite", None)
        if refuse is None or not _refuses(lambda: refuse(unported, exists=lambda _path: True), RuntimeError):
            problems.append("Synapse must refuse to abandon an existing SQLite database")
        elif _refuses(lambda: refuse(unported, exists=lambda _path: False), RuntimeError) or _refuses(
            lambda: refuse(closed, exists=lambda _path: True), RuntimeError
        ):
            problems.append("Synapse must start on a fresh volume and on an already ported one")
        return problems

    def federation() -> list[str]:
        problems = []
        if closed.get("federation_domain_whitelist") != [] or "federation" in listener_names(closed) or closed.get("trusted_key_servers") != []:
            problems.append("Synapse federation must be closed by default (empty whitelist, no federation listener, no key server)")
        opened = configure(_existing_homeserver(), {FEDERATION_ENV_NAME: "b.example.org, a.example.org", "KODERA_CORE_AUTHORITY_ORIGIN": "https://core.example.org", "KODERA_AGENT_TOKEN": "synthetic"})
        if opened.get("federation_domain_whitelist") != ["a.example.org", "b.example.org"] or "federation" not in listener_names(opened):
            problems.append("Synapse federation opt-in must be the operator's explicit allowlist")
        for unsafe in ("*", "localhost", "partner.internal", "a.example.org,*"):
            if not _refuses(lambda unsafe=unsafe: configure(_existing_homeserver(), {FEDERATION_ENV_NAME: unsafe, "KODERA_CORE_AUTHORITY_ORIGIN": "https://core.example.org", "KODERA_AGENT_TOKEN": "synthetic"})):
                problems.append("Synapse federation allowlist must refuse a wildcard or private server name")
                break
        public = configure(_existing_homeserver(), {"KODERA_FEDERATION_MODE": "open"})
        if public.get("federation_domain_whitelist", "missing") is not None or "federation" not in listener_names(public):
            problems.append("Synapse explicit open mode must enable federation transport")
        if (public.get("rc_federation") != {"window_size": 1000, "sleep_limit": 10, "sleep_delay": 500, "reject_limit": 50, "concurrent": 3}
                or public.get("federation_verify_certificates") is not True
                or public.get("ip_range_whitelist") != []
                or not {"127.0.0.0/8", "10.0.0.0/8", "169.254.0.0/16", "fc00::/7"} <= set(public.get("ip_range_blacklist", []))
                or public.get("allow_profile_lookup_over_federation") is not False):
            problems.append("Synapse open federation must retain rate, TLS and private-address abuse controls")
        for unsafe in ({"KODERA_FEDERATION_MODE": "typo"}, {"KODERA_FEDERATION_MODE": "partner"}, {"KODERA_FEDERATION_MODE": "closed", FEDERATION_ENV_NAME: "a.example.org"}, {"KODERA_FEDERATION_MODE": "open", FEDERATION_ENV_NAME: "a.example.org"}, {"KODERA_FEDERATION_MODE": "open", "HTTPS_PROXY": "http://proxy.example.org"}):
            if not _refuses(lambda unsafe=unsafe: configure(_existing_homeserver(), unsafe)):
                problems.append("Synapse federation modes must refuse ambiguity and proxy bypass")
                break
        return problems

    def policy() -> list[str]:
        if not any(item.get("module") == "kodera_synapse_policy.KoderaPolicy" for item in closed.get("modules", [])):
            return ["Synapse room-policy module is missing or misconfigured"]
        wired = {"KODERA_CHANNEL_GOVERNANCE_ENABLED": "true", "KODERA_CORE_AUTHORITY_ORIGIN": "https://core.example.org", "KODERA_AGENT_TOKEN": "synthetic"}
        enabled = configure(_existing_homeserver(), wired)
        config = next(item["config"] for item in enabled["modules"] if item.get("module") == "kodera_synapse_policy.KoderaPolicy")
        if config.get("channel_governance_enabled") is not True or config.get("core_authority_origin") != wired["KODERA_CORE_AUTHORITY_ORIGIN"] or config.get("core_authority_token") != "synthetic":
            return ["Synapse governance authority wiring is missing"]
        for missing in ("KODERA_CORE_AUTHORITY_ORIGIN", "KODERA_AGENT_TOKEN"):
            if not _refuses(lambda: configure(_existing_homeserver(), {key: value for key, value in wired.items() if key != missing})):
                return ["Synapse governance must refuse incomplete authority"]
        wanted = {"module": "kodera_synapse_policy.KoderaPolicy", "config": {
            "agent_user_id": "@kodera-agent:chat.example.org",
            "room_access_user_id": "@kodera-rooms:chat.example.org",
            "federation_domain_allowlist": [],
            "federation_mode": "closed",
            "channel_governance_enabled": False,
        }}
        modules = closed.get("modules") or []
        if modules.count(wanted) != 1 or {"module": "operator.module"} not in modules:
            return ["Synapse room-policy module is missing or misconfigured"]
        return []

    def rate_limits() -> list[str]:
        problems = []
        for path, (max_per_second, max_burst) in RATE_LIMIT_CEILINGS.items():
            limit: object = closed
            for key in path:
                limit = limit.get(key) if isinstance(limit, dict) else None
            per_second = limit.get("per_second") if isinstance(limit, dict) else None
            burst = limit.get("burst_count") if isinstance(limit, dict) else None
            if (
                not isinstance(per_second, (int, float)) or isinstance(per_second, bool) or per_second <= 0
                or not isinstance(burst, int) or isinstance(burst, bool) or burst < 1
            ):
                problems.append("Synapse rate limits must be set: " + ".".join(path))
            elif per_second > max_per_second or burst > max_burst:
                problems.append(
                    "Synapse rate limits must not be looser than the reviewed ceiling: "
                    + ".".join(path) + f" (at most {max_per_second} per second, burst {max_burst})"
                )
        fronted_port = getattr(module, "PROXIED_LISTENER_PORT", None)
        if f"synapse:{fronted_port}" not in ALLOWED_PUBLIC_ROUTES:
            problems.append("Synapse must name the listener Caddy fronts (PROXIED_LISTENER_PORT is not Caddy's upstream)")
        for listener in closed.get("listeners", []):
            fronted = listener.get("port") == fronted_port
            if fronted and listener.get("x_forwarded") is not True:
                problems.append("Synapse rate limits must see each client: the listener Caddy fronts must set x_forwarded")
            if not fronted and listener.get("x_forwarded") is not False:
                problems.append(
                    "Synapse must believe a forwarded address only on the listener Caddy fronts "
                    f"(x_forwarded is set on port {listener.get('port')})"
                )
        return problems

    def accounts() -> list[str]:
        problems = []
        if closed.get("enable_registration") is not False or (closed.get("password_config") or {}).get("enabled") is not False:
            problems.append("Synapse must keep open registration and password sign-in off")
        if "oidc_providers" in closed:
            problems.append("Synapse must not invent an identity provider when none is configured")
        for key, value in PILOT_SETTINGS.items():
            if closed.get(key) != value:
                problems.append(f"Synapse must keep the documented setting {key}")
        if configure(copy.deepcopy(closed), {}) != closed:
            problems.append("Synapse configuration must be idempotent across restarts")
        return problems

    def sign_in() -> list[str]:
        problems = []
        cases = (
            ("kodera", {SYNAPSE_OIDC_ISSUER_ENV_NAME: "https://id.example.org/realms/studio", SYNAPSE_OIDC_ENV_NAME: SYNTHETIC_CREDENTIAL},
             "https://id.example.org/realms/studio"),
            ("community", {COMMUNITY_KEYS[0]: "community", COMMUNITY_KEYS[1]: "https://id.example.org/realms/community",
                           SYNAPSE_OIDC_ENV_NAME: SYNTHETIC_CREDENTIAL}, "https://id.example.org/realms/community"),
        )
        for idp_id, environment, issuer in cases:
            signed = configure(_existing_homeserver(), environment)
            deconfigured = configure(copy.deepcopy(signed), {})
            if "oidc_providers" in deconfigured:
                problems.append("Synapse must revoke persisted OIDC providers when its issuer is removed")
            providers = signed.get("oidc_providers") or []
            provider = providers[0] if len(providers) == 1 else {}
            mapping = (provider.get("user_mapping_provider") or {}).get("config") or {}
            if (
                provider.get("idp_id") != idp_id or provider.get("issuer") != issuer or provider.get("client_id") != "synapse"
                or provider.get("client_secret") != SYNTHETIC_CREDENTIAL or provider.get("pkce_method") != "always"
                or provider.get("allow_existing_users") is not False or provider.get("backchannel_logout_enabled") is not True
                or mapping.get("localpart_template") != "{{ user.sub }}" or mapping.get("subject_template") != "{{ user.sub }}"
            ):
                problems.append(f"Synapse OIDC sign-in is not wired as documented ({idp_id}: client synapse, PKCE, subject localpart)")
            template = mapping.get("display_name_template") or ""
            if template != "{{ user.given_name }}":
                problems.append(f"Synapse OIDC sign-in must provision the member's display name from the given name claim only ({idp_id})")
            # registrationEmailAsUsername makes preferred_username the member's e-mail address:
            # neither claim may ever reach a public display name.
            if "preferred_username" in template or "email" in template:
                problems.append(f"Synapse OIDC sign-in must never expose the preferred_username or email claim in the public display name ({idp_id})")
            if (signed.get("sso") or {}).get("client_whitelist") != ["https://chat.example.org/espace/callback?"] or signed.get("public_baseurl") != "https://chat.example.org/":
                problems.append(f"Synapse OIDC sign-in must grant only the bounded HTTPS web callback ({idp_id})")
            if (signed.get("password_config") or {}).get("enabled") is not False or signed.get("enable_registration") is not False:
                problems.append(f"Synapse OIDC sign-in must keep password sign-in and registration off ({idp_id})")
            if configure(copy.deepcopy(signed), environment) != signed:
                problems.append(f"Synapse OIDC configuration must be idempotent across restarts ({idp_id})")
            unrelated = dict(_existing_homeserver(), oidc_providers=[{"idp_id": "unrelated"}])
            if not _refuses(lambda unrelated=unrelated, environment=environment: configure(unrelated, environment)):
                problems.append(f"Synapse OIDC sign-in must not silently replace an unrelated identity provider ({idp_id})")
        generic, community = cases[0][1], cases[1][1]
        unsafe = (
            dict(generic, **{SYNAPSE_OIDC_ISSUER_ENV_NAME: "http://id.example.org/realms/studio"}),
            dict(generic, **{SYNAPSE_OIDC_ISSUER_ENV_NAME: "https://id.internal/realms/studio"}),
            dict(generic, **{SYNAPSE_OIDC_ENV_NAME: ""}),
            dict(generic, **{SYNAPSE_OIDC_ENV_NAME: "CHANGE_ME_ISSUED_SYNAPSE_CLIENT_SECRET"}),
            dict(generic, **{SYNAPSE_OIDC_ISSUER_ENV_NAME: ""}),
            dict(community, **{COMMUNITY_KEYS[1]: "http://id.example.org/realms/community"}),
            dict(community, **{SYNAPSE_OIDC_ENV_NAME: ""}),
            dict(community, **{COMMUNITY_KEYS[0]: "other"}),
            dict(community, **{SYNAPSE_OIDC_ISSUER_ENV_NAME: "https://id.example.org/realms/studio"}),
        )
        if not all(_refuses(lambda environment=environment: configure(_existing_homeserver(), environment)) for environment in unsafe):
            problems.append("Synapse OIDC sign-in accepts an unsafe issuer or a missing client credential")
        return problems

    def profiles() -> list[str]:
        problems = []
        modes = (
            ("no OIDC", {}),
            ("kodera", {SYNAPSE_OIDC_ISSUER_ENV_NAME: "https://id.example.org/realms/studio",
                        SYNAPSE_OIDC_ENV_NAME: SYNTHETIC_CREDENTIAL}),
            ("community", {COMMUNITY_KEYS[0]: "community", COMMUNITY_KEYS[1]: "https://id.example.org/realms/community",
                           SYNAPSE_OIDC_ENV_NAME: SYNTHETIC_CREDENTIAL}),
        )
        for topology_name in ("single", "split"):
            for mode, environment in modes:
                environment = {**environment, TOPOLOGY_ENV_NAME: topology_name, COMPOSE_TOPOLOGY_ENV_NAME: topology_name}
                for state, seed in (("fresh", _generated_homeserver), ("existing", _existing_homeserver)):
                    configured = configure(seed(), environment)
                    label = f"{state}, {mode}, {topology_name}"
                    if configured.get("enable_set_displayname") is not True:
                        problems.append(f"Synapse must let members set their own Matrix display name (enable_set_displayname is not true: {label})")
                    if (configured.get("sso") or {}).get("update_profile_information") is not False:
                        problems.append(f"Synapse SSO sign-in must never overwrite a member-chosen display name ({label})")
                    for provider in configured.get("oidc_providers", []):
                        mapping = (provider.get("user_mapping_provider") or {}).get("config") or {}
                        if mapping.get("localpart_template") != "{{ user.sub }}":
                            problems.append(f"Synapse OIDC sign-in is not wired as documented ({label}: subject localpart)")
                        if mapping.get("display_name_template") != "{{ user.given_name }}":
                            problems.append(f"Synapse OIDC sign-in must provision the member's display name from the given name claim only ({label})")
                    if configure(copy.deepcopy(configured), environment) != configured:
                        problems.append(f"Synapse profile configuration must be idempotent across restarts ({label})")
        return problems

    def topologies() -> list[str]:
        problems = []
        split = {TOPOLOGY_ENV_NAME: "split", COMPOSE_TOPOLOGY_ENV_NAME: "split"}
        plain = configure(_existing_homeserver(), split)
        if plain.get("public_baseurl") != "https://matrix.chat.example.org/" or plain.get("server_name") != "chat.example.org":
            problems.append("Synapse split topology must publish its client API at https://matrix.<server_name>/")
        community = {COMMUNITY_KEYS[0]: "community", COMMUNITY_KEYS[1]: "https://id.example.org/realms/community",
                     SYNAPSE_OIDC_ENV_NAME: SYNTHETIC_CREDENTIAL, **split}
        signed = configure(_existing_homeserver(), community)
        if signed.get("public_baseurl") != "https://matrix.chat.example.org/":
            problems.append("Synapse split topology must publish its client API at https://matrix.<server_name>/")
        if (signed.get("sso") or {}).get("client_whitelist") != ["https://chat.example.org/espace/callback?"]:
            problems.append("Synapse split sign-in must grant only the bounded HTTPS web callback")
        app = configure(copy.deepcopy(signed), dict(community, KODERA_APP_ORIGIN="https://app.example.org"))
        if app["sso"]["client_whitelist"] != ["https://chat.example.org/espace/callback?", "https://app.example.org/espace/callback?"]:
            problems.append("Synapse split sign-in must grant only the two bounded HTTPS web callbacks")
        android = configure(_existing_homeserver(), dict(community, KODERA_APP_ORIGIN="https://app.kodera.io"))
        android_callback = "https://app.kodera.io/espace/callback/android?state=x"
        if any(android_callback.startswith(prefix) for prefix in android["sso"]["client_whitelist"]):
            problems.append("The Android callback must keep Synapse confirmation, never a whitelist grant")
        if (app["user_directory"].get("search_all_users") is not False or app["allow_public_rooms_without_auth"] is not False
                or app["allow_public_rooms_over_federation"] is not False or app["federation_domain_whitelist"] != []
                or "federation" in listener_names(app)):
            problems.append("A second web origin must preserve Matrix directory privacy and closed federation")
        if configure(copy.deepcopy(app), split)["sso"]["client_whitelist"] != signed["sso"]["client_whitelist"]:
            problems.append("Synapse must revoke the optional callback when OIDC and the app origin are removed")
        if configure(copy.deepcopy(app), community) != signed:
            problems.append("Synapse must revoke the optional callback when its origin is removed")
        if configure(copy.deepcopy(signed), community) != signed:
            problems.append("Synapse split configuration must be idempotent across restarts")
        if configure(copy.deepcopy(plain), {}).get("public_baseurl") == "https://matrix.chat.example.org/":
            problems.append("Synapse must drop the split public base URL when the stack returns to the single topology")
        mismatched = (
            {TOPOLOGY_ENV_NAME: "split"}, {COMPOSE_TOPOLOGY_ENV_NAME: "split"},
            {TOPOLOGY_ENV_NAME: "split", COMPOSE_TOPOLOGY_ENV_NAME: "single"},
            {TOPOLOGY_ENV_NAME: "both", COMPOSE_TOPOLOGY_ENV_NAME: "both"},
            {TOPOLOGY_ENV_NAME: "Split", COMPOSE_TOPOLOGY_ENV_NAME: "Split"},
        )
        if not all(_refuses(lambda environment=environment: configure(_existing_homeserver(), environment)) for environment in mismatched):
            problems.append("Synapse must refuse a topology the Compose files do not run")
        return problems

    for label, call in (
        ("database", database), ("federation", federation), ("room policy", policy),
        ("rate limits", rate_limits), ("accounts", accounts), ("sign-in", sign_in),
        ("profiles", profiles), ("topologies", topologies),
    ):
        guarded(label, call)
    return errors


# packages/create-kodera ships a copy of this stack's Compose assets. The copy is derived, never
# edited: the only difference admitted is the path of the source checkout, because a generated
# directory sits outside it. `packages/create-kodera/sync-assets.mjs` holds the same manifest.
SCAFFOLDER_DIR = ROOT / "packages" / "create-kodera"
SCAFFOLDER_MANIFEST: dict = {
    "source": "deploy/community",
    "files": [".env.example", "Caddyfile", "configure_synapse.py", "docker-compose.yml", "docker-compose.turn.yml", "livekit.yaml"],
    "rewrites": {
        "docker-compose.yml": [["../..", "${KODERA_SOURCE_DIR:?Set the Community source checkout}"]],
    },
}


def derive_scaffolder_asset(name: str, source: str) -> str:
    for old, new in SCAFFOLDER_MANIFEST["rewrites"].get(name, []):
        source = source.replace(old, new)
    return source


def canonical_stack_compose(compose: str) -> str:
    """Admit the generated stack's exact reviewed path rewrite, and nothing else.

    Run the normal guards on the source form only if the entire generated file
    matches. Partial rewrites or other edits still go through the refusal guards.
    Certificate paths remain relative to the selected operator stack directory.
    """
    source = read_regular_file(DEFAULT_COMPOSE)
    if source is not None and compose == derive_scaffolder_asset("docker-compose.yml", source):
        return source
    return compose


def scaffolder_source_errors(settings: dict[str, str], *, shell_environment=None) -> list[str]:
    """The accepted generated path rewrite must still build the checkout being checked."""
    source = settings.get("KODERA_SOURCE_DIR", "").strip("'\"")
    if source != str(ROOT):
        return ["Generated stack KODERA_SOURCE_DIR must name this source checkout"]
    if shell_environment and shell_environment.get("KODERA_SOURCE_DIR", source) != source:
        return ["KODERA_SOURCE_DIR must not conflict with exported environment variables"]
    return []


def check_scaffolder_parity(manifest: object, sources: dict[str, str], assets: dict[str, str]) -> list[str]:
    """Every way packages/create-kodera/assets differs from deploy/community, by name."""
    errors: list[str] = []
    if manifest != SCAFFOLDER_MANIFEST:
        errors.append("packages/create-kodera/assets.manifest.json is not the reviewed manifest")
    for name in SCAFFOLDER_MANIFEST["files"]:
        if name not in sources:
            errors.append(f"deploy/community/{name} is missing")
        elif name not in assets:
            errors.append(f"create-kodera asset is missing: {name}")
        elif assets[name] != derive_scaffolder_asset(name, sources[name]):
            errors.append(f"create-kodera asset drifted from deploy/community: {name}")
    for name in sorted(assets):
        if name not in SCAFFOLDER_MANIFEST["files"]:
            errors.append(f"create-kodera asset has no source in deploy/community: {name}")
    return errors


def path_problem(path: Path, root: Path = ROOT) -> str | None:
    """Why a path may not be read, or None. A file is read only when it is a regular file whose
    real path is the root's real path joined with its relative path: no component of the path,
    the last one or any directory above it, may be a symbolic link. A path outside `root` is
    the caller's own (an operator checking a copy); its directory is then taken as the root.
    """
    absolute = Path(os.path.abspath(path))
    base = Path(os.path.abspath(root))
    try:
        relative = absolute.relative_to(base)
    except ValueError:
        base, relative = absolute.parent, Path(absolute.name)
    try:
        mode = os.lstat(absolute).st_mode
    except OSError:
        return "missing"
    if stat.S_ISLNK(mode):
        return "a symbolic link"
    if os.path.realpath(absolute) != os.path.join(os.path.realpath(base), relative):
        return "reached through a symbolic link"
    if not stat.S_ISREG(mode) and not stat.S_ISDIR(mode):
        return "not a regular file"
    return None


def read_regular_file(path: Path, root: Path = ROOT) -> str | None:
    """The text of a regular file inside `root`, or None. No symbolic link is followed, in the
    file's own name or in any directory leading to it: a link could make the gate read, and
    quote in its messages, a file outside the repository."""
    if path_problem(path, root) is not None:
        return None
    try:
        descriptor = os.open(path, os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0))
    except OSError:
        return None
    if not stat.S_ISREG(os.fstat(descriptor).st_mode):
        os.close(descriptor)
        return None
    with os.fdopen(descriptor, "rb") as stream:
        try:
            return stream.read().decode("utf-8")
        except UnicodeDecodeError:
            return None


def read_scaffolder_state(root: Path = ROOT) -> tuple[object, dict[str, str], dict[str, str], list[str]]:
    """The manifest, the sources, the assets, and every entry that is not a regular file reached
    without a symbolic link."""
    refused: list[str] = []

    def texts(paths: list[Path], label: str) -> dict[str, str]:
        found: dict[str, str] = {}
        for path in paths:
            problem = path_problem(path, root)
            if problem == "missing":
                continue
            if problem is not None:
                refused.append(f"{label} is {problem}, which the gate does not follow: {path.name}")
                continue
            text = read_regular_file(path, root)
            if text is None:
                refused.append(f"{label} is not a regular UTF-8 file: {path.name}")
            else:
                found[path.name] = text
        return found

    scaffolder = root / "packages" / "create-kodera"
    manifest = None
    manifest_problem = path_problem(scaffolder / "assets.manifest.json", root)
    if manifest_problem not in (None, "missing"):
        refused.append(f"create-kodera manifest is {manifest_problem}, which the gate does not follow: assets.manifest.json")
    else:
        manifest_text = read_regular_file(scaffolder / "assets.manifest.json", root)
        try:
            manifest = json.loads(manifest_text) if manifest_text is not None else None
        except ValueError:
            manifest = None
    sources = texts([root / "deploy" / "community" / name for name in SCAFFOLDER_MANIFEST["files"]], "deploy/community file")
    assets_dir = scaffolder / "assets"
    directory_problem = path_problem(assets_dir, root)
    if directory_problem is not None:
        # The directory is not listed at all: a listing through a link names files elsewhere.
        refused.append(f"create-kodera assets directory is {directory_problem}, which the gate does not follow")
        return manifest, sources, {}, refused
    assets = texts(sorted(assets_dir.iterdir()) if assets_dir.is_dir() else [], "create-kodera asset")
    return manifest, sources, assets, refused


def run_scaffolder_selftest() -> int:
    manifest, sources, assets, refused = read_scaffolder_state()
    baseline = refused + check_scaffolder_parity(manifest, sources, assets)
    if baseline:
        for error in baseline:
            print(f"[FAIL] baseline scaffolder parity invalid: {error}", file=sys.stderr)
        return 1
    widened = copy.deepcopy(SCAFFOLDER_MANIFEST)
    widened["rewrites"]["Caddyfile"] = [["/api/* /health/*", "/api/* /health/* /agent/*"]]
    cases: list[tuple[str, object, dict[str, str], str]] = [
        ("the scaffolder routes the agent API again", manifest,
         dict(assets, Caddyfile=assets["Caddyfile"].replace("/api/* /health/*", "/api/* /health/* /agent/*")),
         "create-kodera asset drifted from deploy/community: Caddyfile"),
        ("the scaffolder keeps Synapse on SQLite", manifest,
         {**assets, "docker-compose.yml": assets["docker-compose.yml"].replace("  synapse-db:\n", "  synapse-cache:\n")},
         "create-kodera asset drifted from deploy/community: docker-compose.yml"),
        ("the scaffolder edits the Synapse configuration", manifest,
         {**assets, "configure_synapse.py": assets["configure_synapse.py"].replace('"psycopg2"', '"sqlite3"')},
         "create-kodera asset drifted from deploy/community: configure_synapse.py"),
        ("the scaffolder ships a default secret", manifest,
         {**assets, ".env.example": assets[".env.example"].replace("SYNAPSE_POSTGRES_PASSWORD=CHANGE_ME_", "SYNAPSE_POSTGRES_PASSWORD=synapse_")},
         "create-kodera asset drifted from deploy/community: .env.example"),
        ("an asset is deleted", manifest, {name: text for name, text in assets.items() if name != "livekit.yaml"},
         "create-kodera asset is missing: livekit.yaml"),
        ("an asset has no source", manifest, {**assets, "override.yml": "services: {}\n"},
         "create-kodera asset has no source in deploy/community: override.yml"),
        ("the manifest hides a difference", widened, assets,
         "packages/create-kodera/assets.manifest.json is not the reviewed manifest"),
        ("the manifest is unreadable", None, assets,
         "packages/create-kodera/assets.manifest.json is not the reviewed manifest"),
    ]
    for label, case_manifest, case_assets, expected in cases:
        if case_manifest == manifest and case_assets == assets:
            print(f"[FAIL] scaffolder mutation '{label}' produced no change", file=sys.stderr)
            return 1
        if expected not in check_scaffolder_parity(case_manifest, sources, case_assets):
            print(f"[FAIL] scaffolder mutation '{label}' did not trigger '{expected}'", file=sys.stderr)
            return 1
    # A symbolic link is refused by name, wherever it sits on the path, and nothing it leads to
    # is read or quoted: not the last component, and not a directory above it.
    marker = "OUTSIDE-FILE-CONTENT-MUST-NOT-BE-READ"
    link_cases = 0
    with tempfile.TemporaryDirectory(prefix="community-deploy-selftest-") as tmp:
        outside = Path(tmp) / "outside.txt"
        outside.write_text(f"@api path /agent/* {marker}\n", encoding="utf-8")

        def populate(base: Path, poisoned: bool) -> None:
            """A valid tree, or the same tree outside the repository carrying the marker."""
            (base / "deploy" / "community").mkdir(parents=True)
            (base / "packages" / "create-kodera" / "assets").mkdir(parents=True)
            (base / "packages" / "create-kodera" / "assets.manifest.json").write_text(json.dumps(SCAFFOLDER_MANIFEST), encoding="utf-8")
            for name, text in sources.items():
                text = text + (f"\n# {marker}\n" if poisoned else "")
                (base / "deploy" / "community" / name).write_text(text, encoding="utf-8")
                (base / "packages" / "create-kodera" / "assets" / name).write_text(derive_scaffolder_asset(name, text), encoding="utf-8")

        elsewhere = Path(tmp) / "elsewhere"
        populate(elsewhere, poisoned=True)

        def judged(fixture: Path) -> tuple[list[str], str]:
            state = read_scaffolder_state(fixture)
            return state[3] + check_scaffolder_parity(*state[:3]), json.dumps(state[0]) + "".join(state[1].values()) + "".join(state[2].values())

        fixture = Path(tmp) / "repository"
        populate(fixture, poisoned=False)
        if judged(fixture)[0]:
            print("[FAIL] scaffolder fixture must pass before a link is planted", file=sys.stderr)
            return 1
        # The elsewhere tree is self-consistent: a gate that followed a linked directory into it
        # would find matching assets and pass. It must refuse the link instead.
        if judged(elsewhere)[0]:
            print("[FAIL] the outside tree must be valid on its own, or the link cases prove nothing", file=sys.stderr)
            return 1
        planted: tuple[tuple[str, str, str], ...] = (
            ("packages/create-kodera/assets/Caddyfile", "file", "create-kodera asset is a symbolic link, which the gate does not follow: Caddyfile"),
            ("deploy/community/Caddyfile", "file", "deploy/community file is a symbolic link, which the gate does not follow: Caddyfile"),
            ("packages/create-kodera/assets.manifest.json", "file", "create-kodera manifest is a symbolic link, which the gate does not follow: assets.manifest.json"),
            ("packages/create-kodera/assets", "directory", "create-kodera assets directory is a symbolic link, which the gate does not follow"),
            ("deploy/community", "directory", "deploy/community file is reached through a symbolic link, which the gate does not follow: Caddyfile"),
            ("deploy", "directory", "deploy/community file is reached through a symbolic link, which the gate does not follow: docker-compose.yml"),
            ("packages/create-kodera", "directory", "create-kodera assets directory is reached through a symbolic link, which the gate does not follow"),
            ("packages", "directory", "create-kodera manifest is reached through a symbolic link, which the gate does not follow: assets.manifest.json"),
        )
        for relative, kind, expected in planted:
            link = fixture / relative
            aside = fixture / (relative.replace("/", "_") + ".aside")
            link.rename(aside)
            link.symlink_to(outside if kind == "file" else elsewhere / relative, target_is_directory=kind == "directory")
            got, loaded = judged(fixture)
            link.unlink()
            aside.rename(link)
            if expected not in got or any(marker in error for error in got) or marker in loaded:
                print(f"[FAIL] a symbolic link at {relative} was followed or not refused by name: {expected} (got {got})", file=sys.stderr)
                return 1
            link_cases += 1
        if judged(fixture)[0]:
            print("[FAIL] scaffolder fixture must pass again once every link is removed", file=sys.stderr)
            return 1
        if read_regular_file(outside) is None or read_regular_file(fixture / "deploy", fixture) is not None:
            print("[FAIL] read_regular_file must read a regular file and nothing else", file=sys.stderr)
            return 1
        direct = (
            ("link-to-outside", "link-to-outside", outside, False),
            ("linked-directory", "linked-directory/deploy/community/Caddyfile", elsewhere, True),
        )
        for name, read_as, target, is_directory in direct:
            (fixture / name).symlink_to(target, target_is_directory=is_directory)
            if read_regular_file(fixture / read_as, fixture) is not None or path_problem(fixture / read_as, fixture) is None:
                print(f"[FAIL] read_regular_file followed a symbolic link: {read_as}", file=sys.stderr)
                return 1
            link_cases += 1
    print(f"OK: create-kodera assets match deploy/community, {len(cases)} drift mutations and {link_cases} symbolic links refused by name.")
    return 0


def _deployable_issuer(issuer: object) -> bool:
    if not isinstance(issuer, str) or not issuer.startswith("https://"):
        return False
    host = issuer[len("https://") :].split("/", 1)[0].split(":", 1)[0].lower()
    return host not in {"", "localhost", "127.0.0.1", "::1", "[::1]"}


def _base64url_32_bytes(value: str) -> bool:
    if not re.fullmatch(r"[A-Za-z0-9_-]{43}=?", value):
        return False
    try:
        return len(base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))) == 32
    except (binascii.Error, ValueError):
        return False


def _base64_32_bytes(value: str) -> bool:
    if len(value) != 44:
        return False
    try:
        decoded = base64.b64decode(value, validate=True)
    except (binascii.Error, ValueError):
        return False
    return len(decoded) == 32 and base64.b64encode(decoded).decode("ascii") == value


def _valid_attachment_base(value: str, *, core_origin: str, provider_origin: str) -> bool:
    if (
        len(value) > 2048
        or not value.startswith("https://")
        or not value.endswith("/")
        or any(ord(ch) < 32 or ord(ch) == 127 or ch in " \\'\"`;*?#" for ch in value)
    ):
        return False
    parsed = urllib.parse.urlsplit(value)
    hostname = parsed.hostname or ""
    if (
        parsed.scheme != "https"
        or not hostname
        or parsed.username
        or parsed.password
        or parsed.port
        or parsed.query
        or parsed.fragment
        or len(hostname) > 253
        or not PUBLIC_SERVER_NAME_RE.fullmatch(hostname)
        or hostname.endswith((".local", ".localhost", ".internal"))
        or hostname.rsplit(".", 1)[-1].isdigit()
    ):
        return False
    path = parsed.path
    if (
        not path.startswith("/")
        or not path.endswith("/")
        or path == "/"
        or "//" in path
        or "%" in path
        or any(part in {".", ".."} for part in path.split("/"))
    ):
        return False
    origin = f"https://{hostname}"
    return origin not in {core_origin.rstrip("/"), provider_origin.rstrip("/")}


def app_origin_errors(settings: dict[str, str], validate: Callable[[str, bool], None]) -> list[str]:
    origin = settings["KODERA_APP_ORIGIN"]
    if not origin:
        return []
    try:
        validate(origin, settings[TOPOLOGY_ENV_NAME] == "split")
    except ValueError as error:
        return [str(error)]
    web = settings["KODERA_DOMAIN"].lower()
    base = settings["KODERA_MATRIX_DOMAIN"].lower()
    host = origin.removeprefix("https://")
    if not host.endswith("." + base):
        return ["KODERA_APP_ORIGIN must be a subdomain of KODERA_MATRIX_DOMAIN"]
    reserved_hosts = {web, f"api.{base}", f"matrix.{web}", f"livekit.{web}"}
    try:
        issuers = json.loads(settings["KODERA_AUTH_TRUST"])
        urls = [settings["KODERA_OIDC_PROVIDER_ORIGIN"]]
        urls.extend(entry["issuer"] for entry in issuers if isinstance(entry, dict) and isinstance(entry.get("issuer"), str))
        reserved_hosts.update((urllib.parse.urlsplit(url).hostname or "").rstrip(".") for url in urls)
    except (TypeError, ValueError):
        return ["KODERA_APP_ORIGIN requires valid OIDC origins"]
    if host in reserved_hosts:
        return ["KODERA_APP_ORIGIN must be distinct from the primary web, API, Matrix, LiveKit and OIDC hosts"]
    return []


# Closed opt-in surface: changes require updating its mutation tests as well.
REVIEWED_TURN_OVERRIDE = """\
# Opt-in embedded TURN. Requires Compose >= 2.24.4 and two distinct host IPv4 addresses.
# Apply LAST, after docker-compose.yml and (if used) docker-compose.split.yml.
services:
  caddy:
    ports: !override
      - "${KODERA_HTTPS_BIND_IP:?Set the web host IPv4 address}:80:80"
      - "${KODERA_HTTPS_BIND_IP:?Set the web host IPv4 address}:443:443"
      - "${KODERA_HTTPS_BIND_IP:?Set the web host IPv4 address}:443:443/udp"

  livekit:
    command:
      - --config
      - /etc/livekit.yaml
      - --turn.enabled=true
      - --turn.domain=${LIVEKIT_TURN_DOMAIN:?Set the relay DNS hostname}
      - --turn.tls_port=5349
      - --turn.udp_port=3478
      - --turn.external_tls=false
      - --turn.cert_file=/etc/livekit-turn/fullchain.pem
      - --turn.key_file=/etc/livekit-turn/privkey.pem
      - --turn.relay_range_start=51000
      - --turn.relay_range_end=51200
    ports:
      # v1.13.11 advertises turns:<domain>:443, independently of turn.tls_port.
      - "${LIVEKIT_TURN_BIND_IP:?Set the relay host IPv4 address}:443:5349/tcp"
      - "${LIVEKIT_TURN_BIND_IP:?Set the relay host IPv4 address}:3478:3478/udp"
      - "51000-51200:51000-51200/udp"
    volumes:
      - type: bind
        source: ./turn-certs
        target: /etc/livekit-turn
        read_only: true
        bind:
          create_host_path: false
"""


def check_turn_override(text: str) -> list[str]:
    return [] if text == REVIEWED_TURN_OVERRIDE else ["docker-compose.turn.yml differs from its reviewed routing and listener configuration"]


TURN_ENV_KEYS = frozenset({
    "LIVEKIT_TURN_ENABLED", "LIVEKIT_TURN_DOMAIN", "LIVEKIT_TURN_BIND_IP", "KODERA_HTTPS_BIND_IP",
})


def turn_path_errors(path: Path, *, directory: bool = False) -> list[str]:
    """Reject links at every path component, including the mount root itself."""
    absolute = Path(os.path.abspath(path))
    try:
        for component in (*reversed(absolute.parents), absolute):
            if stat.S_ISLNK(component.lstat().st_mode):
                return ["TURN certificate path must not contain symbolic links"]
        mode = absolute.stat().st_mode
        if not (stat.S_ISDIR(mode) if directory else stat.S_ISREG(mode)):
            return ["TURN certificates require a dedicated directory and regular files"]
    except OSError:
        return ["TURN certificate directory and both certificate files must exist and be readable"]
    return []


def turn_certificate_errors(directory: Path, hostname: str) -> list[str]:
    errors = turn_path_errors(directory, directory=True)
    if errors:
        return errors
    try:
        directory_stat = directory.stat()
        if directory_stat.st_mode & 0o077 or directory_stat.st_uid not in (0, os.getuid()):
            return ["TURN certificate directory must be owner-only and owned by the operator or root"]
        if {path.name for path in directory.iterdir()} != {"fullchain.pem", "privkey.pem"}:
            return ["TURN certificate directory must contain only fullchain.pem and privkey.pem"]
    except OSError:
        return ["TURN certificate directory must be readable"]
    cert, key = directory / "fullchain.pem", directory / "privkey.pem"
    for path in (cert, key):
        errors.extend(turn_path_errors(path))
    if errors:
        return errors
    key_stat = key.stat()
    if key_stat.st_mode & 0o077 or key_stat.st_uid not in (0, os.getuid()):
        return ["TURN private key must be owner-only and owned by the operator or root"]
    try:
        # CPython's stdlib decoder reads only the public leaf certificate. A runtime
        # without it must refuse clearly. SAN matching below needs no private helper.
        leaf = ssl._ssl._test_decode_cert(str(cert))
        now = time.time()
        if not (ssl.cert_time_to_seconds(leaf["notBefore"]) <= now < ssl.cert_time_to_seconds(leaf["notAfter"])):
            errors.append("TURN certificate must be currently valid")
        if not any(kind == "DNS" and turn_dnsname_matches(name, hostname)
                   for kind, name in leaf.get("subjectAltName", ())):
            errors.append("TURN certificate SAN must cover LIVEKIT_TURN_DOMAIN")
        # Also refuse malformed, encrypted or mismatched keys, without prompting or
        # reporting certificate/key contents. Chain trust remains an operator check.
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(str(cert), str(key), password=lambda: "")
    except AttributeError:
        errors.append("TURN certificate validation requires a Python runtime with certificate decoding support")
    except (OSError, ValueError, KeyError, ssl.SSLError):
        errors.append("TURN certificate and private key must form a readable unencrypted pair")
    return errors


def turn_dnsname_matches(pattern: str, hostname: str) -> bool:
    """Require exact DNS SANs or a whole leftmost wildcard with two suffix labels."""
    pattern, hostname = pattern.lower(), hostname.lower()
    if "*" not in pattern:
        return pattern == hostname
    labels = pattern.split(".")
    return (len(labels) >= 3 and labels[0] == "*" and pattern.count("*") == 1
            and len(hostname.split(".")) == len(labels)
            and hostname.split(".")[1:] == labels[1:])


def turn_hostname_errors(settings: dict[str, str], hostname: str) -> list[str]:
    """The relay's separate address cannot also serve any Caddy hostname."""
    web = settings.get("KODERA_DOMAIN", "").strip("'\"").lower().rstrip(".")
    base = settings.get("KODERA_MATRIX_DOMAIN", "").strip("'\"").lower().rstrip(".")
    reserved = {web, f"api.{base}", f"matrix.{web}", f"livekit.{web}"}
    try:
        app_host = urllib.parse.urlsplit(settings.get("KODERA_APP_ORIGIN", "").strip("'\"")).hostname
    except ValueError:
        return ["TURN requires a valid KODERA_APP_ORIGIN"]
    if app_host:
        reserved.add(app_host.lower().rstrip("."))
    if hostname.lower().rstrip(".") in reserved:
        return ["LIVEKIT_TURN_DOMAIN must be distinct from the web, API, Matrix, LiveKit and app hosts"]
    return []


def turn_preflight(actual: dict[str, str], *, compose_dir: Path | None = None, shell_environment=None) -> list[str]:
    values = {key: actual.get(key, "").strip("'\"") for key in TURN_ENV_KEYS}
    values["LIVEKIT_TURN_ENABLED"] = values["LIVEKIT_TURN_ENABLED"] or "false"
    # Compose gives exported variables precedence over --env-file. Refuse an
    # inconsistent opt-in rather than validating a different mount/routing choice.
    if shell_environment and any(key in shell_environment and shell_environment[key] != value
                                 for key, value in values.items()):
        return ["TURN settings must not conflict with exported environment variables"]
    enabled = values["LIVEKIT_TURN_ENABLED"] or "false"
    if enabled not in ("true", "false"):
        return ["LIVEKIT_TURN_ENABLED must be true or false"]
    if enabled == "false":
        return []  # No TURN ports, configuration or certificate mount in the base stack.
    errors = []
    hostname = values["LIVEKIT_TURN_DOMAIN"]
    if not re.fullmatch(r"(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}", hostname) or hostname.endswith((".local", ".localhost", ".internal")):
        errors.append("LIVEKIT_TURN_DOMAIN must be a public DNS hostname")
    errors.extend(turn_hostname_errors(actual, hostname))
    if shell_environment:
        effective = {**actual, **shell_environment}
        errors.extend(error for error in turn_hostname_errors(effective, hostname) if error not in errors)
    addresses = []
    for name in ("KODERA_HTTPS_BIND_IP", "LIVEKIT_TURN_BIND_IP"):
        try:
            address = ipaddress.IPv4Address(values[name])
            if address.is_unspecified or address.is_loopback or address.is_multicast or address.is_reserved or address.is_link_local:
                raise ValueError
            addresses.append(address)
        except ValueError:
            errors.append(name + " must be an explicit unicast host IPv4 address")
    if len(addresses) == 2 and addresses[0] == addresses[1]:
        errors.append("KODERA_HTTPS_BIND_IP and LIVEKIT_TURN_BIND_IP must be distinct")
    if compose_dir is None:
        errors.append("TURN preflight requires the verified Compose directory")
        return errors
    override = compose_dir / "docker-compose.turn.yml"
    if turn_path_errors(override):
        errors.append("TURN requires a regular docker-compose.turn.yml without symbolic links")
    else:
        try:
            errors.extend(check_turn_override(override.read_text(encoding="utf-8")))
        except (OSError, UnicodeError):
            errors.append("TURN override must be readable UTF-8")
    errors.extend(turn_certificate_errors(compose_dir / "turn-certs", hostname))
    return errors


def preflight_env(env_example_text: str, env_text: str, *, shell_environment=None, compose_dir: Path | None = None) -> list[str]:
    """Check an operator's .env against .env.example. Names keys, never values."""
    example, _ = parse_env_example(env_example_text)
    actual, parse_errors = parse_env_example(env_text)
    community_enabled = bool(actual.get("KODERA_DEFAULT_COMMUNITY_ORG_SLUG", "").strip("'\""))
    errors = [err.replace(".env.example", ".env").split(":", 1)[0] + ": malformed or duplicate" for err in parse_errors]
    synapse_issuer = actual.get(SYNAPSE_OIDC_ISSUER_ENV_NAME, "").strip("'\"")
    synapse_secret = actual.get(SYNAPSE_OIDC_ENV_NAME, "").strip("'\"")
    for key in example:
        if key in TURN_ENV_KEYS:
            continue  # Validated together, including the opt-in certificate mount.
        if key in ("KODERA_CORE_AUTHORITY_ORIGIN", "KODERA_CHANNEL_GOVERNANCE_ENABLED", "KODERA_GOVERNANCE_AUTHORITY_CONFIGURED", "KODERA_STAFF_ISSUER", FEDERATION_ENV_NAME, FEDERATION_MODE_ENV_NAME, "KODERA_MATRIX_PARTNER_CHANNELS", SYNAPSE_OIDC_ISSUER_ENV_NAME, TOPOLOGY_ENV_NAME, "KODERA_APP_ORIGIN", "KODERA_COMMUNITY_ORIGIN", "KODERA_CONSOLE_CLIENT_ID", "KODERA_IOS_APP_IDS", "KODERA_ANDROID_ASSETLINKS_SHA256", "KODERA_MEDIA_SECRETS_SOURCE", "KODERA_ATTACHMENT_BASE", "KODERA_API_INGRESS_SUBNET", "KODERA_CADDY_API_ADDRESS", "KODERA_SERVER_API_ADDRESS", "KODERA_ADMISSION_API_ADDRESS") and not actual.get(key, "").strip("'\""):
            continue  # Empty optional configuration retains the reviewed Compose defaults.
        if key in AGENT_ENV_NAMES and actual.get("KODERA_CORE_AUTHORITY_ORIGIN", "").strip("'\""):
            pass  # Isolated governed deployments also enroll an organisation agent.
        elif key == SYNAPSE_OIDC_ENV_NAME and not community_enabled and synapse_issuer:
            pass  # An isolated self-host may sign members in to Synapse with its own realm.
        elif key in (*COMMUNITY_KEYS, *AGENT_ENV_NAMES, SYNAPSE_OIDC_ENV_NAME) and not community_enabled:
            if actual.get(key, "").strip("'\""):
                errors.append(
                    f"{SYNAPSE_OIDC_ENV_NAME} requires {SYNAPSE_OIDC_ISSUER_ENV_NAME} or the canonical Community workspace"
                    if key == SYNAPSE_OIDC_ENV_NAME
                    else "Community issuer and owner require KODERA_DEFAULT_COMMUNITY_ORG_SLUG"
                )
            continue
        value = actual.get(key, "").strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in "'\"":
            value = value[1:-1]
        if not value:
            errors.append(f"{key} is not set")
        elif "CHANGE_ME_" in value:
            errors.append(f"{key} still holds a CHANGE_ME_ placeholder")
        elif "BASE64URL_32" in example.get(key, "") and not _base64url_32_bytes(value):
            # The collaboration server and the seal keys refuse to start on any other length.
            errors.append(f"{key} must be 32 random bytes in URL-safe base64")
        elif (
            key == "KODERA_DISCOVERY_HMAC_KEY"
            or ("BASE64_32" in example.get(key, "") and "BASE64URL_32" not in example.get(key, ""))
        ) and not _base64_32_bytes(value):
            # Realm discovery refuses any key that is not canonical 44-char standard base64 for 32 bytes.
            errors.append(f"{key} must be 32 random bytes in canonical 44-character standard base64")
        elif key == "KODERA_AUTH_TRUST":
            try:
                entries = json.loads(value)
            except ValueError:
                errors.append("KODERA_AUTH_TRUST is not a JSON list")
                continue
            if not isinstance(entries, list) or not entries:
                errors.append("KODERA_AUTH_TRUST must list at least one issuer")
                continue
            for index, entry in enumerate(entries):
                if not isinstance(entry, dict) or entry.get("lane") not in {"customer", "staff"}:
                    errors.append(f"KODERA_AUTH_TRUST entry {index} has no customer or staff lane")
                elif not _deployable_issuer(entry.get("issuer")):
                    errors.append(f"KODERA_AUTH_TRUST entry {index} issuer is not a public https URL")
        elif key == "KODERA_OIDC_PROVIDER_ORIGIN" and not _deployable_issuer(value):
            errors.append("KODERA_OIDC_PROVIDER_ORIGIN is not a public https origin")
        elif key == FEDERATION_ENV_NAME and not all(
            PUBLIC_SERVER_NAME_RE.fullmatch(name.strip())
            and not name.strip().endswith((".local", ".localhost", ".internal"))
            for name in value.split(",")
        ):
            errors.append(f"{FEDERATION_ENV_NAME} must list public server names, comma-separated, with no wildcard")
        elif key == "KODERA_MEDIA_SECRETS_SOURCE" and value != "media_secrets":
            from pathlib import PurePosixPath
            source_path = PurePosixPath(value)
            forbidden_roots = ("/etc", "/var/run", "/run", "/proc", "/sys", "/dev", "/usr", "/boot")
            if (
                ":" in value
                or any(ord(ch) < 32 or ord(ch) == 127 for ch in value)
                or not source_path.is_absolute()
                or str(source_path) != value
                or ".." in source_path.parts
                or len(source_path.parts) < 3
                or any(value == root or value.startswith(root + "/") for root in forbidden_roots)
            ):
                errors.append(
                    "KODERA_MEDIA_SECRETS_SOURCE must be media_secrets or a dedicated normalized colon-free absolute host directory"
                )
    errors.extend(turn_preflight(actual, compose_dir=compose_dir, shell_environment=shell_environment))
    errors.extend(console_configuration_errors(actual))
    federation_environment = {key: actual.get(key, "").strip("'\"") for key in (FEDERATION_ENV_NAME, FEDERATION_MODE_ENV_NAME)}
    renderer = runpy.run_path(str(ROOT / "deploy/community/configure_synapse.py"))
    try:
        mode = renderer["federation_mode"](federation_environment, renderer["federation_allowlist"](federation_environment))
    except (ValueError, TypeError):
        errors.append("KODERA_FEDERATION_MODE requires closed, partner or open with an unambiguous global allowlist")
        mode = "closed"
    partner_raw = actual.get("KODERA_MATRIX_PARTNER_CHANNELS", "").strip("'\"")
    if partner_raw:
        validation = runpy.run_path(str(ROOT / "apps/server/tenant_agent/federation.py"))
        try:
            allowed = validation["servers"]([name.strip() for name in actual.get(FEDERATION_ENV_NAME, "").strip("'\"").split(",") if name.strip()], empty=mode == "open")
            validation["parse"](partner_raw, None if mode == "open" else allowed)
        except (ValueError, TypeError):
            errors.append("KODERA_MATRIX_PARTNER_CHANNELS requires bounded UUIDs and allowlisted public servers")
    database_passwords = [actual.get(key, "").strip().strip("'\"") for key in (
        "POSTGRES_PASSWORD", "KODERA_API_DATABASE_PASSWORD", "KODERA_COLLAB_DATABASE_PASSWORD"
    )]
    if all(database_passwords) and len(set(database_passwords)) != len(database_passwords):
        errors.append("database passwords must be independent")
    if synapse_issuer:
        try:
            trust_entries = json.loads(actual.get("KODERA_AUTH_TRUST", "").strip("'\""))
            trusted = isinstance(trust_entries, list) and any(
                isinstance(entry, dict) and entry.get("lane") == "customer" and entry.get("issuer") == synapse_issuer
                for entry in trust_entries
            )
        except ValueError:
            trusted = False
        if not _deployable_issuer(synapse_issuer) or not trusted:
            errors.append(f"{SYNAPSE_OIDC_ISSUER_ENV_NAME} must be a public https issuer admitted on the customer trust lane")
        if not synapse_secret:
            errors.append(f"{SYNAPSE_OIDC_ISSUER_ENV_NAME} requires the issued {SYNAPSE_OIDC_ENV_NAME}")
        if community_enabled and synapse_issuer != actual.get(COMMUNITY_KEYS[1], "").strip("'\""):
            errors.append(f"{SYNAPSE_OIDC_ISSUER_ENV_NAME} must be empty or the canonical Community issuer")
    if community_enabled:
        slug = actual.get(COMMUNITY_KEYS[0], "").strip("'\"")
        issuer = actual.get(COMMUNITY_KEYS[1], "").strip("'\"")
        if slug != "community":
            errors.append("KODERA_DEFAULT_COMMUNITY_ORG_SLUG must be community")
        if actual.get("KODERA_DOMAIN", "").strip("'\"") != "community." + actual.get("KODERA_MATRIX_DOMAIN", "").strip("'\""):
            errors.append("KODERA_DOMAIN must match community.KODERA_MATRIX_DOMAIN")
        if not _deployable_issuer(issuer) or not issuer.endswith("/realms/community"):
            errors.append("KODERA_DEFAULT_COMMUNITY_ISSUER must name the public Community realm")
        try:
            uuid.UUID(actual.get(COMMUNITY_KEYS[2], "").strip("'\""))
        except ValueError:
            errors.append("KODERA_DEFAULT_COMMUNITY_OWNER_USER_ID must be an existing user UUID")
        try:
            trust = json.loads(actual.get("KODERA_AUTH_TRUST", "").strip("'\""))
            admitted = isinstance(trust, list) and any(
                isinstance(entry, dict) and entry.get("lane") == "customer" and entry.get("issuer") == issuer
                for entry in trust
            )
        except ValueError:
            admitted = False
        if not admitted:
            errors.append("KODERA_DEFAULT_COMMUNITY_ISSUER must be admitted on the customer trust lane")
    topology = actual.get(TOPOLOGY_ENV_NAME, "").strip("'\"") or "single"
    origin_settings = {}
    for key in ("KODERA_APP_ORIGIN", TOPOLOGY_ENV_NAME, "KODERA_DOMAIN", "KODERA_MATRIX_DOMAIN",
                "KODERA_OIDC_PROVIDER_ORIGIN", "KODERA_AUTH_TRUST"):
        value = actual.get(key, "")
        if len(value) >= 2 and value[0] == value[-1] and value[0] in "'\"":
            value = value[1:-1]
        origin_settings[key] = value
    errors.extend(app_origin_errors(origin_settings, renderer["validate_app_origin"]))
    if shell_environment:
        # Compose gives exported variables precedence over --env-file.
        effective = {key: shell_environment.get(key, value) for key, value in origin_settings.items()}
        if effective != origin_settings:
            errors.extend(app_origin_errors(effective, renderer["validate_app_origin"]))
    if topology not in TOPOLOGIES:
        errors.append(f"{TOPOLOGY_ENV_NAME} must be single or split")
    elif topology == "split":
        base = actual.get("KODERA_MATRIX_DOMAIN", "").strip("'\"")
        host = actual.get("KODERA_DOMAIN", "").strip("'\"")
        if not base or not host.endswith("." + base):
            errors.append("KODERA_DOMAIN must be a subdomain of KODERA_MATRIX_DOMAIN in the split topology")
        if actual.get("DJANGO_ALLOWED_HOSTS", "").strip("'\"") != f"api.{base},127.0.0.1,server":
            errors.append("DJANGO_ALLOWED_HOSTS must be api.<KODERA_MATRIX_DOMAIN>,127.0.0.1,server in the split topology")
    elif community_enabled:
        host = actual.get("KODERA_DOMAIN", "").strip("'\"")
        if actual.get("DJANGO_ALLOWED_HOSTS", "").strip("'\"") != f"{host},127.0.0.1,server":
            errors.append("DJANGO_ALLOWED_HOSTS must be <KODERA_DOMAIN>,127.0.0.1,server for the canonical Community workspace")
    staff = actual.get("KODERA_STAFF_ISSUER", "").strip("'\"")
    if staff:
        try:
            entries = json.loads(actual.get("KODERA_AUTH_TRUST", "").strip("'\""))
            admitted_staff = isinstance(entries, list) and any(
                isinstance(entry, dict) and entry.get("lane") == "staff" and entry.get("issuer") == staff
                for entry in entries
            )
        except ValueError:
            admitted_staff = False
        if not _deployable_issuer(staff) or not staff.endswith("/realms/kodera-staff") or not admitted_staff:
            errors.append("KODERA_STAFF_ISSUER must name the exact trusted staff realm")
    subnet_raw = actual.get("KODERA_API_INGRESS_SUBNET", "").strip().strip("'\"") or "172.30.240.0/28"
    caddy_ip_raw = actual.get("KODERA_CADDY_API_ADDRESS", "").strip().strip("'\"") or "172.30.240.2"
    server_ip_raw = actual.get("KODERA_SERVER_API_ADDRESS", "").strip().strip("'\"") or "172.30.240.3"
    admission_ip_raw = actual.get("KODERA_ADMISSION_API_ADDRESS", "").strip().strip("'\"") or "172.30.240.4"
    ingress_net: ipaddress.IPv4Network | None = None
    try:
        candidate_net = ipaddress.IPv4Network(subnet_raw, strict=True)
        rfc1918_blocks = (
            ipaddress.IPv4Network("10.0.0.0/8"),
            ipaddress.IPv4Network("172.16.0.0/12"),
            ipaddress.IPv4Network("192.168.0.0/16"),
        )
        if any(candidate_net.subnet_of(block) for block in rfc1918_blocks) and 24 <= candidate_net.prefixlen <= 29:
            ingress_net = candidate_net
        else:
            errors.append("KODERA_API_INGRESS_SUBNET must be a strict private IPv4 subnet (/24 to /29)")
    except ValueError:
        errors.append("KODERA_API_INGRESS_SUBNET must be a strict private IPv4 subnet (/24 to /29)")
    caddy_ip: ipaddress.IPv4Address | None = None
    server_ip: ipaddress.IPv4Address | None = None
    admission_ip: ipaddress.IPv4Address | None = None
    try:
        caddy_ip = ipaddress.IPv4Address(caddy_ip_raw)
        if ingress_net is not None and (
            caddy_ip not in ingress_net
            or caddy_ip in {ingress_net.network_address, ingress_net.broadcast_address, ingress_net.network_address + 1}
        ):
            errors.append("KODERA_CADDY_API_ADDRESS must be a usable container IPv4 address inside KODERA_API_INGRESS_SUBNET")
    except ValueError:
        errors.append("KODERA_CADDY_API_ADDRESS must be a usable container IPv4 address inside KODERA_API_INGRESS_SUBNET")
    try:
        server_ip = ipaddress.IPv4Address(server_ip_raw)
        if ingress_net is not None and (
            server_ip not in ingress_net
            or server_ip in {ingress_net.network_address, ingress_net.broadcast_address, ingress_net.network_address + 1}
        ):
            errors.append("KODERA_SERVER_API_ADDRESS must be a usable container IPv4 address inside KODERA_API_INGRESS_SUBNET")
    except ValueError:
        errors.append("KODERA_SERVER_API_ADDRESS must be a usable container IPv4 address inside KODERA_API_INGRESS_SUBNET")
    try:
        admission_ip = ipaddress.IPv4Address(admission_ip_raw)
        if ingress_net is not None and (
            admission_ip not in ingress_net
            or admission_ip in {ingress_net.network_address, ingress_net.broadcast_address, ingress_net.network_address + 1}
        ):
            errors.append("KODERA_ADMISSION_API_ADDRESS must be a usable container IPv4 address inside KODERA_API_INGRESS_SUBNET")
    except ValueError:
        errors.append("KODERA_ADMISSION_API_ADDRESS must be a usable container IPv4 address inside KODERA_API_INGRESS_SUBNET")
    if caddy_ip is not None and server_ip is not None and caddy_ip == server_ip:
        errors.append("KODERA_CADDY_API_ADDRESS and KODERA_SERVER_API_ADDRESS must be distinct usable container IPv4 addresses")
    if admission_ip is not None and (admission_ip == caddy_ip or admission_ip == server_ip):
        errors.append("KODERA_ADMISSION_API_ADDRESS must be distinct from KODERA_CADDY_API_ADDRESS and KODERA_SERVER_API_ADDRESS")
    attachment_base = actual.get("KODERA_ATTACHMENT_BASE", "").strip().strip("'\"")
    if attachment_base:
        host_domain = actual.get("KODERA_DOMAIN", "").strip().strip("'\"")
        matrix_domain = actual.get("KODERA_MATRIX_DOMAIN", "").strip().strip("'\"")
        core_origin = f"https://api.{matrix_domain}" if topology == "split" else f"https://{host_domain}"
        provider_raw = actual.get("KODERA_OIDC_PROVIDER_ORIGIN", "").strip().strip("'\"")
        provider_parsed = urllib.parse.urlsplit(provider_raw)
        provider_origin = f"{provider_parsed.scheme}://{provider_parsed.hostname}" if provider_parsed.scheme and provider_parsed.hostname else provider_raw
        if not _valid_attachment_base(attachment_base, core_origin=core_origin, provider_origin=provider_origin):
            errors.append("KODERA_ATTACHMENT_BASE must be a dedicated public https://<host>/<path>/ prefix outside the Core API and OIDC origins")
    return errors


MutationFn = Callable[[str, str, str], tuple[str, str, str]]


def drop_service_key(compose_text: str, service: str, key: str) -> str:
    """The compose text without the first `key:` line of `service`'s own block.

    Scanned line by line rather than matched: a pattern that has to skip a service's body
    needs alternatives for each indentation it may carry, and those overlap, so the engine
    backtracks exponentially over a block that holds no such key.
    """
    out: list[str] = []
    inside = False
    dropped = False
    for line in compose_text.splitlines(keepends=True):
        stripped = line.strip()
        if stripped:
            indent = len(line) - len(line.lstrip(" "))
            if indent < 4:
                inside = indent == 2 and stripped == service + ":"
            elif inside and not dropped and indent == 4 and stripped.startswith(key + ":"):
                dropped = True
                continue
        out.append(line)
    return "".join(out)


def quotes_host(message: str, host: str) -> bool:
    """Whether an error message quotes back a URL or a hostname served by `host`.

    The hostname is parsed out of each token and compared, never searched for: a substring
    test also answers yes to `id.example.net.operator.test`, which is a different host that
    merely ends in the same text.
    """
    for token in message.replace("'", " ").replace('"', " ").replace(",", " ").split():
        candidate = token.rstrip(".,;:)")
        if "://" not in candidate:
            candidate = "//" + candidate
        try:
            hostname = urllib.parse.urlsplit(candidate).hostname
        except ValueError:
            continue
        if hostname is not None and (hostname == host or hostname.endswith("." + host)):
            return True
    return False


def run_selftest(compose_text: str, env_text: str, caddyfile_text: str) -> int:
    for service, expected in GOVERNANCE_WIRING.items():
        for key, value in expected.items():
            pattern = r"(?ms)^  " + re.escape(service) + r":\n.*?(?=^  [a-z][a-z0-9-]*:|^volumes:|\Z)"
            match = re.search(pattern, compose_text)
            assert match is not None
            changed = compose_text[:match.start()] + match[0].replace(f"      {key}: {value}\n", "", 1) + compose_text[match.end():]
            if f"governance wiring missing or changed: {service}.{key}" not in check_governance_wiring(changed):
                print(f"[FAIL] governance wiring mutation escaped: {service}.{key}", file=sys.stderr)
                return 1
    for file_name in ("Caddyfile", "Caddyfile.split"):
        source = (ROOT / "deploy/community" / file_name).read_text()
        check = check_caddy_routes if file_name == "Caddyfile" else check_split_caddy_routes
        scope_lines = SPLIT_SCOPE_LINES if file_name == "Caddyfile.split" else REVIEWED_SCOPE_LINES
        if file_name == "Caddyfile":
            for guard in ANDROID_CALLBACK_HEADERS:
                changed = source.replace("\t" + guard + "\n", "", 1)
                if changed == source or not any("response headers differ" in error for error in check(changed)):
                    print(f"[FAIL] Android callback header mutation escaped: {file_name}", file=sys.stderr)
                    return 1
        gate = "\t\tforward_auth synapse:8008 {\n" + "".join("\t\t\t" + line + "\n" for line in scope_lines) + "\t\t}\n"
        for line in scope_lines:
            changed = source.replace(gate, gate.replace("\t\t\t" + line + "\n", "", 1), 1)
            if not any("request-scope gate" in error for error in check(changed)):
                print(f"[FAIL] Matrix scope mutation escaped: {file_name} {line}", file=sys.stderr)
                return 1
    baseline_errors = check_community_deploy(compose_text, env_text, caddyfile_text)
    if baseline_errors:
        print(
            f"[FAIL] baseline community deploy invalid ({len(baseline_errors)} error(s))",
            file=sys.stderr,
        )
        return 1

    mutations: list[tuple[str, MutationFn, str]] = [
        ("Caddy implicit IPv6 publish", lambda c, e, cf: (c.replace('"0.0.0.0:80:80"', '"80:80"'), e, cf), "Caddy published ports must bind explicitly to IPv4"),
        ("Caddy explicit IPv6 publish", lambda c, e, cf: (c.replace('"0.0.0.0:443:443"', '"[::]:443:443"'), e, cf), "Caddy published ports must bind explicitly to IPv4"),
        ("Caddy implicit UDP publish", lambda c, e, cf: (c.replace('"0.0.0.0:443:443/udp"', '"443:443/udp"'), e, cf), "Caddy published ports must bind explicitly to IPv4"),
        ("global timeouts removed", lambda c, e, cf: (c, e, cf[cf.index("\n# Caddy"):]), "must set reviewed request timeouts"),
        ("idle timeout removed", lambda c, e, cf: (c, e, cf.replace("idle 120s", "")), "global options differ"),
        ("slow header timeout removed", lambda c, e, cf: (c, e, cf.replace("read_header 10s", "")), "global options differ"),
        ("API body limit removed", lambda c, e, cf: (c, e, cf.replace("\t\trequest_body {\n\t\t\tmax_size 1MiB\n\t\t}\n", "", 1)), "max_size 1MiB"),
        ("API body limit widened", lambda c, e, cf: (c, e, cf.replace("max_size 1MiB", "max_size 2MiB", 1)), "max_size 1MiB"),
        ("Matrix body timeout shortened", lambda c, e, cf: (c, e, cf.replace("read_body 300s", "read_body 10s")), "global options differ"),
        ("API body placeholder added", lambda c, e, cf: (c, e, cf.replace("handle @api {", "handle @api {\n\t\t@invalid_api_body not vars_regexp {http.request.body} (?s).*", 1)), "unreviewed directive in a handle"),
        ("API request buffering added", lambda c, e, cf: (c, e, cf.replace("reverse_proxy api-admission:8080 {", "reverse_proxy api-admission:8080 {\n\t\t\trequest_buffers 1MiB", 1)), "unreviewed reverse_proxy option"),
        ("Caddy bypasses api-admission and proxies directly to server:8000", lambda c, e, cf: (c, e, cf.replace("reverse_proxy api-admission:8080 {", "reverse_proxy server:8000 {", 1)), "proxies 'handle @api' to an unreviewed upstream 'server:8000'"),
        (
            "Caddy waits for the web client the split topology does not start",
            lambda c, e, cf: (c.replace("    depends_on:\n      server:\n        condition: service_healthy\n      room-access:",
                                        "    depends_on:\n      web:\n        condition: service_started\n      server:\n        condition: service_healthy\n      room-access:", 1), e, cf),
            "service 'caddy' must not wait for 'web': the split topology does not start the web client",
        ),
        (
            "the LiveKit media range is narrower than the firewall range",
            lambda c, e, cf: (c.replace('"50000-50200:50000-50200/udp"', '"50000-50060:50000-50060/udp"', 1), e, cf),
            "service 'livekit' must publish exactly the media ports of livekit.yaml: 7881:7881, 50000-50200:50000-50200/udp",
        ),
        (
            "LiveKit publishes its signalling port around Caddy",
            lambda c, e, cf: (c.replace('      - "7881:7881"\n', '      - "7881:7881"\n      - "7880:7880"\n', 1), e, cf),
            "service 'livekit' must publish exactly the media ports of livekit.yaml",
        ),
        (
            "LiveKit drops its TCP media fallback",
            lambda c, e, cf: (c.replace('      - "7881:7881"\n', '', 1), e, cf),
            "service 'livekit' must publish exactly the media ports of livekit.yaml",
        ),
        (
            "Synapse is not told which Compose files run",
            lambda c, e, cf: (c.replace(f"      {COMPOSE_TOPOLOGY_ENV_NAME}: single\n", "", 1), e, cf),
            f"service 'synapse' must set {COMPOSE_TOPOLOGY_ENV_NAME}: single",
        ),
        (
            "the base Compose file claims the split topology",
            lambda c, e, cf: (c.replace(f"      {COMPOSE_TOPOLOGY_ENV_NAME}: single\n", f"      {COMPOSE_TOPOLOGY_ENV_NAME}: split\n", 1), e, cf),
            f"service 'synapse' must set {COMPOSE_TOPOLOGY_ENV_NAME}: single",
        ),
        (
            "Synapse ignores the operator's topology",
            lambda c, e, cf: (c.replace(f"      {TOPOLOGY_ENV_NAME}: ${{{TOPOLOGY_ENV_NAME}:-single}}\n", "", 1), e, cf),
            f"service 'synapse' must consume {TOPOLOGY_ENV_NAME} with the default 'single'",
        ),
        (
            "the template defaults to the split topology",
            lambda c, e, cf: (c, e.replace(f"{TOPOLOGY_ENV_NAME}=single", f"{TOPOLOGY_ENV_NAME}=split", 1), cf),
            f".env.example must default {TOPOLOGY_ENV_NAME} to 'single'",
        ),
        (
            "the template drops internal server host from DJANGO_ALLOWED_HOSTS",
            lambda c, e, cf: (c, e.replace("DJANGO_ALLOWED_HOSTS=chat.example.org,127.0.0.1,server", "DJANGO_ALLOWED_HOSTS=chat.example.org,127.0.0.1", 1), cf),
            "public config key DJANGO_ALLOWED_HOSTS in .env.example must be 'chat.example.org,127.0.0.1,server'",
        ),
        (
            "server drops internal server host from DJANGO_ALLOWED_HOSTS fallback",
            lambda c, e, cf: (c.replace("      DJANGO_ALLOWED_HOSTS: ${DJANGO_ALLOWED_HOSTS:-${KODERA_DOMAIN:-chat.example.org},127.0.0.1,server}\n      DJANGO_SECRET_KEY:",
                                        "      DJANGO_ALLOWED_HOSTS: ${DJANGO_ALLOWED_HOSTS:-${KODERA_DOMAIN:-chat.example.org},127.0.0.1}\n      DJANGO_SECRET_KEY:", 1), e, cf),
            "service 'server' must admit internal host 'server' in DJANGO_ALLOWED_HOSTS fallback for tenant-agent polling",
        ),
        (
            "leak LIVEKIT_API_SECRET into server environment",
            lambda c, e, cf: (
                c.replace(
                    "      KODERA_EDITION: community\n",
                    "      KODERA_EDITION: community\n      LIVEKIT_API_SECRET: ${LIVEKIT_API_SECRET}\n",
                    1,
                ),
                e,
                cf,
            ),
            "ADR-0003 isolation violation: forbidden secret 'LIVEKIT_API_SECRET' in service 'server'",
        ),
        (
            "leak ROOM_ACCESS_MATRIX_TOKEN into migrate environment",
            lambda c, e, cf: (
                c.replace(
                    "      KODERA_BILLING_ENABLED: \"false\"\n",
                    "      KODERA_BILLING_ENABLED: \"false\"\n      ROOM_ACCESS_MATRIX_TOKEN: ${ROOM_ACCESS_MATRIX_TOKEN}\n",
                    1,
                ),
                e,
                cf,
            ),
            "ADR-0003 isolation violation: forbidden secret 'ROOM_ACCESS_MATRIX_TOKEN' in service 'migrate'",
        ),
        (
            "remove KODERA_BILLING_ENABLED false on server",
            lambda c, e, cf: (
                c.replace(
                    '      KODERA_EDITION: community\n      KODERA_BILLING_ENABLED: "false"',
                    '      KODERA_EDITION: community\n      KODERA_BILLING_ENABLED: "true"',
                    1,
                ),
                e,
                cf,
            ),
            'service \'server\' must set KODERA_BILLING_ENABLED to \'"false"\'',
        ),
        (
            "change KODERA_EDITION on server to enterprise",
            lambda c, e, cf: (
                c.replace(
                    "      KODERA_EDITION: community",
                    "      KODERA_EDITION: enterprise",
                    1,
                ),
                e,
                cf,
            ),
            "service 'server' must set KODERA_EDITION to 'community'",
        ),
        (
            "weaken server dependency on migrate completion",
            lambda c, e, cf: (
                c.replace(
                    "      migrate:\n        condition: service_completed_successfully",
                    "      migrate:\n        condition: service_started",
                    1,
                ),
                e,
                cf,
            ),
            "service 'server' must depend on 'migrate' with condition 'service_completed_successfully'",
        ),
        (
            "change migrate restart policy from no",
            lambda c, e, cf: (
                c.replace(
                    '    restart: "no"',
                    "    restart: always",
                    1,
                ),
                e,
                cf,
            ),
            'service \'migrate\' must set restart: "no"',
        ),
        (
            "change migrate dockerfile from Dockerfile.migrator",
            lambda c, e, cf: (
                c.replace(
                    "      dockerfile: Dockerfile.migrator",
                    "      dockerfile: Dockerfile",
                    1,
                ),
                e,
                cf,
            ),
            "service 'migrate' must build from 'Dockerfile.migrator'",
        ),
        (
            "remove healthcheck from server",
            lambda c, e, cf: (
                c.replace(
                    "    healthcheck:\n      test: [\"CMD-SHELL\", \"python -c \\\"import urllib.request; urllib.request.urlopen('http://127.0.0.1:8000/health/ready')\\\"\"]",
                    "    # healthcheck removed",
                    1,
                ),
                e,
                cf,
            ),
            "service 'server' must define a healthcheck block",
        ),
        (
            "remove required variable from .env.example",
            lambda c, e, cf: (
                c,
                re.sub(r"(?m)^KODERA_CONTACT_SEAL_KEY=.*\n?", "", e, count=1),
                cf,
            ),
            "missing variable in .env.example: KODERA_CONTACT_SEAL_KEY",
        ),
        (
            "non-placeholder secret in .env.example",
            lambda c, e, cf: (
                c,
                re.sub(
                    r"(?m)^DJANGO_SECRET_KEY=.*$",
                    "DJANGO_SECRET_KEY=real_production_secret_key_value_not_placeholder",
                    e,
                    count=1,
                ),
                cf,
            ),
            "non-placeholder secret value in .env.example for DJANGO_SECRET_KEY",
        ),
        (
            "remove KODERA_DOMAIN from caddy service",
            lambda c, e, cf: (
                c.replace(
                    "      KODERA_DOMAIN: ${KODERA_DOMAIN:-chat.example.org}\n",
                    "",
                    1,
                ),
                e,
                cf,
            ),
            "service 'caddy' must consume public config key 'KODERA_DOMAIN'",
        ),
        (
            "unpin the synapse image digest",
            lambda c, e, cf: (re.sub(r"(image: matrixdotorg/synapse:[^@\s]+)@sha256:[0-9a-f]{64}", r"\1", c, count=1), e, cf),
            "service 'synapse' image must be pinned as name:tag@sha256:<digest>",
        ),
        (
            "drop the memory limit of livekit",
            lambda c, e, cf: (drop_service_key(c, "livekit", "mem_limit"), e, cf),
            "service 'livekit' must set mem_limit",
        ),
        (
            "server stops requiring KODERA_AUTH_TRUST",
            lambda c, e, cf: (re.sub(r"(?m)^      KODERA_AUTH_TRUST: .*\n", "", c), e, cf),
            "service 'server' must require KODERA_AUTH_TRUST",
        ),
        (
            "web signs in at the stack's own domain",
            lambda c, e, cf: (
                c.replace(
                    "VITE_KEYCLOAK_URL: ${KODERA_OIDC_PROVIDER_ORIGIN:?",
                    "VITE_KEYCLOAK_URL: https://${KODERA_DOMAIN:-chat.example.org}  # ${KODERA_OIDC_PROVIDER_ORIGIN:?",
                    1,
                ),
                e,
                cf,
            ),
            "service 'web' must build VITE_KEYCLOAK_URL from KODERA_OIDC_PROVIDER_ORIGIN",
        ),
        (
            "KODERA_AUTH_TRUST gets a default in .env.example",
            lambda c, e, cf: (c, re.sub(r"(?m)^KODERA_AUTH_TRUST=.*$", "KODERA_AUTH_TRUST=[]", e, count=1), cf),
            "KODERA_AUTH_TRUST in .env.example must be a CHANGE_ME_ placeholder",
        ),
        (
            "KODERA_DISCOVERY_HMAC_KEY reverts to a hex placeholder in .env.example",
            lambda c, e, cf: (
                c,
                e.replace(
                    "KODERA_DISCOVERY_HMAC_KEY=CHANGE_ME_GENERATE_WITH_OPENSSL_RAND_BASE64_32",
                    "KODERA_DISCOVERY_HMAC_KEY=CHANGE_ME_GENERATE_WITH_OPENSSL_RAND_HEX_32",
                    1,
                ),
                cf,
            ),
            "KODERA_DISCOVERY_HMAC_KEY in .env.example must request 32-byte standard base64 (BASE64_32)",
        ),
    ]

    # The gate refuses what it cannot follow. Each construct below would otherwise get past a
    # reader that matches lines: a different quoting, an inline form, an indirection, another file.
    synapse_head = "  synapse:\n    mem_limit: 1g\n"
    server_edition = "      KODERA_EDITION: community\n"
    site_open = "{$KODERA_DOMAIN} {\n"
    api_matcher = "\t@api path /api/* /health/*\n"
    api_proxy = "\t\treverse_proxy api-admission:8080 {\n\t\t\timport client_address\n\t\t}\n"
    shadow_site = (
        "admin.example.org {\n\t@api path /agent/*\n\thandle @api {\n"
        "\t\treverse_proxy api-admission:8080 {\n\t\t\timport client_address\n\t\t}\n\t}\n}\n\n"
    )

    def compose_case(label: str, old: str, new: str, expected: str) -> tuple[str, MutationFn, str]:
        return (label, lambda c, e, cf: (c.replace(old, new, 1), e, cf), expected)

    def caddy_case(label: str, old: str, new: str, expected: str) -> tuple[str, MutationFn, str]:
        return (label, lambda c, e, cf: (c, e, cf.replace(old, new, 1)), expected)

    mutations += [
        compose_case("host networking, quoted", synapse_head, synapse_head + '    network_mode: "host"\n',
                     "service 'synapse' must not publish a port: network_mode is refused"),
        compose_case("host networking through another service", synapse_head, synapse_head + "    network_mode: service:caddy\n",
                     "service 'synapse' must not publish a port: network_mode is refused"),
        compose_case("a port published in inline form", synapse_head, synapse_head + '    ports: ["8008:8008"]\n',
                     "service 'synapse' must not publish a port: it is reached through Caddy only, and its listener believes"),
        compose_case("a port published under a quoted key", synapse_head, synapse_head + '    "ports":\n      - "8008:8008"\n',
                     "service 'synapse' must not publish a port: it is reached through Caddy only, and its listener believes"),
        (
            "a port published through a merge key",
            lambda c, e, cf: (
                c.replace("services:\n", 'x-published: &published\n  ports:\n    - "8008:8008"\n\nservices:\n', 1)
                .replace(synapse_head, synapse_head + "    <<: *published\n", 1), e, cf,
            ),
            "YAML anchors, aliases and merge keys are refused",
        ),
        compose_case("an alias without a merge key", server_edition, server_edition + "      KODERA_EXTRA: *shared\n",
                     "YAML anchors, aliases and merge keys are refused"),
        compose_case("an anchor on a service", "\n  server:\n    mem_limit", "\n  server: &api\n    mem_limit", "YAML anchors, aliases and merge keys are refused"),
        compose_case("an unreviewed extension field", "services:\n", 'x-defaults:\n  restart: always\n\nservices:\n',
                     "unreviewed top-level key 'x-defaults'"),
        compose_case("another Compose file is included", "services:\n", "include:\n  - extra.yml\n\nservices:\n",
                     "unreviewed top-level key 'include'"),
        compose_case("secrets loaded from a file into the API", "  server:\n    mem_limit: 768m\n", "  server:\n    mem_limit: 768m\n    env_file: .env\n",
                     "service 'server' uses an unreviewed key 'env_file'"),
        compose_case("a service extends another file", synapse_head, synapse_head + "    extends:\n      file: extra.yml\n      service: synapse\n",
                     "service 'synapse' uses an unreviewed key 'extends'"),
        compose_case("a privileged service", synapse_head, synapse_head + "    privileged: true\n",
                     "service 'synapse' uses an unreviewed key 'privileged'"),
        compose_case("a service written in flow form", "\n" + synapse_head, '\n  extra: {image: "postgres:17", ports: ["5432:5432"]}\n\n' + synapse_head,
                     "unsupported service definition"),
        compose_case("an environment written in flow form", "    environment:\n" + server_edition, "    environment: {KODERA_EDITION: community}\n",
                     "service 'server' must write 'environment' in block form"),
        compose_case("an environment written as a list", server_edition, server_edition + "      - EXTRA_TOKEN=${EXTRA_TOKEN}\n",
                     "environment must be a mapping of NAME: value"),
        compose_case("a key hidden by odd indentation", synapse_head, synapse_head + '     ports:\n       - "8008:8008"\n',
                     "indentation must be a multiple of two spaces"),
        compose_case("a service whose keys sit one level too deep", "\n" + synapse_head, '\n  extra:\n      image: postgres:17\n      ports:\n        - "5432:5432"\n\n' + synapse_head,
                     "service 'extra' must indent its keys by four spaces"),
        compose_case("a service defined twice", "\n  livekit:\n    mem_limit", '\n  synapse:\n    image: example/other:1\n\n  livekit:\n    mem_limit',
                     "service 'synapse' is defined twice"),
        compose_case("the Docker socket mounted into Synapse", "      - synapse_data:/data\n", "      - synapse_data:/data\n      - /var/run/docker.sock:/var/run/docker.sock\n",
                     "service 'synapse' has an unreviewed bind mount"),
        compose_case("a reviewed mount made writable", "/opt/kodera-policy:ro\n", "/opt/kodera-policy\n",
                     "service 'synapse' has an unreviewed bind mount"),
        compose_case("a volume in long form", "      - synapse_data:/data\n", "      - type: bind\n        source: /\n        target: /host\n",
                     "volumes must be short 'source:target' entries"),
        compose_case("tab indentation", synapse_head, synapse_head + "\tports:\n", "tab indentation is refused"),
        compose_case("an image built from somewhere else", "      context: ../..\n", "      context: https://example.org/other.git\n",
                     "service 'web' builds from an unreviewed context or Dockerfile"),
        compose_case("the API built from another Dockerfile", "      dockerfile: Dockerfile\n    restart: unless-stopped\n    environment:\n      KODERA_EDITION", "      dockerfile: Dockerfile.debug\n    restart: unless-stopped\n    environment:\n      KODERA_EDITION",
                     "service 'server' builds from an unreviewed context or Dockerfile"),
        caddy_case("a second site block shadows a matcher name and exposes the agent API", site_open, shadow_site + site_open,
                   "Caddyfile must not expose the agent API to the internet (got '/agent/*')"),
        caddy_case("a second site block", site_open, shadow_site + site_open, "Caddyfile must hold exactly one site block"),
        caddy_case("a matcher defined twice in one site block", api_matcher, api_matcher + "\t@api path /agent/*\n",
                   "Caddyfile defines the matcher '@api' twice in one site block"),
        caddy_case("a matcher in block form", api_matcher, "\t@api {\n\t\tpath /api/* /health/* /agent/*\n\t}\n",
                   "Caddyfile matcher '@api' must be a single-line path matcher"),
        caddy_case("a matcher that is not a path matcher", api_matcher, "\t@api not path /nothing\n",
                   "Caddyfile matcher '@api' must be a single-line path matcher"),
        caddy_case("a handle with an inline path", "\thandle @api {\n", "\thandle /agent/* {\n",
                   "Caddyfile has an unreviewed block in a site block: 'handle'"),
        caddy_case("directives imported from another file", site_open, site_open + "\timport extra.caddy\n",
                   "Caddyfile import 'extra.caddy' is not a snippet defined in this file"),
        caddy_case("site blocks imported from a directory", site_open, "import sites/*\n\n" + site_open,
                   "Caddyfile import 'sites/*' is not a snippet defined in this file"),
        caddy_case("an unknown snippet imported into an upstream", api_proxy, api_proxy.replace("import client_address", "import client_address\n\t\t\timport upstream_options"),
                   "Caddyfile import 'upstream_options' is not a snippet defined in this file"),
        caddy_case("a file imported inside a handle", "\thandle @api {\n", "\thandle @api {\n\t\timport /etc/caddy/extra\n",
                   "Caddyfile import '/etc/caddy/extra' is not a snippet defined in this file"),
        caddy_case("a snippet imported where it was not reviewed", site_open, site_open + "\timport client_address\n",
                   "Caddyfile imports a snippet outside a reverse_proxy block"),
        caddy_case("an allowed path rewritten onto the agent API", "\thandle @api {\n", "\thandle @api {\n\t\trewrite * /agent/v1/commands\n",
                   "Caddyfile has an unreviewed directive in a handle: 'rewrite'"),
        caddy_case("the reviewed rewrite moved to the API", "\thandle @api {\n", "\thandle @api {\n\t\trewrite * /token\n",
                   "Caddyfile rewrites a path in a handle that is not the reviewed one"),
        caddy_case("a prefix-stripping handle", "\thandle @api {\n\t\trequest_body {\n\t\t\tmax_size 1MiB\n\t\t}\n" + api_proxy + "\t}\n", "\thandle_path /internal/* {\n" + api_proxy + "\t}\n",
                   "Caddyfile has an unreviewed block in a site block: 'handle_path'"),
        caddy_case("an upstream option that was not reviewed", api_proxy,
                   api_proxy.replace("import client_address", "import client_address\n\t\t\theader_up Host internal.example.org"),
                   "Caddyfile has an unreviewed reverse_proxy option for 'api-admission:8080': 'header_up Host'"),
        caddy_case("the snippet gains a directive", "\theader_up -Forwarded\n", "\theader_up -Forwarded\n\theader_up X-Internal-Token secret\n",
                   "Caddyfile snippet 'client_address' differs from the reviewed one"),
        caddy_case("a security response header is dropped", '\theader ?X-Frame-Options "DENY"\n', "",
                   "Caddyfile response headers differ from the reviewed set"),
        caddy_case("an unconditional header duplicates upstream policy", '\theader ?Referrer-Policy "strict-origin-when-cross-origin"\n',
                   '\theader Referrer-Policy "strict-origin-when-cross-origin"\n',
                   "Caddyfile response headers differ from the reviewed set"),
        caddy_case("Permissions-Policy is dropped from Caddyfile", f'\theader ?Permissions-Policy "{PERMISSIONS_POLICY_VALUE}"\n', "",
                   "Caddyfile response headers differ from the reviewed set"),
        caddy_case("Server header suppression is dropped from Caddyfile", "\t\t-Server\n", "",
                   "Caddyfile response headers differ from the reviewed set"),
        caddy_case("deferred header application is dropped from Caddyfile", "\t\tdefer\n", "",
                   "Caddyfile response headers differ from the reviewed set"),
        caddy_case("Synapse Server header stripping is dropped from Caddyfile", "\t\t\theader_down -Server\n", "",
                   "Caddyfile must set the reviewed reverse_proxy option for 'synapse:8008': 'header_down -Server'"),
        caddy_case("Synapse CORS exposed Server stripping is dropped from Caddyfile", f"\t\t\t{SYNAPSE_STRIP_EXPOSED_SERVER}\n", "",
                   f"Caddyfile must set the reviewed reverse_proxy option for 'synapse:8008': '{SYNAPSE_STRIP_EXPOSED_SERVER}'"),
        caddy_case("Caddy's admin API is opened", "\temail {$KODERA_ACME_EMAIL}\n", "\temail {$KODERA_ACME_EMAIL}\n\tadmin 0.0.0.0:2019\n",
                   "Caddyfile global options differ from the reviewed ACME contact and request timeouts"),
        caddy_case("a directive outside every block", site_open, "debug\n\n" + site_open,
                   "Caddyfile has an unreviewed directive outside every block: 'debug'"),
        caddy_case("an unreviewed directive in the site block", "\tencode zstd gzip\n", "\tencode zstd gzip\n\tfile_server browse\n",
                   "Caddyfile has an unreviewed directive in a site block: 'file_server'"),
        caddy_case("a block left open", "\t\trespond 404\n\t}\n\n\t@api", "\t\trespond 404\n\n\t@api",
                   "Caddyfile leaves a block open"),
    ]

    for guard in (
        "../../packages/synapse-policy:/opt/kodera-policy:ro",
        "--no-index --no-deps --no-build-isolation",
        "PYTHONPATH: /tmp/kodera-policy",
        "python /opt/community/configure_synapse.py /data/homeserver.yaml",
    ):
        mutations.append((
            "remove Synapse policy guard " + guard,
            lambda c, e, cf, guard=guard: (c.replace(guard, "removed-policy-guard", 1), e, cf),
            "missing room-policy guard",
        ))

    for guard in (
        "python manage.py bootstrap_community_workspace --settings config.settings.deploy",
        'if [ -n "$$KODERA_DEFAULT_COMMUNITY_ORG_SLUG" ]; then',
    ):
        mutations.append((
            "remove canonical bootstrap guard " + guard,
            lambda c, e, cf, guard=guard: (c.replace(guard, "removed-bootstrap-guard", 1), e, cf),
            "service 'migrate' must",
        ))
    for key in COMMUNITY_KEYS:
        mutations.append((
            "remove Community bootstrap setting " + key,
            lambda c, e, cf, key=key: (c.replace("      " + key + ": ${" + key + ":-}\n", "", 1), e, cf),
            "service 'migrate' must consume " + key,
        ))
    for key in AGENT_ENV_NAMES:
        mutations.append((
            "leak isolated agent credential " + key,
            lambda c, e, cf, key=key: (c.replace("      KODERA_EDITION: community\n", "      KODERA_EDITION: community\n      " + key + ": ${" + key + "}\n", 1), e, cf),
            "ADR-0003 isolation violation: forbidden secret",
        ))
    mutations.append((
        "agent reconciliation mode removed",
        lambda c, e, cf: (c.replace("KODERA_APPS: matrix", "KODERA_APPS: docs,meet", 1), e, cf),
        "tenant-agent must use Matrix-only reconciliation",
    ))

    # Hardening invariants. Each mutation is refused by the name of the invariant it breaks.
    synthetic_hex = "0123456789abcdef" * 4
    synapse_db_password = "${" + SYNAPSE_DB_ENV_NAME + ":?Set " + SYNAPSE_DB_ENV_NAME + " in .env}"
    mutations += [
        (
            "Synapse falls back to SQLite: its database dependency is removed",
            lambda c, e, cf: (c.replace("    depends_on:\n      synapse-db:\n        condition: service_healthy\n", "", 1), e, cf),
            "Synapse must run on PostgreSQL: service 'synapse' must wait for a healthy 'synapse-db'",
        ),
        (
            "Synapse falls back to SQLite: its database credential is removed",
            lambda c, e, cf: (c.replace("      PGPASSWORD: " + synapse_db_password + "\n", "", 1), e, cf),
            "Synapse must run on PostgreSQL: service 'synapse' must read PGPASSWORD",
        ),
        (
            "Synapse falls back to SQLite: its database service is removed",
            lambda c, e, cf: (c.replace("  synapse-db:\n", "  synapse-cache:\n", 1), e, cf),
            "missing required service 'synapse-db'",
        ),
        (
            "Synapse shares the server's database credential",
            lambda c, e, cf: (c.replace("      PGPASSWORD: " + synapse_db_password, "      PGPASSWORD: ${POSTGRES_PASSWORD:?shared}", 1), e, cf),
            "Synapse must run on PostgreSQL: service 'synapse' must not hold the server's database credential",
        ),
        (
            "Synapse's database loses the C collation",
            lambda c, e, cf: (c.replace(" --lc-collate=C --lc-ctype=C", "", 1), e, cf),
            "Synapse must run on PostgreSQL: service 'synapse-db' must initialise the C collation",
        ),
        (
            "Synapse's database credential reaches the API",
            lambda c, e, cf: (c.replace("      KODERA_EDITION: community\n", "      KODERA_EDITION: community\n      PGPASSWORD: ${" + SYNAPSE_DB_ENV_NAME + "}\n", 1), e, cf),
            f"ADR-0003 isolation violation: forbidden secret '{SYNAPSE_DB_ENV_NAME}' in service 'server'",
        ),
        (
            "federation is open by default: the template ships an allowlist",
            lambda c, e, cf: (c, re.sub(r"(?m)^" + FEDERATION_ENV_NAME + r"=.*$", FEDERATION_ENV_NAME + "=matrix.org", e, count=1), cf),
            "federation must be closed by default: " + FEDERATION_ENV_NAME + " must be empty in .env.example",
        ),
        (
            "federation is open by default: compose defaults the allowlist",
            lambda c, e, cf: (("${" + FEDERATION_ENV_NAME + ":-matrix.org}").join(c.rsplit("${" + FEDERATION_ENV_NAME + ":-}", 1)), e, cf),
            "federation must be closed by default: service 'synapse' must consume " + FEDERATION_ENV_NAME,
        ),
        (
            "tenant agent defaults global partner admission",
            lambda c, e, cf: (c.replace("${" + FEDERATION_ENV_NAME + ":-}", "${" + FEDERATION_ENV_NAME + ":-matrix.org}", 1), e, cf),
            "tenant-agent partner policy must consume " + FEDERATION_ENV_NAME + " with an empty default",
        ),
        (
            "tenant agent defaults a partner channel",
            lambda c, e, cf: (c.replace("${KODERA_MATRIX_PARTNER_CHANNELS:-}", "${KODERA_MATRIX_PARTNER_CHANNELS:-unsafe}", 1), e, cf),
            "tenant-agent partner policy must consume KODERA_MATRIX_PARTNER_CHANNELS with an empty default",
        ),
        (
            "template enables partner channels",
            lambda c, e, cf: (c, e.replace("KODERA_MATRIX_PARTNER_CHANNELS=", "KODERA_MATRIX_PARTNER_CHANNELS=unsafe", 1), cf),
            "partner channels must be closed by default in .env.example",
        ),
        (
            "federation is open by default: Caddy routes every Matrix path",
            lambda c, e, cf: (
                c,
                e,
                cf.replace(
                    "/_matrix/client/* /_matrix/media/v3/upload /_matrix/media/v3/upload/* /_matrix/media/v1/create /_matrix/media/v3/config",
                    "/_matrix/*",
                    1,
                ),
            ),
            "federation must be closed by default: Caddyfile must route only the Matrix client API",
        ),
        (
            "unauthenticated legacy Matrix media v3 download is exposed on Caddyfile",
            lambda c, e, cf: (c, e, cf.replace("/_synapse/client/*\n", "/_synapse/client/* /_matrix/media/v3/download/*\n", 1)),
            "never federation, key or admin routes (got '/_matrix/media/v3/download/*')",
        ),
        (
            "unauthenticated legacy Matrix media r0 download is exposed on Caddyfile",
            lambda c, e, cf: (c, e, cf.replace("/_synapse/client/*\n", "/_synapse/client/* /_matrix/media/r0/download/*\n", 1)),
            "never federation, key or admin routes (got '/_matrix/media/r0/download/*')",
        ),
        (
            "wildcard Matrix media route is re-opened on Caddyfile",
            lambda c, e, cf: (c, e, cf.replace("/_synapse/client/*\n", "/_synapse/client/* /_matrix/media/*\n", 1)),
            "never federation, key or admin routes (got '/_matrix/media/*')",
        ),
        (
            "single-origin Synapse keeps granting wildcard CORS",
            lambda c, e, cf: (c, e, cf.replace(f"\t\t\t{SINGLE_SYNAPSE_CORS}\n", "", 1)),
            f"Caddyfile must set the reviewed reverse_proxy option for 'synapse:8008': '{SINGLE_SYNAPSE_CORS}'",
        ),
        (
            "single-origin Synapse sets wildcard Access-Control-Allow-Origin",
            lambda c, e, cf: (c, e, cf.replace(SINGLE_SYNAPSE_CORS, 'header_down Access-Control-Allow-Origin "*"', 1)),
            "Caddyfile has an unreviewed reverse_proxy option for 'synapse:8008': 'header_down Access-Control-Allow-Origin'",
        ),
        (
            "federation is open by default: Caddy routes the federation API",
            lambda c, e, cf: (c, e, cf.replace("/_synapse/client/*\n", "/_synapse/client/* /_matrix/federation/* /_matrix/key/*\n", 1)),
            "never federation, key or admin routes (got '/_matrix/federation/*')",
        ),
        (
            "the Synapse admin API is routed to the internet",
            lambda c, e, cf: (c, e, cf.replace("/_synapse/client/*\n", "/_synapse/client/* /_synapse/admin/*\n", 1)),
            "never federation, key or admin routes (got '/_synapse/admin/*')",
        ),
        (
            "federation is open by default: the federation port is published",
            lambda c, e, cf: (c.replace('      - "7881:7881"\n', '      - "7881:7881"\n      - "8448:8448"\n', 1), e, cf),
            "docker-compose.yml must not publish the federation port 8448",
        ),
        (
            "the agent API is exposed again",
            lambda c, e, cf: (c, e, cf.replace("@api path /api/* /health/*", "@api path /api/* /health/* /agent/*", 1)),
            "Caddyfile must not expose the agent API to the internet (got '/agent/*')",
        ),
        (
            "the agent API is exposed through its own handle",
            lambda c, e, cf: (c, e, cf.replace("\t\trespond 404\n\t}\n\n\t@api", "\t\treverse_proxy api-admission:8080\n\t}\n\n\t@api", 1)),
            "Caddyfile must not expose the agent API to the internet (got '/agent')",
        ),
        (
            "the client address override is removed from the Synapse upstream",
            lambda c, e, cf: (
                c,
                e,
                cf.replace(
                    f"reverse_proxy synapse:8008 {{\n\t\t\timport client_address\n\t\t\t{SINGLE_SYNAPSE_CORS}\n\t\t\t{SYNAPSE_STRIP_SERVER}\n\t\t\t{SYNAPSE_STRIP_EXPOSED_SERVER}\n\t\t}}",
                    f"reverse_proxy synapse:8008 {{\n\t\t\t{SINGLE_SYNAPSE_CORS}\n\t\t\t{SYNAPSE_STRIP_SERVER}\n\t\t\t{SYNAPSE_STRIP_EXPOSED_SERVER}\n\t\t}}",
                    1,
                ),
            ),
            "Caddyfile must overwrite X-Forwarded-For with the peer address for 'synapse:8008'",
        ),
        (
            "the client address override is removed from every upstream",
            lambda c, e, cf: (c, e, cf.replace("\theader_up X-Forwarded-For {remote_host}\n", "", 1)),
            "Caddyfile must overwrite X-Forwarded-For with the peer address for 'api-admission:8080'",
        ),
        (
            "the client's own X-Forwarded-For is passed on",
            lambda c, e, cf: (c, e, cf.replace("header_up X-Forwarded-For {remote_host}", "header_up X-Forwarded-For {header.X-Forwarded-For}", 1)),
            "Caddyfile must overwrite X-Forwarded-For with the peer address for 'synapse:8008'",
        ),
        (
            "the client's X-Forwarded-For is appended to the override",
            lambda c, e, cf: (c, e, cf.replace("\theader_up X-Forwarded-For {remote_host}\n", "\theader_up X-Forwarded-For {remote_host}\n\theader_up +X-Forwarded-For {header.X-Forwarded-For}\n", 1)),
            "Caddyfile must overwrite X-Forwarded-For with the peer address for 'synapse:8008'",
        ),
        (
            "a forged X-Real-IP reaches an upstream",
            lambda c, e, cf: (c, e, cf.replace("\theader_up -X-Real-IP\n", "", 1)),
            "Caddyfile must drop the client-supplied header for 'synapse:8008': 'header_up -X-Real-IP'",
        ),
        (
            "trusted_proxies believes every address",
            lambda c, e, cf: (c, e, cf.replace("\temail {$KODERA_ACME_EMAIL}\n", "\temail {$KODERA_ACME_EMAIL}\n\tservers {\n\t\ttrusted_proxies static 0.0.0.0/0\n\t}\n", 1)),
            "Caddyfile must not declare trusted_proxies",
        ),
        (
            "trusted_proxies believes a private range",
            lambda c, e, cf: (c, e, cf.replace("\temail {$KODERA_ACME_EMAIL}\n", "\temail {$KODERA_ACME_EMAIL}\n\tservers {\n\t\ttrusted_proxies static private_ranges\n\t}\n", 1)),
            "Caddyfile must not declare trusted_proxies",
        ),
        (
            "trusted_proxies is set on one upstream",
            lambda c, e, cf: (c, e, cf.replace("\theader_up -Forwarded\n", "\theader_up -Forwarded\n\ttrusted_proxies 10.0.0.0/8\n", 1)),
            "Caddyfile must not declare trusted_proxies",
        ),
        (
            "the Synapse port is published on the host",
            lambda c, e, cf: (c.replace("      PYTHONPATH: /tmp/kodera-policy\n", "      PYTHONPATH: /tmp/kodera-policy\n    ports:\n      - \"8008:8008\"\n", 1), e, cf),
            "service 'synapse' must not publish a port: it is reached through Caddy only, and its listener believes the address Caddy forwards",
        ),
        (
            "Synapse joins the host network",
            lambda c, e, cf: (c.replace("  synapse:\n    mem_limit: 1g\n", "  synapse:\n    mem_limit: 1g\n    network_mode: host\n", 1), e, cf),
            "service 'synapse' must not publish a port",
        ),
        (
            "the API port is published on the host",
            lambda c, e, cf: (c.replace("      KODERA_EDITION: community\n", "      KODERA_EDITION: community\n    ports:\n      - \"8000:8000\"\n", 1), e, cf),
            "service 'server' must not publish a port",
        ),
        (
            "an unreviewed route reaches the API",
            lambda c, e, cf: (c, e, cf.replace("@api path /api/* /health/*", "@api path /api/* /health/* /admin/*", 1)),
            "Caddyfile exposes an unreviewed route to 'api-admission:8080': '/admin/*'",
        ),
        (
            "Apple Universal Links association route is removed from Caddyfile",
            lambda c, e, cf: (
                c,
                e,
                cf.replace(" /.well-known/apple-app-site-association", "", 1),
            ),
            "Caddyfile must proxy mobile association route '/.well-known/apple-app-site-association' to 'api-admission:8080'",
        ),
        (
            "Android App Links assetlinks.json route is removed from Caddyfile",
            lambda c, e, cf: (
                c,
                e,
                cf.replace(" /.well-known/assetlinks.json", "", 1),
            ),
            "Caddyfile must proxy mobile association route '/.well-known/assetlinks.json' to 'api-admission:8080'",
        ),
        (
            "mobile association handle block is removed from Caddyfile",
            lambda c, e, cf: (
                c,
                e,
                cf.replace(
                    "\t# Exact mobile association routes only; /.well-known/matrix/* stays on web:8080.\n"
                    "\t@mobile_association path /.well-known/apple-app-site-association /.well-known/assetlinks.json\n"
                    "\thandle @mobile_association {\n"
                    "\t\trequest_body {\n\t\t\tmax_size 1MiB\n\t\t}\n"
                    "\t\treverse_proxy api-admission:8080 {\n"
                    "\t\t\timport client_address\n"
                    "\t\t}\n"
                    "\t}\n",
                    "",
                    1,
                ),
            ),
            "Caddyfile must proxy mobile association route '/.well-known/apple-app-site-association' to 'api-admission:8080'",
        ),
        (
            "wildcard /.well-known/* steals Matrix discovery from web:8080",
            lambda c, e, cf: (
                c,
                e,
                cf.replace(
                    "@mobile_association path /.well-known/apple-app-site-association /.well-known/assetlinks.json",
                    "@mobile_association path /.well-known/*",
                    1,
                ),
            ),
            "Caddyfile exposes an unreviewed route to 'api-admission:8080': '/.well-known/*'",
        ),
        (
            "the staff plane is exposed on Community customer ingress",
            lambda c, e, cf: (
                c,
                e,
                cf.replace("@api path /api/* /health/*", "@api path /api/* /health/* /staff/*", 1),
            ),
            "Caddyfile must not expose the staff plane to the internet (got '/staff/*')",
        ),
        (
            "the staff plane 404 guard is removed from Caddyfile",
            lambda c, e, cf: (
                c,
                e,
                cf.replace("@internal path /agent /agent/* /staff /staff/*", "@internal path /agent /agent/*", 1),
            ),
            "Caddyfile must answer 404 on internal or staff path '/staff/*'",
        ),
        (
            "the catch-all proxies to the API",
            lambda c, e, cf: (c, e, cf.replace("reverse_proxy web:8080", "reverse_proxy server:8000", 1)),
            "Caddyfile catch-all must proxy to 'web:8080' only",
        ),
        (
            "a secret-looking default under an innocent name",
            lambda c, e, cf: (c, re.sub(r"(?m)^KODERA_OIDC_CLIENT_ID=.*$", "KODERA_OIDC_CLIENT_ID=" + synthetic_hex, e, count=1), cf),
            "secret-looking default in .env.example for KODERA_OIDC_CLIENT_ID",
        ),
        (
            "a secret default in the compose file",
            lambda c, e, cf: (c.replace("      POSTGRES_PASSWORD: " + synapse_db_password, "      POSTGRES_PASSWORD: ${" + SYNAPSE_DB_ENV_NAME + ":-synapse}", 1), e, cf),
            f"secret default in docker-compose.yml for {SYNAPSE_DB_ENV_NAME}",
        ),
        (
            "a literal secret in the compose file",
            lambda c, e, cf: (c.replace("      POSTGRES_PASSWORD: " + synapse_db_password, "      POSTGRES_PASSWORD: synapse", 1), e, cf),
            "literal secret in docker-compose.yml: service 'synapse-db' sets POSTGRES_PASSWORD",
        ),
        (
            "the Synapse database password becomes a readable default",
            lambda c, e, cf: (c, re.sub(r"(?m)^" + SYNAPSE_DB_ENV_NAME + r"=.*$", SYNAPSE_DB_ENV_NAME + "=synapse", e, count=1), cf),
            f"non-placeholder secret value in .env.example for {SYNAPSE_DB_ENV_NAME}",
        ),
    ]

    preflight_cases: list[tuple[str, Callable[[str], str], str]] = [
        ("a placeholder is left", lambda env: env, "DJANGO_SECRET_KEY still holds a CHANGE_ME_ placeholder"),
        ("a key is missing", lambda env: re.sub(r"(?m)^LIVEKIT_API_SECRET=.*\n?", "", env), "LIVEKIT_API_SECRET is not set"),
        ("the trust is not JSON", lambda env: re.sub(r"(?m)^KODERA_AUTH_TRUST=.*$", "KODERA_AUTH_TRUST=keycloak", env), "KODERA_AUTH_TRUST is not a JSON list"),
        ("the trust is empty", lambda env: re.sub(r"(?m)^KODERA_AUTH_TRUST=.*$", "KODERA_AUTH_TRUST='[]'", env), "KODERA_AUTH_TRUST must list at least one issuer"),
        (
            "the issuer is loopback",
            lambda env: env.replace("https://id.example.net/realms/acme", "http://localhost:8080/realms/acme"),
            "KODERA_AUTH_TRUST entry 0 issuer is not a public https URL",
        ),
        (
            "the collaboration key is hex, not 32 bytes of base64url",
            lambda env: re.sub(r"(?m)^KODERA_COLLAB_TICKET_KEY=.*$", "KODERA_COLLAB_TICKET_KEY=" + "ab" * 32, env),
            "KODERA_COLLAB_TICKET_KEY must be 32 random bytes in URL-safe base64",
        ),
        (
            "a seal key is too short",
            lambda env: re.sub(r"(?m)^KODERA_CONTACT_SEAL_KEY=.*$", "KODERA_CONTACT_SEAL_KEY=" + base64.urlsafe_b64encode(bytes(16)).decode(), env),
            "KODERA_CONTACT_SEAL_KEY must be 32 random bytes in URL-safe base64",
        ),
        (
            "the discovery HMAC key is 64-char hex, not standard base64",
            lambda env: re.sub(r"(?m)^KODERA_DISCOVERY_HMAC_KEY=.*$", "KODERA_DISCOVERY_HMAC_KEY=" + "ab" * 32, env),
            "KODERA_DISCOVERY_HMAC_KEY must be 32 random bytes in canonical 44-character standard base64",
        ),
        (
            "the discovery HMAC key uses URL-safe base64 instead of standard base64",
            lambda env: re.sub(
                r"(?m)^KODERA_DISCOVERY_HMAC_KEY=.*$",
                "KODERA_DISCOVERY_HMAC_KEY=" + base64.urlsafe_b64encode(b"\xfb\xff" * 16).decode("ascii"),
                env,
            ),
            "KODERA_DISCOVERY_HMAC_KEY must be 32 random bytes in canonical 44-character standard base64",
        ),
        (
            "the discovery HMAC key is non-canonical standard base64",
            lambda env: re.sub(r"(?m)^KODERA_DISCOVERY_HMAC_KEY=.*$", "KODERA_DISCOVERY_HMAC_KEY=" + "A" * 42 + "B=", env),
            "KODERA_DISCOVERY_HMAC_KEY must be 32 random bytes in canonical 44-character standard base64",
        ),
        (
            "the discovery HMAC key is unpadded 43-char base64",
            lambda env: re.sub(
                r"(?m)^KODERA_DISCOVERY_HMAC_KEY=.*$",
                "KODERA_DISCOVERY_HMAC_KEY=" + base64.b64encode(bytes(32)).decode("ascii").rstrip("="),
                env,
            ),
            "KODERA_DISCOVERY_HMAC_KEY must be 32 random bytes in canonical 44-character standard base64",
        ),
        (
            "the provider origin is plain http",
            lambda env: re.sub(r"(?m)^KODERA_OIDC_PROVIDER_ORIGIN=.*$", "KODERA_OIDC_PROVIDER_ORIGIN=http://id.example.net", env),
            "KODERA_OIDC_PROVIDER_ORIGIN is not a public https origin",
        ),
        (
            "API ingress subnet uses a public CIDR",
            lambda env: re.sub(r"(?m)^KODERA_API_INGRESS_SUBNET=.*$", "KODERA_API_INGRESS_SUBNET=198.51.100.0/28", env),
            "KODERA_API_INGRESS_SUBNET must be a strict private IPv4 subnet (/24 to /29)",
        ),
        (
            "Caddy API address sits outside KODERA_API_INGRESS_SUBNET",
            lambda env: re.sub(r"(?m)^KODERA_CADDY_API_ADDRESS=.*$", "KODERA_CADDY_API_ADDRESS=172.30.241.2", env),
            "KODERA_CADDY_API_ADDRESS must be a usable container IPv4 address inside KODERA_API_INGRESS_SUBNET",
        ),
        (
            "Caddy API address collides with the bridge gateway .1",
            lambda env: re.sub(r"(?m)^KODERA_CADDY_API_ADDRESS=.*$", "KODERA_CADDY_API_ADDRESS=172.30.240.1", env),
            "KODERA_CADDY_API_ADDRESS must be a usable container IPv4 address inside KODERA_API_INGRESS_SUBNET",
        ),
        (
            "Server API address sits outside KODERA_API_INGRESS_SUBNET",
            lambda env: re.sub(r"(?m)^KODERA_SERVER_API_ADDRESS=.*$", "KODERA_SERVER_API_ADDRESS=172.30.241.3", env),
            "KODERA_SERVER_API_ADDRESS must be a usable container IPv4 address inside KODERA_API_INGRESS_SUBNET",
        ),
        (
            "Server API address collides with KODERA_CADDY_API_ADDRESS",
            lambda env: re.sub(r"(?m)^KODERA_SERVER_API_ADDRESS=.*$", "KODERA_SERVER_API_ADDRESS=172.30.240.2", env),
            "KODERA_CADDY_API_ADDRESS and KODERA_SERVER_API_ADDRESS must be distinct usable container IPv4 addresses",
        ),
        (
            "Admission API address sits outside KODERA_API_INGRESS_SUBNET",
            lambda env: re.sub(r"(?m)^KODERA_ADMISSION_API_ADDRESS=.*$", "KODERA_ADMISSION_API_ADDRESS=172.30.241.4", env),
            "KODERA_ADMISSION_API_ADDRESS must be a usable container IPv4 address inside KODERA_API_INGRESS_SUBNET",
        ),
        (
            "Admission API address collides with KODERA_CADDY_API_ADDRESS",
            lambda env: re.sub(r"(?m)^KODERA_ADMISSION_API_ADDRESS=.*$", "KODERA_ADMISSION_API_ADDRESS=172.30.240.2", env),
            "KODERA_ADMISSION_API_ADDRESS must be distinct from KODERA_CADDY_API_ADDRESS and KODERA_SERVER_API_ADDRESS",
        ),
        (
            "Admission API address collides with KODERA_SERVER_API_ADDRESS",
            lambda env: re.sub(r"(?m)^KODERA_ADMISSION_API_ADDRESS=.*$", "KODERA_ADMISSION_API_ADDRESS=172.30.240.3", env),
            "KODERA_ADMISSION_API_ADDRESS must be distinct from KODERA_CADDY_API_ADDRESS and KODERA_SERVER_API_ADDRESS",
        ),
        (
            "KODERA_ATTACHMENT_BASE is a bare origin without bucket path",
            lambda env: re.sub(r"(?m)^KODERA_ATTACHMENT_BASE=.*$", "KODERA_ATTACHMENT_BASE=https://media.example.net/", env),
            "KODERA_ATTACHMENT_BASE must be a dedicated public https://<host>/<path>/ prefix outside the Core API and OIDC origins",
        ),
        (
            "KODERA_ATTACHMENT_BASE reuses the OIDC provider origin",
            lambda env: re.sub(r"(?m)^KODERA_ATTACHMENT_BASE=.*$", "KODERA_ATTACHMENT_BASE=https://id.example.net/bucket/", env),
            "KODERA_ATTACHMENT_BASE must be a dedicated public https://<host>/<path>/ prefix outside the Core API and OIDC origins",
        ),
        (
            "KODERA_ATTACHMENT_BASE reuses the single-origin Core API domain",
            lambda env: re.sub(
                r"(?m)^KODERA_DOMAIN=.*$",
                "KODERA_DOMAIN=chat.example.net",
                re.sub(r"(?m)^KODERA_ATTACHMENT_BASE=.*$", "KODERA_ATTACHMENT_BASE=https://chat.example.net/bucket/", env),
            ),
            "KODERA_ATTACHMENT_BASE must be a dedicated public https://<host>/<path>/ prefix outside the Core API and OIDC origins",
        ),
    ]
    trust = '[{"lane":"customer","issuer":"https://id.example.net/realms/acme","generation":"g1","expires_at":4102444800,"public_jwks":{"keys":[]}}]'
    filled = "\n".join(
        f"{key}='{trust}'" if key == "KODERA_AUTH_TRUST"
        else f"{key}=https://id.example.net" if key == "KODERA_OIDC_PROVIDER_ORIGIN"
        else f"{key}=" if key in ("KODERA_CORE_AUTHORITY_ORIGIN", "KODERA_CHANNEL_GOVERNANCE_ENABLED", "KODERA_GOVERNANCE_AUTHORITY_CONFIGURED", "KODERA_STAFF_ISSUER", FEDERATION_ENV_NAME, FEDERATION_MODE_ENV_NAME, "KODERA_MATRIX_PARTNER_CHANNELS", SYNAPSE_OIDC_ISSUER_ENV_NAME)
        else f"{key}=" if key in ("KODERA_APP_ORIGIN", "KODERA_COMMUNITY_ORIGIN", "KODERA_CONSOLE_CLIENT_ID", "KODERA_IOS_APP_IDS", "KODERA_ANDROID_ASSETLINKS_SHA256", "KODERA_ATTACHMENT_BASE")
        else f"{key}=console" if key == "KODERA_OIDC_CLIENT_ID"
        else f"{key}=media_secrets" if key == "KODERA_MEDIA_SECRETS_SOURCE"
        else f"{key}=172.30.240.0/28" if key == "KODERA_API_INGRESS_SUBNET"
        else f"{key}=172.30.240.2" if key == "KODERA_CADDY_API_ADDRESS"
        else f"{key}=172.30.240.3" if key == "KODERA_SERVER_API_ADDRESS"
        else f"{key}=172.30.240.4" if key == "KODERA_ADMISSION_API_ADDRESS"
        else f"{key}=false" if key == "LIVEKIT_TURN_ENABLED"
        else f"{key}=" if key in TURN_ENV_KEYS
        else f"{key}=single" if key == TOPOLOGY_ENV_NAME
        else f"{key}=" if key in (*COMMUNITY_KEYS, *AGENT_ENV_NAMES, SYNAPSE_OIDC_ENV_NAME)
        else f"{key}={base64.urlsafe_b64encode(bytes([i % 256]) * 32).decode('ascii')}" if "BASE64URL_32" in value
        else f"{key}={base64.b64encode(bytes([i % 256]) * 32).decode('ascii')}" if "BASE64_32" in value
        else f"{key}=filled-value-{i}"
        for i, (key, value) in enumerate(parse_env_example(env_text)[0].items())
    ) + "\n"
    credential_pairs = (
        ("POSTGRES_PASSWORD", "KODERA_API_DATABASE_PASSWORD"),
        ("POSTGRES_PASSWORD", "KODERA_COLLAB_DATABASE_PASSWORD"),
        ("KODERA_API_DATABASE_PASSWORD", "KODERA_COLLAB_DATABASE_PASSWORD"),
    )
    for left, right in credential_pairs:
        shared = parse_env_example(filled)[0][left]
        reused = re.sub(r"(?m)^" + right + r"=.*$", right + "='" + shared + "'", filled)
        if "database passwords must be independent" not in preflight_env(env_text, reused):
            print("[FAIL] preflight accepted database credential reuse", file=sys.stderr)
            return 1
    if preflight_env(env_text, filled):
        print(f"[FAIL] preflight refuses a complete .env: {preflight_env(env_text, filled)}", file=sys.stderr)
        return 1
    governed = filled
    for key, value in {
        "KODERA_CHANNEL_GOVERNANCE_ENABLED": "true",
        "KODERA_GOVERNANCE_AUTHORITY_CONFIGURED": "true",
        "KODERA_CORE_AUTHORITY_ORIGIN": "https://core.example.org",
        "KODERA_AGENT_TOKEN": "synthetic-agent",
        "KODERA_SYNAPSE_TOKEN": "synthetic-synapse",
    }.items():
        governed = re.sub(r"(?m)^" + key + r"=.*$", key + "=" + value, governed)
    if preflight_env(env_text, governed):
        print("[FAIL] preflight refuses an isolated governed deployment", file=sys.stderr)
        return 1
    for label, mutate, expected in preflight_cases:
        source = env_text if label == "a placeholder is left" else filled
        got = preflight_env(env_text, mutate(source))
        if expected not in got:
            print(f"[FAIL] preflight case '{label}' did not report the expected error", file=sys.stderr)
            return 1
        if any("filled-value" in err or quotes_host(err, "example.net") for err in got):
            print(f"[FAIL] preflight case '{label}' printed a value", file=sys.stderr)
            return 1

    # Topologies: an .env that predates the setting runs `single`; `split` needs the API host.
    def setting(env: str, key: str, value: str) -> str:
        return re.sub(r"(?m)^" + key + r"=.*$", key + "=" + value, env)

    split_env = setting(setting(setting(setting(filled, TOPOLOGY_ENV_NAME, "split"), "KODERA_DOMAIN", "chat.example.net"),
                                "KODERA_MATRIX_DOMAIN", "example.net"), "DJANGO_ALLOWED_HOSTS", "api.example.net,127.0.0.1,server")
    topology_accepted = (
        ("an .env written before topologies existed", re.sub(r"(?m)^" + TOPOLOGY_ENV_NAME + r"=.*\n?", "", filled)),
        ("a split deployment with a second web origin", setting(split_env, "KODERA_APP_ORIGIN", "https://app.example.net")),
        ("a split deployment predating the app origin", split_env.replace("KODERA_APP_ORIGIN=\n", "")),
        ("an empty topology", setting(filled, TOPOLOGY_ENV_NAME, "")),
        ("the split topology with its API and internal server hosts", split_env),
    )
    topology_refused = (
        ("a second web origin on single", setting(filled, "KODERA_APP_ORIGIN", "https://app.example.net"),
         "KODERA_APP_ORIGIN requires the split topology"),
        *(("an app origin outside the tenant subdomains", setting(split_env, "KODERA_APP_ORIGIN", "https://" + host),
           "KODERA_APP_ORIGIN must be a subdomain of KODERA_MATRIX_DOMAIN")
          for host in ("app.example.org", "example.net", "notexample.net")),
        *(("a malformed app origin", setting(split_env, "KODERA_APP_ORIGIN", value),
           "KODERA_APP_ORIGIN must be an exact public HTTPS origin")
          for value in ("http://app.example.net", "https://u:p@app.example.net", "https://@app.example.net",
                        "https://app.example.net:443", "https://app.example.net/", "https://app.example.net/path",
                        "https://app.example.net?", "https://app.example.net#", "https://*.example.net",
                        "https://app.example.net,https://alt.example.net", "https://app.internal")),
        *(("a reserved app origin", setting(split_env, "KODERA_APP_ORIGIN", "https://" + host),
           "KODERA_APP_ORIGIN must be distinct from the primary web, API, Matrix, LiveKit and OIDC hosts")
          for host in ("chat.example.net", "api.example.net", "matrix.chat.example.net", "livekit.chat.example.net", "id.example.net")),
        ("an unknown topology", setting(filled, TOPOLOGY_ENV_NAME, "both"), f"{TOPOLOGY_ENV_NAME} must be single or split"),
        ("a topology in another case", setting(filled, TOPOLOGY_ENV_NAME, "Split"), f"{TOPOLOGY_ENV_NAME} must be single or split"),
        ("split with the single-origin allowed hosts", setting(split_env, "DJANGO_ALLOWED_HOSTS", "chat.example.net,127.0.0.1,server"),
         "DJANGO_ALLOWED_HOSTS must be api.<KODERA_MATRIX_DOMAIN>,127.0.0.1,server in the split topology"),
        ("split missing internal server host for tenant-agent", setting(split_env, "DJANGO_ALLOWED_HOSTS", "api.example.net,127.0.0.1"),
         "DJANGO_ALLOWED_HOSTS must be api.<KODERA_MATRIX_DOMAIN>,127.0.0.1,server in the split topology"),
        ("split admitting a wildcard host", setting(split_env, "DJANGO_ALLOWED_HOSTS", "*"),
         "DJANGO_ALLOWED_HOSTS must be api.<KODERA_MATRIX_DOMAIN>,127.0.0.1,server in the split topology"),
        ("split with a web origin outside the base domain", setting(split_env, "KODERA_DOMAIN", "chat.example.com"),
         "KODERA_DOMAIN must be a subdomain of KODERA_MATRIX_DOMAIN in the split topology"),
        ("split with the web origin on the base domain itself", setting(split_env, "KODERA_DOMAIN", "example.net"),
         "KODERA_DOMAIN must be a subdomain of KODERA_MATRIX_DOMAIN in the split topology"),
    )
    if not preflight_env(env_text, split_env, shell_environment={"KODERA_APP_ORIGIN": "https://api.example.net"}):
        print("[FAIL] preflight accepted a conflicting exported app origin", file=sys.stderr)
        return 1
    for label, env in topology_accepted:
        if preflight_env(env_text, env):
            print(f"[FAIL] preflight refuses {label}: {preflight_env(env_text, env)}", file=sys.stderr)
            return 1
    for label, env, expected in topology_refused:
        got = preflight_env(env_text, env)
        if expected not in got or any(re.search(r"\bexample\.(?:net|com)\b", err) for err in got):
            print(f"[FAIL] preflight case '{label}' did not report '{expected}' without a value (got {got})", file=sys.stderr)
            return 1
    preflight_cases += [(label, lambda env: env, expected) for label, _env, expected in topology_refused]

    canonical = filled.replace("KODERA_DEFAULT_COMMUNITY_ORG_SLUG=\n", "KODERA_DEFAULT_COMMUNITY_ORG_SLUG=community\n")
    canonical = canonical.replace("KODERA_DEFAULT_COMMUNITY_ISSUER=\n", "KODERA_DEFAULT_COMMUNITY_ISSUER=https://id.example.net/realms/community\n")
    canonical = canonical.replace("KODERA_DEFAULT_COMMUNITY_OWNER_USER_ID=\n", "KODERA_DEFAULT_COMMUNITY_OWNER_USER_ID=00000000-0000-4000-8000-000000000001\n")
    canonical = canonical.replace("https://id.example.net/realms/acme", "https://id.example.net/realms/community")
    canonical = re.sub(r"(?m)^KODERA_DOMAIN=.*$", "KODERA_DOMAIN=community.example.net", canonical)
    canonical = re.sub(r"(?m)^KODERA_MATRIX_DOMAIN=.*$", "KODERA_MATRIX_DOMAIN=example.net", canonical)
    canonical = re.sub(r"(?m)^DJANGO_ALLOWED_HOSTS=.*$", "DJANGO_ALLOWED_HOSTS=community.example.net,127.0.0.1,server", canonical)
    for key in (*AGENT_ENV_NAMES, SYNAPSE_OIDC_ENV_NAME):
        canonical = canonical.replace(key + "=\n", key + "=synthetic-issued-token-for-test-only\n")
    if preflight_env(env_text, canonical):
        print("[FAIL] canonical Community preflight refused valid public configuration", file=sys.stderr)
        return 1
    canonical_split = setting(setting(canonical, TOPOLOGY_ENV_NAME, "split"), "DJANGO_ALLOWED_HOSTS", "api.example.net,127.0.0.1,server")
    if preflight_env(env_text, canonical_split):
        print("[FAIL] canonical Community split preflight refused valid public configuration", file=sys.stderr)
        return 1
    community_mutations = [
        ("wrong base domain", canonical.replace("KODERA_MATRIX_DOMAIN=example.net", "KODERA_MATRIX_DOMAIN=community.example.net"), "KODERA_DOMAIN must match"),
        ("missing internal server host in single topology", canonical.replace("DJANGO_ALLOWED_HOSTS=community.example.net,127.0.0.1,server", "DJANGO_ALLOWED_HOSTS=community.example.net,127.0.0.1"), "DJANGO_ALLOWED_HOSTS must be <KODERA_DOMAIN>,127.0.0.1,server"),
        ("missing internal server host in split topology", canonical_split.replace("DJANGO_ALLOWED_HOSTS=api.example.net,127.0.0.1,server", "DJANGO_ALLOWED_HOSTS=api.example.net,127.0.0.1"), "DJANGO_ALLOWED_HOSTS must be api.<KODERA_MATRIX_DOMAIN>,127.0.0.1,server"),
        ("missing owner", canonical.replace("00000000-0000-4000-8000-000000000001", ""), "KODERA_DEFAULT_COMMUNITY_OWNER_USER_ID"),
        ("wrong slug", canonical.replace("ORG_SLUG=community", "ORG_SLUG=wrong"), "KODERA_DEFAULT_COMMUNITY_ORG_SLUG"),
        ("foreign issuer", canonical.replace("ISSUER=https://id.example.net/realms/community", "ISSUER=https://other.example.net/realms/community"), "customer trust lane"),
        ("wrong trust lane", canonical.replace('"lane":"customer"', '"lane":"staff"'), "customer trust lane"),
    ]
    for label, value, expected in community_mutations:
        if not any(expected in error for error in preflight_env(env_text, value)):
            print("[FAIL] Community preflight mutation survived: " + label, file=sys.stderr)
            return 1

    # Matrix sign-in and federation settings: the refusals first, then what is accepted.
    def with_values(source: str, **values: str) -> str:
        for key, value in values.items():
            source = re.sub(r"(?m)^" + key + r"=.*$", lambda _match, key=key, value=value: key + "=" + value, source)
        return source

    generic_issuer = "https://id.example.net/realms/acme"
    signed_in = with_values(filled, **{SYNAPSE_OIDC_ISSUER_ENV_NAME: generic_issuer, SYNAPSE_OIDC_ENV_NAME: SYNTHETIC_CREDENTIAL})
    hardening_refusals = [
        ("unknown federation mode", with_values(filled, **{FEDERATION_MODE_ENV_NAME: "unrecognized"}),
         "KODERA_FEDERATION_MODE requires closed, partner or open"),
        ("partner mode without global servers", with_values(filled, **{FEDERATION_MODE_ENV_NAME: "partner"}),
         "KODERA_FEDERATION_MODE requires closed, partner or open"),
        ("closed mode with global servers", with_values(filled, **{FEDERATION_MODE_ENV_NAME: "closed", FEDERATION_ENV_NAME: "partner.example.net"}),
         "KODERA_FEDERATION_MODE requires closed, partner or open"),
        ("open mode with ambiguous global servers", with_values(filled, **{FEDERATION_MODE_ENV_NAME: "open", FEDERATION_ENV_NAME: "partner.example.net"}),
         "KODERA_FEDERATION_MODE requires closed, partner or open"),
        ("Synapse client secret without an issuer", with_values(filled, **{SYNAPSE_OIDC_ENV_NAME: SYNTHETIC_CREDENTIAL}),
         f"{SYNAPSE_OIDC_ENV_NAME} requires {SYNAPSE_OIDC_ISSUER_ENV_NAME}"),
        ("Synapse issuer without its client secret", with_values(filled, **{SYNAPSE_OIDC_ISSUER_ENV_NAME: generic_issuer}),
         f"{SYNAPSE_OIDC_ISSUER_ENV_NAME} requires the issued {SYNAPSE_OIDC_ENV_NAME}"),
        ("Synapse issuer outside the trust registry", with_values(signed_in, **{SYNAPSE_OIDC_ISSUER_ENV_NAME: "https://other.example.net/realms/acme"}),
         f"{SYNAPSE_OIDC_ISSUER_ENV_NAME} must be a public https issuer admitted on the customer trust lane"),
        ("Synapse issuer on the staff lane only", signed_in.replace('"lane":"customer"', '"lane":"staff"'),
         f"{SYNAPSE_OIDC_ISSUER_ENV_NAME} must be a public https issuer admitted on the customer trust lane"),
        ("Synapse client secret left as a placeholder", with_values(signed_in, **{SYNAPSE_OIDC_ENV_NAME: "CHANGE_ME_ISSUED_SYNAPSE_CLIENT_SECRET"}),
         f"{SYNAPSE_OIDC_ENV_NAME} still holds a CHANGE_ME_ placeholder"),
        ("Community with a second Synapse issuer", with_values(canonical, **{SYNAPSE_OIDC_ISSUER_ENV_NAME: generic_issuer}),
         f"{SYNAPSE_OIDC_ISSUER_ENV_NAME} must be empty or the canonical Community issuer"),
        ("federation opened to every server", with_values(filled, **{FEDERATION_ENV_NAME: "*"}),
         f"{FEDERATION_ENV_NAME} must list public server names"),
        ("federation opened to a private name", with_values(filled, **{FEDERATION_ENV_NAME: "partner.example.net,synapse.internal"}),
         f"{FEDERATION_ENV_NAME} must list public server names"),
    ]
    partner_example = '{"11111111-1111-4111-8111-111111111111":["partner.example.net"]}'
    for label, raw, global_names in (
        ("partner channel outside global allowlist", partner_example, "other.example.net"),
        ("partner channel invalid UUID", '{"everyone":["partner.example.net"]}', "partner.example.net"),
        ("partner channel private server", '{"11111111-1111-4111-8111-111111111111":["127.0.0.1"]}', "partner.example.net"),
    ):
        hardening_refusals.append((label, with_values(filled, **{FEDERATION_ENV_NAME: global_names, "KODERA_MATRIX_PARTNER_CHANNELS": raw}), "KODERA_MATRIX_PARTNER_CHANNELS requires bounded UUIDs and allowlisted public servers"))
    for label, value, expected in hardening_refusals:
        got = preflight_env(env_text, value)
        if not any(expected in error for error in got):
            print(f"[FAIL] preflight hardening case '{label}' did not report '{expected}' (got {got})", file=sys.stderr)
            return 1
        if any(quotes_host(error, "example.net") or SYNTHETIC_CREDENTIAL in error for error in got):
            print(f"[FAIL] preflight hardening case '{label}' printed a value", file=sys.stderr)
            return 1
    hardening_accepted = [
        ("legacy file without federation mode", re.sub(r"(?m)^KODERA_FEDERATION_MODE=.*\n?", "", filled)),
        ("explicit closed federation", with_values(filled, **{FEDERATION_MODE_ENV_NAME: "closed"})),
        ("explicit open transport with exact room admission", with_values(filled, **{FEDERATION_MODE_ENV_NAME: "open", "KODERA_MATRIX_PARTNER_CHANNELS": partner_example})),
        ("isolated self-host with Matrix sign-in", signed_in),
        ("federation opened to named servers", with_values(filled, **{FEDERATION_ENV_NAME: "partner.example.net,other.example.net"})),
        ("Community naming its own issuer for Synapse", with_values(canonical, **{SYNAPSE_OIDC_ISSUER_ENV_NAME: "https://id.example.net/realms/community"})),
    ]
    hardening_accepted.append(("explicit bounded partner channel", with_values(filled, **{FEDERATION_ENV_NAME: "partner.example.net", "KODERA_MATRIX_PARTNER_CHANNELS": partner_example})))
    hardening_accepted.append(
        (
            "discovery HMAC key containing standard base64 + and / characters",
            with_values(filled, KODERA_DISCOVERY_HMAC_KEY=base64.b64encode(b"\xfb\xff" * 16).decode("ascii")),
        )
    )
    hardening_accepted.append(
        (
            "dedicated external HTTPS attachment bucket base",
            with_values(filled, KODERA_DOMAIN="chat.example.net", KODERA_ATTACHMENT_BASE="https://media.example.net/attachments/"),
        )
    )
    for label, value in hardening_accepted:
        if preflight_env(env_text, value):
            print(f"[FAIL] preflight refused '{label}': {preflight_env(env_text, value)}", file=sys.stderr)
            return 1

    for label, mutate, expected_substring in mutations:
        m_compose, m_env, m_caddy = mutate(compose_text, env_text, caddyfile_text)
        if (m_compose, m_env, m_caddy) == (compose_text, env_text, caddyfile_text):
            print(f"[FAIL] selftest mutation '{label}' produced no change", file=sys.stderr)
            return 1
        errs = check_community_deploy(m_compose, m_env, m_caddy)
        if not any(expected_substring in err for err in errs):
            print(
                f"[FAIL] selftest mutation '{label}' did not trigger '{expected_substring}' (got {errs})",
                file=sys.stderr,
            )
            return 1

    print(
        f"OK: deploy/community stack valid, {len(mutations)} negative selftest mutations refused, "
        f"{len(preflight_cases) + len(credential_pairs) + len(community_mutations) + len(hardening_refusals) + len(hardening_accepted)} preflight cases reported."
    )
    return 0


# Each entry breaks one hardening invariant in configure_synapse.py; the behavioural check must
# then name that invariant. (label, text to replace, replacement, expected refusal)
SYNAPSE_CONFIG_MUTATIONS: tuple[tuple[str, str, str, str], ...] = (
    ("web callback lacks query boundary", 'callbacks = [f"https://{server}/espace/callback?"]', 'callbacks = [f"https://{server}/espace/callback"]',
     "Synapse OIDC sign-in must grant only the bounded HTTPS web callback"),
    ("optional web callback lacks query boundary", 'callbacks.append(app_origin + "/espace/callback?")', 'callbacks.append(app_origin + "/espace/callback")',
     "Synapse split sign-in must grant only the two bounded HTTPS web callbacks"),
    ("native SSO callback granted", 'document["sso"]["client_whitelist"] = callbacks',
     'document["sso"]["client_whitelist"] = callbacks + ["io.kodera.app:/oauth2redirect?"]',
     "Synapse OIDC sign-in must grant only the bounded HTTPS web callback"),
    ("optional origin grants a native SSO callback", 'callbacks.append(app_origin + "/espace/callback?")',
     'callbacks.extend([app_origin + "/espace/callback?", "io.kodera.app:/oauth2redirect?"])',
     "Synapse split sign-in must grant only the two bounded HTTPS web callbacks"),
    ("persisted OIDC providers retained", 'document.pop("oidc_providers", None)', 'pass',
     "Synapse must revoke persisted OIDC providers when its issuer is removed"),
    ("open federation loses rate control", 'document["rc_federation"] = copy.deepcopy(FEDERATION_RATE_LIMITS)', 'document["rc_federation"] = {"concurrent": 10000}',
     "Synapse open federation must retain rate, TLS and private-address abuse controls"),
    ("open federation loses TLS verification", 'document["federation_verify_certificates"] = True', 'document["federation_verify_certificates"] = False',
     "Synapse open federation must retain rate, TLS and private-address abuse controls"),
    ("open federation allows private-address exception", 'document["ip_range_whitelist"] = []', 'document["ip_range_whitelist"] = ["127.0.0.1/32"]',
     "Synapse open federation must retain rate, TLS and private-address abuse controls"),
    ("open federation accepts proxy bypass", 'if mode == "open" and any(environment.get(name)', 'if False and any(environment.get(name)',
     "Synapse federation modes must refuse ambiguity and proxy bypass"),
    ("Synapse stays on SQLite", 'document["database"] = {"name": "psycopg2"', 'document["database_unused"] = {"name": "psycopg2"',
     "Synapse must run on PostgreSQL, not SQLite"),
    ("the database password is written to the configuration", '"host": DATABASE_HOST,', '"host": DATABASE_HOST, "password": "synapse",',
     "its database password stays out of homeserver.yaml"),
    ("an existing SQLite database is abandoned", 'if database.get("name") == "sqlite3" and', 'if database.get("name") == "never" and',
     "Synapse must refuse to abandon an existing SQLite database"),
    ("federation is open by default: no whitelist", 'document["federation_domain_whitelist"] = allowlist', 'document.pop("federation_domain_whitelist", None)',
     "Synapse federation must be closed by default"),
    ("federation is open by default: the listener stays", 'if name != "federation"]', 'if name]',
     "Synapse federation must be closed by default"),
    ("federation is open by default: the notary stays", 'document["trusted_key_servers"] = []', 'document.setdefault("trusted_key_servers", [])',
     "Synapse federation must be closed by default"),
    ("the federation allowlist accepts a wildcard", 'if len(name) > 253 or any(len(label) > 63 for label in name.split(".")) or not re.fullmatch(PUBLIC_DOMAIN, name) or name.endswith((*PRIVATE_SUFFIXES, ".invalid", ".test", ".example", ".onion")):', 'if False:',
     "Synapse federation allowlist must refuse a wildcard or private server name"),
    ("governance flag dropped", 'policy_config["channel_governance_enabled"] = governance == "true"', 'policy_config["channel_governance_enabled"] = False',
     "Synapse governance authority wiring is missing"),
    ("governance origin requirement dropped", 'if (governance == "true" or mode == "partner") and not origin:', 'if False:',
     "Synapse governance must refuse incomplete authority"),
    ("governance credential requirement dropped", 'or not credential or any(c.isspace() for c in credential):', 'or any(c.isspace() for c in credential):',
     "Synapse governance must refuse incomplete authority"),
    ("the room-policy module is missing", '    modules.append({"module": MODULE, "config": {', '    dict({"module": MODULE, "config": {',
     "Synapse room-policy module is missing or misconfigured"),
    ("the room-access account is not named to the policy", '"room_access_user_id": f"@kodera-rooms:{server}",', '',
     "Synapse room-policy module is missing or misconfigured"),
    ("message rate limit removed", '    "rc_message": {"per_second": 0.2, "burst_count": 10},\n', '',
     "Synapse rate limits must be set: rc_message"),
    ("login rate limit loosened to a test value", '"address": {"per_second": 0.17, "burst_count": 20}', '"address": {"per_second": 50, "burst_count": 100}',
     "Synapse rate limits must not be looser than the reviewed ceiling: rc_login.address"),
    ("per-address login limit loosened past the reviewed value", '"address": {"per_second": 0.17, "burst_count": 20}', '"address": {"per_second": 0.5, "burst_count": 50}',
     "Synapse rate limits must not be looser than the reviewed ceiling: rc_login.address"),
    ("per-account login limit loosened past Synapse's default", '"account": {"per_second": 0.003, "burst_count": 5}', '"account": {"per_second": 0.1, "burst_count": 20}',
     "Synapse rate limits must not be looser than the reviewed ceiling: rc_login.account"),
    ("failed-attempt limit loosened past Synapse's default", '"failed_attempts": {"per_second": 0.17, "burst_count": 3}', '"failed_attempts": {"per_second": 0.17, "burst_count": 4}',
     "Synapse rate limits must not be looser than the reviewed ceiling: rc_login.failed_attempts"),
    ("registration limit loosened past Synapse's default", '"rc_registration": {"per_second": 0.17, "burst_count": 3}', '"rc_registration": {"per_second": 0.18, "burst_count": 3}',
     "Synapse rate limits must not be looser than the reviewed ceiling: rc_registration"),
    ("message limit loosened past Synapse's default", '"rc_message": {"per_second": 0.2, "burst_count": 10}', '"rc_message": {"per_second": 0.2, "burst_count": 11}',
     "Synapse rate limits must not be looser than the reviewed ceiling: rc_message"),
    ("invite limit loosened past Synapse's default", '"per_user": {"per_second": 0.003, "burst_count": 5}', '"per_user": {"per_second": 0.3, "burst_count": 5}',
     "Synapse rate limits must not be looser than the reviewed ceiling: rc_invites.per_user"),
    ("a zero rate is not a limit", '"remote": {"per_second": 0.01, "burst_count": 10}', '"remote": {"per_second": 0, "burst_count": 10}',
     "Synapse rate limits must be set: rc_joins.remote"),
    ("rate limits are never written", "        document[key] = copy.deepcopy(value)", "        pass",
     "Synapse rate limits must be set: rc_invites.per_user"),
    ("rate limits see the proxy, not the client", 'listener["x_forwarded"] = listener.get("port") == PROXIED_LISTENER_PORT', 'listener["x_forwarded"] = False',
     "Synapse rate limits must see each client: the listener Caddy fronts must set x_forwarded"),
    ("every listener believes a forwarded address", 'listener["x_forwarded"] = listener.get("port") == PROXIED_LISTENER_PORT', 'listener["x_forwarded"] = True',
     "Synapse must believe a forwarded address only on the listener Caddy fronts (x_forwarded is set on port 9000)"),
    ("an unfronted listener keeps believing a forwarded address", 'listener["x_forwarded"] = listener.get("port") == PROXIED_LISTENER_PORT', 'listener["x_forwarded"] = listener.get("x_forwarded") or listener.get("port") == PROXIED_LISTENER_PORT',
     "Synapse must believe a forwarded address only on the listener Caddy fronts (x_forwarded is set on port 9000)"),
    ("the trusted listener is not the one Caddy fronts", 'PROXIED_LISTENER_PORT = 8008', 'PROXIED_LISTENER_PORT = 9000',
     "Synapse must name the listener Caddy fronts"),
    ("password sign-in stays on", 'document["password_config"] = {"enabled": False}', 'document["password_config"] = {"enabled": True}',
     "Synapse must keep open registration and password sign-in off"),
    ("open registration", 'document["enable_registration"] = False', 'document["enable_registration"] = True',
     "Synapse must keep open registration and password sign-in off"),
    ("tokens never expire", 'document["refreshable_access_token_lifetime"] = "5m"', 'pass',
     "Synapse must keep the documented setting refreshable_access_token_lifetime"),
    ("room encryption by default", 'document["encryption_enabled_by_default_for_room_type"] = "off"', 'document["encryption_enabled_by_default_for_room_type"] = "all"',
     "Synapse must keep the documented setting encryption_enabled_by_default_for_room_type"),
    ("PKCE is optional", '"pkce_method": "always"', '"pkce_method": "never"',
     "Synapse OIDC sign-in is not wired as documented"),
    ("the Matrix ID comes from a mutable claim", '"localpart_template": "{{ user.sub }}"', '"localpart_template": "{{ user.preferred_username }}"',
     "Synapse OIDC sign-in is not wired as documented"),
    ("the stable subject is lowercased", '"localpart_template": "{{ user.sub }}"', '"localpart_template": "{{ user.sub | lower }}"',
     "Synapse OIDC sign-in is not wired as documented"),
    ("initial display-name provisioning is dropped", '"display_name_template": "{{ user.given_name }}",\n', '',
     "Synapse OIDC sign-in must provision the member's display name"),
    ("the display name leaks the e-mail-shaped username", '"display_name_template": "{{ user.given_name }}"', '"display_name_template": "{{ user.given_name }} {{ user.preferred_username }}"',
     "must never expose the preferred_username or email claim"),
    ("the display name is the member's e-mail address", '"display_name_template": "{{ user.given_name }}"', '"display_name_template": "{{ user.email }}"',
     "must never expose the preferred_username or email claim"),
    ("the display name exposes the full name claim", '"display_name_template": "{{ user.given_name }}"', '"display_name_template": "{{ user.name }}"',
     "display name from the given name claim only"),
    ("the display name exposes the family name", '"display_name_template": "{{ user.given_name }}"', '"display_name_template": "{{ user.given_name }} {{ user.family_name }}"',
     "display name from the given name claim only"),
    ("SSO sign-in overwrites the member-chosen display name", 'update_profile_information=False', 'update_profile_information=True',
     "Synapse SSO sign-in must never overwrite a member-chosen display name"),
    ("unsafe existing SSO profile updates are retained", 'document["sso"] = dict(document.get("sso") or {}, update_profile_information=False)',
     'document.setdefault("sso", {"update_profile_information": False})',
     "Synapse SSO sign-in must never overwrite a member-chosen display name (existing, no OIDC, single)"),
    ("SSO profile updates stay on without OIDC", 'update_profile_information=False', 'update_profile_information=issuer is None',
     "Synapse SSO sign-in must never overwrite a member-chosen display name (fresh, no OIDC, single)"),
    ("SSO profile updates stay on in split topology", 'update_profile_information=False', 'update_profile_information=split',
     "Synapse SSO sign-in must never overwrite a member-chosen display name (fresh, no OIDC, split)"),
    ("members cannot set their own display name", 'document["enable_set_displayname"] = True', 'document["enable_set_displayname"] = False',
     "enable_set_displayname"),
    ("unsafe existing display-name restrictions are retained", 'document["enable_set_displayname"] = True', 'document.setdefault("enable_set_displayname", True)',
     "enable_set_displayname is not true: existing, no OIDC, single"),
    ("OIDC disables member display-name edits", 'document["enable_set_displayname"] = True', 'document["enable_set_displayname"] = issuer is None',
     "enable_set_displayname is not true: fresh, kodera, single"),
    ("split topology disables member display-name edits", 'document["enable_set_displayname"] = True', 'document["enable_set_displayname"] = not split',
     "enable_set_displayname is not true: fresh, no OIDC, split"),
    ("the login token goes to a look-alike origin", 'callbacks = [f"https://{server}/espace/callback?"]', 'callbacks = [f"https://{server}"]',
     "Synapse OIDC sign-in must grant only the bounded HTTPS web callback"),
    ("the Android callback bypasses confirmation", 'callbacks.append(app_origin + "/espace/callback?")',
     'callbacks.append(app_origin + "/espace/callback")',
     "The Android callback must keep Synapse confirmation, never a whitelist grant"),
    ("a plain-http issuer is accepted", 'r"https://" + PUBLIC_DOMAIN + r"(?:/[A-Za-z0-9._~/-]{0,512})?", issuer', 'r"https?://" + PUBLIC_DOMAIN + r"(?:/[A-Za-z0-9._~/-]{0,512})?", issuer',
     "Synapse OIDC sign-in accepts an unsafe issuer or a missing client credential"),
    ("an unrelated identity provider is replaced", 'raise ValueError("Synapse sign-in refuses to replace an unrelated identity provider")', 'pass',
     "Synapse OIDC sign-in must not silently replace an unrelated identity provider (kodera)"),
    ("the split client API is published on the web origin", 'split_baseurl = f"https://matrix.{server}/"', 'split_baseurl = f"https://{server}/"',
     "Synapse split topology must publish its client API at https://matrix.<server_name>/"),
    ("split sign-in returns the login token to the Matrix origin", 'callbacks = [f"https://{server}/espace/callback?"]', 'callbacks = [split_baseurl if split else f"https://{server}/espace/callback?"]',
     "Synapse split sign-in must grant only the bounded HTTPS web callback"),
    ("a topology the Compose files do not run is accepted", '    if chosen != running:', '    if False:',
     "Synapse must refuse a topology the Compose files do not run"),
    ("an unknown topology is accepted", '    if chosen not in TOPOLOGIES or running not in TOPOLOGIES:', '    if False:',
     "Synapse must refuse a topology the Compose files do not run"),
    ("the split base URL survives a return to single", '        del document["public_baseurl"]', '        pass',
     "Synapse must drop the split public base URL when the stack returns to the single topology"),
)


SplitMutation = tuple[str, str, Callable[[str], str], str]


def _first(old: str, new: str) -> Callable[[str], str]:
    return lambda text: text.replace(old, new, 1)


def _last(old: str, new: str) -> Callable[[str], str]:
    return lambda text: new.join(text.rsplit(old, 1))


# (label, file mutated: "override" or "caddy", mutation, expected refusal)
SPLIT_MUTATIONS: tuple[SplitMutation, ...] = (
    ("global timeouts removed", "caddy", lambda cf: cf[cf.index("\n# Split topology"):], "must set reviewed request timeouts"),
    ("idle timeout removed", "caddy", _first("idle 120s", ""), "global options differ"),
    ("slow header timeout removed", "caddy", _first("read_header 10s", ""), "global options differ"),
    ("API body limit removed", "caddy", _first("\t\trequest_body {\n\t\t\tmax_size 1MiB\n\t\t}\n", ""), "max_size 1MiB"),
    ("API body limit widened", "caddy", _first("max_size 1MiB", "max_size 2MiB"), "max_size 1MiB"),
    ("Matrix body timeout shortened", "caddy", _first("read_body 300s", "read_body 10s"), "global options differ"),
    ("API body placeholder added", "caddy", _first("handle @api {", "handle @api {\n\t\t@invalid_api_body not vars_regexp {http.request.body} (?s).*"), "unreviewed directive in a handle"),
    ("API request buffering added", "caddy", _first("reverse_proxy api-admission:8080 {", "reverse_proxy api-admission:8080 {\n\t\t\trequest_buffers 1MiB"), "unreviewed reverse_proxy option"),
    ("split API origin bypasses api-admission directly to server:8000", "caddy", _first("reverse_proxy api-admission:8080 {", "reverse_proxy server:8000 {"),
     "Caddyfile.split proxies 'handle @api' to an unreviewed upstream 'server:8000'"),
    ("the API origin routes the agent API", "caddy", _first("@api path /api/* /health/*", "@api path /api/* /health/* /agent/*"),
     "Caddyfile.split must not expose the agent API to the internet (got '/agent/*')"),
    ("the API origin exposes the staff plane", "caddy", _first("@api path /api/* /health/*", "@api path /api/* /health/* /staff/*"),
     "Caddyfile.split must not expose the staff plane to the internet (got '/staff/*')"),
    ("the API origin drops the staff 404 guard", "caddy", _first("@internal path /agent /agent/* /staff /staff/*", "@internal path /agent /agent/*"),
     "Caddyfile.split must answer 404 on internal or staff path '/staff/*'"),
    ("the API origin drops Apple Universal Links association", "caddy", _first(" /.well-known/apple-app-site-association", ""),
     "Caddyfile.split must proxy mobile association route '/.well-known/apple-app-site-association' to 'api-admission:8080'"),
    ("the API origin drops Android App Links assetlinks.json", "caddy", _first(" /.well-known/assetlinks.json", ""),
     "Caddyfile.split must proxy mobile association route '/.well-known/assetlinks.json' to 'api-admission:8080'"),
    ("the API origin widens /.well-known/* onto discovery paths", "caddy",
     _first("@mobile_association path /.well-known/apple-app-site-association /.well-known/assetlinks.json", "@mobile_association path /.well-known/*"),
     "Caddyfile.split exposes an unreviewed route to 'api-admission:8080': '/.well-known/*'"),
    ("the Matrix origin routes federation", "caddy", _first("/_synapse/client/*", "/_synapse/client/* /_matrix/federation/*"),
     "federation must be closed by default: Caddyfile.split must route only the Matrix client API, never federation, key or admin routes (got '/_matrix/federation/*')"),
    ("the Matrix origin routes the key API", "caddy", _first("/_synapse/client/*", "/_synapse/client/* /_matrix/key/*"),
     "(got '/_matrix/key/*')"),
    ("the Matrix origin answers server discovery", "caddy", _first("/_synapse/client/*", "/_synapse/client/* /.well-known/matrix/server"),
     "(got '/.well-known/matrix/server')"),
    ("the Matrix origin routes the admin API", "caddy", _first("/_synapse/client/*", "/_synapse/client/* /_synapse/admin/*"),
     "(got '/_synapse/admin/*')"),
    ("the Matrix origin exposes legacy media v3 download", "caddy", _first("/_synapse/client/*", "/_synapse/client/* /_matrix/media/v3/download/*"),
     "(got '/_matrix/media/v3/download/*')"),
    ("the Matrix origin exposes legacy media r0 download", "caddy", _first("/_synapse/client/*", "/_synapse/client/* /_matrix/media/r0/download/*"),
     "(got '/_matrix/media/r0/download/*')"),
    ("Matrix echoes any Origin", "caddy", _first("header @web_origin Access-Control-Allow-Origin", "header Access-Control-Allow-Origin"),
     "must grant Matrix CORS only to an exact web origin"),
    ("Matrix omits Vary on denied origins", "caddy", _first("header +Vary Origin", "header @web_origin +Vary Origin"),
     "must grant Matrix CORS only to an exact web origin"),
    ("Synapse keeps granting every origin", "caddy", _last("\t\t\t" + SPLIT_STRIP_CORS + "\n", ""),
     f"Caddyfile.split must set the reviewed reverse_proxy option for 'synapse:8008': '{SPLIT_STRIP_CORS}'"),
    ("Synapse keeps exposing its Server banner", "caddy", _first("\t\t\t" + SYNAPSE_STRIP_SERVER + "\n", ""),
     f"Caddyfile.split must set the reviewed reverse_proxy option for 'synapse:8008': '{SYNAPSE_STRIP_SERVER}'"),
    ("Synapse keeps exposing Server in Access-Control-Expose-Headers", "caddy", _first("\t\t\t" + SYNAPSE_STRIP_EXPOSED_SERVER + "\n", ""),
     f"Caddyfile.split must set the reviewed reverse_proxy option for 'synapse:8008': '{SYNAPSE_STRIP_EXPOSED_SERVER}'"),
    ("split API origin duplicates upstream Referrer-Policy", "caddy",
     _first('\theader ?Referrer-Policy "strict-origin-when-cross-origin"\n', '\theader Referrer-Policy "strict-origin-when-cross-origin"\n'),
     "Caddyfile.split response headers differ from the reviewed set"),
    ("split origin drops Server header suppression", "caddy", _first("\t\t-Server\n", ""),
     "Caddyfile.split response headers differ from the reviewed set"),
    ("Synapse grants a wildcard origin", "caddy", _last(SPLIT_STRIP_CORS, 'header_down Access-Control-Allow-Origin "*"'),
     "Caddyfile.split has an unreviewed reverse_proxy option for 'synapse:8008': 'header_down Access-Control-Allow-Origin'"),
    ("the API is answered on the signalling origin", "caddy", _first("reverse_proxy livekit:7880 {", "reverse_proxy api-admission:8080 {"),
     "Caddyfile.split site 'livekit.{$KODERA_DOMAIN}' proxies to 'api-admission:8080', which is not reviewed for that site"),
    ("room-access is answered on the API origin", "caddy", _first("@api path /api/* /health/*", "@api path /_kodera/rooms/token"),
     "Caddyfile.split exposes an unreviewed route to 'api-admission:8080': '/_kodera/rooms/token'"),
    ("an unrouted API path falls through to the web client", "caddy",
     _first("\thandle {\n\t\trespond 404\n\t}", "\thandle {\n\t\treverse_proxy web:8080 {\n\t\t\timport client_address\n\t\t}\n\t}"),
     "Caddyfile.split catch-all must answer 404, never proxy (got 'web:8080')"),
    ("the signalling origin answers unrouted paths", "caddy", _last("\n\thandle {\n\t\trespond 404\n\t}", ""),
     "Caddyfile.split site 'livekit.{$KODERA_DOMAIN}' must answer 404 for every path it does not route"),
    ("a client-supplied address reaches the API", "caddy", _first("\t\t\timport client_address\n", ""),
     "Caddyfile.split must overwrite X-Forwarded-For with the peer address for 'api-admission:8080'"),
    ("the stack serves the web origin too", "caddy", _last("}\n", "}\n\n{$KODERA_DOMAIN} {\n\thandle {\n\t\trespond 404\n\t}\n}\n"),
     "Caddyfile.split must hold exactly the site blocks api.{$KODERA_MATRIX_DOMAIN}, matrix.{$KODERA_DOMAIN}, livekit.{$KODERA_DOMAIN}, in that order"),
    ("a forwarded address is believed", "caddy", _first("\temail {$KODERA_ACME_EMAIL}\n", "\temail {$KODERA_ACME_EMAIL}\n\tservers {\n\t\ttrusted_proxies static private_ranges\n\t}\n"),
     "Caddyfile.split must not declare trusted_proxies"),
    ("the web client is started", "override", _first("  web:\n    profiles: [single-origin-web]\n", ""),
     "docker-compose.split.yml must change service 'web'"),
    ("the web client joins the default profile", "override", _first("profiles: [single-origin-web]", "profiles: [default]"),
     "docker-compose.split.yml must leave the web client unstarted"),
    ("Caddy keeps the single-origin Caddyfile", "override", _first("./Caddyfile.split:/etc/caddy/Caddyfile:ro", "./Caddyfile:/etc/caddy/Caddyfile:ro"),
     "docker-compose.split.yml must mount Caddyfile.split as Caddy's only configuration"),
    ("Caddy cannot name the API origin", "override", _first("      KODERA_MATRIX_DOMAIN: ", "      KODERA_MATRIX_DOMAIN_UNUSED: "),
     "docker-compose.split.yml must set KODERA_MATRIX_DOMAIN on service 'caddy'"),
    ("the API lacks the app origin", "override",
     _first("  server:\n    environment:\n      KODERA_APP_ORIGIN: ${KODERA_APP_ORIGIN:-}\n", "  server:\n    environment:\n"),
     "docker-compose.split.yml must set KODERA_APP_ORIGIN on service 'server'"),
    ("the API admits every origin", "override", _first("KODERA_CONSOLE_ORIGINS: https://${KODERA_DOMAIN:?", "KODERA_CONSOLE_ORIGINS: '*'${KODERA_DOMAIN:?"),
     "docker-compose.split.yml must set KODERA_CONSOLE_ORIGINS on service 'server' to https://${KODERA_DOMAIN:?"),
    ("room-access hands out the single-origin signalling URL", "override", _first("wss://livekit.${KODERA_DOMAIN", "wss://${KODERA_DOMAIN"),
     "docker-compose.split.yml must set LIVEKIT_WS_URL on service 'room-access' to wss://livekit.${KODERA_DOMAIN:?"),
    ("Community origin falls back only when unset", "override",
     _first("${KODERA_COMMUNITY_ORIGIN:-https://${KODERA_DOMAIN}}", "${KODERA_COMMUNITY_ORIGIN-https://${KODERA_DOMAIN}}"),
     "docker-compose.split.yml must set KODERA_COMMUNITY_ORIGIN on service 'server'"),
    ("Community origin requires a nonempty override", "override",
     _first("${KODERA_COMMUNITY_ORIGIN:-https://${KODERA_DOMAIN}}", "${KODERA_COMMUNITY_ORIGIN:?Set Community origin}"),
     "docker-compose.split.yml must set KODERA_COMMUNITY_ORIGIN on service 'server'"),
    ("Community origin falls back to the app origin", "override",
     _first("${KODERA_COMMUNITY_ORIGIN:-https://${KODERA_DOMAIN}}", "${KODERA_COMMUNITY_ORIGIN:-${KODERA_APP_ORIGIN}}"),
     "docker-compose.split.yml must set KODERA_COMMUNITY_ORIGIN on service 'server'"),
    ("Community origin has no Community host fallback", "override",
     _first("${KODERA_COMMUNITY_ORIGIN:-https://${KODERA_DOMAIN}}", "${KODERA_COMMUNITY_ORIGIN:-}"),
     "docker-compose.split.yml must set KODERA_COMMUNITY_ORIGIN on service 'server'"),
    ("Community origin is not passed to Core", "override",
     _first("      KODERA_COMMUNITY_ORIGIN: ${KODERA_COMMUNITY_ORIGIN:-https://${KODERA_DOMAIN}}\n", ""),
     "docker-compose.split.yml must set KODERA_COMMUNITY_ORIGIN on service 'server'"),
    ("Synapse is not told it runs split", "override", _first(f"      {COMPOSE_TOPOLOGY_ENV_NAME}: split\n", ""),
     f"docker-compose.split.yml must set {COMPOSE_TOPOLOGY_ENV_NAME} on service 'synapse'"),
    ("a LiveKit secret reaches the server", "override",
     _first("      KODERA_CONSOLE_ORIGINS:", "      LIVEKIT_API_SECRET: ${LIVEKIT_API_SECRET:?Set it}\n      KODERA_CONSOLE_ORIGINS:"),
     "ADR-0003 isolation violation: forbidden secret 'LIVEKIT_API_SECRET' in service 'server' (docker-compose.split.yml)"),
    ("split override tampers with KODERA_TRUSTED_EDGE_ADDRESSES", "override",
     _first("      KODERA_CONSOLE_ORIGINS:", "      KODERA_TRUSTED_EDGE_ADDRESSES: 0.0.0.0/0\n      KODERA_CONSOLE_ORIGINS:"),
     "docker-compose.split.yml sets an unreviewed variable KODERA_TRUSTED_EDGE_ADDRESSES on service 'server'"),
    ("Synapse is published around Caddy", "override", _first("  synapse:\n", '  synapse:\n    ports:\n      - "8008:8008"\n'),
     "service 'synapse' must not publish a port"),
    ("an unreviewed service is changed", "override", lambda text: text + "  db:\n    mem_limit: 4g\n",
     "docker-compose.split.yml changes an unreviewed service 'db'"),
    ("split override tampers with api-admission", "override", lambda text: text + "  api-admission:\n    mem_limit: 512m\n",
     "docker-compose.split.yml changes an unreviewed service 'api-admission'"),
    ("the server image is replaced", "override", _first("  server:\n", "  server:\n    image: example.org/server:latest\n"),
     "docker-compose.split.yml changes an unreviewed key 'image' of service 'server'"),
    ("an undocumented variable is read", "override", _first("wss://livekit.${KODERA_DOMAIN", "wss://livekit.${KODERA_SIGNALLING_HOST:?x}${KODERA_DOMAIN"),
     "missing variable in .env.example: KODERA_SIGNALLING_HOST (docker-compose.split.yml)"),
)


def run_collaboration_selftest(compose: str, env: str, caddy: str, split: str, split_caddy: str) -> int:
    """Native process isolation and exact-route checks must refuse named mutations."""
    key_line = "      KODERA_COLLAB_TICKET_KEY: ${KODERA_COLLAB_TICKET_KEY:?Set the application collaboration key}"
    cases = [
        ("API readiness replaced with liveness", compose.replace("http://127.0.0.1:8000/health/ready", "http://127.0.0.1:8000/health/live"), env, caddy,
         "server healthcheck must verify database readiness"),
        ("API database owner restored", compose.replace("postgresql://kodera_api:${KODERA_API_DATABASE_PASSWORD:?Set the isolated API database password}@db:5432/${POSTGRES_DB:-kodera_server}", "postgresql://${POSTGRES_USER:-kodera}:${POSTGRES_PASSWORD}@db:5432/${POSTGRES_DB:-kodera_server}"), env, caddy,
         "server must use the isolated API database login"),
        ("API login provisioning skipped", compose.replace("python manage.py configure_api_role --settings config.settings.deploy &&", "true &&"), env, caddy,
         "migrate must provision the isolated API login"),
        ("API database password undocumented", compose, re.sub(r"(?m)^KODERA_API_DATABASE_PASSWORD=.*\n?", "", env), caddy,
         "missing required secret key in .env.example: KODERA_API_DATABASE_PASSWORD"),
        ("native database owner restored", compose.replace("postgresql://kodera_collab:${KODERA_COLLAB_DATABASE_PASSWORD:?Set the isolated collaboration database password}@db:5432/${POSTGRES_DB:-kodera_server}", "postgresql://${POSTGRES_USER:-kodera}:${POSTGRES_PASSWORD}@db:5432/${POSTGRES_DB:-kodera_server}"), env, caddy,
         "yjs-collab must hold only its reviewed database and application settings"),
        ("native login provisioning skipped", compose.replace("python manage.py configure_collab_role --settings config.settings.deploy &&", "true &&"), env, caddy,
         "migrate must provision the isolated collaboration login"),
        ("native database password undocumented", compose, re.sub(r"(?m)^KODERA_COLLAB_DATABASE_PASSWORD=.*\n?", "", env), caddy,
         "missing required secret key in .env.example: KODERA_COLLAB_DATABASE_PASSWORD"),
        ("Core application key missing", compose.replace(key_line + "\n", "", 1), env, caddy,
         "server must set reviewed collaboration setting KODERA_COLLAB_TICKET_KEY"),
        ("Core transformer pointed elsewhere", compose.replace("http://yjs-collab:8098/internal/transform", "http://example.org/transform"), env, caddy,
         "server must set reviewed collaboration setting KODERA_COLLAB_ENGINE_URL"),
        ("native application key missing", compose.rsplit(key_line + "\n", 1)[0] + compose.rsplit(key_line + "\n", 1)[1], env, caddy,
         "yjs-collab must hold only its reviewed database and application settings"),
        ("native provider credential", compose.replace("      KODERA_COLLAB_ALLOWED_ORIGINS:", "      AWS_ACCESS_KEY_ID: CHANGE_ME_PROVIDER\n      KODERA_COLLAB_ALLOWED_ORIGINS:"), env, caddy,
         "yjs-collab must hold only its reviewed database and application settings"),
        ("native origin wildcard", compose.replace("KODERA_COLLAB_ALLOWED_ORIGINS: https://${KODERA_DOMAIN:-chat.example.org}", "KODERA_COLLAB_ALLOWED_ORIGINS: '*'"), env, caddy,
         "yjs-collab must hold only its reviewed database and application settings"),
        ("native migrations not awaited", compose.replace("      migrate:\n        condition: service_completed_successfully", "      migrate:\n        condition: service_started"), env, caddy,
         "yjs-collab must wait for completed migrations"),
        ("native build context changed", compose.replace("context: ../../apps/server/yjs_collab", "context: ../.."), env, caddy,
         "yjs-collab must build its reviewed isolated native runtime"),
        ("native credential directory mounted", compose.replace("  yjs-collab:\n    mem_limit", "  yjs-collab:\n    volumes:\n      - ./Caddyfile:/etc/caddy/Caddyfile:ro\n    mem_limit"), env, caddy,
         "yjs-collab must not mount files or credential directories"),
        ("application key undocumented", compose, re.sub(r"(?m)^KODERA_COLLAB_TICKET_KEY=.*\n?", "", env), caddy,
         "missing required secret key in .env.example: KODERA_COLLAB_TICKET_KEY"),
        ("private transformer published", compose, env, caddy.replace("@documents path /documents/collab", "@documents path /documents/collab /internal/transform"),
         "exposes an unreviewed route to 'yjs-collab:8098': '/internal/transform'"),
        ("wildcard native document route", compose, env, caddy.replace("@documents path /documents/collab", "@documents path /documents/*"),
         "exposes an unreviewed route to 'yjs-collab:8098': '/documents/*'"),
    ]
    for label, changed, example, route, expected in cases:
        if (changed, example, route) == (compose, env, caddy):
            print("[FAIL] native mutation produced no change: " + label, file=sys.stderr)
            return 1
        got = check_community_deploy(changed, example, route)
        if not any(expected in error for error in got):
            print(f"[FAIL] native mutation '{label}' did not report '{expected}' (got {got})", file=sys.stderr)
            return 1
    changed = split_caddy.replace("@documents path /documents/collab", "@documents path /internal/transform")
    if not any("exposes an unreviewed route to 'yjs-collab:8098': '/internal/transform'" in error for error in check_split_topology(split, changed, env)):
        print("[FAIL] split native transformer route escaped", file=sys.stderr)
        return 1
    print(f"OK: native collaboration baseline valid, {len(cases) + 1} isolation and route mutations refused by name.")
    return 0


def run_split_selftest(override_text: str, split_caddyfile_text: str, env_text: str) -> int:
    baseline = check_split_topology(override_text, split_caddyfile_text, env_text)
    if baseline:
        for error in baseline:
            print(f"[FAIL] baseline split topology invalid: {error}", file=sys.stderr)
        return 1
    for label, target, mutate, expected in SPLIT_MUTATIONS:
        override, caddy = (mutate(override_text), split_caddyfile_text) if target == "override" else (override_text, mutate(split_caddyfile_text))
        if (override, caddy) == (override_text, split_caddyfile_text):
            print(f"[FAIL] split mutation '{label}' produced no change", file=sys.stderr)
            return 1
        errors = check_split_topology(override, caddy, env_text)
        if not any(expected in error for error in errors):
            print(f"[FAIL] split mutation '{label}' did not trigger '{expected}' (got {errors})", file=sys.stderr)
            return 1
    print(f"OK: split topology valid, {len(SPLIT_MUTATIONS)} override and Caddyfile.split mutations refused by name.")
    return 0


def run_synapse_config_selftest(source: str) -> int:
    baseline = check_synapse_config(source)
    if baseline:
        for error in baseline:
            print(f"[FAIL] baseline Synapse configuration invalid: {error}", file=sys.stderr)
        return 1
    for label, old, new, expected in SYNAPSE_CONFIG_MUTATIONS:
        if source.count(old) != 1:
            print(f"[FAIL] Synapse configuration mutation '{label}' does not apply exactly once", file=sys.stderr)
            return 1
        errors = check_synapse_config(source.replace(old, new))
        if not any(expected in error for error in errors):
            print(f"[FAIL] Synapse configuration mutation '{label}' did not trigger '{expected}' (got {errors})", file=sys.stderr)
            return 1
    print(f"OK: Synapse configuration hardened, {len(SYNAPSE_CONFIG_MUTATIONS)} configuration mutations refused by name.")
    return 0


def check_generator_and_allowed_hosts(deploy_source: str, suite_source: str) -> list[str]:
    """Execute deploy/community/kodera_deploy.py selftest() and test_deploy_allowed_hosts.py."""
    community_dir = str(ROOT / "deploy" / "community")
    previous_deploy = sys.modules.get("kodera_deploy")
    previous_suite = sys.modules.get("test_deploy_allowed_hosts")
    added_path = community_dir not in sys.path
    if added_path:
        sys.path.insert(0, community_dir)
    try:
        deploy_mod = types.ModuleType("kodera_deploy")
        deploy_mod.__file__ = str(ROOT / "deploy" / "community" / "kodera_deploy.py")
        sys.modules["kodera_deploy"] = deploy_mod
        try:
            exec(compile(deploy_source, "kodera_deploy.py", "exec"), deploy_mod.__dict__)  # noqa: S102 - reviewed repository file
            with contextlib.redirect_stdout(io.StringIO()):
                deploy_mod.selftest()
        except Exception as error:  # noqa: BLE001
            return [f"kodera_deploy.py selftest failed: {type(error).__name__}: {error}"]
        suite_mod = types.ModuleType("test_deploy_allowed_hosts")
        suite_mod.__file__ = str(ROOT / "deploy" / "community" / "test_deploy_allowed_hosts.py")
        sys.modules["test_deploy_allowed_hosts"] = suite_mod
        try:
            exec(compile(suite_source, "test_deploy_allowed_hosts.py", "exec"), suite_mod.__dict__)  # noqa: S102 - reviewed repository file
            loaded = unittest.defaultTestLoader.loadTestsFromModule(suite_mod)
            result = unittest.TextTestRunner(stream=io.StringIO(), verbosity=0).run(loaded)
        except Exception as error:  # noqa: BLE001
            return [f"test_deploy_allowed_hosts.py could not run: {type(error).__name__}: {error}"]
        if result.testsRun < 4 or not result.wasSuccessful():
            return ["test_deploy_allowed_hosts.py failed"]
        return []
    finally:
        if previous_deploy is None:
            sys.modules.pop("kodera_deploy", None)
        else:
            sys.modules["kodera_deploy"] = previous_deploy
        if previous_suite is None:
            sys.modules.pop("test_deploy_allowed_hosts", None)
        else:
            sys.modules["test_deploy_allowed_hosts"] = previous_suite
        if added_path and community_dir in sys.path:
            sys.path.remove(community_dir)


def run_generator_selftest(deploy_source: str, suite_source: str) -> int:
    baseline = check_generator_and_allowed_hosts(deploy_source, suite_source)
    if baseline:
        for error in baseline:
            print(f"[FAIL] baseline generator or allowed-hosts suite invalid: {error}", file=sys.stderr)
        return 1
    mutations = (
        (
            "generator drops internal server host in single topology",
            "deploy",
            "allowed_hosts = host + ',127.0.0.1,server'",
            "allowed_hosts = host + ',127.0.0.1'",
            "kodera_deploy.py selftest failed",
        ),
        (
            "generator drops internal server host in split topology",
            "deploy",
            "allowed_hosts = domain('api.' + matrix_domain) + ',127.0.0.1,server'",
            "allowed_hosts = domain('api.' + matrix_domain) + ',127.0.0.1'",
            "kodera_deploy.py selftest failed",
        ),
        (
            "generator writes hex instead of standard base64 for BASE64_32",
            "deploy",
            "elif 'BASE64_32' in value:",
            "elif False:",
            "kodera_deploy.py selftest failed",
        ),
        (
            "allowed-hosts unit suite assertion fails",
            "suite",
            'self.assertIn("server", hosts)',
            'self.assertNotIn("server", hosts)',
            "test_deploy_allowed_hosts.py failed",
        ),
    )
    for label, target, old, new, expected in mutations:
        mutated_deploy = deploy_source.replace(old, new, 1) if target == "deploy" else deploy_source
        mutated_suite = suite_source.replace(old, new, 1) if target == "suite" else suite_source
        if (mutated_deploy, mutated_suite) == (deploy_source, suite_source):
            print(f"[FAIL] generator mutation '{label}' produced no change", file=sys.stderr)
            return 1
        errors = check_generator_and_allowed_hosts(mutated_deploy, mutated_suite)
        if not any(expected in error for error in errors):
            print(f"[FAIL] generator mutation '{label}' did not trigger '{expected}' (got {errors})", file=sys.stderr)
            return 1
    print(f"OK: kodera_deploy.py selftest and test_deploy_allowed_hosts.py passed, {len(mutations)} generator and suite mutations refused by name.")
    return 0


# Source paths are fixed, and every parser reads declarations without executing application code.
COMMUNITY_STRUCTURE_PATHS = {
    "template": "deploy/community/workspace-templates.json",
    "server": "apps/server/apps/workspaces/community.py",
    "web": "apps/web/src/features/docs/communityStructure.ts",
    "ios": "apps/ios/packages/KoderaDomain/Sources/KoderaDomain/CommunityStructure.swift",
    "android": "apps/android/domain/src/main/kotlin/io/kodera/android/domain/CommunityStructure.kt",
    "scaffolder": "packages/create-kodera/src/cli.ts",
    "scaffolder_runtime": "packages/create-kodera/runtime/cli.mjs",
}


def declaration_parts(source: str) -> list[str]:
    """Split top-level comma-separated declarations; reject unbalanced or computed syntax later."""
    parts = []
    start = 0
    stack = []
    quote = None
    escaped = False
    pairs = {"(": ")", "[": "]", "{": "}"}
    for index, char in enumerate(source):
        if quote:
            if escaped:
                escaped = False
            elif char == "\\":
                escaped = True
            elif char == quote:
                quote = None
        elif char in "\"'":
            quote = char
        elif char in pairs:
            stack.append(pairs[char])
        elif char in ")]}":
            if not stack or stack.pop() != char:
                raise ValueError("unbalanced declaration")
        elif char == "," and not stack:
            parts.append(source[start:index].strip())
            start = index + 1
    if quote or stack:
        raise ValueError("unterminated declaration")
    parts.append(source[start:].strip())
    return [part for part in parts if part]


def literal_declaration(source: str) -> object:
    """Parse the JSON-like TypeScript literal subset, refusing expressions and duplicate keys."""
    source = source.strip()
    if source.startswith("{") and source.endswith("}"):
        result = {}
        for part in declaration_parts(source[1:-1]):
            key, separator, value = part.partition(":")
            if not separator:
                raise ValueError("missing property value")
            key = key.strip()
            key = ast.literal_eval(key) if key.startswith(("'", '"')) else key
            if not isinstance(key, str) or key in result:
                raise ValueError("invalid or duplicate property")
            result[key] = literal_declaration(value)
        return result
    if source.startswith("[") and source.endswith("]"):
        return [literal_declaration(part) for part in declaration_parts(source[1:-1])]
    if source in ("true", "false"):
        return source == "true"
    value = ast.literal_eval(source)
    if not isinstance(value, str):
        raise ValueError("expected a literal string")
    return value


def call_fields(source: str, constructor: str, separator: str) -> dict[str, str]:
    source = source.strip()
    prefix = constructor + "("
    if not source.startswith(prefix) or not source.endswith(")"):
        raise ValueError("expected " + constructor + " declaration")
    result = {}
    for part in declaration_parts(source[len(prefix) : -1]):
        key, found, value = part.partition(separator)
        key = key.strip()
        if not found or key in result:
            raise ValueError("invalid or duplicate constructor argument")
        result[key] = value.strip()
    return result


def native_categories(source: str, platform: str) -> tuple[list[tuple], list[str]]:
    swift = platform == "ios"
    pattern = (
        r"public static let categories: \[CommunityCategoryBlueprint\] = \[(.*?)\n    \]"
        if swift
        else r"val categories: List<CommunityCategoryBlueprint> = listOf\((.*?)\n    \)"
    )
    matches = re.findall(pattern, source, re.DOTALL)
    if len(matches) != 1:
        raise ValueError("expected one static category list")
    categories, voices = [], []
    for declaration in declaration_parts(matches[0]):
        category = call_fields(
            declaration, "CommunityCategoryBlueprint", ":" if swift else "="
        )
        category_id = category["categoryId"]
        ids = (
            {
                ".community": "community",
                ".coreKodera": "core-kodera",
                ".designPartners": "design-partners",
            }
            if swift
            else {
                "CommunityCategoryId.COMMUNITY": "community",
                "CommunityCategoryId.CORE_KODERA": "core-kodera",
                "CommunityCategoryId.DESIGN_PARTNERS": "design-partners",
            }
        )
        channels = category["channels"]
        opening, closing = ("[", "]") if swift else ("listOf(", ")")
        if not channels.startswith(opening) or not channels.endswith(closing):
            raise ValueError("expected static native channel list")
        names = []
        for channel in declaration_parts(channels[len(opening) : -len(closing)]):
            fields = call_fields(
                channel, "CommunityChannelBlueprint", ":" if swift else "="
            )
            name = ast.literal_eval(fields["name"])
            if (
                ast.literal_eval(fields["id"]) != name
                or fields["categoryId"] != category_id
            ):
                raise ValueError("channel identifier or category mismatch")
            kind = fields["kind"]
            if kind not in (
                (".text", ".audio")
                if swift
                else ("CommunityChannelKind.TEXT", "CommunityChannelKind.AUDIO")
            ):
                raise ValueError("unknown channel kind")
            if kind in (".audio", "CommunityChannelKind.AUDIO"):
                voices.append(name)
            names.append(name)
        categories.append((ids[category_id], ast.literal_eval(category["name"]), names))
    return categories, voices


def server_voice_channels(tree: ast.Module) -> list[str]:
    """Read audio channel names from the provisioner's literal kind conditions."""
    voices = []
    for function in tree.body:
        if (
            not isinstance(function, ast.FunctionDef)
            or function.name != "provision_community_workspace"
        ):
            continue
        for node in ast.walk(function):
            if not (
                isinstance(node, ast.IfExp)
                and isinstance(node.body, ast.Constant)
                and node.body.value == "audio"
                and isinstance(node.orelse, ast.Constant)
                and node.orelse.value == "text"
            ):
                continue
            test = node.test
            if not (
                isinstance(test, ast.Compare)
                and isinstance(test.left, ast.Name)
                and test.left.id == "channel_name"
                and len(test.ops) == 1
                and isinstance(test.ops[0], ast.Eq)
                and isinstance(test.comparators[0], ast.Constant)
                and isinstance(test.comparators[0].value, str)
            ):
                raise ValueError("expected a literal audio channel name condition")
            name = test.comparators[0].value
            if name not in voices:
                voices.append(name)
    if not voices:
        raise ValueError("expected a static audio channel kind condition")
    return voices


def check_community_structure(sources: dict[str, str]) -> list[str]:
    errors = []
    try:
        template = json.loads(sources["template"])["community"]
        expected = [
            (c["name"].lower().replace(" ", "-"), c["name"], c["channels"])
            for c in template["categories"]
        ]
        flattened = [name for _, _, names in expected for name in names]
        if template["channels"] != flattened or len(set(flattened)) != len(flattened):
            errors.append("community template flattened channel ordering drift")
    except (ValueError, KeyError, TypeError) as error:
        return [f"community template declaration invalid: {error}"]
    for label in (
        "server",
        "web",
        "ios",
        "android",
        "scaffolder",
        "scaffolder_runtime",
    ):
        refusal = (
            f"community structure parity drift: {COMMUNITY_STRUCTURE_PATHS[label]}"
        )
        try:
            source = sources[label]
            if label == "server":
                tree = ast.parse(source)
                assignments = [
                    node.value
                    for node in tree.body
                    if isinstance(node, ast.Assign)
                    and any(
                        isinstance(t, ast.Name) and t.id == "CATEGORIES"
                        for t in node.targets
                    )
                ]
                if len(assignments) != 1:
                    raise ValueError("expected one literal CATEGORIES")
                actual = [
                    (key.replace("_", "-"), name, list(names))
                    for key, name, names in ast.literal_eval(assignments[0])
                ]
                voices = server_voice_channels(tree)
            elif label in ("ios", "android"):
                actual, voices = native_categories(source, label)
            else:
                pattern = (
                    r"export const COMMUNITY_CATEGORIES = (\[.*?\]) as const"
                    if label == "web"
                    else r"export const TEMPLATES = Object.freeze\((\{.*?\})\)\n"
                )
                declarations = re.findall(pattern, source, re.DOTALL)
                if len(declarations) != 1:
                    raise ValueError("expected one static template declaration")
                data = literal_declaration(declarations[0])
                if label.startswith("scaffolder"):
                    if data["community"] != template:
                        errors.append(refusal)
                    continue
                actual = [
                    (c["id"], c["name"], [ch["id"] for ch in c["channels"]])
                    for c in data
                ]
                if any(
                    ch["id"] != ch["name"] or not isinstance(ch["voice"], bool)
                    for c in data
                    for ch in c["channels"]
                ):
                    raise ValueError("invalid web channel metadata")
                voices = [ch["id"] for c in data for ch in c["channels"] if ch["voice"]]
            if actual != expected or voices != template["voiceChannels"]:
                errors.append(refusal)
        except (ValueError, SyntaxError, KeyError, TypeError) as error:
            errors.append(f"{refusal} (invalid declaration: {error})")
    return errors


def read_community_structure() -> tuple[dict[str, str], list[str]]:
    sources, errors = {}, []
    for label, name in COMMUNITY_STRUCTURE_PATHS.items():
        source = read_regular_file(ROOT / name)
        if source is None:
            errors.append(
                "community structure source is not a regular UTF-8 file: " + name
            )
        else:
            sources[label] = source
    return sources, errors


def community_structure_status(sources: dict[str, str]) -> int:
    errors = check_community_structure(sources)
    for error in errors:
        print("[FAIL] " + error, file=sys.stderr)
    return 1 if errors else 0


def run_community_structure_selftest(sources: dict[str, str]) -> int:
    """Each mutation must produce the same refusal and nonzero status as the CI gate."""
    cases = []
    for label in (
        "server",
        "web",
        "ios",
        "android",
        "scaffolder",
        "scaffolder_runtime",
    ):
        quote = '"' if label in ("server", "ios", "android") else "'"
        cases.extend(
            [
                (
                    label,
                    "drop arrivals",
                    lambda s, q=quote: "\n".join(
                        line for line in s.split("\n") if q + "arrivals" + q not in line
                    ),
                ),
                (
                    label,
                    "reorder channels",
                    lambda s, q=quote: (
                        s.replace(q + "general" + q, q + "swap-room" + q)
                        .replace(q + "arrivals" + q, q + "general" + q)
                        .replace(q + "swap-room" + q, q + "arrivals" + q)
                    ),
                ),
                (
                    label,
                    "mismatch category",
                    lambda s, q=quote: s.replace(
                        q + "Community" + q, q + "Wrong Category" + q
                    ),
                ),
            ]
        )
    # Also prove the parsers bind category boundaries, not just a flattened room list.
    cases += [
        (
            "server",
            "move room to another category",
            lambda s: s.replace('            "arrivals",\n', "").replace(
                '("dev", "strategy",', '("arrivals", "dev", "strategy",'
            ),
        ),
        (
            "web",
            "move room to another category",
            lambda s: s.replace(
                "      { id: 'arrivals', name: 'arrivals', description: 'arrivals', voice: false },\n",
                "",
            ).replace(
                "      { id: 'dev',",
                "      { id: 'arrivals', name: 'arrivals', description: 'arrivals', voice: false },\n      { id: 'dev',",
            ),
        ),
        (
            "server",
            "change voice kind",
            lambda s: s.replace(
                '"audio" if channel_name == "office-hours" else "text"',
                '"audio" if channel_name == "general" else "text"',
                1,
            ),
        ),
        (
            "web",
            "change voice kind",
            lambda s: s.replace(
                "description: 'arrivals', voice: false",
                "description: 'arrivals', voice: true",
            ),
        ),
        (
            "server",
            "computed categories",
            lambda s: s.replace("CATEGORIES = (", "CATEGORIES = tuple("),
        ),
    ]
    cases.append(
        (
            "template",
            "flattened channel ordering",
            lambda s: json.dumps(
                {
                    **json.loads(s),
                    "community": {
                        **json.loads(s)["community"],
                        "channels": [
                            name
                            for name in json.loads(s)["community"]["channels"]
                            if name != "arrivals"
                        ],
                    },
                }
            ),
        )
    )
    for label, description, mutate in cases:
        if label == "server" and description == "drop arrivals":
            changed = re.sub(
                r"^CATEGORIES = \(\n.*?^\)",
                lambda match: match[0].replace('            "arrivals",\n', ""),
                sources[label],
                count=1,
                flags=re.MULTILINE | re.DOTALL,
            )
        elif label == "android" and description == "drop arrivals":
            changed = re.sub(
                r'                CommunityChannelBlueprint\(\n\s*id = "arrivals",.*?\n                \),\n',
                "",
                sources[label],
                flags=re.DOTALL,
            )
        else:
            changed = mutate(sources[label])
        result = subprocess.run(
            [
                sys.executable,
                "-c",
                "import json, runpy, sys; gate = runpy.run_path(sys.argv[1]); "
                "sys.exit(gate['community_structure_status'](json.load(sys.stdin)))",
                str(Path(__file__).resolve()),
            ],
            input=json.dumps({**sources, label: changed}),
            text=True,
            capture_output=True,
            timeout=10,
            check=False,
        )
        expected = (
            "community template flattened channel ordering drift"
            if label == "template"
            else f"community structure parity drift: {COMMUNITY_STRUCTURE_PATHS[label]}"
        )
        if (
            changed == sources[label]
            or result.returncode != 1
            or expected not in result.stderr
            or (
                description != "computed categories"
                and "invalid declaration" in result.stderr
            )
        ):
            print(
                f"[FAIL] {label} mutation '{description}' did not exit nonzero with '{expected}': {result.stderr}",
                file=sys.stderr,
            )
            return 1
    print(
        f"OK: community structure parity valid across server, web, iOS, Android and scaffolder; {len(cases)} mutations refused by name with nonzero status."
    )
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--compose",
        type=Path,
        default=DEFAULT_COMPOSE,
        help="Path to deploy/community/docker-compose.yml",
    )
    parser.add_argument(
        "--env-example",
        type=Path,
        default=DEFAULT_ENV_EXAMPLE,
        help="Path to deploy/community/.env.example",
    )
    parser.add_argument(
        "--caddyfile",
        type=Path,
        default=DEFAULT_CADDYFILE,
        help="Path to deploy/community/Caddyfile",
    )
    parser.add_argument(
        "--preflight",
        type=Path,
        metavar="ENV_FILE",
        help="Also check an operator's .env against .env.example before `docker compose up`",
    )
    parser.add_argument(
        "--selftest",
        action="store_true",
        help="Run negative mutation self-tests after checking baseline files",
    )
    args = parser.parse_args()

    texts: dict[str, str] = {}
    for path, label in (
        (args.compose, "docker-compose.yml"),
        (args.env_example, ".env.example"),
        (args.caddyfile, "Caddyfile"),
        (ROOT / "deploy/community/configure_synapse.py", "configure_synapse.py"),
        (ROOT / "deploy/community/livekit.yaml", "livekit.yaml"),
        (ROOT / "deploy/community/docker-compose.turn.yml", "docker-compose.turn.yml"),
        (ROOT / "deploy/community/kodera_deploy.py", "kodera_deploy.py"),
        (ROOT / "deploy/community/test_deploy_allowed_hosts.py", "test_deploy_allowed_hosts.py"),
        (DEFAULT_SPLIT_COMPOSE, "docker-compose.split.yml"),
        (DEFAULT_SPLIT_CADDYFILE, "Caddyfile.split"),
    ):
        problem = path_problem(path)
        text = read_regular_file(path) if problem is None else None
        if text is None:
            reason = f"is {problem}, which the gate does not follow" if problem not in (None, "missing") else "is not a readable regular UTF-8 file"
            print(f"[FAIL] {label} {reason}: {path}", file=sys.stderr)
            return 1
        texts[label] = text

    structure_sources, structure_errors = read_community_structure()
    if structure_errors:
        for error in structure_errors:
            print("[FAIL] " + error, file=sys.stderr)
        return 1

    if community_structure_status(structure_sources):
        return 1
    if args.selftest and run_community_structure_selftest(structure_sources):
        return 1

    compose_text = canonical_stack_compose(texts["docker-compose.yml"])
    env_text = texts[".env.example"]
    caddyfile_text = texts["Caddyfile"]
    policy_source = texts["configure_synapse.py"]
    livekit_text = texts["livekit.yaml"]
    source_errors = check_turn_override(texts["docker-compose.turn.yml"]) + check_synapse_policy_source(policy_source) + check_synapse_config(policy_source) + check_livekit_config(livekit_text)
    if source_errors:
        for error in source_errors:
            print("[FAIL] " + error, file=sys.stderr)
        return 1
    if args.selftest:
        result = subprocess.run(
            [sys.executable, "-m", "unittest", "discover", "-s", str(ROOT / "deploy/community"),
             "-p", "test_community_turn.py"], check=False,
        )
        if result.returncode:
            return 1
    if args.selftest:
        for guard in ('kodera_synapse_policy.KoderaPolicy', 'room_access_user_id', '0.1.8'):
            if not check_synapse_policy_source(policy_source.replace(guard, "removed")):
                print("[FAIL] Synapse policy source mutation escaped", file=sys.stderr)
                return 1
        livekit_mutations = (
            ("an API key written into the file", "port: 7880\n", "port: 7880\nkeys:\n  devkey: devsecret\n",
             "livekit.yaml differs from its reviewed text at line 2: found 'keys' indented by 0, the reviewed file holds 'rtc' indented by 0"),
            ("rooms created on demand", "auto_create: false", "auto_create: true",
             "at line 8: found 'auto_create' indented by 2, the reviewed file holds 'auto_create' indented by 2 (same setting, another value or spacing)"),
            ("a webhook to an unreviewed receiver", "logging:\n", "webhook:\n  urls: [https://example.org/hook]\nlogging:\n",
             "at line 10: found 'webhook' indented by 0"),
            ("the media port range widened", "port_range_end: 50200", "port_range_end: 65535",
             "at line 5: found 'port_range_end' indented by 2, the reviewed file holds 'port_range_end' indented by 2 (same setting"),
            ("a reviewed setting removed", "  use_external_ip: true\n", "",
             "at line 6: found 'room' indented by 0, the reviewed file holds 'use_external_ip' indented by 2"),
            ("a setting repeated further down", "logging:\n", "port: 7880\nlogging:\n",
             "at line 10: found 'port' indented by 0, the reviewed file holds 'logging' indented by 0"),
            ("a reviewed setting moved under another parent", "  use_external_ip: true\nroom:\n  auto_create: false\n", "  use_external_ip: true\n  auto_create: false\nroom:\n",
             "at line 7: found 'auto_create' indented by 2, the reviewed file holds 'room' indented by 0"),
            ("a reviewed child placed under the wrong parent", "logging:\n  level: info\n", "logging:\n  level: info\n  tcp_port: 7881\n",
             "at line 12: found 'tcp_port' indented by 2, the reviewed file holds '' indented by 0"),
            ("a reviewed key duplicated in place", "  auto_create: false\n", "  auto_create: false\n  auto_create: false\n",
             "at line 9: found 'auto_create' indented by 2, the reviewed file holds 'empty_timeout' indented by 2"),
            ("a reviewed line at the wrong indentation", "  auto_create: false\n", "auto_create: false\n",
             "at line 8: found 'auto_create' indented by 0, the reviewed file holds 'auto_create' indented by 2"),
            ("a reviewed line nested one level deeper", "  level: info\n", "    level: info\n",
             "at line 11: found 'level' indented by 4, the reviewed file holds 'level' indented by 2"),
            ("a comment that hides a setting from a casual reader", "room:\n", "room: # keys: {devkey: devsecret}\n",
             "at line 7: found 'room' indented by 0, the reviewed file holds 'room' indented by 0 (same setting"),
            ("a trailing document", "  level: info\n", "  level: info\n---\nkeys:\n  devkey: devsecret\n",
             "at line 12: found '---' indented by 0"),
        )
        for label, old, new, expected in livekit_mutations:
            if old not in livekit_text or not any(expected in error for error in check_livekit_config(livekit_text.replace(old, new, 1))):
                print(f"[FAIL] livekit.yaml mutation '{label}' did not trigger '{expected}'", file=sys.stderr)
                return 1
        print(f"OK: livekit.yaml is its reviewed text byte for byte, {len(livekit_mutations)} mutations refused by name.")
        startup_errors = check_media_worker_startup()
        if startup_errors:
            for error in startup_errors:
                print("[FAIL] " + error, file=sys.stderr)
            return 1
        return (
            run_media_console_selftest(compose_text, env_text, caddyfile_text, texts["docker-compose.split.yml"])
            or run_proximity_selftest(compose_text)
            or run_synapse_config_selftest(policy_source)
            or run_scaffolder_selftest()
            or run_split_selftest(texts["docker-compose.split.yml"], texts["Caddyfile.split"], env_text)
            or run_collaboration_selftest(compose_text, env_text, caddyfile_text, texts["docker-compose.split.yml"], texts["Caddyfile.split"])
            or run_generator_selftest(texts["kodera_deploy.py"], texts["test_deploy_allowed_hosts.py"])
            or run_selftest(compose_text, env_text, caddyfile_text)
        )

    errors = check_community_deploy(compose_text, env_text, caddyfile_text)
    errors += check_split_topology(texts["docker-compose.split.yml"], texts["Caddyfile.split"], env_text)
    errors += effective_runtime_errors(compose_text, texts["docker-compose.split.yml"])
    scaffolder_state = read_scaffolder_state()
    errors += scaffolder_state[3] + check_scaffolder_parity(*scaffolder_state[:3])
    if args.preflight is not None:
        if not args.preflight.is_file():
            print(f"[FAIL] .env not found: {args.preflight}", file=sys.stderr)
            return 1
        try:
            operator_env = args.preflight.read_text(encoding="utf-8")
        except UnicodeDecodeError:
            print("[FAIL] .env is not UTF-8 text", file=sys.stderr)
            return 1
        errors += [f".env: {err}" for err in preflight_env(env_text, operator_env, shell_environment=os.environ, compose_dir=args.compose.parent)]
        if compose_text != texts["docker-compose.yml"]:
            settings, _ = parse_env_example(operator_env)
            errors += scaffolder_source_errors(settings, shell_environment=os.environ)
    else:
        if compose_text != texts["docker-compose.yml"]:
            errors.append("Generated stack validation requires --preflight")
        errors += check_generator_and_allowed_hosts(texts["kodera_deploy.py"], texts["test_deploy_allowed_hosts.py"])
        errors += check_media_worker_startup()
    if errors:
        for err in errors:
            print(f"[FAIL] {err}", file=sys.stderr)
        return 1

    print("OK: deploy/community passed all compose, .env.example, Caddyfile, split topology, LiveKit, Synapse, generator, community structure and scaffolder parity checks.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
