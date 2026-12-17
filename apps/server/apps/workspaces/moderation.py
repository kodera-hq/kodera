"""Issuer-bound moderation and serialized reusable invite redemption."""

from __future__ import annotations

import hashlib
import secrets
from datetime import datetime, timedelta
from typing import Any
from uuid import UUID

from django.db import connection, transaction
from django.db.models import F
from django.utils import timezone

from apps.audit.services import record_workspace_resource_event
from apps.identity.selectors import (
    IdentitySnapshot,
    PersonSnapshot,
    current_identity,
    current_identity_for_organisation,
    is_storable_subject,
)
from apps.orgs.actor_selectors import (
    TenantCaller,
    TenantCallerNotFoundError,
    TenantCallerUnknownError,
    read_tenant_caller,
)
from apps.orgs.selectors import lock_organisation_fence
from apps.orgs.workspace_members import (
    WorkspaceMembership,
    create_from_workspace_link,
    for_user,
    for_workspace,
)
from services.identity.access_tokens import VerifiedAccessToken

from .capabilities import (
    INVITABLE_CHANNEL_LIFECYCLES,
    can_invite_to_channel,
    can_invite_to_workspace,
)
from .models import (
    Channel,
    ChannelNotice,
    Workspace,
    WorkspaceAbuseReport,
    WorkspaceInviteLink,
    WorkspaceInviteRedemption,
    WorkspaceMemberRestriction,
    WorkspaceModerator,
)
from .moderation_policy import target_allowed
from .selectors import lock_workspace

ADMINS = frozenset({"org_owner", "org_admin"})
_UNSET = object()


class RefusalError(Exception):
    def __init__(
        self, status: int, kind: str | None = None, *, current_etag: str | None = None
    ) -> None:
        super().__init__("workspace action refused")
        self.status = status
        # On `412`, the tag to re-read against (contract `PreconditionFailed`).
        self.current_etag = current_etag
        self.kind = (
            kind
            or {
                400: "malformed-request",
                403: "forbidden",
                404: "not-found",
                409: "conflict",
                412: "precondition-failed",
                422: "validation-error",
                428: "precondition-required",
            }[status]
        )


def _audit(
    workspace: Workspace,
    actor_id: UUID,
    action: str,
    target: UUID,
    request_id: str,
    *,
    metadata: dict[str, object] | None = None,
) -> None:
    record_workspace_resource_event(
        action=action,
        actor_id=actor_id,
        organisation_id=workspace.organisation_id,
        target_id=target,
        request_id=request_id,
        metadata=metadata,
    )


def _context(
    verified: VerifiedAccessToken,
    organisation_id: UUID,
    *,
    moderator: bool = False,
    admin: bool = False,
    lock: bool = True,
) -> tuple[Workspace, TenantCaller]:
    if lock:
        # Refuse unauthorised callers before they can contend on the workspace domain lock.
        initial, _ = _context(
            verified, organisation_id, moderator=moderator, admin=admin, lock=False
        )
        lock_workspace(workspace_id=initial.id)
        return _context(verified, organisation_id, moderator=moderator, admin=admin, lock=False)
    # Re-read current authority after taking the lock; never trust the precheck snapshot.
    rows = Workspace.objects.filter(organisation_id=organisation_id)
    workspace = (rows.select_for_update() if lock else rows).first()
    if workspace is None:
        raise RefusalError(404)
    try:
        caller = read_tenant_caller(
            verified=verified, organisation_id=organisation_id, allow_community=True
        )
    except TenantCallerUnknownError:
        raise RefusalError(403, "identity-unknown") from None
    except TenantCallerNotFoundError:
        raise RefusalError(404) from None
    if caller.organisation_state != "active":
        raise RefusalError(403)
    denied, _ = member_restrictions(workspace.id, caller.membership_id)
    if denied:
        raise RefusalError(403)
    if admin and caller.role not in ADMINS:
        raise RefusalError(403)
    if (
        moderator
        and caller.role not in ADMINS
        and not WorkspaceModerator.objects.filter(
            workspace=workspace, membership_id=caller.membership_id
        ).exists()
    ):
        raise RefusalError(403)
    return workspace, caller


