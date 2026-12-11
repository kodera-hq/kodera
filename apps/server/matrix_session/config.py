"""matrix-session settings, read once from its environment (ADR-0027 "The service").

The service holds no credential: no signing key, no Synapse administrator token, no Core or
LiveKit secret. Its configuration has no setting for one; every `MATRIX_SESSION_*` variable outside
the list below, and every credential-shaped variable of an adjacent Kodera, Synapse or LiveKit
service, stops the process, so a misplaced credential or a second issuer is refused instead of
ignored. Both listeners bind one internal address, and Synapse is reached on the VM only. Error
messages name the setting, never its value.
"""

from __future__ import annotations

import os
import re
from collections.abc import Mapping
from dataclasses import dataclass
from pathlib import PurePosixPath

from .jwks import _https
from .limits import canonical_ip
from .synapse_login import synapse_base_url

PREFIX = "MATRIX_SESSION_"
ISSUER = PREFIX + "ISSUER"
SERVER_NAME = PREFIX + "SERVER_NAME"
SYNAPSE_URL = PREFIX + "SYNAPSE_URL"
AGENT_SOCKET = PREFIX + "AGENT_SOCKET"
TRUSTED_EDGES = PREFIX + "TRUSTED_EDGES"
BIND = PREFIX + "BIND"
PORT = PREFIX + "PORT"
HEALTH_BIND = PREFIX + "HEALTH_BIND"
HEALTH_PORT = PREFIX + "HEALTH_PORT"
SETTINGS = frozenset(
    {
        ISSUER,
        SERVER_NAME,
        SYNAPSE_URL,
        AGENT_SOCKET,
        TRUSTED_EDGES,
        BIND,
        PORT,
        HEALTH_BIND,
        HEALTH_PORT,
    }
)
# Linux's `sun_path` holds 108 bytes, its terminating NUL included.
MAX_SOCKET_PATH = 107
_DNS_LABEL = r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"
_SERVER_NAME = re.compile(rf"({_DNS_LABEL}(?:\.{_DNS_LABEL})*)(?::([1-9][0-9]{{0,4}}))?")
# Another service's credential in this process's environment: refused by name, never read.
_ADJACENT = ("KODERA_", "SYNAPSE_", "LIVEKIT_")
_CREDENTIAL = re.compile(
    r"(?:^|_)(?:TOKENS?|KEYS?|SECRETS?|SEEDS?|PASSWORDS?|PASSPHRASES?|CREDENTIALS?|PRIVATE)(?:_|$)"
    # A connection string carries its password inline, whatever the variable is called.
    r"|DATABASE_URL|DSN"
)
# Published discovery values, credential-shaped by name only: the Web Push public key every
# browser receives.
_PUBLIC = frozenset({"KODERA_PUSH_VAPID_PUBLIC_KEY"})


class ConfigError(Exception):
    pass


def _issuer(value: str) -> str:
    """Exactly one Kodera-operated issuer: zero or several stop the process (ADR-0027)."""
    entries = [entry for entry in re.split(r"[\s,]+", value) if entry]
    if len(entries) != 1:
        raise ConfigError(f"{ISSUER} names exactly one issuer")
    try:
        _https(entries[0])
    except ValueError:
        raise ConfigError(f"{ISSUER} must be an https issuer URL on a DNS host") from None
    return entries[0]


def _server_name(value: str) -> str:
    match = _SERVER_NAME.fullmatch(value)
    if (
        match is None
        or len(match.group(1)) > 253
        or (match.group(2) is not None and int(match.group(2)) > 65535)
    ):
        raise ConfigError(f"{SERVER_NAME} must be the homeserver's lower-case DNS name")
    return value


def _synapse_url(value: str) -> str:
    try:
        synapse_base_url(value)
    except ValueError:
        raise ConfigError(
            f"{SYNAPSE_URL} must be http(s)://host[:port] on the VM's own network, with no path,"
            " query or credential"
        ) from None
    return value


def _agent_socket(value: str) -> str:
    path = PurePosixPath(value)
    if (
        not path.is_absolute()
        or str(path) != value
        or ".." in path.parts
        or "\x00" in value
        or path == PurePosixPath("/")
        or len(os.fsencode(value)) > MAX_SOCKET_PATH
    ):
        raise ConfigError(f"{AGENT_SOCKET} must be an absolute, normalised socket path")
    return value


def _edges(value: str) -> frozenset[str]:
    entries = [entry for entry in re.split(r"[\s,]+", value) if entry]
    try:
        edges = frozenset(str(canonical_ip(entry)) for entry in entries)
    except ValueError:
        raise ConfigError(f"{TRUSTED_EDGES} is a list of IP addresses") from None
    if not edges:
        raise ConfigError(f"{TRUSTED_EDGES} names at least one edge address")
    return edges


def _bind(name: str, value: str) -> str:
    """One IP literal on the VM's internal network: never a public address, never every one."""
    try:
        address = canonical_ip(value)
    except ValueError:
        raise ConfigError(f"{name} must be an IP address") from None
    if address.is_unspecified:
        raise ConfigError(f"{name} must name one internal address, not every one")
    if not (address.is_loopback or address.is_private) or address.is_link_local:
        raise ConfigError(f"{name} must never bind a public IP address")
    return str(address)


def _port(name: str, value: str) -> int:
    if re.fullmatch(r"[1-9][0-9]{0,4}", value) is None or int(value) > 65535:
        raise ConfigError(f"{name} is a port from 1 to 65535")
    return int(value)


@dataclass(frozen=True)
class Config:
    issuer: str
    server_name: str
    synapse_url: str
    agent_socket: str
    trusted_edges: frozenset[str]
    bind: str = "127.0.0.1"
    port: int = 8097
    # Internal only: never published by the edge, and never the exchange's own listener.
    health_bind: str = "127.0.0.1"
    health_port: int = 8098

    @classmethod
    def from_env(cls, env: Mapping[str, str]) -> Config:
        unknown = sorted(name for name in env if name.startswith(PREFIX) and name not in SETTINGS)
        if unknown:
            raise ConfigError(f"unknown setting {unknown[0]}: the service holds no credential")
        adjacent = sorted(
            name
            for name in env
            if (name.upper().startswith(_ADJACENT) or name.upper() == "DATABASE_URL")
            and _CREDENTIAL.search(name.upper())
            and name.upper() not in _PUBLIC
        )
        if adjacent:
            raise ConfigError(
                f"{adjacent[0]} is another service's credential: the service holds no credential"
            )

        def need(name: str) -> str:
            value = env.get(name, "")
            if not value.strip():
                raise ConfigError(f"{name} is required")
            return value.strip()

        config = cls(
            issuer=_issuer(env.get(ISSUER, "")),
            server_name=_server_name(need(SERVER_NAME)),
            synapse_url=_synapse_url(need(SYNAPSE_URL)),
            agent_socket=_agent_socket(need(AGENT_SOCKET)),
            trusted_edges=_edges(need(TRUSTED_EDGES)),
            bind=_bind(BIND, env.get(BIND, "127.0.0.1")),
            port=_port(PORT, env.get(PORT, "8097")),
            health_bind=_bind(HEALTH_BIND, env.get(HEALTH_BIND, "127.0.0.1")),
            health_port=_port(HEALTH_PORT, env.get(HEALTH_PORT, "8098")),
        )
        if config.health_port == config.port:
            raise ConfigError(f"{HEALTH_PORT} must differ from {PORT}")
        return config
