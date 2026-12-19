"""Operator-only personal reminder dispatcher with delivery-time policy and erasure checks."""

from __future__ import annotations

import logging
import math
import time
from collections.abc import Callable
from dataclasses import dataclass
from datetime import datetime, timedelta
from typing import Any
from uuid import UUID, uuid4

from django.db import connection, transaction
from django.db.models import Q
from django.db.models.functions import Coalesce
from django.utils import timezone

from apps.e2ee.services import has_confidential_room
from apps.orgs.selectors import (
    lock_erasure_cutoff_fences,
    membership_delivery_state,
    organisation_delivery_state,
    privacy_cutoff_reason,
)
from apps.orgs.workspace_members import for_workspace
from apps.workspaces.moderation import member_restrictions
from apps.workspaces.selectors import (
    MatrixTransportError,
    active_partner_agreement_exists,
    configured_matrix_directory_client as configured_matrix_client,
    has_foreign_partner_room_binding,
    is_designated_confidential_channel,
    matrix_directory_resolver_available,
    may_view_channel_for_reminder,
    partner_channel_matrix_room_id,
    undeleted_text_channel_exists,
    verify_channel_room_binding,
    workspace_id_for,
)

from . import services
from .models import PersonalReminder

LOG = logging.getLogger(__name__)
LEASE_TTL_SECONDS = 60
RETRY_BASE_DELAY_SECONDS = 30
RETRY_MAX_DELAY_SECONDS = 900
MAX_RETRY_ATTEMPTS = 10
INFRA_BACKOFF_CAP_ATTEMPTS = 6
DEFER_DIRECTORY_ERROR_CODES = frozenset({"matrix_http_401", "matrix_http_403", "matrix_http_500"})
_monotonic: Callable[[], float] = time.monotonic


def _retry_delay_seconds(attempts: int) -> int:
    exponent = min(max(attempts - 1, 0), 5)
    return min(RETRY_BASE_DELAY_SECONDS * (2**exponent), RETRY_MAX_DELAY_SECONDS)


@dataclass(frozen=True, slots=True)
class ClaimedReminderJob:
    id: UUID
    organisation_id: UUID
    membership_id: UUID
    channel_id: UUID | None
    room_id: str
    lease_id: UUID
    origin_state: str
    retry_attempts: int


def _evaluate_reminder_authority(
    *,
    row: PersonalReminder,
    now: datetime,
    resolved_synapse_room_id: str | None = None,
    check_synapse_binding: bool = False,
) -> tuple[str, str, UUID | None]:
    """Return `(verdict, reason, user_id)` where verdict is `ok|obsolete`."""
    member_row = membership_delivery_state(
        membership_id=row.membership_id, organisation_id=row.organisation_id
    )
    user_id: UUID | None = member_row[0] if member_row is not None else None

    cutoff = privacy_cutoff_reason(organisation_id=row.organisation_id, user_id=user_id)
    if cutoff is not None:
        return "obsolete", cutoff, user_id

    org_row = organisation_delivery_state(organisation_id=row.organisation_id)
    if org_row is None or org_row[0] != "active":
        return "obsolete", "organisation_inactive", user_id

    if (
        member_row is None
        or member_row[2] != "active"
        or member_row[3] is None
        or member_row[4] is not None
        or for_workspace(
            organisation_id=row.organisation_id, membership_id=row.membership_id, lock=False
        )
        is None
    ):
        return "obsolete", "membership_inactive", user_id

    workspace_id = workspace_id_for(organisation_id=row.organisation_id)
    if workspace_id is None:
        return "obsolete", "workspace_absent", user_id

    denied, _ = member_restrictions(workspace_id, row.membership_id, now=now)
    if denied:
        return "obsolete", "member_banned_or_kicked", user_id

    if row.channel_id is None:
        return "obsolete", "channel_binding_required", user_id

    if is_designated_confidential_channel(
        workspace_id=workspace_id, channel_id=row.channel_id
    ) or has_confidential_room(channel_id=row.channel_id, organisation_id=row.organisation_id):
        return "obsolete", "confidential_channel_refused", user_id

    if not undeleted_text_channel_exists(workspace_id=workspace_id, channel_id=row.channel_id):
        return "obsolete", "channel_deleted", user_id

    if check_synapse_binding:
        room_ok, _ = verify_channel_room_binding(
            workspace_id=workspace_id,
            channel_id=row.channel_id,
            room_id=row.room_id,
            resolved_synapse_room_id=resolved_synapse_room_id,
        )
        if not room_ok:
            return "obsolete", "channel_room_mismatch", user_id
    elif row.room_id:
        if has_foreign_partner_room_binding(channel_id=row.channel_id, room_id=row.room_id):
            return "obsolete", "channel_room_mismatch", user_id
        partner_room = partner_channel_matrix_room_id(channel_id=row.channel_id)
        if partner_room is not None and row.room_id != partner_room:
            return "obsolete", "channel_room_mismatch", user_id

    view_verdict = may_view_channel_for_reminder(
        channel_id=row.channel_id,
        organisation_id=row.organisation_id,
        membership_id=row.membership_id,
        authority_revision=org_row[1],
    )
    if view_verdict is None:
        return "obsolete", "channel_policy_unavailable", user_id
    if not view_verdict:
        return "obsolete", "channel_view_denied", user_id

    return "ok", "", user_id