@transaction.atomic
def authorise_workspace(
    *,
    verified: VerifiedAccessToken,
    organisation_id: UUID,
    moderator: bool = False,
    admin: bool = False,
    lock: bool = True,
) -> TenantCaller:
    """Current workspace admission as an immutable caller, without leaking a stored model."""
    return _context(verified, organisation_id, moderator=moderator, admin=admin, lock=lock)[1]


def member_restrictions(
    workspace_id: UUID, membership_id: UUID, *, now: datetime | None = None
) -> tuple[bool, bool]:
    row = (
        WorkspaceMemberRestriction.objects.filter(
            workspace_id=workspace_id, membership_id=membership_id
        )
        .values_list("banned", "kicked", "muted_until")
        .first()
    )
    if row is None:
        return False, False
    return row[0] or row[1], row[2] is not None and row[2] > (now or timezone.now())


def _target(
    workspace: Workspace, membership_id: UUID, *, lock: bool = False
) -> WorkspaceMembership:
    member = for_workspace(
        organisation_id=workspace.organisation_id, membership_id=membership_id, lock=lock
    )
    if member is None:
        raise RefusalError(404)
    return member


def _target_context(
    verified: VerifiedAccessToken,
    organisation_id: UUID,
    target_id: UUID,
    *,
    moderator: bool = False,
    admin: bool = False,
) -> tuple[Workspace, TenantCaller, WorkspaceMembership]:
    """Acquire `organisation (FOR NO KEY UPDATE) -> workspace (FOR UPDATE)` without locking memberships."""
    initial_workspace, _ = _context(
        verified, organisation_id, moderator=moderator, admin=admin, lock=False
    )
    _target(initial_workspace, target_id, lock=False)
    lock_organisation_fence(organisation_id=organisation_id)
    lock_workspace(workspace_id=initial_workspace.id)
    workspace, caller = _context(
        verified, organisation_id, moderator=moderator, admin=admin, lock=False
    )
    target = _target(workspace, target_id, lock=False)
    return workspace, caller, target


def clear_member_moderation_authority(
    *, workspace_id: UUID, membership_id: UUID, revoke_links: bool = True
) -> None:
    WorkspaceModerator.objects.filter(
        workspace_id=workspace_id, membership_id=membership_id
    ).delete()
    if revoke_links:
        now = timezone.now()
        WorkspaceInviteLink.objects.filter(
            workspace_id=workspace_id,
            created_by_id=membership_id,
            revoked_at__isnull=True,
        ).update(revoked_at=now, updated_at=now)


@transaction.atomic
def revoke_moderator(
    *,
    verified: VerifiedAccessToken,
    organisation_id: UUID,
    target_id: UUID,
    request_id: str,
) -> None:
    workspace, caller, target = _target_context(verified, organisation_id, target_id, admin=True)
    if target.id == caller.membership_id or (caller.role != "org_owner" and target.role in ADMINS):
        raise RefusalError(403)
    deleted, _ = WorkspaceModerator.objects.filter(
        workspace=workspace, membership_id=target.id
    ).delete()
    if deleted:
        _audit(workspace, caller.identity_id, "workspace.moderator.revoked", target.id, request_id)
        _emit(workspace, "workspace.moderator.revoked")


def _storable_text(value: str) -> bool:
    return all(char != "\x00" and not 0xD800 <= ord(char) <= 0xDFFF for char in value)


def _text(value: Any, maximum: int) -> str:
    if (
        not isinstance(value, str)
        or not value.strip()
        or len(value) > maximum
        or not _storable_text(value)
    ):
        raise RefusalError(422)
    return value


def _expiry(value: datetime | None) -> datetime:
    now = timezone.now()
    if (
        not isinstance(value, datetime)
        or timezone.is_naive(value)
        or not now < value <= now + timedelta(days=30)
    ):
        raise RefusalError(422)
    return value


def _emit(workspace: Workspace, reason: str) -> None:
    from .channel_sets import emit_for

    emit_for(organisation_id=workspace.organisation_id, workspace_id=workspace.id, reason=reason)


