"""The agent's settings, read once from its environment. Secrets stay in that environment."""

import os
from collections.abc import Mapping
from dataclasses import dataclass
from pathlib import Path

from . import federation


class ConfigError(Exception):
    pass


# The La Suite apps whose accounts the agent converges, named as the tenant record's `apps` names
# them (deployment profiles): `meet` is the app Kodera sells as Visio.
APPS = frozenset({"docs", "meet", "matrix"})

# `(uid_t)-1`: the 32-bit sentinel for "no user", and one past the largest real user ID.
_UID_INVALID = 2**32 - 1
_UID_DIGITS = len(str(_UID_INVALID))


@dataclass(frozen=True)
class Config:
    core_url: str
    token: str
    state_dir: Path
    compose_project: str
    livekit_url: str
    livekit_key: str
    livekit_secret: str
    # The apps this tenant runs: an engine it does not run is never asked, so its absence does
    # not fail every member set.
    apps: frozenset[str] = frozenset({"docs", "meet"})
    docs_service: str = "docs-backend"
    meet_service: str = "meet-backend"
    docker_socket: str = "/var/run/docker.sock"
    webhook_port: int = 8090
    # The VM's internal address LiveKit reaches the agent on; never a public interface.
    webhook_bind: str = "0.0.0.0"  # noqa: S104 - overridden per VM by KODERA_WEBHOOK_BIND
    # Espace (ADR-0018): the VM's Synapse and the agent's server-administrator token. Without
    # them the agent does not take channel sets, and the member set skips Synapse.
    synapse_url: str = ""
    synapse_token: str = ""
    matrix_server_name: str = ""
    room_access_user: str = ""
    partner_channels: tuple[tuple[str, tuple[str, ...]], ...] = ()
    # The Matrix session exchange (ADR-0027), the names Fleet delivers (FL2). The ledger marker is
    # on the VM whether the exchange is on or off; the other three arrive only while it is on.
    exchange_ledger_marker: Path | None = None
    exchange_signing_key: Path | None = None
    exchange_socket: Path | None = None
    # The user ID `matrix-session` runs under, which no other process on the VM shares.
    exchange_peer_uid: int | None = None

    @property
    def exchange_socket_configured(self) -> bool:
        """The socket serves only with its path, the signing key and the peer identity all set."""
        return (
            self.exchange_socket is not None
            and self.exchange_signing_key is not None
            and self.exchange_peer_uid is not None
        )

    @classmethod
    def from_env(cls, env: Mapping[str, str]) -> "Config":
        def need(name: str) -> str:
            value = env.get(name, "")
            if not value:
                raise ConfigError(f"{name} is required")
            return value

        apps = frozenset(
            a.strip() for a in env.get("KODERA_APPS", "docs,meet").split(",") if a.strip()
        )
        if not apps:
            # No engine would be asked: without Synapse, every member set would succeed having
            # revoked nothing.
            raise ConfigError("KODERA_APPS names no app")
        if not apps <= APPS:
            raise ConfigError(f"KODERA_APPS names unknown apps: {sorted(apps - APPS)}")

        if "matrix" in apps:
            for name in ("KODERA_SYNAPSE_URL", "KODERA_SYNAPSE_TOKEN", "KODERA_MATRIX_SERVER_NAME"):
                need(name)

        try:
            names = [
                name.strip()
                for name in env.get("KODERA_MATRIX_FEDERATION_ALLOWLIST", "").split(",")
                if name.strip()
            ]
            allowlist = federation.servers(names, empty=True)
            mode = env.get("KODERA_FEDERATION_MODE") or ("partner" if allowlist else "closed")
            if mode not in ("closed", "partner", "open") or (
                mode in ("closed", "open") and allowlist
            ):
                raise ValueError("invalid federation mode and allowlist combination")
            if mode == "partner" and not allowlist:
                raise ValueError("partner mode requires an allowlist")
            partners = federation.parse(
                env.get("KODERA_MATRIX_PARTNER_CHANNELS", ""), None if mode == "open" else allowlist
            )
            if any(env.get("KODERA_MATRIX_SERVER_NAME", "") in names for _, names in partners):
                raise ValueError("a partner homeserver must be external")
        except (ValueError, TypeError):
            raise ConfigError(
                "KODERA_MATRIX_PARTNER_CHANNELS requires bounded channel UUIDs and explicitly allowlisted public servers"
            ) from None
        if partners and "matrix" not in apps:
            raise ConfigError("KODERA_MATRIX_PARTNER_CHANNELS requires the matrix app")

        def exchange_path(name: str) -> Path | None:
            value = env.get(name, "")
            if not value:
                return None
            path = Path(value)
            if not path.is_absolute() or ".." in path.parts:
                raise ConfigError(f"{name} must be an absolute path")
            return path

        peer = env.get("KODERA_EXCHANGE_PEER_UID", "")
        peer_uid: int | None = None
        if peer:
            # The length is checked before `int()`: a 32-bit `uid_t` has at most ten digits, and
            # a huge digit string would otherwise escape as a ValueError, not a ConfigError.
            if not peer.isascii() or not peer.isdigit() or len(peer) > _UID_DIGITS:
                raise ConfigError("KODERA_EXCHANGE_PEER_UID must be a numeric user ID")
            peer_uid = int(peer)
            # A socket peer presents a 32-bit `uid_t`, and `(uid_t)-1` is no user at all.
            if not 0 <= peer_uid < _UID_INVALID:
                raise ConfigError("KODERA_EXCHANGE_PEER_UID is outside the 32-bit user ID range")
            # Root and the agent's own user ID are shared with other processes: neither tells
            # `matrix-session` apart.
            if peer_uid == 0 or peer_uid == os.geteuid():
                raise ConfigError("KODERA_EXCHANGE_PEER_UID must be a dedicated user ID")

        return cls(
            apps=apps,
            core_url=need("KODERA_CORE_URL").rstrip("/"),
            token=need("KODERA_AGENT_TOKEN"),
            state_dir=Path(need("KODERA_AGENT_STATE_DIR")),
            compose_project=need("KODERA_COMPOSE_PROJECT"),
            livekit_url=need("LIVEKIT_URL").rstrip("/"),
            livekit_key=need("LIVEKIT_API_KEY"),
            livekit_secret=need("LIVEKIT_API_SECRET"),
            docs_service=env.get("KODERA_DOCS_SERVICE", "docs-backend"),
            meet_service=env.get("KODERA_MEET_SERVICE", "meet-backend"),
            docker_socket=env.get("DOCKER_SOCKET", "/var/run/docker.sock"),
            webhook_port=int(env.get("KODERA_WEBHOOK_PORT", "8090")),
            webhook_bind=env.get("KODERA_WEBHOOK_BIND", "0.0.0.0"),  # noqa: S104
            synapse_url=env.get("KODERA_SYNAPSE_URL", "").rstrip("/"),
            synapse_token=env.get("KODERA_SYNAPSE_TOKEN", ""),
            matrix_server_name=env.get("KODERA_MATRIX_SERVER_NAME", ""),
            room_access_user=env.get("KODERA_ROOM_ACCESS_USER", ""),
            partner_channels=partners,
            exchange_ledger_marker=exchange_path("KODERA_EXCHANGE_LEDGER_MARKER"),
            exchange_signing_key=exchange_path("KODERA_EXCHANGE_SIGNING_KEY"),
            exchange_socket=exchange_path("KODERA_EXCHANGE_SOCKET"),
            exchange_peer_uid=peer_uid,
        )
