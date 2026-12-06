"""Nonsecret common HTTP defaults; each profile validates its own environment."""

import ipaddress
import os

ROOT_URLCONF = "config.urls"
KODERA_PROXIMITY_BROKER_SOCKET = os.environ.get("KODERA_PROXIMITY_BROKER_SOCKET") or None
WSGI_APPLICATION = "config.wsgi.application"
INSTALLED_APPS = ["rest_framework"]
MIDDLEWARE = [
    # First: no view, and no other middleware, reads a caller's X-Request-Id before it is
    # namespaced (core/api/edge.py, docs/specs/TRUSTED_EDGE.md).
    "core.api.edge.CallerRequestIdMiddleware",
    # Next, and outside everything that can answer: which origin may read the answer
    # (docs/specs/ABUSE_AND_ORIGIN_CONTROLS.md §3).
    "core.api.edge.ConsoleCorsMiddleware",
    # While the confidential relay is off, its routes answer 503 here: before the bucket below
    # verifies a bearer or charges a principal, and before any other middleware or view
    # (apps/e2ee/api/gate.py).
    "apps.e2ee.api.gate.ConfidentialGateMiddleware",
    # Before any view: one principal's writes per minute (§2).
    "core.api.edge.MutationRateLimitMiddleware",
    # Zero-trust C1 staff plane (/staff/v1/*): JSON-only 404s, workspace wall, and listed CORS.
    "core.staff_api.middleware.StaffPlaneMiddleware",
    "django.middleware.security.SecurityMiddleware",
    "django.middleware.common.CommonMiddleware",
    "core.api.ee_billing.EnterpriseBillingMiddleware",
    "core.api.edition.EnterpriseEditionMiddleware",
    "apps.workspaces.guest_http.GuestScopeMiddleware",
]
REST_FRAMEWORK = {
    "UNICODE_JSON": True,
    "DEFAULT_AUTHENTICATION_CLASSES": [],
    "DEFAULT_PERMISSION_CLASSES": ["rest_framework.permissions.IsAuthenticated"],
    "DEFAULT_RENDERER_CLASSES": ["rest_framework.renderers.JSONRenderer"],
    "UNAUTHENTICATED_USER": None,
}
# The operator's edge proxies whose X-Forwarded-For Core believes (core/api/edge.py). Empty: none,
# the client is the direct peer. Only the deployed API profile reads it from its environment.
KODERA_TRUSTED_EDGE: tuple[ipaddress.IPv4Network | ipaddress.IPv6Network, ...] = ()
# One principal's writes per rolling minute on the customer API (core/api/edge.py): the
# documented default here; a serving profile reads KODERA_MUTATION_RATE_PER_MINUTE. Never off.
KODERA_MUTATION_RATE_PER_MINUTE = 60
# The Console's browser origins, the only ones CORS names (core/api/edge.py) and discovery admits.
# None: no browser origin. A serving profile reads KODERA_CONSOLE_ORIGINS.
KODERA_CONSOLE_ORIGINS: str | None = None
KODERA_APP_ORIGIN: str | None = None
KODERA_COMMUNITY_ORIGIN: str | None = None
KODERA_SELF_SERVE_DISPOSABLE_DOMAINS: frozenset[str] = frozenset()
USE_TZ = True
TIME_ZONE = "UTC"
APPEND_SLASH = False
# Where an accepted legal text is read, permanently (apps/legal); each profile that serves or mails
# its URL reads it from KODERA_LEGAL_TEXT_ORIGIN. None: no URL is named.
KODERA_LEGAL_TEXT_ORIGIN: str | None = None
# Each application's default URL template, `https://{slug}.<host>`, from
# KODERA_TENANT_APP_URLS. Empty: no tenant application has a URL.
KODERA_TENANT_APP_URLS: dict[str, str] = {}
# Whether Core bills (docs/specs/QUICK_WORKSPACE.md §2). Each profile that serves, settles or runs
# jobs reads it from KODERA_BILLING_ENABLED; true, today's behaviour, everywhere else.
KODERA_BILLING_ENABLED = True
# Product edition (GOVERNANCE.md §1): open-source `community` by default; serving profiles read
# KODERA_EDITION (`community` or `enterprise`).
KODERA_EDITION = "community"
# Optional application seed for tenant-derived Enterprise compliance audit signing keys; serving
# profiles read and validate KODERA_EE_AUDIT_SIGNING_SEED (`None` when unset).
KODERA_EE_AUDIT_SIGNING_SEED: bytes | None = None
# Every record at WARNING and above, as one JSON line on stderr (core/logs.py says what a line may
# carry). Without it an uncaught exception answered 500 and wrote nothing: Django's own console
# handler logs only with DEBUG on, which no profile turns on. The handler's level is the filter, since
# `django` loggers log INFO to their parents. `django.request` logs at ERROR: a 4xx is the caller's
# error, answered to the caller, and an unmatched path is text the caller chose.
LOGGING = {
    "version": 1,
    "disable_existing_loggers": False,
    "formatters": {"json_line": {"()": "core.logs.JsonLine"}},
    "handlers": {
        "stderr": {
            "class": "logging.StreamHandler",
            "stream": "ext://sys.stderr",
            "formatter": "json_line",
            "level": "WARNING",
        }
    },
    "root": {"handlers": ["stderr"]},
    "loggers": {"django.request": {"level": "ERROR"}},
}

