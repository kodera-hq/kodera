"""Refuse unsafe inputs before constructing local database settings."""

import ipaddress
import json
import re
import socket
import unicodedata
from collections.abc import Mapping
from typing import TYPE_CHECKING, Any
from urllib.parse import urlsplit

if TYPE_CHECKING:
    import environ
    from django.core.exceptions import ImproperlyConfigured as ImproperlyConfigured
else:
    try:
        import environ
    except ModuleNotFoundError:  # pragma: no cover - stdlib-only media-worker preflight
        environ = None

    try:
        from django.core.exceptions import ImproperlyConfigured
    except ModuleNotFoundError:  # pragma: no cover - stdlib-only media-worker preflight

        class ImproperlyConfigured(Exception):  # noqa: N818 - matches Django's exception name
            pass


if TYPE_CHECKING:
    from services.identity.trusted_issuers import TrustedIssuer

LOCAL_HOSTS = {"localhost", "127.0.0.1", "::1", "api.localhost"}
# The one banned list of docs/dev/SETTINGS_AND_SECRETS.md §3 (ADR-0003): every API, operator and
# worker profile refuses these names at start. Core never reads a TF_ variable, so OpenTofu's whole
# prefix is refused (tokens, variables, the http backend's credentials); and so are the credentials
# of the state backends OpenTofu could use: AWS_ and SCW_ (s3), ARM_ (azurerm), GOOGLE_ (gcs),
# CONSUL_HTTP_ (consul) and PG_CONN_STR (pg).
INFRASTRUCTURE_PREFIXES = (
    "SCW_",
    "AWS_",
    "ARM_",
    "AZURE_",
    "SSH_",
    "AGE_",
    "SOPS_",
    "TF_",
    "GOOGLE_",
    "CONSUL_HTTP_",
)
# Installed CLI extension location, never read or used by this API.
NONCREDENTIAL_METADATA_NAMES = {"AZURE_EXTENSION_DIR"}
INFRASTRUCTURE_NAMES = {
    "ANSIBLE_PRIVATE_KEY_FILE",
    "KEYCLOAK_ADMIN",
    "KEYCLOAK_ADMIN_PASSWORD",
    "KEYCLOAK_CLIENT_SECRET",
    "KC_BOOTSTRAP_ADMIN_PASSWORD",
    "PG_CONN_STR",
}

# A deployed profile also refuses the names that select a credential file or a credential helper
# rather than hold one: an inherited selector keeps a readable credential within reach. Core reads
# none of them; its database credential is DATABASE_URL.
CREDENTIAL_FILE_SELECTORS = frozenset(
    {
        "KUBECONFIG",  # a cluster's credentials (kubectl, client libraries)
        "PGPASSFILE",  # libpq: a password file
        "PGSERVICEFILE",  # libpq: service definitions, passwords included
        "PGSSLKEY",  # libpq: a client certificate's private key
        "PGSSLCERT",  # libpq: the client certificate that key authenticates
        "DOCKER_CONFIG",  # the Docker CLI's directory, registry credentials included
        "DOCKER_CERT_PATH",  # the Docker daemon's client certificate and key
        "NETRC",  # machine logins and passwords (curl, requests)
        "GIT_ASKPASS",  # a program that answers Git's credential prompts
        "SSH_ASKPASS",  # the same for SSH (SSH_ is refused already)
        "GNUPGHOME",  # a GnuPG home, private keys included
        "CLOUDSDK_CONFIG",  # the Google Cloud SDK's directory, credentials included
        "KODERA_FCM_SERVICE_ACCOUNT_FILE",  # push-worker-only FCM service account file path
    }
)
# PGSSLROOTCERT is left out: it names whom libpq trusts, not a credential.

# A deployed profile also refuses any environment name shaped like a credential that no list above
# names (a vault token, a DNS provider's API token, a forge token): the lists cannot enumerate every
# provider, the shape can. Admitted are only the secrets SETTINGS_AND_SECRETS.md §2 lets a Core
# process hold, each read by name, and the base image's public signing-key fingerprint.
# KEY counts as a word (`_KEY`, `KEYS_`, `APIKEY`), not a substring: KEYCLOAK_* names an origin.
SECRET_SHAPED_NAME = re.compile(
    r"(?:^|_)(?:API)?KEYS?(?:_|$)|APIKEY|SECRET|PASSW(?:OR)?D|TOKEN|CREDENTIAL|PRIVATE"
    r"|(?:^|_)PAT(?:_|$)"
)
ADMITTED_SECRET_NAMES = frozenset(
    {
        "DJANGO_SECRET_KEY",  # the application signing key
        "KODERA_COLLAB_TICKET_KEY",  # collaboration ticket and transform HMAC key
        "KODERA_NOTIFICATION_SEAL_KEY",  # sealed per-device application data
        "KODERA_AI_SEAL_KEY",  # optional HKDF master key sealing BYOM AI configs
        "KODERA_AI_MISTRAL_API_KEY",  # optional EU-sovereign Mistral API key
        "KODERA_CALENDAR_SEAL_KEY",  # optional HKDF master key sealing CalDAV source credentials
        "KODERA_PUSH_VAPID_PUBLIC_KEY",  # public P-256 discovery point
        "KODERA_PUSH_GATEWAY_TOKEN",  # bearer shared secret authenticating Synapse to the Matrix push gateway
        "KODERA_CONTACT_SEAL_KEY",  # application secrets
        "KODERA_OUTBOX_SEAL_KEY",
        "KODERA_EE_INTERNAL_TOKEN",
        "KODERA_MEMBERSHIP_CURSOR_KEY",
        "KODERA_DISCOVERY_HMAC_KEY",
        "KODERA_EE_AUDIT_SIGNING_SEED",  # application audit-export signing seed
        "KODERA_STRIPE_SECRET_KEY",  # a restricted key, apps/billing/configuration.py
        "KODERA_STRIPE_WEBHOOK_SECRET",
        "KODERA_QONTO_PA_TOKEN",  # enterprise e-invoicing application token, read outside settings
        "KODERA_MAIL_SMTP_PASSWORD",  # transactional mail, the operator's sender
        "KODERA_SYNAPSE_ADMIN_TOKEN",  # optional Matrix worker homeserver admin access token
        "KODERA_LIVEKIT_API_KEY",  # optional LiveKit RoomService API key for authoritative call rosters
        "KODERA_LIVEKIT_API_SECRET",  # optional LiveKit RoomService API secret
        "KODERA_REALM_WORKER_SECRET_DIR",  # a path to per-realm secrets, never a secret
        "GPG_KEY",  # python image: the fingerprint of CPython's release signing key
    }
)

