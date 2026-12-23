"""Member-to-member blocks: private to the member who made them, enforced by each client.

A block changes nothing for the blocked member and is never shown to them or to an administrator.
Clients hide the blocked member's content by `membershipId` or `matrixUserId`.
"""

from __future__ import annotations

from datetime import datetime
from typing import Any
from uuid import UUID

from django.core import signing
from django.db import IntegrityError, transaction
from django.db.models import Q

from apps.orgs.selectors import has_privacy_cutoff
from core.api.pagination import clamp_page_rows
from services.identity.access_tokens import VerifiedAccessToken

from .matrix_senders import matrix_user_ids_by_user
from .models import WorkspaceUserBlock
from .moderation import RefusalError, _audit, _context, _target, _target_context

CURSOR_MAX_AGE_S = 3600
CURSOR_MAX_LENGTH = 512
CHECK_VIOLATION = "23514"


def block_wire(row: WorkspaceUserBlock, matrix_user_id: str | None) -> dict[str, Any]:
    return {
        "id": str(row.id),
        "membershipId": str(row.blocked_id),
        "matrixUserId": matrix_user_id,
        "createdAt": row.created_at.isoformat(),
    }


def _anchor(cursor: str, salt: str) -> tuple[datetime, UUID]:
    if not cursor or len(cursor) > CURSOR_MAX_LENGTH:
        raise RefusalError(400)
    try:
        created_at, row_id = signing.loads(cursor, salt=salt, max_age=CURSOR_MAX_AGE_S)
        return datetime.fromisoformat(created_at), UUID(row_id)
    except (signing.BadSignature, ValueError, TypeError, AttributeError):
        raise RefusalError(400) from None


@transaction.atomic
def list_blocks(
    *, verified: VerifiedAccessToken, organisation_id: UUID, cursor: str | None, limit: int
) -> dict[str, Any]:
    """The caller's own blocks, newest first. It takes no lock: clients read it at every start."""
    workspace, caller = _context(verified, organisation_id, lock=False)
    if type(limit) is not int or not 1 <= limit <= 200:
        raise RefusalError(400)
    salt = f"workspace-page:blocks:{workspace.id}:{caller.membership_id}"
    rows = WorkspaceUserBlock.objects.filter(
        workspace=workspace, blocker_id=caller.membership_id
    ).select_related("blocked")
    if cursor is not None:
        # The cursor holds the position itself, so unblocking its row does not break the walk.
        created_at, row_id = _anchor(cursor, salt)
        rows = rows.filter(Q(created_at__lt=created_at) | Q(created_at=created_at, id__lt=row_id))
    selected = list(rows.order_by("-created_at", "-id")[: limit + 1])
    matrix_ids = matrix_user_ids_by_user(
        organisation_id, {row.blocked.user_id for row in selected[:limit]}
    )
    emitted, data, more = clamp_page_rows(
        selected,
        limit=limit,
        render=lambda row: block_wire(row, matrix_ids.get(row.blocked.user_id)),
    )
    return {
        "data": data,
        "has_more": more,
        "next_cursor": signing.dumps(
            [emitted[-1].created_at.isoformat(), str(emitted[-1].id)], salt=salt
        )
        if more and emitted
        else None,
    }


@transaction.atomic
def create_block(
    *, verified: VerifiedAccessToken, organisation_id: UUID, target_id: UUID, request_id: str
) -> tuple[dict[str, Any], bool]:
    """Block one current member; the flag is false when the caller had already blocked them."""
    workspace, caller, target = _target_context(verified, organisation_id, target_id)
    if target.id == caller.membership_id:
        raise RefusalError(422)
    blocker = _target(workspace, caller.membership_id)
    if any(
        has_privacy_cutoff(organisation_id=organisation_id, user_id=user_id)
        for user_id in (blocker.user_id, target.user_id)
    ):
        raise RefusalError(404)
    try:
        row, created = WorkspaceUserBlock.objects.get_or_create(
            workspace=workspace, blocker_id=blocker.id, blocked_id=target.id
        )
    except IntegrityError as error:
        # The table's scope and cutoff triggers check again under their own locks. A departure or
        # an erasure that commits after the checks above gets the same answer as one before them.
        if getattr(error.__cause__, "sqlstate", None) != CHECK_VIOLATION:
            raise
        raise RefusalError(404) from None
    if created:
        # The block's own id only: administrators read this log, and whom a member blocks is private.
        _audit(workspace, caller.identity_id, "workspace.user_block.created", row.id, request_id)
    matrix_ids = matrix_user_ids_by_user(organisation_id, {target.user_id})
    return block_wire(row, matrix_ids.get(target.user_id)), created


@transaction.atomic
def delete_block(
    *, verified: VerifiedAccessToken, organisation_id: UUID, target_id: UUID, request_id: str
) -> None:
    """Remove the caller's block. The blocked member may have left since, so only the row counts."""
    workspace, caller = _context(verified, organisation_id)
    row = WorkspaceUserBlock.objects.filter(
        workspace=workspace, blocker_id=caller.membership_id, blocked_id=target_id
    ).first()
    if row is None:
        raise RefusalError(404)
    row_id = row.id
    row.delete()
    _audit(workspace, caller.identity_id, "workspace.user_block.deleted", row_id, request_id)
