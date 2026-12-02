"""Scoped bearer authority with live sponsor, confidentiality and cutoff checks."""

from __future__ import annotations

import hashlib
import hmac
import re
import secrets
from datetime import timedelta
from typing import Any
from uuid import UUID, uuid5

from django.db import transaction
from django.utils import timezone

from apps.e2ee import selectors as e2ee_selectors
from apps.identity.selectors import (
    is_identity_and_user_enabled,
    lock_delivery_identity,
    lock_user_fence,
    organisation_user_identity_id,
)
from apps.orgs.selectors import (
    lock_erasure_cutoff_fences,
    lock_membership_fence,
    lock_organisation,
    membership_state_and_role,
    membership_user_id,
)
from apps.workspaces.selectors import lock_workspace, lock_workspace_channels_confidentiality

from . import services
from .models import AgentPrincipal, WorkspaceCutoff
from .wire import ExtensionRefusedError

ALLOWED_AGENT_SCOPES = frozenset(
    {
        "messages:read",
        "messages:write",
        "threads:write",
        "channels:read",
        "docs:read",
        "docs:write",
        "ephemeral:write",
        "commands:register",
    }
)
SLUG = re.compile(r"^[a-z0-9][a-z0-9-]{0,61}[a-z0-9]\Z")
TOKEN = re.compile(r"kda_[0-9a-f]{48}\Z")
MASS_MENTIONS = re.compile(r"@(room|everyone|here)", re.IGNORECASE)
FORBIDDEN_BODY_CHARS = frozenset(
    chr(code)
    for code in (
        *range(0x00, 0x20),
        *range(0x7F, 0xA0),
        *range(0x202A, 0x202F),
        *range(0x2066, 0x206A),
    )
    if chr(code) not in {"\n", "\t"}
)


def text(
    value: Any, maximum: int, reason: str, *, empty: bool = False, multiline: bool = False
) -> str:
    if not isinstance(value, str) or any(
        (ord(c) < 32 and not (multiline and c in "\n\t")) or 0xD800 <= ord(c) <= 0xDFFF
        for c in value
    ):
        raise ExtensionRefusedError(reason, 422)
    value = value.strip()
    if not (0 if empty else 1) <= len(value) <= maximum:
        raise ExtensionRefusedError(reason, 422)
    return value


def canonical_ids(value: Any, maximum: int, reason: str, *, minimum: int = 1) -> list[str]:
    if not isinstance(value, list) or not minimum <= len(value) <= maximum:
        raise ExtensionRefusedError(reason, 422)
    try:
        if any(not isinstance(item, str) or str(UUID(item)) != item for item in value):
            raise ValueError()
        if len(set(value)) != len(value):
            raise ValueError()
    except (ValueError, TypeError, AttributeError):
        raise ExtensionRefusedError(reason, 422) from None
    return sorted(value)


def public_channels(
    workspace_id: UUID,
    value: Any,
    *,
    maximum: int = 50,
    reason: str = "agent_principal_channels_invalid",
    confidential_reason: str = "agent_principal_confidential_channel_forbidden",
) -> list[str]:
    ids = canonical_ids(value, maximum, reason)
    # Channel locks serialize confidentiality changes with dispatch and configuration writes.
    channels = lock_workspace_channels_confidentiality(workspace_id=workspace_id, channel_ids=ids)
    if len(channels) != len(ids):
        raise ExtensionRefusedError(reason, 422)
    for ch_id, is_confidential in channels:
        if is_confidential or e2ee_selectors.is_confidential_channel(channel_id=ch_id):
            raise ExtensionRefusedError(confidential_reason, 422)
    return ids


def serialize(row: AgentPrincipal) -> dict[str, Any]:
    return {
        "id": str(row.id),
        "workspaceId": str(row.workspace_id),
        "slug": row.slug,
        "displayName": row.display_name,
        "description": row.description,
        "sponsorMembershipId": str(row.sponsor_membership_id),
        "allowedScopes": row.allowed_scopes,
        "allowedChannelIds": row.allowed_channel_ids,
        "rateLimitPerMinute": row.rate_limit_per_minute,
        "tokenPrefix": row.token_prefix,
        "lastUsedAt": row.last_used_at.isoformat() if row.last_used_at else None,
        "revokedAt": row.revoked_at.isoformat() if row.revoked_at else None,
        "createdAt": row.created_at.isoformat(),
    }