# Credential selectors admitted strictly by the isolated `dispatch_push` worker profile
# (`config.settings.deploy_push_worker`) and NEVER by the customer-facing API profile (`deploy`).
PUSH_WORKER_SECRET_NAMES = frozenset(
    {
        "KODERA_APNS_KEY_FILE",
        "KODERA_APNS_KEY_ID",
        "KODERA_APNS_TEAM_ID",
        "KODERA_APNS_BUNDLE_ID",
        "KODERA_FCM_PROJECT_ID",
        "KODERA_FCM_SERVICE_ACCOUNT_FILE",
    }
)


def unadmitted_secret_names(environment: Mapping[str, str]) -> list[str]:
    """The environment names a deployed profile refuses beyond the banned list: the known
    credential-file selectors, and names shaped like a credential that are not admitted. It
    refuses the known credential names and shapes; it does not claim to exclude every credential.
    Names only, never a value."""
    return sorted(
        name
        for name in environment
        if name in CREDENTIAL_FILE_SELECTORS
        or (SECRET_SHAPED_NAME.search(name.upper()) and name not in ADMITTED_SECRET_NAMES)
    )


CONSOLE_CLIENT_ID = re.compile(r"[A-Za-z0-9._:-]{1,128}\Z")


def console_client_id(environment: Mapping[str, str]) -> str | None:
    """The exact Console OAuth client identifier, with no fallback or normalization."""
    name = "KODERA_CONSOLE_CLIENT_ID"
    if name not in environment:
        return None
    value = environment[name]
    if CONSOLE_CLIENT_ID.fullmatch(value) is None:
        raise ImproperlyConfigured(
            "KODERA_CONSOLE_CLIENT_ID must be 1 to 128 ASCII letters, digits, dot, underscore, colon or hyphen"
        )
    return value


ALLOWED_OIDC_CLIENT_IDS_DEFAULT = "console,kodera-ios,kodera-android,kodera-desktop"


def allowed_oidc_client_ids(
    environment: Mapping[str, str], *, local_profile: bool = False
) -> tuple[str, ...]:
    """The OAuth clients whose tokens the customer lane admits, as the `azp` claim: the
    comma-separated KODERA_ALLOWED_OIDC_CLIENT_IDS (unset: the web console and the three native
    apps, ALLOWED_OIDC_CLIENT_IDS_DEFAULT), with KODERA_CONSOLE_CLIENT_ID added when it is set.
    Each entry is an exact client identifier, no normalization. A list that resolves to no client
    would refuse every customer token, so it stops the process unless the profile is a local one
    (`local_profile`, True only in the profiles of LOOPBACK_PROFILES). No value is reflected into
    a refusal."""
    raw = environment.get("KODERA_ALLOWED_OIDC_CLIENT_IDS", ALLOWED_OIDC_CLIENT_IDS_DEFAULT)
    clients = [entry.strip() for entry in raw.split(",") if entry.strip()]
    if any(CONSOLE_CLIENT_ID.fullmatch(client) is None for client in clients):
        raise ImproperlyConfigured(
            "KODERA_ALLOWED_OIDC_CLIENT_IDS is a comma-separated list of client identifiers, each "
            "1 to 128 ASCII letters, digits, dot, underscore, colon or hyphen"
        )
    console = console_client_id(environment)
    if console is not None:
        clients.append(console)
    if not clients and not local_profile:
        raise ImproperlyConfigured(
            "KODERA_ALLOWED_OIDC_CLIENT_IDS names no client, so every customer token would be "
            "refused; only a local profile may run with none"
        )
    return tuple(dict.fromkeys(clients))


def local_database(environment: Mapping[str, str]) -> dict[str, Any]:
    """Local/test only: known credentials fail even when declared empty."""
    refused = sorted(
        key if re.fullmatch(r"[A-Z][A-Z0-9_]{0,127}", key) else "<nonconventional name>"
        for key in environment
        if key not in NONCREDENTIAL_METADATA_NAMES
        and (key.startswith(INFRASTRUCTURE_PREFIXES) or key in INFRASTRUCTURE_NAMES)
    )
    if refused:
        raise ImproperlyConfigured(
            "API refuses infrastructure configuration: " + ", ".join(refused)
        )
    if environment.get("DJANGO_DEBUG", "0").lower() not in {"0", "false"}:
        raise ImproperlyConfigured("Unsafe local configuration: debug must be disabled")
    hosts = environment.get("DJANGO_ALLOWED_HOSTS", "localhost,127.0.0.1").split(",")
    if not hosts or any(host not in LOCAL_HOSTS for host in hosts):
        raise ImproperlyConfigured("Unsafe local configuration: only local hosts are allowed")
    url = environment.get("DATABASE_URL", "postgres://kodera:kodera@localhost:5432/kodera_server")
    try:
        parsed = urlsplit(url)
        if (
            parsed.scheme not in {"postgres", "postgresql"}
            or parsed.hostname not in {"localhost", "127.0.0.1", "::1", "db"}
            or not parsed.username
            or not parsed.password
            or parsed.path != "/kodera_server"
            or parsed.query
            or parsed.fragment
            or not 0 < (5432 if parsed.port is None else parsed.port) <= 65535
        ):
            raise ValueError("unsupported local database")
        database = environ.Env.db_url_config(url)
    except ValueError:
        raise ImproperlyConfigured(
            "Unsafe local configuration: local PostgreSQL is required"
        ) from None
    database["CONN_MAX_AGE"] = 0
    database["OPTIONS"] = {"connect_timeout": 2, "options": "-c statement_timeout=2000"}
    return database