def _member_view_allowed(
    workspace: Workspace,
    channel_access: Any,
    membership_id: UUID,
    authority_revision: int,
) -> bool:
    from .channel_access import may_view
    from .models import WorkspaceMemberRole
    from .role_overrides import effective_channel_overrides

    role_ids = tuple(
        sorted(
            {
                str(role_id)
                for role_id in WorkspaceMemberRole.objects.filter(
                    workspace=workspace, membership_id=membership_id
                ).values_list("role_id", flat=True)
            }
        )
    )
    overrides = effective_channel_overrides(workspace.id).get(channel_access.channel_id, [])
    return may_view(
        channel_access,
        organisation_id=workspace.organisation_id,
        membership_id=membership_id,
        authority_revision=authority_revision,
        member_role_ids=role_ids,
        channel_overrides=overrides,
    )


@transaction.atomic
def moderate(
    *,
    verified: VerifiedAccessToken,
    organisation_id: UUID,
    target_id: UUID,
    action: str,
    reason: str,
    expires_at: datetime | None,
    request_id: str,
) -> dict[str, Any]:
    workspace, caller, target = _target_context(
        verified, organisation_id, target_id, moderator=True
    )
    if not target_allowed(caller.role, target.role, action) or target.id == caller.membership_id:
        raise RefusalError(403)
    if not isinstance(action, str) or action not in {"kick", "ban", "unban", "mute"}:
        raise RefusalError(422)
    _text(reason, 2000)
    if action == "mute":
        expires_at = _expiry(expires_at)
    elif expires_at is not None:
        raise RefusalError(422)
    row, _ = WorkspaceMemberRestriction.objects.get_or_create(
        workspace=workspace, membership_id=target.id
    )
    if action == "mute":
        row.muted_until = expires_at
    elif action == "unban":
        row.banned = row.kicked = False
    else:
        row.kicked = True
        if action == "ban":
            row.banned = True
        clear_member_moderation_authority(
            workspace_id=workspace.id, membership_id=target.id, revoke_links=True
        )
    row.save(update_fields=["banned", "kicked", "muted_until", "updated_at"])
    _audit(workspace, caller.identity_id, "workspace.member." + action, target.id, request_id)
    _emit(workspace, "workspace.member." + action)
    return {
        "id": str(row.id),
        "membershipId": str(target.id),
        "action": action,
        "expiresAt": expires_at.isoformat() if expires_at else None,
        "createdAt": row.updated_at.isoformat(),
    }


@transaction.atomic
def create_link(
    *,
    verified: VerifiedAccessToken,
    organisation_id: UUID,
    expires_at: datetime,
    max_uses: int,
    role: str,
    channel_id: UUID | None,
    request_id: str,
    auto_role_ids: Any = _UNSET,
) -> tuple[WorkspaceInviteLink, str]:
    workspace, caller = _context(verified, organisation_id, admin=True)
    if not can_invite_to_workspace(caller=caller, invites_paused=workspace.invites_paused):
        raise RefusalError(403)
    from .iam import check_manage, resolve_roles

    roles = resolve_roles(workspace, [] if auto_role_ids is _UNSET else auto_role_ids)
    if roles:
        check_manage(workspace, caller, roles)
    _expiry(expires_at)
    if (
        type(max_uses) is not int
        or not 1 <= max_uses <= 10000
        or not isinstance(role, str)
        or role not in {"org_member", "moderator"}
    ):
        raise RefusalError(422)
    channel = None
    if channel_id is not None:
        from .channel_access import resolve
        from .structure import WorkspaceUnavailableError

        channel = Channel.objects.filter(id=channel_id, workspace=workspace).first()
        if channel is None:
            raise RefusalError(404)
        can_view = False
        if channel.lifecycle in INVITABLE_CHANNEL_LIFECYCLES:
            try:
                channel_access = resolve(channel.id)
            except WorkspaceUnavailableError:
                raise RefusalError(404) from None
            can_view = _member_view_allowed(
                workspace, channel_access, caller.membership_id, caller.authority_revision
            )
        if not can_invite_to_channel(
            caller=caller,
            invites_paused=workspace.invites_paused,
            channel_lifecycle=channel.lifecycle,
            caller_can_view_channel=can_view,
        ):
            raise RefusalError(404)
    code = secrets.token_urlsafe(32)
    link = WorkspaceInviteLink.objects.create(
        workspace=workspace,
        code_digest=hashlib.sha256(code.encode()).hexdigest(),
        created_by_id=caller.membership_id,
        auto_role_ids=[str(role.id) for role in roles],
        expires_at=expires_at,
        max_uses=max_uses,
        role=role,
        channel=channel,
    )
    _audit(workspace, caller.identity_id, "workspace.invite_link.created", link.id, request_id)
    return link, code


