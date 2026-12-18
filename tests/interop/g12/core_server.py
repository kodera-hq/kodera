"""Disposable local Core HTTP server for G-12 3-way confidential interop.

Runs real Django (`config.settings.test`, `ROOT_URLCONF=config.customer_urls`,
`KODERA_E2EE_RELAY_ENABLED=true`, `DEBUG=False`) against a fresh PostgreSQL
database (passed via `DATABASE_URL` env var, never CLI argv) with an ephemeral
runtime-generated RS256 OIDC trust anchor (zero committed keys or secrets).
"""

from __future__ import annotations

import argparse
import json
import os
import secrets
import signal
import sys
import time
from pathlib import Path
from uuid import uuid4


def _build_trust_and_tokens(
    *,
    issuer: str,
    subjects: dict[str, str],
) -> tuple[str, dict[str, str]]:
    import jwt
    from cryptography.hazmat.primitives.asymmetric import rsa

    private_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    public_jwk = json.loads(jwt.algorithms.RSAAlgorithm.to_jwk(private_key.public_key()))
    public_jwk.update(kid="g12-ephemeral-rs256", alg="RS256", use="sig", key_ops=["verify"])

    now = int(time.time())
    trust_entries = [
        {
            "lane": "customer",
            "issuer": issuer,
            "generation": "g12-interop-v1",
            "expires_at": now + 3600,
            "public_jwks": {"keys": [public_jwk]},
        }
    ]
    tokens: dict[str, str] = {}
    for name, subject in subjects.items():
        payload = {
            "iss": issuer,
            "sub": subject,
            "aud": "kodera-server",
            "iat": now - 5,
            "exp": now + 3600,
            "typ": "Bearer",
            "azp": "synthetic-console",
            "email_verified": True,
        }
        tokens[name] = jwt.encode(
            payload,
            private_key,
            algorithm="RS256",
            headers={"kid": public_jwk["kid"]},
        )
    return json.dumps(trust_entries), tokens


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--server-root", required=True, type=Path)
    parser.add_argument("--port", required=True, type=int)
    parser.add_argument("--ready-file", required=True, type=Path)
    args = parser.parse_args()

    if not os.environ.get("DATABASE_URL"):
        raise RuntimeError("DATABASE_URL environment variable is required")

    slug = f"g12-{uuid4().hex[:10]}"
    issuer = f"http://127.0.0.1:{args.port}/realms/{slug}"
    subjects = {
        "alice": str(uuid4()),
        "bob": str(uuid4()),
        "carol": str(uuid4()),
    }
    trust_json, bearer_tokens = _build_trust_and_tokens(issuer=issuer, subjects=subjects)

    os.environ["DJANGO_SETTINGS_MODULE"] = "config.settings.test"
    os.environ["DJANGO_DEBUG"] = "0"
    os.environ["DJANGO_SECRET_KEY"] = secrets.token_urlsafe(48)
    os.environ["DJANGO_ALLOWED_HOSTS"] = "127.0.0.1,localhost"
    os.environ["KODERA_E2EE_RELAY_ENABLED"] = "true"
    os.environ["KODERA_CONSOLE_CLIENT_ID"] = "synthetic-console"
    os.environ["KODERA_AUTH_TRUST"] = trust_json
    os.environ["KODERA_CONSOLE_ORIGINS"] = f"http://localhost:{args.port}"

    server_root = str(args.server_root.resolve())
    if server_root not in sys.path:
        sys.path.insert(0, server_root)

    import django

    django.setup()

    from django.conf import settings
    from django.core.management import call_command
    from django.core.servers.basehttp import ThreadedWSGIServer, WSGIRequestHandler
    from django.core.wsgi import get_wsgi_application
    from django.db import transaction
    from django.utils import timezone

    if settings.DEBUG is not False:
        raise RuntimeError("settings.DEBUG must be False")
    if getattr(settings, "KODERA_E2EE_RELAY_ENABLED", False) is not True:
        raise RuntimeError("KODERA_E2EE_RELAY_ENABLED did not activate")
    if settings.ROOT_URLCONF != "config.customer_urls":
        raise RuntimeError(f"unexpected ROOT_URLCONF: {settings.ROOT_URLCONF}")

    call_command("migrate", verbosity=0, interactive=False)

    from apps.identity.models import Identity, User
    from apps.orgs.models import Membership, Organisation, SlugReservation
    from apps.workspaces.models import Channel, ResourcePolicy, Workspace

    with transaction.atomic():
        org = Organisation.objects.create(
            slug=slug,
            realm=slug,
            name="G12 Confidential Interop",
            issuer=issuer,
            state="active",
        )
        SlugReservation.objects.create(
            organisation=org,
            slug=slug,
            namespace="organisation",
            state="permanent",
            protected_at=timezone.now(),
        )
        workspace = Workspace.objects.create(organisation=org)
        policy = ResourcePolicy.objects.create(workspace=workspace, visibility="organisation")
        Workspace.objects.filter(pk=workspace.id).update(default_policy=policy)
        channel = Channel.objects.create(
            workspace=workspace,
            kind="text",
            name="confidential-interop",
            position=0,
            lifecycle="active",
            room_state="ready",
            is_confidential=True,
        )

        members_payload: dict[str, dict[str, str]] = {}
        specs = (
            ("alice", "org_owner", "Alice Web"),
            ("bob", "org_member", "Bob iOS"),
            ("carol", "org_member", "Carol Android"),
        )
        for key, role, display_name in specs:
            subject = subjects[key]
            user = User.objects.create(
                email=f"{key}-{slug}@interop.test",
                display_name=display_name,
            )
            Identity.objects.create(
                user=user,
                organisation=org,
                issuer=issuer,
                realm=slug,
                subject=subject,
                email=user.email,
            )
            membership = Membership.objects.create(
                user=user,
                organisation=org,
                role=role,
                state="active",
                accepted_at=timezone.now(),
            )
            members_payload[key] = {
                "role": role,
                "displayName": display_name,
                "userId": str(user.id),
                "membershipId": str(membership.id),
                "subject": subject,
                "bearerToken": bearer_tokens[key],
            }

    class QuietHandler(WSGIRequestHandler):
        def log_message(self, format: str, *log_args: object) -> None:
            del format, log_args

    application = get_wsgi_application()
    httpd = ThreadedWSGIServer(("127.0.0.1", args.port), QuietHandler)
    httpd.set_app(application)

    def _stop(signum: int, frame: object) -> None:
        del signum, frame
        raise KeyboardInterrupt

    signal.signal(signal.SIGTERM, _stop)
    signal.signal(signal.SIGINT, _stop)

    ready_payload = {
        "origin": f"http://127.0.0.1:{args.port}",
        "organisationId": str(org.id),
        "workspaceId": str(workspace.id),
        "channelId": str(channel.id),
        "members": members_payload,
    }
    tmp_ready = args.ready_file.with_suffix(".tmp")
    fd = os.open(tmp_ready, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as handle:
        json.dump(ready_payload, handle)
    os.replace(tmp_ready, args.ready_file)

    try:
        httpd.serve_forever(poll_interval=0.2)
    except KeyboardInterrupt:
        pass
    finally:
        httpd.server_close()


if __name__ == "__main__":
    main()