LEGAL_TEXT_HOST = re.compile(r"(?=.{1,253}\Z)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}\Z")


def legal_text_origin(environment: Mapping[str, str]) -> str | None:
    """The public origin Core's legal texts are read at, from KODERA_LEGAL_TEXT_ORIGIN.

    The permanent URL of an accepted text is this origin and the text's route
    (`getLegalDocumentText`), so it ends up in order confirmations: `https`, an ASCII DNS name
    (no IP literal), an optional port, nothing else. Unset or empty, no URL is given; anything
    else stops the process."""
    return _https_origin(environment, "KODERA_LEGAL_TEXT_ORIGIN")


def community_origin(environment: Mapping[str, str]) -> str | None:
    """Optional public Community web origin; unset deployments use the app origin."""
    return _https_origin(environment, "KODERA_COMMUNITY_ORIGIN")


def app_origin(environment: Mapping[str, str]) -> str | None:
    """Canonical browser origin for shared-realm customer workspaces in split deployments."""
    from services.identity.discovery_input import allowed_origins

    origin = _https_origin(environment, "KODERA_APP_ORIGIN")
    raw = environment.get("KODERA_CONSOLE_ORIGINS", "").strip()
    if not raw:
        return origin
    origins = allowed_origins(
        raw, loopback_http=environment.get("DJANGO_SETTINGS_MODULE") == "config.settings.e2e"
    )
    if origin:
        if not origins or origin not in origins:
            raise ImproperlyConfigured("KODERA_APP_ORIGIN must be listed in KODERA_CONSOLE_ORIGINS")
        return origin
    if origins and len(origins) > 1:
        raise ImproperlyConfigured("Multiple console origins require KODERA_APP_ORIGIN")
    return next(iter(origins)) if origins else None


def self_serve_disposable_domains(environment: Mapping[str, str]) -> frozenset[str]:
    """Additional disposable email domains, including their subdomains; comma separated."""
    domains = set()
    for field in environment.get("KODERA_SELF_SERVE_DISPOSABLE_DOMAINS", "").split(","):
        if not (domain := field.strip().rstrip(".")):
            continue
        try:
            domain = domain.encode("idna").decode("ascii").lower()
        except UnicodeError:
            raise ImproperlyConfigured("Invalid KODERA_SELF_SERVE_DISPOSABLE_DOMAINS") from None
        if not LEGAL_TEXT_HOST.fullmatch(domain):
            raise ImproperlyConfigured("Invalid KODERA_SELF_SERVE_DISPOSABLE_DOMAINS")
        domains.add(domain)
    return frozenset(domains)


def _https_origin(environment: Mapping[str, str], name: str) -> str | None:
    value = environment.get(name, "").strip()
    if not value:
        return None
    refused = ImproperlyConfigured(
        f"{name} is https://<dns name>[:port], with no path, query or user"
    )
    try:
        parsed = urlsplit(value)
        port = parsed.port
    except ValueError:
        raise refused from None
    host = parsed.hostname or ""
    if (
        parsed.scheme != "https"
        or parsed.netloc.lower() != (host if port is None else f"{host}:{port}")
        or not LEGAL_TEXT_HOST.match(host)
        or (port is not None and not 1 <= port <= 65535)
        or parsed.path not in ("", "/")
        or parsed.query
        or parsed.fragment
    ):
        raise refused
    return f"https://{host}" + ("" if port is None else f":{port}")


def intake_admitted(environment: Mapping[str, str]) -> bool:
    """Whether this database admits the staff intake, from KODERA_INTAKE_ADMITTED.

    docs/specs/FIRST_OWNER_BOOTSTRAP.md §3.8: no organisation row on a live database before that
    database's ADR-0015 cutover is declared final. Unset, empty or `0`, the intake is refused; `1`
    admits it, and is set only by whoever declared the cutover final (or on a disposable database).
    Anything else is refused at start."""
    value = environment.get("KODERA_INTAKE_ADMITTED", "")
    if value in {"", "0"}:
        return False
    if value == "1":
        return True
    raise ImproperlyConfigured("KODERA_INTAKE_ADMITTED must be 1, 0 or unset")


def billing_enabled(environment: Mapping[str, str]) -> bool:
    """Whether Core bills, from KODERA_BILLING_ENABLED (docs/specs/QUICK_WORKSPACE.md §2).

    Unset or empty is `true`, today's behaviour, so a deployment stops billing only when someone
    sets `false`. With `false`, nothing that charges runs (placeOrder, createPaymentLink,
    settle_complimentary_order) and an owner creates a workspace in one step (createTenant).
    Anything other than `true`, `false` or empty is refused at start."""
    value = environment.get("KODERA_BILLING_ENABLED", "")
    if value in {"", "true"}:
        return True
    if value == "false":
        return False
    raise ImproperlyConfigured("KODERA_BILLING_ENABLED must be true, false or unset")


EDITIONS = frozenset({"community", "enterprise"})


def edition(environment: Mapping[str, str]) -> str:
    """Which product edition serves HTTP, from KODERA_EDITION (GOVERNANCE.md §1).

    Unset or empty is `community`, the open-source default. Setting `enterprise` activates the
    clean-room `/api/v1/ee/*` dispatcher when the `ee/` package is installed. Anything else is
    refused at start without reflecting the caller's value."""
    value = environment.get("KODERA_EDITION", "").strip()
    if value == "":
        return "community"
    if value in EDITIONS:
        return value
    raise ImproperlyConfigured("KODERA_EDITION must be community, enterprise or unset")