# Explicit opt-in; the canonical workspace is provisioned by an operator command.
KODERA_DEFAULT_COMMUNITY_ORG_SLUG = os.environ.get("KODERA_DEFAULT_COMMUNITY_ORG_SLUG", "")
KODERA_DEFAULT_COMMUNITY_ISSUER = os.environ.get("KODERA_DEFAULT_COMMUNITY_ISSUER", "")
KODERA_DEFAULT_COMMUNITY_OWNER_USER_ID = os.environ.get(
    "KODERA_DEFAULT_COMMUNITY_OWNER_USER_ID", ""
)
# Zero-trust /staff/v1/* C1 plane and mobile Universal/App Links (/.well-known/*); fail-closed (503) when unset.
KODERA_STAFF_OIDC_ISSUER: str | None = None
KODERA_STAFF_OIDC_JWKS_URL: str | None = None
KODERA_STAFF_ADMIN_HOSTS: tuple[str, ...] = ()
KODERA_STAFF_OPS_HOSTS: tuple[str, ...] = ()
KODERA_STAFF_ADMIN_ORIGINS: str | None = None
KODERA_IOS_APP_IDS: tuple[str, ...] = ()
KODERA_ANDROID_ASSETLINKS_SHA256: tuple[str, ...] = ()
# Optional explicit sign-in link URL on an allowed Console origin for Passport magic-link mails.
KODERA_PASSPORT_MAGIC_LINK: str | None = None
# Optional internal room-access endpoint verifying Matrix DM room membership for attachments.
KODERA_MEDIA_ROOM_VERIFIER_URL: str | None = None
KODERA_PUBLIC_API_ORIGIN: str | None = None
KODERA_SAML_SP_BASE_URL: str | None = None
KODERA_AI_GATEWAY_ENABLED = False
KODERA_AI_SEAL_KEY: bytes | None = None
KODERA_AI_MISTRAL_API_KEY: str | None = None
KODERA_AI_ACTOR_SUBJECTS: tuple[str, ...] = ()
KODERA_AI_CLIENT_IDS: tuple[str, ...] = ()
KODERA_CHANNEL_GOVERNANCE_ENABLED = False
KODERA_GOVERNANCE_AUTHORITY_CONFIGURED = False
KODERA_CALENDAR_SEAL_KEY: bytes | None = None
# Optional Matrix worker settings for dispatch_extension_coexistence (queued Matrix history
# imports and inbound coexistence deliveries). Each profile that runs the worker reads them from
# its environment through config.environment's validators; unset, the command refuses to run
# rather than silently draining nothing. KODERA_MATRIX_REPLAY_TRANSPORT_FACTORY holds a dotted
# Python path, resolved by the command; the command also accepts a callable assigned directly.
KODERA_SYNAPSE_URL: str | None = None
KODERA_SYNAPSE_ADMIN_TOKEN: str | None = None
KODERA_SYNAPSE_SERVER_NAME: str = ""
KODERA_MATRIX_DOMAIN_SUFFIX: str = "kodera.io"
KODERA_MATRIX_REPLAY_TRANSPORT_FACTORY: str | None = None
KODERA_LIVEKIT_ROOM_SERVICE_URL: str | None = None
KODERA_LIVEKIT_API_KEY: str | None = None
KODERA_LIVEKIT_API_SECRET: str | None = None
KODERA_LIVEKIT_ALLOW_INTERNAL_URL: bool = False
KODERA_STRIPE_EXPECTED_LIVEMODE: bool | None = None
KODERA_STRIPE_PLATFORM_ACCOUNT_ID: str | None = None

from core.db.ee_erasure import install_ee_erasure_key_sync as _install_ee_erasure_key_sync  # noqa: E402

_install_ee_erasure_key_sync()
del _install_ee_erasure_key_sync

# Keep application cleanup and migration 0016's quota fence identical.
from config.upload_limits import UPLOAD_STREAM_DRAIN_SECONDS  # noqa: E402

KODERA_MEDIA_MAX_UPLOAD_STREAM_S = UPLOAD_STREAM_DRAIN_SECONDS
if os.environ.get("KODERA_MEDIA_MAX_UPLOAD_STREAM_S", str(UPLOAD_STREAM_DRAIN_SECONDS)) != str(
    UPLOAD_STREAM_DRAIN_SECONDS
):
    raise ValueError("media upload drain window must be 300 seconds")

# Session advisory leases require direct PostgreSQL. Explicit transaction-pooler mode uses
# transaction-scoped leases on a separate connection so pooled sessions retain no lock.
_pooler = os.environ.get("KODERA_DATABASE_TRANSACTION_POOLER", "0")
if _pooler not in {"0", "1"}:
    raise ValueError("KODERA_DATABASE_TRANSACTION_POOLER must be 0 or 1")
KODERA_DATABASE_TRANSACTION_POOLER = _pooler == "1"
del _pooler

# Bounded base64 raster workspace logos; each JSON endpoint retains its own smaller limit.
DATA_UPLOAD_MAX_MEMORY_SIZE = 2830000

# Operational notifications are configured only in the command-only operator profile.
KODERA_OPS_DISCORD_WEBHOOK_URL: str | None = None
