"""Identity projections for workspace deletion admission and inactivity cutoff."""

from dataclasses import dataclass
from uuid import UUID

from django.db.models import Q

from .models import Identity, User


@dataclass(frozen=True, slots=True)
class LifecycleIdentity:
    id: UUID
    issuer: str
    subject: str


def active_workspace_identities(
    *, user_id: UUID, organisation_id: UUID, issuer: str
) -> tuple[LifecycleIdentity, ...]:
    """Read current enabled identities without exposing identity model instances."""
    return tuple(
        LifecycleIdentity(*row)
        for row in Identity.objects.filter(
            user_id=user_id,
            organisation_id=organisation_id,
            issuer=issuer,
            enabled=True,
            deleted_at__isnull=True,
        ).values_list("id", "issuer", "subject")
    )


def first_active_workspace_identity_id(*, user_id: UUID, organisation_id: UUID) -> UUID | None:
    return (
        Identity.objects.filter(
            user_id=user_id,
            organisation_id=organisation_id,
            enabled=True,
            deleted_at__isnull=True,
        )
        .order_by("id")
        .values_list("id", flat=True)
        .first()
    )


def deletion_requester_is_revoked(
    *, user_id: UUID, organisation_id: UUID, issuer: str, subject: str
) -> bool:
    """Keep purge pseudonyms readable, but honor person and other-workspace revocations."""
    revoked = (
        Identity.objects.filter(issuer=issuer, subject=subject)
        .filter(Q(enabled=False) | Q(deleted_at__isnull=False))
        .exclude(organisation_id=organisation_id)
        .exists()
    )
    person = User.objects.filter(pk=user_id).first()
    return (
        person is None
        or revoked
        or person.deleted_at is not None
        or (not person.enabled and not person.email.startswith("erased:"))
    )