def ee_audit_signing_seed(environment: Mapping[str, str]) -> bytes | None:
    """Application seed for tenant-derived Enterprise audit-export signing keys, from
    KODERA_EE_AUDIT_SIGNING_SEED.

    Unset or empty returns `None` (audit exports derive tenant keys from `SECRET_KEY` and record
    each verification public key in `ee_audit_signing_key`). When set, must be 32 to 512 printable
    non-whitespace ASCII characters with at least 8 distinct characters, and never a PEM private
    key block. Malformed values stop the process without reflecting the secret."""
    raw = environment.get("KODERA_EE_AUDIT_SIGNING_SEED", "")
    if raw == "":
        return None
    if (
        not 32 <= len(raw) <= 512
        or any(not (0x21 <= ord(ch) <= 0x7E) for ch in raw)
        or len(set(raw)) < 8
        or "PRIVATE" in raw.upper()
    ):
        raise ImproperlyConfigured(
            "KODERA_EE_AUDIT_SIGNING_SEED must be 32 to 512 printable non-whitespace ASCII "
            "characters with sufficient entropy, or unset"
        )
    return raw.encode("ascii")


def ai_mistral_api_key(environment: Mapping[str, str]) -> str | None:
    """Optional EU-sovereign Mistral API key for managed AI requests, from
    KODERA_AI_MISTRAL_API_KEY.

    Unset or empty returns `None`. When set, must be 1 to 512 printable non-whitespace ASCII
    characters and never a PEM private key, Stripe full secret key or Scaleway access key."""
    raw = environment.get("KODERA_AI_MISTRAL_API_KEY", "")
    if raw == "":
        return None
    upper = raw.upper()
    if (
        not 1 <= len(raw) <= 512
        or any(not (0x21 <= ord(ch) <= 0x7E) for ch in raw)
        or "PRIVATE" in upper
        or raw.startswith(("sk_live_", "sk_test_"))
        or re.search(r"\bSCW[A-Z0-9]{17}\b", raw) is not None
    ):
        raise ImproperlyConfigured(
            "KODERA_AI_MISTRAL_API_KEY must be 1 to 512 printable non-whitespace ASCII "
            "characters, or unset"
        )
    return raw


def _normalized_comma_tokens(environment: Mapping[str, str], name: str) -> tuple[str, ...]:
    raw = environment.get(name, "")
    if not raw:
        return ()
    items = [entry.strip().lower() for entry in raw.split(",") if entry.strip()]
    if any(
        len(entry) > 255 or any(ord(ch) <= 32 or ord(ch) == 127 for ch in entry) for entry in items
    ):
        raise ImproperlyConfigured(f"{name} entries must be 1 to 255 printable ASCII characters")
    return tuple(dict.fromkeys(items))


def ai_actor_subjects(environment: Mapping[str, str]) -> tuple[str, ...]:
    """Lowercase-normalized OIDC subject identifiers treated as AI/service actors."""
    return _normalized_comma_tokens(environment, "KODERA_AI_ACTOR_SUBJECTS")


def ai_client_ids(environment: Mapping[str, str]) -> tuple[str, ...]:
    """Lowercase-normalized OAuth client (`azp`) identifiers treated as AI/service actors."""
    return _normalized_comma_tokens(environment, "KODERA_AI_CLIENT_IDS")


def synapse_url(environment: Mapping[str, str]) -> str | None:
    """The internal Matrix homeserver's base URL for the coexistence replay worker, from
    KODERA_SYNAPSE_URL.

    Unset or empty returns `None`. When set, must be one `http` or `https` URL of a host with an
    optional port and nothing else: no userinfo, path, query or fragment. Anything else stops the
    process without reflecting the value."""
    value = environment.get("KODERA_SYNAPSE_URL", "").strip()
    if not value:
        return None
    refused = ImproperlyConfigured(
        "KODERA_SYNAPSE_URL must be http(s)://<host>[:port], with no path, query, fragment or user"
    )
    if len(value) > 2048 or any(ord(ch) <= 32 or ord(ch) == 127 for ch in value):
        raise refused
    try:
        parsed = urlsplit(value)
        port = parsed.port
    except ValueError:
        raise refused from None
    if (
        parsed.scheme not in {"http", "https"}
        or not parsed.hostname
        or parsed.username is not None
        or parsed.password is not None
        or parsed.path not in ("", "/")
        or parsed.query
        or parsed.fragment
        or (port is not None and not 1 <= port <= 65535)
        or "\\" in parsed.netloc
    ):
        raise refused
    return value


def synapse_admin_token(environment: Mapping[str, str]) -> str | None:
    """Optional Matrix homeserver admin access token for the coexistence replay worker, from
    KODERA_SYNAPSE_ADMIN_TOKEN.

    Unset or empty returns `None`. When set, must be 1 to 512 printable non-whitespace ASCII
    characters and never a PEM private key, Stripe full secret key or Scaleway access key."""
    raw = environment.get("KODERA_SYNAPSE_ADMIN_TOKEN", "")
    if raw == "":
        return None
    upper = raw.upper()
    if (
        not 1 <= len(raw) <= 512
        or any(not (0x21 <= ord(ch) <= 0x7E) for ch in raw)
        or "PRIVATE" in upper
        or raw.startswith(("sk_live_", "sk_test_"))
        or re.search(r"\bSCW[A-Z0-9]{17}\b", raw) is not None
    ):
        raise ImproperlyConfigured(
            "KODERA_SYNAPSE_ADMIN_TOKEN must be 1 to 512 printable non-whitespace ASCII "
            "characters, or unset"
        )
    return raw


MATRIX_SERVER_NAME = re.compile(
    r"(?=.{1,255}\Z)[a-z0-9](?:[a-z0-9.-]{0,253}[a-z0-9])?(?::[1-9][0-9]{0,4})?\Z"
)


def synapse_server_name(environment: Mapping[str, str]) -> str:
    """The Matrix homeserver's `server_name`, from KODERA_SYNAPSE_SERVER_NAME.

    Unset or empty returns `""`: the worker then sends with the token's own server name. When set,
    must be a lowercase host name or address with an optional port; anything else stops the
    process without reflecting the value."""
    value = environment.get("KODERA_SYNAPSE_SERVER_NAME", "").strip().lower()
    if not value:
        return ""
    if MATRIX_SERVER_NAME.fullmatch(value) is None:
        raise ImproperlyConfigured(
            "KODERA_SYNAPSE_SERVER_NAME must be a lowercase host name or address with an "
            "optional port"
        )
    return value


MATRIX_DOMAIN_SUFFIX = re.compile(
    r"(?=.{1,253}\Z)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+\Z"
)


