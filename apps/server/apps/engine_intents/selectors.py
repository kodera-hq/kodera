"""Tenant agent reads for the tenant status view."""

from datetime import datetime
from uuid import UUID

from django.db.models import Exists, OuterRef

from .models import (
    EngineAgentCredential,
    EngineChannelSet,
    EngineChannelSetHead,
    EngineKnownSubject,
    EngineMemberSet,
)


def organisation_has_member_set_exists(*, organisation_id_field: str = "organisation_id") -> Exists:
    """Correlate recorded member-set existence with an outer organisation field."""
    return Exists(EngineMemberSet.objects.filter(organisation_id=OuterRef(organisation_id_field)))


def last_heartbeat(*, organisation_id: UUID, tenant_id: UUID) -> datetime | None:
    """The newest pull by an active credential serving this tenant; failing one, by an active
    credential serving the organisation as a whole. None when neither has pulled."""
    active = EngineAgentCredential.objects.filter(
        organisation_id=organisation_id, state="active", last_seen_at__isnull=False
    ).order_by("-last_seen_at")
    seen: datetime | None = (
        active.filter(tenant_ref=tenant_id).values_list("last_seen_at", flat=True).first()
    )
    if seen is None:
        seen = active.filter(tenant_ref__isnull=True).values_list("last_seen_at", flat=True).first()
    return seen


def erased_user_ids(*, organisation_id: UUID, user_ids: set[UUID]) -> set[UUID]:
    """People recorded as GDPR-erased in `organisation_id`."""
    if not user_ids:
        return set()
    return set(
        EngineKnownSubject.objects.filter(
            organisation_id=organisation_id,
            user_id__in=user_ids,
            erased_at__isnull=False,
        ).values_list("user_id", flat=True)
    )


def known_organisation_subjects(*, organisation_id: UUID) -> set[str]:
    """Every non-tombstoned subject ever recorded in `EngineKnownSubject` for `organisation_id`."""
    return set(
        EngineKnownSubject.objects.filter(organisation_id=organisation_id)
        .exclude(subject__startswith="erased:")
        .values_list("subject", flat=True)
    )


def latest_channel_set_had_moderation(*, organisation_id: UUID) -> bool:
    """Whether the organisation's latest recorded `EngineChannelSet` carried `banned_subjects`."""
    latest = (
        EngineChannelSet.objects.filter(organisation_id=organisation_id)
        .order_by("-revision")
        .values_list("moderation", flat=True)
        .first()
    )
    return bool(isinstance(latest, dict) and "banned_subjects" in latest)


def has_active_tenant_agent_credential(*, organisation_id: UUID, tenant_id: UUID) -> bool:
    """Whether an active, unrevoked credential is enrolled for `(organisation_id, tenant_id)`."""
    return EngineAgentCredential.objects.filter(
        organisation_id=organisation_id,
        tenant_ref=tenant_id,
        state="active",
        revoked_at__isnull=True,
    ).exists()


def channel_set_head_revision(*, organisation_id: UUID) -> int | None:
    """Current `EngineChannelSetHead.revision` for `organisation_id`, or `None` if uninitialised."""
    rev = (
        EngineChannelSetHead.objects.filter(organisation_id=organisation_id)
        .values_list("revision", flat=True)
        .first()
    )
    return int(rev) if rev is not None else None