def _link(code: str, *, lock: bool = False, allow_exhausted: bool = False) -> WorkspaceInviteLink:
    if not isinstance(code, str) or not 1 <= len(code) <= 256:
        raise RefusalError(404)
    rows = WorkspaceInviteLink.objects.select_related("workspace__organisation")
    if lock:
        rows = rows.select_for_update(of=("self",))
    link = rows.filter(code_digest=hashlib.sha256(code.encode()).hexdigest()).first()
    if (
        link is None
        or link.workspace.invites_paused
        or link.revoked_at is not None
        or link.expires_at <= timezone.now()
        or (not allow_exhausted and link.uses_count >= link.max_uses)
    ):
        raise RefusalError(404)
    return link


def _identity(
    verified: VerifiedAccessToken, link: WorkspaceInviteLink, *, materialize: bool = False
) -> tuple[PersonSnapshot, IdentitySnapshot]:
    organisation = link.workspace.organisation
    if (
        organisation.state != "active"
        or organisation.deleted_at is not None
        or verified.issuer != organisation.issuer
        or organisation.oidc_audience not in verified.audience
        or not verified.email_verified
        or not is_storable_subject(verified.subject)
    ):
        raise RefusalError(404)
    resolved = current_identity_for_organisation(
        organisation_id=organisation.id, issuer=verified.issuer, subject=verified.subject
    )
    if resolved is not None:
        return resolved
    if not organisation.shared_realm:
        raise RefusalError(404)
    from django.core.exceptions import ValidationError
    from django.core.validators import validate_email

    from apps.identity.community import ensure_shared_realm_identity
    from apps.identity.selectors import organisation_identity_exists

    if organisation_identity_exists(
        organisation_id=organisation.id, issuer=verified.issuer, subject=verified.subject
    ):
        # A disabled or soft-deleted identity in this organisation is never revived.
        raise RefusalError(404)
    if materialize:
        bound = ensure_shared_realm_identity(
            verified=verified,
            organisation_id=organisation.id,
            issuer=organisation.issuer,
            realm=organisation.realm,
        )
        if bound is None:
            raise RefusalError(404)
        return bound
    shared_existing = current_identity(issuer=verified.issuer, subject=verified.subject)
    if shared_existing is not None:
        return shared_existing
    if not verified.email or len(verified.email) > 254:
        raise RefusalError(404)
    try:
        validate_email(verified.email)
    except ValidationError:
        raise RefusalError(404) from None
    placeholder_id = UUID(int=0)
    return (
        PersonSnapshot(placeholder_id, verified.email, None),
        IdentitySnapshot(
            placeholder_id,
            organisation.id,
            organisation.issuer,
            organisation.realm,
            verified.subject,
            verified.email,
        ),
    )


@transaction.atomic
def preview_link(*, verified: VerifiedAccessToken, code: str) -> WorkspaceInviteLink:
    link = _link(code)
    _identity(verified, link)
    return link


def _verify_link_creator(
    workspace: Workspace, link: WorkspaceInviteLink, *, check_auto_roles: bool
) -> list[Any]:
    from .models import WorkspaceRole

    if link.created_by_id is None:
        raise RefusalError(403)
    creator = for_workspace(
        organisation_id=workspace.organisation_id,
        membership_id=link.created_by_id,
        lock=False,
    )
    if creator is None or creator.role not in ADMINS:
        raise RefusalError(403)
    denied, _ = member_restrictions(workspace.id, creator.id)
    if denied:
        raise RefusalError(403)
    if link.channel_id is not None:
        from .channel_access import resolve
        from .structure import WorkspaceUnavailableError

        try:
            channel_access = resolve(link.channel_id)
        except (Channel.DoesNotExist, WorkspaceUnavailableError):
            raise RefusalError(403) from None
        if channel_access.lifecycle not in {
            "active",
            "provisioning",
        } or not _member_view_allowed(
            workspace, channel_access, creator.id, workspace.organisation.authority_revision
        ):
            raise RefusalError(403)
    if not check_auto_roles or not link.auto_role_ids:
        return []
    roles = list(
        WorkspaceRole.objects.filter(workspace=workspace, id__in=link.auto_role_ids).order_by("id")
    )
    if creator.role != "org_owner":
        highest = (
            WorkspaceRole.objects.filter(
                workspace=workspace, workspacememberrole__membership_id=creator.id
            )
            .order_by("-position")
            .values_list("position", flat=True)
            .first()
        )
        if highest is None or any(role.position >= highest for role in roles):
            raise RefusalError(403)
    return roles