def matrix_domain_suffix(environment: Mapping[str, str]) -> str:
    """The base DNS domain suffix under which tenant Matrix homeservers are named (`{slug}.<suffix>`).

    Reads `KODERA_MATRIX_DOMAIN_SUFFIX` or `KODERA_MATRIX_DOMAIN`; unset or empty defaults to
    `"kodera.io"`. Malformed values stop startup without reflecting the supplied string."""
    raw = environment.get("KODERA_MATRIX_DOMAIN_SUFFIX", "").strip().lower()
    if not raw:
        raw = environment.get("KODERA_MATRIX_DOMAIN", "").strip().lower()
    if not raw:
        return "kodera.io"
    clean = raw.lstrip(".")
    if not clean or MATRIX_DOMAIN_SUFFIX.fullmatch(clean) is None:
        raise ImproperlyConfigured(
            "KODERA_MATRIX_DOMAIN_SUFFIX must be a valid lowercase multi-label DNS domain"
        )
    return clean


DOTTED_PYTHON_PATH = re.compile(r"[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)+\Z")


def matrix_replay_transport_factory(environment: Mapping[str, str]) -> str | None:
    """Optional dotted Python path of the callable the coexistence worker builds its Matrix replay
    transport with, from KODERA_MATRIX_REPLAY_TRANSPORT_FACTORY.

    Unset or empty returns `None`: the worker builds the default homeserver transport from
    KODERA_SYNAPSE_URL and KODERA_SYNAPSE_ADMIN_TOKEN. When set, must be one dotted path
    (`package.module.attribute`); anything else stops the process."""
    value = environment.get("KODERA_MATRIX_REPLAY_TRANSPORT_FACTORY", "").strip()
    if not value:
        return None
    if len(value) > 255 or DOTTED_PYTHON_PATH.fullmatch(value) is None:
        raise ImproperlyConfigured(
            "KODERA_MATRIX_REPLAY_TRANSPORT_FACTORY must be one dotted Python path, or unset"
        )
    return value


def livekit_room_service_config(
    environment: Mapping[str, str],
) -> tuple[str | None, str | None, str | None]:
    """Optional LiveKit RoomService endpoint and HS256 API credentials for authoritative live call
    caption roster verification (`KODERA_LIVEKIT_ROOM_SERVICE_URL`, `KODERA_LIVEKIT_API_KEY`,
    `KODERA_LIVEKIT_API_SECRET`).

    All three must be unset/empty together, or all three must be valid together."""
    raw_url = environment.get("KODERA_LIVEKIT_ROOM_SERVICE_URL", "").strip()
    raw_key = environment.get("KODERA_LIVEKIT_API_KEY", "")
    raw_secret = environment.get("KODERA_LIVEKIT_API_SECRET", "")
    if not raw_url and not raw_key and not raw_secret:
        return None, None, None
    if not raw_url or not raw_key or not raw_secret:
        raise ImproperlyConfigured(
            "KODERA_LIVEKIT_ROOM_SERVICE_URL, KODERA_LIVEKIT_API_KEY and "
            "KODERA_LIVEKIT_API_SECRET must be configured together, or all left unset"
        )
    refused_url = ImproperlyConfigured(
        "KODERA_LIVEKIT_ROOM_SERVICE_URL must be http(s)://<host>[:port], with no path, query, "
        "fragment or user"
    )
    if len(raw_url) > 2048 or any(ord(ch) <= 32 or ord(ch) == 127 for ch in raw_url):
        raise refused_url
    try:
        parsed = urlsplit(raw_url)
        port = parsed.port
    except ValueError:
        raise refused_url from None
    if (
        parsed.scheme not in {"http", "https"}
        or not parsed.hostname
        or parsed.username is not None
        or parsed.password is not None
        or parsed.path not in ("", "/")
        or parsed.query
        or parsed.fragment
        or (port is not None and not 1 <= port <= 65535)
        or "\\" in parsed.netloc
    ):
        raise refused_url
    for label, val, min_len, max_len in (
        ("KODERA_LIVEKIT_API_KEY", raw_key, 1, 128),
        ("KODERA_LIVEKIT_API_SECRET", raw_secret, 16, 512),
    ):
        upper = val.upper()
        if (
            not min_len <= len(val) <= max_len
            or any(not (0x21 <= ord(ch) <= 0x7E) for ch in val)
            or "PRIVATE" in upper
            or val.startswith(("sk_live_", "sk_test_"))
            or re.search(r"\bSCW[A-Z0-9]{17}\b", val) is not None
        ):
            raise ImproperlyConfigured(
                f"{label} must be {min_len} to {max_len} printable non-whitespace ASCII characters"
            )
    return raw_url.rstrip("/"), raw_key, raw_secret


STAFF_REALM_SUFFIX = "/realms/kodera-staff"


# The settings modules that may trust a plain-http or loopback issuer, selected by
# DJANGO_SETTINGS_MODULE: the isolated test profile and the local end-to-end stack's API and
# operator commands (dev/e2e/compose.yaml). Every other profile, the deployable customer_http and
# job_queue among them, refuses one at start. The base profiles read the permission while they are
# imported, before a profile built on them could set it, so it is the selected module that decides.
LOOPBACK_PROFILES = frozenset(
    {"config.settings.test", "config.settings.e2e", "config.settings.e2e_operator"}
)


def loopback_profile(environment: Mapping[str, str]) -> bool:
    """Whether the selected settings module is one of LOOPBACK_PROFILES."""
    return environment.get("DJANGO_SETTINGS_MODULE") in LOOPBACK_PROFILES


# Names a resolver maps to the machine itself, besides `localhost` and the names under it.
LOOPBACK_NAMES = frozenset({"localhost.localdomain", "ip6-localhost", "ip6-loopback"})


def _ipv4(host: str) -> ipaddress.IPv4Address | None:
    """The IPv4 address a resolver reads `host` as, shorthand included: `127.1`, `2130706433`,
    `0x7f000001`, `0177.0.0.1` and `0` are all addresses to `inet_aton`, and to a resolver."""
    try:
        return ipaddress.IPv4Address(socket.inet_aton(host))
    except (OSError, ValueError, UnicodeError):
        return None


