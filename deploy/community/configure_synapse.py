"""Install the mandatory Community Synapse configuration on fresh and existing volumes.

Every start rewrites the settings this stack relies on (Core ADR-0018): the room-policy
module, PostgreSQL, a closed federation, rate limits, refreshable tokens, OIDC-only
sign-in and the public base URL of the topology (README.md, "Topologies"). `scripts/ci/check-community-deploy.py` runs `configure` and refuses a change that
drops one of them.
"""

import copy
import os
import re
import sys
import tempfile
from importlib.metadata import version
from pathlib import Path

MODULE = "kodera_synapse_policy.KoderaPolicy"
DATABASE_HOST = "synapse-db"
# The one listener Caddy proxies to (`reverse_proxy synapse:8008`). Only this listener believes
# X-Forwarded-For, and Caddy overwrites that header with the peer address it accepted.
PROXIED_LISTENER_PORT = 8008
PUBLIC_DOMAIN = r"(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\.)+[a-z]{2,63}"
PRIVATE_SUFFIXES = (".local", ".localhost", ".internal")
# Synapse's documented defaults, written out so that a later Synapse default cannot loosen them,
# with one exception: `rc_login.address`. The default (5 sign-ins, then one per 5.5 minutes per
# address) would lock out a team that shares one office address, and the web client signs in again
# on every reload. Password sign-in is off, so the only login an address can attempt is a
# single-use token Synapse itself issued after the identity provider authenticated the member:
# 20 sign-ins, then one every 6 seconds, leaves nothing to guess. Failed attempts and per-account
# sign-ins keep the default. `scripts/ci/check-community-deploy.py` refuses any looser value.
RATE_LIMITS = {
    "rc_message": {"per_second": 0.2, "burst_count": 10},
    "rc_registration": {"per_second": 0.17, "burst_count": 3},
    "rc_login": {
        "address": {"per_second": 0.17, "burst_count": 20},
        "account": {"per_second": 0.003, "burst_count": 5},
        "failed_attempts": {"per_second": 0.17, "burst_count": 3},
    },
    "rc_joins": {
        "local": {"per_second": 0.1, "burst_count": 10},
        "remote": {"per_second": 0.01, "burst_count": 10},
    },
    "rc_invites": {
        "per_room": {"per_second": 0.3, "burst_count": 10},
        "per_user": {"per_second": 0.003, "burst_count": 5},
        "per_issuer": {"per_second": 0.3, "burst_count": 10},
    },
}


TOPOLOGIES = ("single", "split")
FEDERATION_RATE_LIMITS = {"window_size": 1000, "sleep_limit": 10, "sleep_delay": 500, "reject_limit": 50, "concurrent": 3}
FEDERATION_BLOCKED_IP_RANGES = [
    "127.0.0.0/8", "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16",
    "100.64.0.0/10", "192.0.0.0/24", "169.254.0.0/16", "192.88.99.0/24",
    "198.18.0.0/15", "192.0.2.0/24", "198.51.100.0/24", "203.0.113.0/24",
    "224.0.0.0/4", "::1/128", "fe80::/10", "fc00::/7", "2001:db8::/32",
    "ff00::/8", "fec0::/10",
]


def federation_mode(environment, allowlist):
    # Existing explicit partner overlays retain their behavior. An ordinary
    # Community configuration, with neither setting present, remains closed.
    mode = environment.get("KODERA_FEDERATION_MODE") or ("partner" if allowlist else "closed")
    if mode not in ("closed", "partner", "open"):
        raise ValueError("KODERA_FEDERATION_MODE must be closed, partner or open")
    if mode in ("closed", "open") and allowlist:
        raise ValueError("Only partner federation accepts KODERA_MATRIX_FEDERATION_ALLOWLIST")
    if mode == "partner" and not allowlist:
        raise ValueError("Partner federation requires KODERA_MATRIX_FEDERATION_ALLOWLIST")
    return mode