@transaction.atomic
def redeem_link(
    *, verified: VerifiedAccessToken, code: str, request_id: str
) -> WorkspaceMembership:
    # Serialize per-person redemption first, then acquire `organisation (FOR NO KEY UPDATE)` (via
    # `create_from_workspace_link`'s trigger on newcomer join or `lock_organisation_fence` on
    # existing-member redemption) strictly before `workspaces_workspace`, with zero row locks on
    # existing `orgs_membership` rows.
    initial = _link(code, allow_exhausted=True)
    person, identity = _identity(verified, initial)
    organisation_id = initial.workspace.organisation_id
    lock_key = (
        f"workspace_redeem:{organisation_id}:{verified.issuer}:{verified.subject}"
        if person.id == UUID(int=0)
        else f"workspace_redeem:{organisation_id}:{person.id}"
    )
    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT pg_advisory_xact_lock(hashtextextended(%s, 0))",
            [lock_key],
        )
    existing = (
        None
        if person.id == UUID(int=0)
        else for_user(organisation_id=organisation_id, user_id=person.id, lock=False)
    )
    joined = existing is None
    created: WorkspaceMembership | None = None
    if existing is None:
        if initial.uses_count >= initial.max_uses:
            raise RefusalError(404)
        _verify_link_creator(
            initial.workspace, initial, check_auto_roles=bool(initial.auto_role_ids)
        )
        person, identity = _identity(verified, initial, materialize=True)
        existing_after_bind = for_user(
            organisation_id=organisation_id, user_id=person.id, lock=False
        )
        if existing_after_bind is None:
            created = create_from_workspace_link(organisation_id=organisation_id, user_id=person.id)
        else:
            joined = False
            if existing_after_bind.state != "active" or existing_after_bind.accepted_at is None:
                raise RefusalError(403)
            lock_organisation_fence(organisation_id=organisation_id)
    else:
        if existing.state != "active" or existing.accepted_at is None:
            raise RefusalError(403)
        person, identity = _identity(verified, initial, materialize=True)
        lock_organisation_fence(organisation_id=organisation_id)
    lock_workspace(workspace_id=initial.workspace_id)
    workspace = Workspace.objects.select_related("organisation").get(id=initial.workspace_id)
    link = _link(code, lock=True, allow_exhausted=True)
    person, identity = _identity(verified, link)
    auto_roles = _verify_link_creator(workspace, link, check_auto_roles=joined)
    if created is not None:
        membership = created
    else:
        rechecked = for_user(
            organisation_id=workspace.organisation_id, user_id=person.id, lock=False
        )
        if rechecked is None or rechecked.state != "active" or rechecked.accepted_at is None:
            raise RefusalError(403)
        membership = rechecked
        is_self = membership.id == link.created_by_id
        restriction = (
            WorkspaceMemberRestriction.objects.select_for_update()
            .filter(workspace=workspace, membership_id=membership.id)
            .first()
        )
        if restriction is not None and restriction.banned:
            raise RefusalError(403)
        if is_self and (
            link.role == "moderator" or (restriction is not None and restriction.kicked)
        ):
            raise RefusalError(403)
        redeemed = WorkspaceInviteRedemption.objects.filter(
            link=link, membership_id=membership.id
        ).exists()
        if redeemed:
            if restriction is not None and restriction.kicked:
                raise RefusalError(403)
            return membership
        if restriction is not None and restriction.kicked:
            restriction.kicked = False
            restriction.save(update_fields=["kicked", "updated_at"])
    # The row lock is the concurrency boundary; the conditional update is a second guard.
    updated = WorkspaceInviteLink.objects.filter(
        pk=link.pk,
        revoked_at__isnull=True,
        expires_at__gt=timezone.now(),
        uses_count__lt=F("max_uses"),
    ).update(uses_count=F("uses_count") + 1)
    if updated != 1:
        raise RefusalError(404)
    WorkspaceInviteRedemption.objects.get_or_create(link=link, membership_id=membership.id)
    if (
        joined
        and auto_roles
        and membership.role not in ADMINS
        and membership.id != link.created_by_id
    ):
        from .models import WorkspaceMemberRole

        for role in auto_roles:
            WorkspaceMemberRole.objects.get_or_create(
                workspace=workspace, membership_id=membership.id, role=role
            )
        _audit(workspace, identity.id, "workspace.member.roles_updated", membership.id, request_id)
    if link.role == "moderator" and membership.id != link.created_by_id:
        WorkspaceModerator.objects.get_or_create(workspace=workspace, membership_id=membership.id)
    if link.channel_id is not None:
        self_grant = _grant_link_channel(workspace, link.channel_id, membership)
        _audit(
            workspace,
            identity.id,
            "workspace.invite_link.channel_granted",
            link.channel_id,
            request_id,
            metadata={"self_grant": True} if self_grant else None,
        )
    _audit(workspace, identity.id, "workspace.invite_link.redeemed", link.id, request_id)
    from apps.engine_intents.services import emit_member_set

    emit_member_set(organisation_id=workspace.organisation_id, reason="member_joined")
    _emit(workspace, "workspace.invite_link.redeemed")
    return membership