def _mint() -> tuple[str, str, str]:
    token = "kda_" + secrets.token_hex(24)
    return token, token[:16], hashlib.sha256(token.encode("ascii")).hexdigest()


@transaction.atomic
def list_principals(*, verified: Any, organisation_id: UUID) -> dict[str, Any]:
    workspace_id, _ = services.read_admin(verified, organisation_id)
    return {
        "principals": [
            serialize(row)
            for row in AgentPrincipal.objects.filter(workspace_id=workspace_id).order_by(
                "created_at", "id"
            )
        ]
    }


@transaction.atomic
def create_principal(
    *,
    verified: Any,
    organisation_id: UUID,
    slug: str,
    display_name: str,
    allowed_scopes: Any,
    allowed_channel_ids: Any,
    description: str = "",
    rate_limit_per_minute: int = 60,
) -> dict[str, Any]:
    workspace_id, principal = services.admin(verified, organisation_id)
    if not isinstance(slug, str) or not SLUG.fullmatch(slug):
        raise ExtensionRefusedError("agent_principal_slug_invalid", 422)
    display_name = text(display_name, 80, "agent_principal_display_name_invalid")
    description = text(description, 280, "agent_principal_description_invalid", empty=True)
    if (
        not isinstance(allowed_scopes, list)
        or not allowed_scopes
        or any(not isinstance(s, str) or s not in ALLOWED_AGENT_SCOPES for s in allowed_scopes)
    ):
        raise ExtensionRefusedError("agent_principal_scopes_invalid", 422)
    ids = public_channels(workspace_id, allowed_channel_ids)
    if type(rate_limit_per_minute) is not int or not 1 <= rate_limit_per_minute <= 600:
        raise ExtensionRefusedError("agent_principal_rate_limit_invalid", 422)
    if AgentPrincipal.objects.filter(
        workspace_id=workspace_id, slug=slug, revoked_at__isnull=True
    ).exists():
        raise ExtensionRefusedError("agent_principal_slug_conflict", 409)
    token, prefix, digest = _mint()
    row = AgentPrincipal.objects.create(
        organisation_id=organisation_id,
        workspace_id=workspace_id,
        sponsor_membership_id=principal.membership_id,
        slug=slug,
        display_name=display_name,
        description=description,
        allowed_scopes=sorted(set(allowed_scopes)),
        allowed_channel_ids=ids,
        rate_limit_per_minute=rate_limit_per_minute,
        token_prefix=prefix,
        token_sha256=digest,
    )
    services.audit(
        "agent_principal_created",
        principal,
        organisation_id,
        row.id,
        {"principal_id": str(row.id), "sponsor_membership_id": str(row.sponsor_membership_id)},
    )
    return {**serialize(row), "accessToken": token}


def _active(workspace_id: UUID, principal_id: UUID) -> AgentPrincipal:
    row = (
        AgentPrincipal.objects.select_for_update()
        .filter(id=principal_id, workspace_id=workspace_id, revoked_at__isnull=True)
        .first()
    )
    if row is None:
        raise ExtensionRefusedError("agent_principal_absent", 404)
    return row


@transaction.atomic
def rotate_principal_token(
    *, verified: Any, organisation_id: UUID, principal_id: UUID
) -> dict[str, Any]:
    workspace_id, principal = services.admin(verified, organisation_id)
    row = _active(workspace_id, principal_id)
    token, row.token_prefix, row.token_sha256 = _mint()
    row.save(update_fields=["token_prefix", "token_sha256", "updated_at"])
    services.audit(
        "agent_principal_rotated",
        principal,
        organisation_id,
        row.id,
        {"principal_id": str(row.id), "sponsor_membership_id": str(row.sponsor_membership_id)},
    )
    return {**serialize(row), "accessToken": token}


@transaction.atomic
def revoke_principal(*, verified: Any, organisation_id: UUID, principal_id: UUID) -> None:
    workspace_id, principal = services.admin(verified, organisation_id)
    row = _active(workspace_id, principal_id)
    row.revoked_at = timezone.now()
    row.save(update_fields=["revoked_at", "updated_at"])
    services.audit(
        "agent_principal_revoked",
        principal,
        organisation_id,
        row.id,
        {"principal_id": str(row.id), "sponsor_membership_id": str(row.sponsor_membership_id)},
    )