def _due_unresolvable_room_bound_count(
    *,
    organisation_id: UUID | None,
    now: datetime,
) -> int:
    qs = (
        PersonalReminder.objects.annotate(_has_partner=active_partner_agreement_exists())
        .filter(
            state__in=(PersonalReminder.State.PENDING, PersonalReminder.State.SNOOZED),
            remind_at__lte=now,
            channel_id__isnull=False,
            _has_partner=False,
        )
        .exclude(room_id="")
    )
    if organisation_id is not None:
        qs = qs.filter(organisation_id=organisation_id)
    return qs.count()


def _claim_next_reminder(
    *,
    organisation_id: UUID | None = None,
    now: datetime | None = None,
    exclude_ids: set[UUID] | None = None,
    directory_available: bool = True,
) -> tuple[str, ClaimedReminderJob | None]:
    ref = timezone.now() if now is None else now
    with transaction.atomic():
        qs = PersonalReminder.objects.select_for_update(skip_locked=True).filter(
            (
                Q(
                    state__in=(PersonalReminder.State.PENDING, PersonalReminder.State.SNOOZED),
                    remind_at__lte=ref,
                )
                & (Q(retry_after__isnull=True) | Q(retry_after__lte=ref))
            )
            | Q(state=PersonalReminder.State.IN_FLIGHT, lease_expires_at__lte=ref)
        )
        if not directory_available:
            # Skip non-partner room-bound reminders without leasing or churning them when
            # Synapse room resolution is unavailable; room-less and active-partner reminders
            # remain immediately claimable without starvation.
            qs = qs.annotate(_has_partner=active_partner_agreement_exists()).filter(
                Q(room_id="") | Q(channel_id__isnull=True) | Q(_has_partner=True)
            )
        if organisation_id is not None:
            qs = qs.filter(organisation_id=organisation_id)
        if exclude_ids:
            qs = qs.exclude(pk__in=exclude_ids)
        row = qs.order_by(
            Coalesce("retry_after", "lease_expires_at", "remind_at"),
            "remind_at",
            "id",
        ).first()
        if row is None:
            return "empty", None

        verdict, _, _ = _evaluate_reminder_authority(row=row, now=ref)
        if verdict != "ok":
            PersonalReminder.objects.filter(pk=row.pk).update(
                state=PersonalReminder.State.OBSOLETE,
                lease_id=None,
                lease_expires_at=None,
                retry_after=None,
                updated_at=ref,
            )
            return "obsoleted", None

        reclaimed_expired_lease = row.state == PersonalReminder.State.IN_FLIGHT
        origin_state = (
            row.state
            if row.state in (PersonalReminder.State.PENDING, PersonalReminder.State.SNOOZED)
            else PersonalReminder.State.PENDING
        )
        effective_attempts = (
            row.retry_attempts + 1 if reclaimed_expired_lease else row.retry_attempts
        )
        if reclaimed_expired_lease and effective_attempts >= MAX_RETRY_ATTEMPTS:
            PersonalReminder.objects.filter(pk=row.pk).update(
                state=PersonalReminder.State.OBSOLETE,
                lease_id=None,
                lease_expires_at=None,
                retry_after=None,
                retry_attempts=effective_attempts,
                updated_at=ref,
            )
            LOG.warning(
                f"dispatch_reminders_dead_letter reason=lease_expired attempts={effective_attempts}",
            )
            return "obsoleted", None
        lease = uuid4()
        expires_at = ref + timedelta(seconds=LEASE_TTL_SECONDS)
        PersonalReminder.objects.filter(pk=row.pk).update(
            state=PersonalReminder.State.IN_FLIGHT,
            lease_id=lease,
            lease_expires_at=expires_at,
            retry_after=None,
            retry_attempts=effective_attempts,
            updated_at=ref,
        )
        return (
            "claimed",
            ClaimedReminderJob(
                id=row.id,
                organisation_id=row.organisation_id,
                membership_id=row.membership_id,
                channel_id=row.channel_id,
                room_id=row.room_id,
                lease_id=lease,
                origin_state=origin_state,
                retry_attempts=effective_attempts,
            ),
        )