@transaction.atomic
def revoke_link(
    *, verified: VerifiedAccessToken, organisation_id: UUID, link_id: UUID, request_id: str
) -> None:
    workspace, caller = _context(verified, organisation_id, admin=True)
    link = (
        WorkspaceInviteLink.objects.select_for_update()
        .filter(id=link_id, workspace=workspace)
        .first()
    )
    if link is None:
        raise RefusalError(404)
    if link.revoked_at is None:
        link.revoked_at = timezone.now()
        link.save(update_fields=["revoked_at", "updated_at"])
        _audit(workspace, caller.identity_id, "workspace.invite_link.revoked", link.id, request_id)


def _visible_report_channel(workspace: Workspace, channel_id: UUID, caller: TenantCaller) -> Any:
    """Resolve a non-deleted channel in `workspace` that `caller` may currently view, or 404."""
    from .channel_access import resolve

    channel = (
        Channel.objects.filter(id=channel_id, workspace=workspace)
        .exclude(lifecycle=Channel.Lifecycle.DELETED)
        .first()
    )
    if channel is None:
        raise RefusalError(404)
    channel_access = resolve(channel.id)
    if not _member_view_allowed(
        workspace, channel_access, caller.membership_id, caller.authority_revision
    ):
        raise RefusalError(404)
    return channel_access


@transaction.atomic
def report(
    *,
    verified: VerifiedAccessToken,
    organisation_id: UUID,
    target_id: UUID,
    reason: str,
    channel_id: UUID | None,
    event_id: str,
    request_id: str,
) -> WorkspaceAbuseReport:
    workspace, caller, target = _target_context(verified, organisation_id, target_id)
    _text(reason, 4000)
    if not isinstance(event_id, str) or len(event_id) > 512 or not _storable_text(event_id):
        raise RefusalError(422)
    if channel_id is not None:
        _visible_report_channel(workspace, channel_id, caller)
    row = WorkspaceAbuseReport.objects.create(
        workspace=workspace,
        reporter_id=caller.membership_id,
        membership_id=target.id,
        reason=reason,
        channel_id=channel_id,
        event_id=event_id,
    )
    _audit(workspace, caller.identity_id, "workspace.report.created", row.id, request_id)
    return row


