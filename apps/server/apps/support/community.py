"""Community support tickets with database-serialized per-person quotas and safe triage."""

from django.db import connection, transaction
from django.utils import timezone

from apps.audit.services import record_support_ticket_opened
from apps.identity.community import community_identity, lock_person
from apps.orgs.community import community_member, ensure_community_membership
from services.identity.access_tokens import VerifiedAccessToken

from .models import SupportTicket
from .tickets import (
    PER_IDENTITY,
    WINDOW,
    TicketCallerUnknownError,
    TicketInputError,
    TicketRateLimitedError,
    TicketRequest,
    _recent,
    _retry_after,
    is_address,
)
from .triage import classify_support_ticket

PER_COMMUNITY_ORGANISATION = 200


class CommunitySupportForbiddenError(Exception):
    pass


@transaction.atomic
def open_community_ticket(
    *, verified: VerifiedAccessToken, request: TicketRequest, request_id: str = "community-support"
) -> dict[str, str]:
    caller = community_member(verified=verified)
    if caller is None:
        raise CommunitySupportForbiddenError()
    principal, member = caller
    # Serialize per-person and community-wide hourly quotas in deterministic lock order.
    lock_person(principal.user_id)
    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT pg_advisory_xact_lock(hashtextextended('support_tickets:' || %s::text, 0))",
            [str(member.organisation_id)],
        )
    if community_member(verified=verified) is None:
        raise CommunitySupportForbiddenError()
    if (
        request.organisation_id not in (None, member.organisation_id)
        or request.tenant_id is not None
    ):
        raise TicketInputError()
    now = timezone.now()
    since = now - WINDOW
    waits = [
        _retry_after(
            _recent(SupportTicket.objects.filter(created_by__user_id=principal.user_id), since),
            PER_IDENTITY,
            now,
        ),
        _retry_after(
            _recent(SupportTicket.objects.filter(organisation_id=member.organisation_id), since),
            PER_COMMUNITY_ORGANISATION,
            now,
        ),
    ]
    if any(wait is not None for wait in waits):
        raise TicketRateLimitedError(max(wait for wait in waits if wait is not None))
    raw_email = principal.user.email
    safe_reply_to = raw_email if isinstance(raw_email, str) and is_address(raw_email) else None
    ticket = SupportTicket.objects.create(
        organisation_id=member.organisation_id,
        created_by_id=principal.id,
        subject=request.subject,
        body=request.body,
        category=request.category,
        severity=request.severity,
        locale=request.locale,
        reply_to_email=safe_reply_to,
        contact_email=request.contact_email,
    )
    record_support_ticket_opened(
        organisation_id=member.organisation_id,
        ticket_id=ticket.id,
        actor_id=principal.id,
        request_id=request_id,
        category=ticket.category,
        severity=ticket.severity,
    )
    verdict = classify_support_ticket(ticket)
    return {
        "id": str(ticket.id),
        "state": ticket.state,
        "priority": verdict.priority,
        "queue": verdict.queue,
        "confirmation": "ticket-created",
    }


def authorise_community_support(*, verified: VerifiedAccessToken) -> None:
    ensure_community_membership(verified=verified)
    if community_member(verified=verified) is not None:
        return
    if community_identity(verified) is None:
        raise TicketCallerUnknownError()
    raise CommunitySupportForbiddenError()