def is_loopback_host(hostname: str) -> bool:
    """A host that names the machine the process runs on, wherever that is: `localhost`, a name
    under `.localhost`, a resolver's other names for it, or a loopback or unspecified address in
    any spelling a resolver accepts — IPv4 shorthand, an IPv4-mapped or IPv4-compatible IPv6
    address, or compatibility characters such as full-width digits and letters (NFKC)."""
    host = unicodedata.normalize("NFKC", hostname).lower().rstrip(".")
    if host == "localhost" or host.endswith(".localhost") or host in LOOPBACK_NAMES:
        return True
    address: ipaddress.IPv4Address | ipaddress.IPv6Address | None
    try:
        address = ipaddress.ip_address(host)
    except ValueError:
        address = _ipv4(host)
    if address is None:
        return False
    if isinstance(address, ipaddress.IPv6Address):
        if address.ipv4_mapped is not None:
            address = address.ipv4_mapped
        elif address.packed[:12] == bytes(12) and int(address) > 1:
            # IPv4-compatible (deprecated, RFC 4291 §2.5.5.1): ::127.0.0.1 carries 127.0.0.1.
            address = ipaddress.IPv4Address(address.packed[12:])
    return address.is_loopback or address.is_unspecified


def _deployable_issuer(issuer: str) -> bool:
    """An `https` issuer whose host is not the machine itself."""
    try:
        parsed = urlsplit(issuer)
        hostname = parsed.hostname
    except ValueError:
        return False
    return parsed.scheme == "https" and bool(hostname) and not is_loopback_host(hostname or "")


def auth_trust(
    environment: Mapping[str, str], *, loopback_issuers: bool = False
) -> "tuple[TrustedIssuer, ...]":
    """KODERA_AUTH_TRUST, parsed once at start. Every issuer must be an `https` URL of a host
    that is not the machine itself: a plain-`http` or loopback issuer is refused at start, unless
    the profile admits loopback issuers (`KODERA_LOOPBACK_ISSUERS`, True only in the profiles of
    LOOPBACK_PROFILES). The local fixtures' keys are derived from public labels, so a
    deployed trust that admitted one of their issuers would admit tokens anyone can sign.
    Every customer-lane issuer admits only the clients of `allowed_oidc_client_ids` as `azp`."""
    # Imported here: config.settings.dev imports this module and installs no identity code.
    from services.identity.trusted_issuers import load_trust

    trusted = load_trust(
        environment.get("KODERA_AUTH_TRUST"),
        allowed_azp=allowed_oidc_client_ids(environment, local_profile=loopback_issuers),
    )
    if not loopback_issuers and not all(
        _deployable_issuer(entry.snapshot.issuer) for entry in trusted
    ):
        raise ImproperlyConfigured(
            "KODERA_AUTH_TRUST admits a plain-http or loopback issuer, "
            "which only a local profile may trust"
        )
    return trusted


def staff_issuer(environment: Mapping[str, str], *, loopback_issuers: bool = False) -> str | None:
    """The one staff issuer, from KODERA_STAFF_ISSUER: an issuer of the staff realm `kodera-staff`,
    admitted on the `staff` lane of KODERA_AUTH_TRUST (docs/specs/STAFF_IDENTITY.md §1). Absent or
    empty, there is none and no staff identity can be granted a role or resolved. Anything else is
    refused at start. A plain-`http` or loopback issuer is refused too, unless the profile admits
    loopback issuers, and then `http` is admitted on a loopback host only (`auth_trust`)."""
    value = environment.get("KODERA_STAFF_ISSUER", "")
    if value == "":
        return None
    parsed = urlsplit(value)
    if (
        len(value) > 2048
        or parsed.scheme not in {"https", "http"}
        or not parsed.hostname
        or parsed.query
        or parsed.fragment
        or not parsed.path.endswith(STAFF_REALM_SUFFIX)
        or (parsed.scheme == "http" and parsed.hostname not in LOCAL_HOSTS)
    ):
        raise ImproperlyConfigured(
            "KODERA_STAFF_ISSUER must be one issuer URL of the staff realm `kodera-staff`"
        )
    if not loopback_issuers and not _deployable_issuer(value):
        raise ImproperlyConfigured(
            "KODERA_STAFF_ISSUER is a plain-http or loopback issuer, "
            "which only a local profile may trust"
        )
    trusted = auth_trust(environment, loopback_issuers=loopback_issuers)
    if not any(entry.lane == "staff" and entry.snapshot.issuer == value for entry in trusted):
        raise ImproperlyConfigured(
            "KODERA_STAFF_ISSUER is not on the staff lane of KODERA_AUTH_TRUST"
        )
    return value


TENANT_APP_CODES = frozenset({"visio", "docs", "drive", "messaging", "grist"})
# The template's host: `{slug}` once, as a whole label or its prefix, then ASCII DNS labels.
TENANT_APP_HOST = re.compile(
    r"(?=.{1,253}\Z)\{slug\}(?:-[a-z0-9-]{0,40}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+\Z"
)


def tenant_app_urls(environment: Mapping[str, str]) -> dict[str, str]:
    """Each application's default URL template, from KODERA_TENANT_APP_URLS: a JSON object of
    app code to `https://{slug}.<dns name>`, where `{slug}` is the tenant's slug (the contract's
    `Tenant.default_urls`). Unset or empty, no tenant has a URL; anything malformed stops the
    process."""
    value = environment.get("KODERA_TENANT_APP_URLS", "").strip()
    if not value:
        return {}
    refused = ImproperlyConfigured(
        "KODERA_TENANT_APP_URLS is a JSON object of app code to https://{slug}.<dns name>"
    )
    try:
        parsed = json.loads(value)
    except ValueError:
        raise refused from None
    if not isinstance(parsed, dict):
        raise refused
    urls: dict[str, str] = {}
    for code, template in parsed.items():
        if code not in TENANT_APP_CODES or not isinstance(template, str):
            raise refused
        if not template.startswith("https://"):
            raise refused
        if not TENANT_APP_HOST.match(template.removeprefix("https://")):
            raise refused
        urls[code] = template
    return urls