@transaction.atomic
def resolve_report_senders(
    *,
    verified: VerifiedAccessToken,
    organisation_id: UUID,
    parse_payload: Any,
) -> dict[str, Any]:
    """Admit an active non-service workspace member, validate input, and resolve visible Matrix senders.

    Authorization runs strictly before `parse_payload()` so unauthenticated, staff, AI/service,
    unbound-identity, and non-member requests are refused before parsing untrusted input and without
    duplicating the membership/workspace lookup.
    """
    from apps.e2ee.services import is_ai_or_service_actor

    from .matrix_senders import (
        MAX_MATRIX_USER_ID_LEN,
        MAX_RESOLVE_SENDERS,
        resolve_visible_matrix_senders,
    )

    if is_ai_or_service_actor(verified):
        raise RefusalError(403)
    workspace, caller = _context(verified, organisation_id, lock=False)
    channel_id, matrix_user_ids = parse_payload()
    channel_access = _visible_report_channel(workspace, channel_id, caller)
    if (
        not isinstance(matrix_user_ids, list)
        or not 1 <= len(matrix_user_ids) <= MAX_RESOLVE_SENDERS
        or any(
            not isinstance(item, str) or len(item) > MAX_MATRIX_USER_ID_LEN
            for item in matrix_user_ids
        )
    ):
        raise RefusalError(422)
    members = resolve_visible_matrix_senders(
        workspace_id=workspace.id,
        organisation_id=workspace.organisation_id,
        channel_access=channel_access,
        authority_revision=caller.authority_revision,
        matrix_user_ids=matrix_user_ids,
    )
    return {"channelId": str(channel_access.channel_id), "members": members}


@transaction.atomic
def resolve_report(
    *,
    verified: VerifiedAccessToken,
    organisation_id: UUID,
    report_id: UUID,
    status: str,
    resolution: str,
    if_match: str,
    request_id: str,
) -> WorkspaceAbuseReport:
    from .moderation_wire import report_wire, tag

    workspace, caller = _context(verified, organisation_id, moderator=True)
    row = (
        WorkspaceAbuseReport.objects.select_for_update()
        .filter(pk=report_id, workspace=workspace)
        .first()
    )
    if row is None:
        raise RefusalError(404)
    if not if_match:
        raise RefusalError(428)
    current = tag(report_wire(row))
    if if_match not in {"*", current}:
        raise RefusalError(412, current_etag=current)
    if not isinstance(status, str) or status not in {"resolved", "dismissed"}:
        raise RefusalError(422)
    _text(resolution, 4000)
    if row.status != "open":
        raise RefusalError(409)
    row.status, row.resolution, row.resolved_by_id = status, resolution, caller.membership_id
    row.save(update_fields=["status", "resolution", "resolved_by_id", "updated_at"])
    _audit(workspace, caller.identity_id, "workspace.report." + status, row.id, request_id)
    return row


def projection(workspace_id: UUID) -> dict[str, Any]:
    import re

    from apps.engine_intents.selectors import (
        known_organisation_subjects,
        latest_channel_set_had_moderation,
    )
    from apps.identity.selectors import realm_subjects
    from apps.orgs.selectors import current_members, is_default_community_organisation

    subject_shape = re.compile(r"[\x21-\x7e]{1,255}")
    workspace = Workspace.objects.get(pk=workspace_id)
    org_id = workspace.organisation_id
    rows = list(
        WorkspaceMemberRestriction.objects.filter(workspace=workspace).select_related("membership")
    )
    is_community_host = is_default_community_organisation(organisation_id=org_id)
    if not rows and not is_community_host:
        return {}

    by_user: dict[UUID, set[str]] = {}
    usable_by_user: dict[UUID, set[str]] = {}
    community_recorded: set[str] = set()
    # A disabled identity can still have an older Matrix session. Keep its
    # subject in removal and mute facts until the workspace restriction is lifted.
    for user_id, subject, is_usable in realm_subjects(organisation_id=org_id):
        if not subject_shape.fullmatch(subject) or subject.startswith("erased:"):
            continue
        by_user.setdefault(user_id, set()).add(subject)
        community_recorded.add(subject)
        if is_usable:
            usable_by_user.setdefault(user_id, set()).add(subject)

    community_revoked: set[str] = set()
    if is_community_host:
        community_recorded |= {
            s
            for s in known_organisation_subjects(organisation_id=org_id)
            if subject_shape.fullmatch(s)
        }
        active_user_ids = {
            user_id for user_id, _role in current_members(organisation_id=org_id).values()
        }
        community_usable_active = set().union(
            *(usable_by_user.get(uid, set()) for uid in active_user_ids)
        )
        community_revoked = community_recorded - community_usable_active

    if not rows and not community_revoked:
        if is_community_host and latest_channel_set_had_moderation(organisation_id=org_id):
            return {"banned_subjects": [], "muted_subjects": []}
        return {}

    banned = set(community_revoked)
    muted: list[dict[str, str]] = []
    for row in rows:
        subjects = by_user.get(row.membership.user_id, set())
        if row.banned or row.kicked:
            banned.update(subjects)
        if row.muted_until is not None and row.muted_until > timezone.now():
            muted.extend(
                {"subject": subject, "expires_at": row.muted_until.isoformat()}
                for subject in subjects
            )
    return {
        "banned_subjects": sorted(banned),
        "muted_subjects": sorted(muted, key=lambda item: item["subject"]),
    }