def topology(environment):
    """`single` or `split`: the operator's setting, which must be what the running Compose files say."""
    chosen = environment.get("KODERA_TOPOLOGY") or "single"
    running = environment.get("KODERA_COMPOSE_TOPOLOGY") or "single"
    if chosen not in TOPOLOGIES or running not in TOPOLOGIES:
        raise ValueError("KODERA_TOPOLOGY must be single or split")
    if chosen != running:
        raise ValueError(
            "KODERA_TOPOLOGY does not match the Compose files: the split topology runs with docker-compose.split.yml"
        )
    return chosen


def validate_app_origin(origin, split):
    if not origin:
        return
    if not split:
        raise ValueError("KODERA_APP_ORIGIN requires the split topology")
    host = origin.removeprefix("https://")
    if (host == origin or len(host) > 253 or not re.fullmatch(PUBLIC_DOMAIN, host)
            or any(len(label) > 63 for label in host.split(".")) or host.endswith(PRIVATE_SUFFIXES)):
        raise ValueError("KODERA_APP_ORIGIN must be an exact public HTTPS origin")


def federation_allowlist(environment):
    """The servers federation is opened to. Empty, the default, keeps federation closed."""
    names = [name.strip() for name in environment.get("KODERA_MATRIX_FEDERATION_ALLOWLIST", "").split(",")]
    names = [name for name in names if name]
    if len(names) > 32 or len(set(names)) != len(names):
        raise ValueError("KODERA_MATRIX_FEDERATION_ALLOWLIST must be bounded and distinct")
    names = sorted(names)
    for name in names:
        if len(name) > 253 or any(len(label) > 63 for label in name.split(".")) or not re.fullmatch(PUBLIC_DOMAIN, name) or name.endswith((*PRIVATE_SUFFIXES, ".invalid", ".test", ".example", ".onion")):
            raise ValueError("KODERA_MATRIX_FEDERATION_ALLOWLIST must list public server names")
    return names


def oidc_issuer(environment):
    """The realm members sign in to Synapse with, or None when no sign-in is configured."""
    community = environment.get("KODERA_DEFAULT_COMMUNITY_ORG_SLUG", "")
    issuer = environment.get("KODERA_SYNAPSE_OIDC_ISSUER", "")
    secret = environment.get("KODERA_SYNAPSE_OIDC_CLIENT_SECRET", "")
    if community:
        canonical = environment.get("KODERA_DEFAULT_COMMUNITY_ISSUER", "")
        if community != "community" or not re.fullmatch(
            r"https://" + PUBLIC_DOMAIN + r"/realms/community", canonical
        ) or any(canonical.endswith(suffix + "/realms/community") for suffix in PRIVATE_SUFFIXES) or not secret or secret.startswith("CHANGE_ME_"):
            raise ValueError("Community Synapse requires canonical issuer and issued OIDC client credential")
        if issuer and issuer != canonical:
            raise ValueError("Community Synapse signs in at the canonical Community issuer only")
        return canonical
    if not issuer and not secret:
        return None
    if not re.fullmatch(r"https://" + PUBLIC_DOMAIN + r"(?:/[A-Za-z0-9._~/-]{0,512})?", issuer) or any(
        issuer.split("/")[2].endswith(suffix) for suffix in PRIVATE_SUFFIXES
    ) or not secret or secret.startswith("CHANGE_ME_"):
        raise ValueError("Synapse sign-in requires a public https issuer and its issued client credential")
    return issuer


def refuse_unported_sqlite(document, exists=os.path.exists):
    """An existing SQLite homeserver is never silently replaced by an empty PostgreSQL one."""
    database = document.get("database") or {}
    path = (database.get("args") or {}).get("database")
    if database.get("name") == "sqlite3" and isinstance(path, str) and exists(path):
        raise RuntimeError(
            "An existing SQLite Synapse database was found. Port it to PostgreSQL first "
            "(README.md, \"Synapse database\"); the stack no longer runs Synapse on SQLite."
        )