def _release_reminder_lease(
    job: ClaimedReminderJob,
    *,
    now: datetime | None = None,
    count_toward_cap: bool = True,
    reason: str = "unexpected_error",
) -> str:
    ref = timezone.now() if now is None else now
    next_attempts = job.retry_attempts + 1
    exhausted = count_toward_cap and next_attempts >= MAX_RETRY_ATTEMPTS
    with transaction.atomic():
        if exhausted:
            updated = PersonalReminder.objects.filter(
                pk=job.id,
                state=PersonalReminder.State.IN_FLIGHT,
                lease_id=job.lease_id,
            ).update(
                state=PersonalReminder.State.OBSOLETE,
                lease_id=None,
                lease_expires_at=None,
                retry_after=None,
                retry_attempts=next_attempts,
                updated_at=ref,
            )
            if updated:
                LOG.warning(
                    f"dispatch_reminders_dead_letter reason={reason} attempts={next_attempts}",
                )
            return "obsoleted" if updated else "none"
        persisted_attempts = (
            next_attempts
            if count_toward_cap
            else max(job.retry_attempts, min(next_attempts, INFRA_BACKOFF_CAP_ATTEMPTS))
        )
        retry_after = ref + timedelta(seconds=_retry_delay_seconds(persisted_attempts))
        updated = PersonalReminder.objects.filter(
            pk=job.id,
            state=PersonalReminder.State.IN_FLIGHT,
            lease_id=job.lease_id,
        ).update(
            state=job.origin_state,
            lease_id=None,
            lease_expires_at=None,
            retry_after=retry_after,
            retry_attempts=persisted_attempts,
            updated_at=ref,
        )
    return "retryable" if updated else "none"