@transaction.atomic
def dispatch_agent_message(
    *, raw_token: str, channel_id: UUID, body: str, thread_root_event_id: str | None = None
) -> dict[str, Any]:
    if not isinstance(raw_token, str) or not TOKEN.fullmatch(raw_token):
        raise ExtensionRefusedError("agent_principal_token_invalid", 401)
    digest = hashlib.sha256(raw_token.encode("ascii")).hexdigest()
    initial = AgentPrincipal.objects.filter(token_sha256=digest).first()
    if initial is None:
        raise ExtensionRefusedError("agent_principal_token_invalid", 401)
    user_id = membership_user_id(membership_id=initial.sponsor_membership_id)
    lock_erasure_cutoff_fences(organisation_id=initial.organisation_id, user_id=user_id)
    lock_membership_fence(membership_id=initial.sponsor_membership_id)
    identity_id = organisation_user_identity_id(
        user_id=user_id, organisation_id=initial.organisation_id
    )
    if identity_id is None:
        raise ExtensionRefusedError("agent_principal_sponsor_inactive", 403)
    lock_delivery_identity(identity_id=identity_id)
    lock_user_fence(user_id=user_id)
    sponsor_state, sponsor_role = membership_state_and_role(
        membership_id=initial.sponsor_membership_id
    )
    lock_organisation(organisation_id=initial.organisation_id)
    lock_workspace(workspace_id=initial.workspace_id)
    row = AgentPrincipal.objects.select_for_update().filter(token_sha256=digest).first()
    if row is None or not hmac.compare_digest(row.token_sha256, digest):
        raise ExtensionRefusedError("agent_principal_token_invalid", 401)
    if WorkspaceCutoff.objects.filter(organisation_id=row.organisation_id).exists():
        raise ExtensionRefusedError("extension_workspace_cut_off", 410)
    if row.revoked_at is not None:
        raise ExtensionRefusedError("agent_principal_token_invalid", 401)
    if (
        sponsor_state != "active"
        or sponsor_role not in {"org_owner", "org_admin"}
        or not is_identity_and_user_enabled(identity_id=identity_id, user_id=user_id)
    ):
        raise ExtensionRefusedError("agent_principal_sponsor_inactive", 403)
    if "messages:write" not in row.allowed_scopes or (
        thread_root_event_id is not None and "threads:write" not in row.allowed_scopes
    ):
        raise ExtensionRefusedError("agent_principal_scope_forbidden", 403)
    if str(channel_id) not in row.allowed_channel_ids:
        raise ExtensionRefusedError("agent_principal_channel_forbidden", 403)
    try:
        public_channels(row.workspace_id, [str(channel_id)])
    except ExtensionRefusedError as exc:
        raise ExtensionRefusedError(exc.reason, 403) from None
    if (
        not isinstance(body, str)
        or not 1 <= len(body.strip()) <= 4000
        or any(0xD800 <= ord(c) <= 0xDFFF or c in FORBIDDEN_BODY_CHARS for c in body)
    ):
        raise ExtensionRefusedError("agent_principal_body_invalid", 422)
    if thread_root_event_id is not None:
        text(thread_root_event_id, 255, "agent_principal_thread_invalid")
    now = timezone.now()
    if row.window_started_at is None or now >= row.window_started_at + timedelta(minutes=1):
        row.window_started_at, row.window_request_count = now, 0
    if row.window_request_count >= row.rate_limit_per_minute:
        raise ExtensionRefusedError("agent_principal_rate_limited", 429)
    row.window_request_count += 1
    row.last_used_at = now
    row.save(
        update_fields=["window_started_at", "window_request_count", "last_used_at", "updated_at"]
    )
    sanitized = MASS_MENTIONS.sub(lambda match: "@\u200b" + match.group(1), body.strip())
    from apps.audit.services import record_extension_event

    record_extension_event(
        action="agent_principal_acted",
        identity_id=identity_id,
        organisation_id=row.organisation_id,
        target_id=row.id,
        metadata={
            "principal_id": str(row.id),
            "sponsor_membership_id": str(initial.sponsor_membership_id),
            "channel_id": str(channel_id),
            "scope": "threads:write" if thread_root_event_id is not None else "messages:write",
        },
    )
    return {
        "id": str(uuid5(row.id, f"{row.window_started_at.isoformat()}:{row.window_request_count}")),
        "principalId": str(row.id),
        "slug": row.slug,
        "sponsorMembershipId": str(initial.sponsor_membership_id),
        "channelId": str(channel_id),
        "sanitizedBody": sanitized,
        "createdAt": now.isoformat(),
    }