@transaction.atomic
def admit_redemption(*, verified: VerifiedAccessToken, code: str) -> None:
    link = _link(code, allow_exhausted=True)
    person, _identity_row = _identity(verified, link)
    member = for_user(organisation_id=link.workspace.organisation_id, user_id=person.id, lock=False)
    if member is not None and (member.state != "active" or member.accepted_at is None):
        raise RefusalError(403)
    redeemed = (
        member is not None
        and WorkspaceInviteRedemption.objects.filter(link=link, membership_id=member.id).exists()
    )
    if not redeemed and link.uses_count >= link.max_uses:
        raise RefusalError(404)
    _verify_link_creator(link.workspace, link, check_auto_roles=member is None)
    if member is not None:
        restriction = WorkspaceMemberRestriction.objects.filter(
            workspace_id=link.workspace_id, membership_id=member.id
        ).first()
        if restriction is not None and restriction.banned:
            raise RefusalError(403)
        if member.id == link.created_by_id and (
            link.role == "moderator" or (restriction is not None and restriction.kicked)
        ):
            raise RefusalError(403)
        if restriction is not None and restriction.kicked and redeemed:
            raise RefusalError(403)


def _grant_link_channel(
    workspace: Workspace, channel_id: UUID, membership: WorkspaceMembership
) -> bool:
    from .channel_access import VIEW, resolve
    from .models import ResourcePolicy, ResourcePolicyRule

    channel = Channel.objects.select_for_update().get(pk=channel_id, workspace=workspace)
    access = resolve(channel.id)
    if (
        access.lifecycle not in {"active", "provisioning"}
        or VIEW in access.denied
        or membership.id in access.deny_members
    ):
        raise RefusalError(403)
    already_viewable = _member_view_allowed(
        workspace, access, membership.id, workspace.organisation.authority_revision
    )
    if not already_viewable:
        if channel.policy_mode == Channel.PolicyMode.INHERIT:
            policy = ResourcePolicy.objects.create(
                workspace=workspace, visibility=access.visibility
            )
            for rule in ResourcePolicyRule.objects.filter(policy_id=access.policy_id):
                ResourcePolicyRule.objects.create(
                    policy=policy,
                    kind=rule.kind,
                    membership_id=rule.membership_id,
                    capability=rule.capability,
                )
            Channel.objects.filter(pk=channel.pk).update(
                explicit_policy=policy,
                policy_mode=Channel.PolicyMode.EXPLICIT,
                version=F("version") + 1,
                updated_at=timezone.now(),
            )
        else:
            policy = ResourcePolicy.objects.get(pk=access.policy_id, workspace=workspace)
        ResourcePolicyRule.objects.get_or_create(
            policy=policy, membership_id=membership.id, kind=ResourcePolicyRule.Kind.ALLOW_MEMBER
        )
        if membership.role in ADMINS:
            ChannelNotice.objects.bulk_create(
                [ChannelNotice(channel_id=channel.id, membership_id=membership.id)],
                ignore_conflicts=True,
            )
            return True
    return False


@transaction.atomic
def authorise_link_creation(*, verified: VerifiedAccessToken, organisation_id: UUID) -> None:
    """Pause and current authority gate the initial effect and every stored response replay."""
    workspace, caller = _context(verified, organisation_id, admin=True, lock=False)
    if not can_invite_to_workspace(caller=caller, invites_paused=workspace.invites_paused):
        raise RefusalError(403)