def configure(document, environment=None):
    environment = environment or {}
    server = document["server_name"]
    community = bool(environment.get("KODERA_DEFAULT_COMMUNITY_ORG_SLUG"))
    split = topology(environment) == "split"
    app_origin = environment.get("KODERA_APP_ORIGIN", "")
    validate_app_origin(app_origin, split)
    issuer = oidc_issuer(environment)
    allowlist = federation_allowlist(environment)
    mode = federation_mode(environment, allowlist)
    if mode == "open" and any(environment.get(name) for name in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy")):
        raise ValueError("Open federation refuses HTTP proxies that bypass private-address filtering")

    document.setdefault("presence", {})["enabled"] = True
    modules = document.setdefault("modules", [])
    modules[:] = [item for item in modules if item.get("module") != MODULE]
    modules.append({"module": MODULE, "config": {
        "agent_user_id": f"@kodera-agent:{server}",
        "room_access_user_id": f"@kodera-rooms:{server}",
        "federation_domain_allowlist": allowlist,
        "federation_mode": mode,
    }})

    governance = environment.get("KODERA_CHANNEL_GOVERNANCE_ENABLED", "false")
    if governance not in ("true", "false"):
        raise ValueError("KODERA_CHANNEL_GOVERNANCE_ENABLED must be true or false")
    policy_config = next((item["config"] for item in modules if item.get("module") == MODULE), {})
    policy_config["channel_governance_enabled"] = governance == "true"
    origin = environment.get("KODERA_CORE_AUTHORITY_ORIGIN", "")
    credential = environment.get("KODERA_AGENT_TOKEN", "")
    if (governance == "true" or mode == "partner") and not origin:
        raise ValueError("Governance and partner federation require KODERA_CORE_AUTHORITY_ORIGIN")
    if origin:
        if not re.fullmatch(r"https://" + PUBLIC_DOMAIN + r"(?::[0-9]{1,5})?", origin) or not credential or any(c.isspace() for c in credential):
            raise ValueError("Core authority requires an HTTPS origin and agent credential")
        policy_config.update(core_authority_origin=origin, core_authority_token=credential)

    # PostgreSQL only. The password is read by libpq from PGPASSWORD, never written here.
    document["database"] = {"name": "psycopg2", "args": {
        "user": "synapse", "database": "synapse", "host": DATABASE_HOST, "cp_min": 2, "cp_max": 10,
    }}

    # Federation is closed unless the operator lists the servers it is opened to.
    document["federation_domain_whitelist"] = allowlist
    if mode == "open":
        document["federation_domain_whitelist"] = None
    document["rc_federation"] = copy.deepcopy(FEDERATION_RATE_LIMITS)
    document["federation_verify_certificates"] = True
    document["allow_profile_lookup_over_federation"] = False
    document["allow_device_name_lookup_over_federation"] = False
    document["ip_range_blacklist"] = list(FEDERATION_BLOCKED_IP_RANGES)
    document["ip_range_whitelist"] = []
    document["allow_public_rooms_over_federation"] = False
    document["allow_public_rooms_without_auth"] = False
    document["user_directory"] = dict(document.get("user_directory") or {}, search_all_users=False)
    if not allowlist:
        document["trusted_key_servers"] = []
        document["suppress_key_server_warning"] = True
    for listener in document.get("listeners") or []:
        if listener.get("type", "http") != "http":
            continue
        # Per-address rate limits must see each client, not the proxy, so the listener Caddy
        # targets reads X-Forwarded-For, which Caddy overwrites. No other listener may: a
        # listener reached without Caddy would believe whatever the caller sent.
        listener["x_forwarded"] = listener.get("port") == PROXIED_LISTENER_PORT
        for resource in listener.get("resources") or []:
            names = [name for name in resource.get("names") or [] if name != "federation"]
            resource["names"] = names + ["federation"] if mode != "closed" else names

    for key, value in RATE_LIMITS.items():
        document[key] = copy.deepcopy(value)

    # Accounts come from the operator's identity provider only (Core ADR-0018).
    document["enable_registration"] = False
    document["password_config"] = {"enabled": False}
    # A member picks their own Matrix display name; a later SSO sign-in must not clobber it.
    # An existing homeserver.yaml can carry either setting with the unsafe value, so every
    # start overwrites both, whether or not an identity provider is configured.
    document["enable_set_displayname"] = True
    document["sso"] = dict(document.get("sso") or {}, update_profile_information=False)
    # The web client keeps tokens in memory and refuses one that never expires.
    document["refreshable_access_token_lifetime"] = "5m"
    document["refresh_token_lifetime"] = "24h"
    document["forget_rooms_on_leave"] = True
    document["enable_authenticated_media"] = True
    document["encryption_enabled_by_default_for_room_type"] = "off"
    document["require_auth_for_profile_requests"] = True

    # The split topology publishes the client API on its own origin; the web client, where the
    # login token returns, keeps its own callback. A return to single drops the Matrix URL.
    split_baseurl = f"https://matrix.{server}/"
    if split:
        document["public_baseurl"] = split_baseurl
    elif document.get("public_baseurl") == split_baseurl:
        del document["public_baseurl"]

    if community and any(provider.get("idp_id") != "community" for provider in document.get("oidc_providers", [])):
        raise ValueError("Community Synapse requires one canonical identity provider")
    if issuer is not None:
        idp_id = "community" if community else "kodera"
        if any(provider.get("idp_id") != idp_id for provider in document.get("oidc_providers", [])):
            raise ValueError("Synapse sign-in refuses to replace an unrelated identity provider")
        document["public_baseurl"] = split_baseurl if split else f"https://{server}/"
        document["oidc_providers"] = [{
            "idp_id": idp_id, "idp_name": "Kodera Community" if community else "Kodera",
            "issuer": issuer, "client_id": "synapse",
            "client_secret": environment["KODERA_SYNAPSE_OIDC_CLIENT_SECRET"],
            "scopes": ["openid", "profile", "email"], "pkce_method": "always",
            "allow_existing_users": False, "backchannel_logout_enabled": True,
            "user_mapping_provider": {"config": {
                "subject_template": "{{ user.sub }}", "localpart_template": "{{ user.sub }}",
                # registrationEmailAsUsername makes preferred_username the member's e-mail address,
                # so the initial display name is the given name only, never a surname or an address.
                "display_name_template": "{{ user.given_name }}",
                "confirm_localpart": False,
            }},
        }]
    if issuer is None:
        document.pop("oidc_providers", None)
    # Synapse matches prefixes. Rewrite existing grants too, so disabling the app
    # origin revokes it on a persistent volume, even if OIDC is also deconfigured.
    if issuer or "client_whitelist" in document["sso"]:
        callbacks = [f"https://{server}/espace/callback?"]
        if app_origin:
            callbacks.append(app_origin + "/espace/callback?")
        # Both native apps append state to this exact custom-scheme callback.
        # This skips Synapse confirmation. Android's custom scheme is not
        # owner-verified; residual interception risk lasts until SRV-ADR-0027 lands:
        # apps/server/docs/adr/0027-matrix-session-exchange-for-native-clients.md.
        # Include the query delimiter: a prefix grant without it also admits
        # look-alike paths such as /oauth2redirect-other.
        callbacks.append("io.kodera.app:/oauth2redirect?")
        document["sso"]["client_whitelist"] = callbacks
    return document


if __name__ == "__main__":
    import yaml

    if version("kodera-synapse-policy") != "0.1.8":
        raise RuntimeError("Community requires room-policy version 0.1.8")
    if not os.environ.get("PGPASSWORD") or os.environ["PGPASSWORD"].startswith("CHANGE_ME_"):
        raise RuntimeError("Synapse requires the PostgreSQL credential of its own database")
    config = Path(sys.argv[1])
    document = yaml.safe_load(config.read_text())
    refuse_unported_sqlite(document)
    # A unique mode-0600 file prevents a readable secret window or a stale symlink.
    with tempfile.NamedTemporaryFile("w", dir=config.parent, prefix=config.name + ".policy.", delete=False) as stream:
        temporary = Path(stream.name)
        try:
            stream.write(yaml.safe_dump(configure(document, os.environ), sort_keys=False))
            stream.flush()
            original = config.stat()
            temporary.chmod(0o600)
            if (temporary.stat().st_uid, temporary.stat().st_gid) != (original.st_uid, original.st_gid):
                os.chown(temporary, original.st_uid, original.st_gid)
            temporary.replace(config)
        finally:
            temporary.unlink(missing_ok=True)