TRUSTED_EDGE_MAX = 8


def trusted_edge(
    environment: Mapping[str, str],
) -> tuple[ipaddress.IPv4Network | ipaddress.IPv6Network, ...]:
    """The operator's edge proxies whose `X-Forwarded-For` Core believes, from
    KODERA_TRUSTED_EDGE_ADDRESSES (docs/specs/TRUSTED_EDGE.md): a comma-separated list of at most
    8 addresses or networks, each no wider than an IPv4 /24 or an IPv6 /120, with no host bits set:
    an edge is one or a few proxies, never a whole container network.
    Unset or empty, no edge is trusted and the client is the direct peer; anything else stops the
    process. No value is reflected into the refusal."""
    value = environment.get("KODERA_TRUSTED_EDGE_ADDRESSES", "").strip()
    if not value:
        return ()
    refused = ImproperlyConfigured(
        "KODERA_TRUSTED_EDGE_ADDRESSES is at most 8 comma-separated addresses or networks, "
        "each no wider than IPv4 /24 or IPv6 /120"
    )
    entries = value.split(",")
    if len(entries) > TRUSTED_EDGE_MAX:
        raise refused
    networks: list[ipaddress.IPv4Network | ipaddress.IPv6Network] = []
    for entry in entries:
        try:
            network = ipaddress.ip_network(entry.strip(), strict=True)
        except ValueError:
            raise refused from None
        if network.prefixlen < (24 if network.version == 4 else 120):
            raise refused
        # A peer is compared as IPv4 once unmapped, so a mapped network could never match.
        if isinstance(network, ipaddress.IPv6Network) and network.network_address.ipv4_mapped:
            raise refused
        if network in networks:
            raise refused
        networks.append(network)
    return tuple(networks)


MUTATION_RATE_DEFAULT = 60
MUTATION_RATE_MAX = 6000


def mutation_rate_per_minute(environment: Mapping[str, str]) -> int:
    """How many writes one principal may send per rolling minute, from
    KODERA_MUTATION_RATE_PER_MINUTE (docs/specs/ABUSE_AND_ORIGIN_CONTROLS.md §2): a decimal
    integer from 1 to 6000. Unset or empty, the documented 60 (docs/api/CONVENTIONS.md §11).
    Nothing turns the bucket off: 0, a negative number and anything that is not a number stop the
    process. No value is reflected into the refusal."""
    value = environment.get("KODERA_MUTATION_RATE_PER_MINUTE", "").strip()
    if not value:
        return MUTATION_RATE_DEFAULT
    if re.fullmatch(r"[1-9][0-9]{0,3}", value) is None or int(value) > MUTATION_RATE_MAX:
        raise ImproperlyConfigured(
            "KODERA_MUTATION_RATE_PER_MINUTE is an integer from 1 to 6000; it cannot be disabled"
        )
    return int(value)


IOS_APP_ID = re.compile(r"[A-Z0-9]{10}\.io\.kodera\.app(?:\.[A-Za-z0-9-]+)*\Z")
IOS_APP_IDS_MAX = 16


def ios_app_ids(environment: Mapping[str, str]) -> tuple[str, ...]:
    """Validated Apple Universal Links `<TEAM_ID>.<bundle_id>` identifiers from KODERA_IOS_APP_IDS.

    Unset or empty returns `()`, causing `/.well-known/apple-app-site-association` to fail closed
    with `503` JSON; any malformed identifier stops startup without reflecting input."""
    raw = environment.get("KODERA_IOS_APP_IDS", "").strip()
    if not raw:
        return ()
    entries = [item.strip() for item in raw.split(",")]
    if (
        not entries
        or len(entries) > IOS_APP_IDS_MAX
        or any(not item or IOS_APP_ID.fullmatch(item) is None for item in entries)
    ):
        raise ImproperlyConfigured(
            "KODERA_IOS_APP_IDS must be 1 to 16 comma-separated <10-char Team ID>.io.kodera.app entries"
        )
    return tuple(dict.fromkeys(entries))


ANDROID_SHA256_FINGERPRINT = re.compile(r"(?:[0-9A-Fa-f]{2}:){31}[0-9A-Fa-f]{2}\Z")
ANDROID_FINGERPRINTS_MAX = 16


def android_assetlinks_sha256(environment: Mapping[str, str]) -> tuple[str, ...]:
    """Validated Android App Links SHA-256 cert fingerprints from KODERA_ANDROID_ASSETLINKS_SHA256.

    Unset or empty returns `()`, causing `/.well-known/assetlinks.json` to fail closed with `503`
    JSON; any malformed fingerprint stops startup without reflecting input."""
    raw = environment.get("KODERA_ANDROID_ASSETLINKS_SHA256", "").strip()
    if not raw:
        return ()
    entries = [item.strip() for item in raw.split(",")]
    if (
        not entries
        or len(entries) > ANDROID_FINGERPRINTS_MAX
        or any(not item or ANDROID_SHA256_FINGERPRINT.fullmatch(item) is None for item in entries)
    ):
        raise ImproperlyConfigured(
            "KODERA_ANDROID_ASSETLINKS_SHA256 must be 1 to 16 comma-separated colon-delimited SHA-256 fingerprints"
        )
    return tuple(dict.fromkeys(item.upper() for item in entries))


def staff_oidc_issuer(
    environment: Mapping[str, str], *, loopback_issuers: bool = False
) -> str | None:
    """The `kodera-staff` realm OIDC issuer for `/staff/v1/*`, from KODERA_STAFF_OIDC_ISSUER."""
    value = environment.get("KODERA_STAFF_OIDC_ISSUER", "").strip()
    if not value:
        return None
    parsed = urlsplit(value)
    if (
        len(value) > 2048
        or parsed.scheme not in {"https", "http"}
        or not parsed.hostname
        or parsed.username is not None
        or parsed.password is not None
        or parsed.query
        or parsed.fragment
        or not parsed.path.endswith(STAFF_REALM_SUFFIX)
        or (parsed.scheme == "http" and parsed.hostname not in LOCAL_HOSTS)
    ):
        raise ImproperlyConfigured(
            "KODERA_STAFF_OIDC_ISSUER must be one issuer URL of the staff realm `kodera-staff`"
        )
    if not loopback_issuers and not _deployable_issuer(value):
        raise ImproperlyConfigured(
            "KODERA_STAFF_OIDC_ISSUER is a plain-http or loopback issuer, "
            "which only a local profile may trust"
        )
    return value


