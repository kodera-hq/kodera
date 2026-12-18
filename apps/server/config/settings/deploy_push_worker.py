"""Fixed command-only deployed profile for the isolated `dispatch_push` worker.

No HTTP entrypoint, URLconf, WSGI application, middleware, or local fallbacks. Excluded from the
customer-facing API container image (ADR-0003). Admits only the worker-only APNs/FCM credential
selectors (`PUSH_WORKER_SECRET_NAMES`) while enforcing all shared deployed refusals (banned
infrastructure credentials, debug mode, fault controls, and unapproved secret shapes).
"""

import os
import secrets

from config.deploy_environment import push_worker_deployment
from config.workspace_features import notification_settings

from .base import APPEND_SLASH as APPEND_SLASH, TIME_ZONE as TIME_ZONE, USE_TZ as USE_TZ

_validated = push_worker_deployment(os.environ)
SECRET_KEY = secrets.token_urlsafe(64)
ALLOWED_HOSTS: list[str] = []
DATABASES = _validated["DATABASES"]
DEBUG = False
ROOT_URLCONF: str | None = None
WSGI_APPLICATION: str | None = None
MIDDLEWARE: list[str] = []
INSTALLED_APPS = [
    "apps.identity",
    "apps.orgs",
    "apps.jobs",
    "apps.audit",
    "apps.outbox",
    "apps.legal",
    "apps.tenancy",
    "apps.billing",
    "apps.support",
    "apps.engine_intents",
    "apps.workspaces",
    "apps.media",
    "apps.notifications",
    "apps.e2ee",
    "apps.confidential",
]
KODERA_LOOPBACK_ISSUERS = False
KODERA_NOTIFICATION_SEAL_KEY, KODERA_PUSH_VAPID_PUBLIC_KEY = notification_settings(os.environ)