def dispatch_reminders(
    *,
    organisation_id: UUID | None = None,
    max_jobs: int = 25,
    budget_s: float | None = None,
    matrix_client: Any | None = None,
    mid_flight_hook: Callable[[ClaimedReminderJob], None] | None = None,
) -> dict[str, int]:
    """Drain up to `max_jobs` due personal reminders, emitting inbox notifications + push wakeups."""
    if connection.in_atomic_block:
        raise RuntimeError("dispatch_reminders must run outside an enclosing atomic transaction")
    if type(max_jobs) is not int or not 1 <= max_jobs <= 100:
        raise ValueError("max_jobs must be between 1 and 100")
    if budget_s is not None and (
        isinstance(budget_s, bool)
        or not isinstance(budget_s, (int, float))
        or not math.isfinite(budget_s)
        or not 0 < budget_s <= 300
    ):
        raise ValueError("budget_s must be greater than 0 and at most 300 seconds")

    active_matrix_client = (
        matrix_client if matrix_client is not None else configured_matrix_client()
    )
    directory_available = matrix_directory_resolver_available(active_matrix_client)
    deadline = _monotonic() + float(budget_s) if budget_s is not None else None
    skipped_ids: set[UUID] = set()
    counts: dict[str, int] = {"fired": 0, "obsoleted": 0, "retryable": 0}
    for _ in range(max_jobs):
        if deadline is not None and _monotonic() >= deadline:
            break
        status, job = _claim_next_reminder(
            organisation_id=organisation_id,
            exclude_ids=skipped_ids,
            directory_available=directory_available,
        )
        if status == "empty":
            break
        if status == "obsoleted":
            counts["obsoleted"] += 1
            continue
        if job is None or connection.in_atomic_block:
            raise RuntimeError("claimed reminder job invariant violated")

        try:
            resolved_synapse_room_id: str | None = None
            if job.channel_id is not None and job.room_id:
                partner_room = partner_channel_matrix_room_id(channel_id=job.channel_id)
                if partner_room is not None:
                    # Keep partner-derived authority separate from Synapse directory resolution:
                    # final verification re-queries the active partner agreement inside the commit tx.
                    resolved_synapse_room_id = None
                elif not directory_available or active_matrix_client is None:
                    # Partner bridge disappeared between claim and lookup while Synapse is unavailable.
                    outcome = _release_reminder_lease(
                        job, count_toward_cap=False, reason="directory_unavailable"
                    )
                    if outcome == "retryable":
                        skipped_ids.add(job.id)
                        counts["retryable"] += 1
                    elif outcome == "obsoleted":
                        counts["obsoleted"] += 1
                    continue
                else:
                    try:
                        if connection.in_atomic_block:
                            raise RuntimeError(
                                "Synapse channel lookup must run outside transaction.atomic()"
                            )
                        raw_resolved = active_matrix_client.resolve_channel_room(job.channel_id)
                        resolved_synapse_room_id = (
                            raw_resolved if isinstance(raw_resolved, str) and raw_resolved else None
                        )
                    except MatrixTransportError as exc:
                        if exc.retryable or exc.code in DEFER_DIRECTORY_ERROR_CODES:
                            outcome = _release_reminder_lease(
                                job, count_toward_cap=False, reason=exc.code
                            )
                            if outcome == "retryable":
                                skipped_ids.add(job.id)
                                counts["retryable"] += 1
                            elif outcome == "obsoleted":
                                counts["obsoleted"] += 1
                            continue
                        resolved_synapse_room_id = None

            if mid_flight_hook is not None:
                mid_flight_hook(job)

            with transaction.atomic():
                now_fire = timezone.now()
                row = PersonalReminder.objects.select_for_update().filter(pk=job.id).first()
                if row is None:
                    counts["obsoleted"] += 1
                    continue
                if row.state != PersonalReminder.State.IN_FLIGHT or row.lease_id != job.lease_id:
                    continue

                verdict, _, user_id = _evaluate_reminder_authority(
                    row=row,
                    now=now_fire,
                    resolved_synapse_room_id=resolved_synapse_room_id,
                    check_synapse_binding=True,
                )
                if verdict != "ok":
                    PersonalReminder.objects.filter(
                        pk=job.id,
                        state=PersonalReminder.State.IN_FLIGHT,
                        lease_id=job.lease_id,
                    ).update(
                        state=PersonalReminder.State.OBSOLETE,
                        lease_id=None,
                        lease_expires_at=None,
                        retry_after=None,
                        updated_at=now_fire,
                    )
                    counts["obsoleted"] += 1
                    continue

                if user_id is not None:
                    lock_erasure_cutoff_fences(organisation_id=row.organisation_id, user_id=user_id)
                if (
                    privacy_cutoff_reason(organisation_id=row.organisation_id, user_id=user_id)
                    is not None
                ):
                    PersonalReminder.objects.filter(
                        pk=job.id,
                        state=PersonalReminder.State.IN_FLIGHT,
                        lease_id=job.lease_id,
                    ).update(
                        state=PersonalReminder.State.OBSOLETE,
                        lease_id=None,
                        lease_expires_at=None,
                        retry_after=None,
                        updated_at=now_fire,
                    )
                    counts["obsoleted"] += 1
                    continue

                notif = services.record(
                    organisation_id=row.organisation_id,
                    membership_id=row.membership_id,
                    kind="reminder",
                    resource_id=row.id,
                )
                PersonalReminder.objects.filter(
                    pk=job.id,
                    state=PersonalReminder.State.IN_FLIGHT,
                    lease_id=job.lease_id,
                ).update(
                    state=PersonalReminder.State.FIRED,
                    notification_id=notif.id,
                    lease_id=None,
                    lease_expires_at=None,
                    retry_after=None,
                    updated_at=now_fire,
                )
                counts["fired"] += 1
        except Exception as exc:  # noqa: BLE001 - isolate single poison-pill row with durable backoff
            LOG.error(f"dispatch_reminders_failed error={type(exc).__name__}")
            outcome = _release_reminder_lease(job, count_toward_cap=True, reason=type(exc).__name__)
            if outcome == "retryable":
                skipped_ids.add(job.id)
                counts["retryable"] += 1
            elif outcome == "obsoleted":
                counts["obsoleted"] += 1

    if not directory_available:
        deferred_unconfigured = _due_unresolvable_room_bound_count(
            organisation_id=organisation_id,
            now=timezone.now(),
        )
        if deferred_unconfigured > 0:
            counts["retryable"] += deferred_unconfigured
            LOG.warning(
                "dispatch_reminders deferred=%d room-bound reminders because Matrix directory "
                "resolution is unconfigured or incomplete",
                deferred_unconfigured,
            )

    return counts