def staff_oidc_jwks_url(
    environment: Mapping[str, str], *, loopback_issuers: bool = False
) -> str | None:
    """The JWKS endpoint URL for `/staff/v1/*`, from KODERA_STAFF_OIDC_JWKS_URL."""
    value = environment.get("KODERA_STAFF_OIDC_JWKS_URL", "").strip()
    if not value:
        return None
    parsed = urlsplit(value)
    if (
        len(value) > 2048
        or parsed.scheme not in {"https", "http"}
        or not parsed.hostname
        or parsed.username is not None
        or parsed.password is not None
        or parsed.path in {"", "/"}
        or parsed.fragment
        or (parsed.scheme == "http" and parsed.hostname not in LOCAL_HOSTS)
    ):
        raise ImproperlyConfigured(
            "KODERA_STAFF_OIDC_JWKS_URL must be an HTTPS JWKS endpoint URL with an explicit path"
        )
    if not loopback_issuers and not _deployable_issuer(value):
        raise ImproperlyConfigured(
            "KODERA_STAFF_OIDC_JWKS_URL uses a plain-http or loopback host, "
            "which only a local profile may trust"
        )
    return value


STAFF_OPS_HOST_NAME = re.compile(
    r"(?=.{1,253}\Z)(?:localhost|(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z0-9-]{2,63})"
    r"(?::[1-9][0-9]{0,4})?\Z"
)
STAFF_OPS_HOSTS_MAX = 16


def staff_ops_hosts(
    environment: Mapping[str, str], *, loopback_issuers: bool = False
) -> tuple[str, ...]:
    """Dedicated `/staff/v1/ops/*` Host allowlist, from KODERA_STAFF_OPS_HOSTS.

    Refuses public `admin.*` hostnames so split-plane `/staff/v1/ops/*` enforcement cannot be
    misconfigured onto the read/triage plane."""
    raw = environment.get("KODERA_STAFF_OPS_HOSTS", "").strip()
    if not raw:
        return ()
    entries = [item.strip().lower() for item in raw.split(",")]
    if not entries or len(entries) > STAFF_OPS_HOSTS_MAX:
        raise ImproperlyConfigured(
            "KODERA_STAFF_OPS_HOSTS must list 1 to 16 comma-separated ops hostnames"
        )
    validated: list[str] = []
    for entry in entries:
        if not entry or STAFF_OPS_HOST_NAME.fullmatch(entry) is None:
            raise ImproperlyConfigured(
                "KODERA_STAFF_OPS_HOSTS entries must be valid lowercase DNS hostnames"
            )
        host_only, sep, port_str = entry.partition(":")
        if sep and not (1 <= int(port_str) <= 65535):
            raise ImproperlyConfigured("KODERA_STAFF_OPS_HOSTS port must be between 1 and 65535")
        if host_only == "admin" or host_only.startswith("admin."):
            raise ImproperlyConfigured(
                "KODERA_STAFF_OPS_HOSTS must name dedicated ops-admin hosts, never public admin.*"
            )
        if not loopback_issuers and is_loopback_host(host_only):
            raise ImproperlyConfigured(
                "KODERA_STAFF_OPS_HOSTS names a loopback host, which only a local profile admits"
            )
        validated.append(entry)
    return tuple(dict.fromkeys(validated))


def staff_admin_hosts(
    environment: Mapping[str, str], *, loopback_issuers: bool = False
) -> tuple[str, ...]:
    """Dedicated `/staff/v1/{read,triage}/*` Host allowlist, from KODERA_STAFF_ADMIN_HOSTS
    (or KODERA_STAFF_API_HOSTS)."""
    raw = (
        environment.get("KODERA_STAFF_ADMIN_HOSTS", "").strip()
        or environment.get("KODERA_STAFF_API_HOSTS", "").strip()
    )
    if not raw:
        return ()
    entries = [item.strip().lower() for item in raw.split(",")]
    if not entries or len(entries) > STAFF_OPS_HOSTS_MAX:
        raise ImproperlyConfigured(
            "KODERA_STAFF_ADMIN_HOSTS must list 1 to 16 comma-separated staff-admin hostnames"
        )
    validated: list[str] = []
    for entry in entries:
        if not entry or STAFF_OPS_HOST_NAME.fullmatch(entry) is None:
            raise ImproperlyConfigured(
                "KODERA_STAFF_ADMIN_HOSTS entries must be valid lowercase DNS hostnames"
            )
        host_only, sep, port_str = entry.partition(":")
        if sep and not (1 <= int(port_str) <= 65535):
            raise ImproperlyConfigured("KODERA_STAFF_ADMIN_HOSTS port must be between 1 and 65535")
        if not loopback_issuers and is_loopback_host(host_only):
            raise ImproperlyConfigured(
                "KODERA_STAFF_ADMIN_HOSTS names a loopback host, which only a local profile admits"
            )
        validated.append(entry)
    return tuple(dict.fromkeys(validated))


def ops_discord_webhook_url(environment: Mapping[str, str]) -> str | None:
    """Validate the operator-only webhook without including its credential in errors."""
    value = environment.get("KODERA_OPS_DISCORD_WEBHOOK_URL", "")
    if not value:
        return None
    if (
        re.fullmatch(
            r"https://(?:discord\.com|canary\.discord\.com|ptb\.discord\.com)/api/webhooks/[0-9]{17,20}/[A-Za-z0-9_-]{20,200}",
            value,
        )
        is None
    ):
        raise ImproperlyConfigured("KODERA_OPS_DISCORD_WEBHOOK_URL must be a Discord HTTPS webhook")
    return value
