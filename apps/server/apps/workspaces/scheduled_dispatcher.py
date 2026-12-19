"""Operator-only Send Later scheduled message dispatcher with lock-free Matrix replay."""

from __future__ import annotations

import importlib
import logging
import math
import time
from collections.abc import Callable
from dataclasses import dataclass
from datetime import datetime, timedelta
from typing import Any, Protocol
from uuid import UUID, uuid4

from django.conf import settings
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

from .channel_access import permits_channel_post
from .models import Channel, ScheduledMessage
from .moderation import member_restrictions
from .selectors import (
    MatrixTransportError,
    SynapseRoomDirectoryClient,
    has_foreign_partner_room_binding,
    is_designated_confidential_channel,
    matrix_directory_resolver_available,
    partner_channel_matrix_room_id,
    verify_channel_room_binding,
)

LEASE_TTL_SECONDS = 60
RETRY_BASE_DELAY_SECONDS = 30
RETRY_MAX_DELAY_SECONDS = 900
MAX_RETRY_ATTEMPTS = 10
INFRA_BACKOFF_CAP_ATTEMPTS = 6
_monotonic: Callable[[], float] = time.monotonic


def _retry_delay_seconds(attempts: int) -> int:
    exponent = min(max(attempts - 1, 0), 5)
    return min(RETRY_BASE_DELAY_SECONDS * (2**exponent), RETRY_MAX_DELAY_SECONDS)


class MatrixReplayTransport(Protocol):
    def send_message(self, *, room_id: str, txn_id: str, content: dict[str, Any]) -> str: ...


class MatrixReplayClient(SynapseRoomDirectoryClient):
    """Idempotent Synapse room/thread message sender and compensating redactor."""

    def send_message(self, *, room_id: str, txn_id: str, content: dict[str, Any]) -> str:
        _, answer = self._call(
            "PUT",
            f"/_matrix/client/v3/rooms/{self._q(room_id)}/send/m.room.message/{self._q(txn_id)}",
            content,
        )
        event_id = answer.get("event_id") if isinstance(answer, dict) else None
        if not isinstance(event_id, str) or not event_id.startswith("$"):
            raise MatrixTransportError("matrix_event_id_invalid", retryable=False)
        return event_id

    def redact_message(
        self,
        *,
        room_id: str,
        event_id: str,
        txn_id: str,
        reason: str = "authority_revoked",
    ) -> str | None:
        _, answer = self._call(
            "PUT",
            f"/_matrix/client/v3/rooms/{self._q(room_id)}/redact/{self._q(event_id)}/{self._q(txn_id)}",
            {"reason": reason[:200]},
            ok=(200, 404),
        )
        if isinstance(answer, dict) and isinstance(answer.get("event_id"), str):
            return answer["event_id"]
        return None


def configured_matrix_client() -> Any | None:
    """Instantiate the configured Synapse room-directory / replay client if available."""
    transport_factory = getattr(settings, "KODERA_MATRIX_REPLAY_TRANSPORT_FACTORY", None)
    if callable(transport_factory):
        return transport_factory()
    if isinstance(transport_factory, str) and transport_factory:
        module_name, _, attribute = transport_factory.rpartition(".")
        if module_name and attribute:
            try:
                factory = getattr(importlib.import_module(module_name), attribute)
            except (ImportError, AttributeError):
                return None
            if callable(factory):
                return factory()
        return None
    synapse_url = getattr(settings, "KODERA_SYNAPSE_URL", None)
    synapse_token = getattr(settings, "KODERA_SYNAPSE_ADMIN_TOKEN", None)
    synapse_server = str(getattr(settings, "KODERA_SYNAPSE_SERVER_NAME", "") or "")
    if (
        isinstance(synapse_url, str)
        and synapse_url
        and isinstance(synapse_token, str)
        and synapse_token
    ):
        return MatrixReplayClient(synapse_url, synapse_token, synapse_server)
    return None


def try_compensating_redact(
    matrix_client: Any,
    *,
    room_id: str,
    event_id: str,
    txn_id: str,
    reason: str,
) -> None:
    """Best-effort Matrix redaction when authority or GDPR erasure revokes a mid-flight send."""
    redact_fn = getattr(matrix_client, "redact_message", None)
    if callable(redact_fn):
        try:
            redact_fn(room_id=room_id, event_id=event_id, txn_id=txn_id, reason=reason)
        except Exception:  # noqa: BLE001 - best-effort compensating redaction before refusing
            logging.getLogger(__name__).warning(
                "compensating_scheduled_redaction_failed room_id=%s event_id=%s",
                room_id,
                event_id,
            )


@dataclass(frozen=True, slots=True)
class ClaimedScheduledJob:
    id: UUID
    organisation_id: UUID
    workspace_id: UUID
    channel_id: UUID | None
    room_id: str
    author_id: UUID
    body: str
    mentions: tuple[str, ...]
    thread_root_event_id: str
    matrix_txn_id: str
    lease_id: UUID
    retry_attempts: int


def _evaluate_delivery_authority(
    *,
    row: ScheduledMessage,
    now: datetime,
    resolved_synapse_room_id: str | None = None,
    check_synapse_binding: bool = False,
    expected_room_id: str = "",
) -> tuple[str, str, UUID | None]:
    """Return `(verdict, reason, author_user_id)` where verdict is `ok|refused_policy|obsolete`."""
    member_row = membership_delivery_state(
        membership_id=row.author_id, organisation_id=row.organisation_id
    )
    author_user_id: UUID | None = member_row[0] if member_row is not None else None

    cutoff_reason = privacy_cutoff_reason(
        organisation_id=row.organisation_id, user_id=author_user_id
    )
    if cutoff_reason is not None:
        return "obsolete", cutoff_reason, author_user_id

    org_row = organisation_delivery_state(organisation_id=row.organisation_id)
    if org_row is None or org_row[0] != "active":
        return "refused_policy", "organisation_inactive", author_user_id

    if (
        member_row is None
        or member_row[2] != "active"
        or member_row[3] is None
        or member_row[4] is not None
        or for_workspace(
            organisation_id=row.organisation_id, membership_id=row.author_id, lock=False
        )
        is None
    ):
        return "refused_policy", "membership_inactive", author_user_id

    denied, muted = member_restrictions(row.workspace_id, row.author_id, now=now)
    if denied:
        return "refused_policy", "member_banned_or_kicked", author_user_id
    if muted:
        return "refused_policy", "member_muted", author_user_id

    if row.channel_id is None:
        return "refused_policy", "channel_binding_required", author_user_id

    if is_designated_confidential_channel(
        workspace_id=row.workspace_id, channel_id=row.channel_id
    ) or has_confidential_room(channel_id=row.channel_id, organisation_id=row.organisation_id):
        return "refused_policy", "confidential_channel_refused", author_user_id

    if not Channel.objects.filter(
        id=row.channel_id,
        workspace_id=row.workspace_id,
        kind="text",
        lifecycle="active",
    ).exists():
        return "refused_policy", "channel_unavailable", author_user_id

    if check_synapse_binding:
        room_ok, _ = verify_channel_room_binding(
            workspace_id=row.workspace_id,
            channel_id=row.channel_id,
            room_id=row.room_id or expected_room_id,
            resolved_synapse_room_id=resolved_synapse_room_id,
        )
        if not room_ok:
            return "refused_policy", "channel_room_mismatch", author_user_id
    elif row.room_id:
        if has_foreign_partner_room_binding(channel_id=row.channel_id, room_id=row.room_id):
            return "refused_policy", "channel_room_mismatch", author_user_id
        partner_room = partner_channel_matrix_room_id(channel_id=row.channel_id)
        if partner_room is not None and row.room_id != partner_room:
            return "refused_policy", "channel_room_mismatch", author_user_id

    if not permits_channel_post(
        channel_id=row.channel_id,
        membership_id=row.author_id,
        organisation_id=row.organisation_id,
        member_org_role=str(member_row[1]),
        authority_revision=int(org_row[1]),
    ):
        return "refused_policy", "channel_post_denied", author_user_id

    return "ok", "", author_user_id


def _build_matrix_content(job: ClaimedScheduledJob) -> dict[str, Any]:
    content: dict[str, Any] = {
        "msgtype": "m.text",
        "body": job.body,
        "io.kodera.scheduled_message_id": str(job.id),
        "io.kodera.author_membership_id": str(job.author_id),
    }
    if job.mentions:
        content["io.kodera.mention_membership_ids"] = list(job.mentions)
    if job.thread_root_event_id:
        content["m.relates_to"] = {
            "rel_type": "m.thread",
            "event_id": job.thread_root_event_id,
            "is_falling_back": True,
            "m.in_reply_to": {"event_id": job.thread_root_event_id},
        }
    return content


def _claim_next(
    *,
    organisation_id: UUID | None = None,
    now: datetime | None = None,
    exclude_ids: set[UUID] | None = None,
) -> tuple[str, ClaimedScheduledJob | None]:
    """Claim one due scheduled message or transition it immediately if revoked/erased."""
    ref = timezone.now() if now is None else now
    with transaction.atomic():
        qs = ScheduledMessage.objects.select_for_update(skip_locked=True).filter(
            (
                Q(state=ScheduledMessage.State.PENDING, deliver_at__lte=ref)
                & (Q(retry_after__isnull=True) | Q(retry_after__lte=ref))
            )
            | Q(state=ScheduledMessage.State.IN_FLIGHT, lease_expires_at__lte=ref)
        )
        if organisation_id is not None:
            qs = qs.filter(organisation_id=organisation_id)
        if exclude_ids:
            qs = qs.exclude(pk__in=exclude_ids)
        row = qs.order_by(
            Coalesce("retry_after", "lease_expires_at", "deliver_at"),
            "deliver_at",
            "id",
        ).first()
        if row is None:
            return "empty", None

        verdict, reason, _ = _evaluate_delivery_authority(row=row, now=ref)
        if verdict == "obsolete":
            ScheduledMessage.objects.filter(pk=row.pk).update(
                state=ScheduledMessage.State.OBSOLETE,
                lease_id=None,
                lease_expires_at=None,
                retry_after=None,
                failure_reason=reason,
                updated_at=ref,
            )
            return "obsoleted", None
        if verdict == "refused_policy":
            ScheduledMessage.objects.filter(pk=row.pk).update(
                state=ScheduledMessage.State.REFUSED_POLICY,
                lease_id=None,
                lease_expires_at=None,
                retry_after=None,
                failure_reason=reason,
                updated_at=ref,
            )
            return "refused_policy", None

        reclaimed_expired_lease = row.state == ScheduledMessage.State.IN_FLIGHT
        effective_attempts = (
            row.retry_attempts + 1 if reclaimed_expired_lease else row.retry_attempts
        )
        if reclaimed_expired_lease and effective_attempts >= MAX_RETRY_ATTEMPTS:
            ScheduledMessage.objects.filter(pk=row.pk).update(
                state=ScheduledMessage.State.REFUSED_POLICY,
                lease_id=None,
                lease_expires_at=None,
                retry_after=None,
                retry_attempts=effective_attempts,
                failure_reason="max_retries_exceeded:lease_expired",
                updated_at=ref,
            )
            logging.getLogger(__name__).warning(
                f"dispatch_scheduled_dead_letter reason=lease_expired attempts={effective_attempts}",
            )
            return "refused_policy", None
        lease = uuid4()
        expires_at = ref + timedelta(seconds=LEASE_TTL_SECONDS)
        ScheduledMessage.objects.filter(pk=row.pk).update(
            state=ScheduledMessage.State.IN_FLIGHT,
            lease_id=lease,
            lease_expires_at=expires_at,
            retry_after=None,
            retry_attempts=effective_attempts,
            updated_at=ref,
        )
        mentions = (
            tuple(str(m) for m in row.mentions_json if isinstance(m, str))
            if isinstance(row.mentions_json, list)
            else ()
        )
        return (
            "claimed",
            ClaimedScheduledJob(
                id=row.id,
                organisation_id=row.organisation_id,
                workspace_id=row.workspace_id,
                channel_id=row.channel_id,
                room_id=row.room_id,
                author_id=row.author_id,
                body=row.body,
                mentions=mentions,
                thread_root_event_id=row.thread_root_event_id,
                matrix_txn_id=row.matrix_txn_id,
                lease_id=lease,
                retry_attempts=effective_attempts,
            ),
        )


def _release_scheduled_lease(
    job: ClaimedScheduledJob,
    *,
    reason: str,
    now: datetime | None = None,
    count_toward_cap: bool = True,
) -> str:
    ref = timezone.now() if now is None else now
    next_attempts = job.retry_attempts + 1
    exhausted = count_toward_cap and next_attempts >= MAX_RETRY_ATTEMPTS
    with transaction.atomic():
        if exhausted:
            detail = f"max_retries_exceeded:{reason}"[:128]
            updated = ScheduledMessage.objects.filter(
                pk=job.id,
                state=ScheduledMessage.State.IN_FLIGHT,
                lease_id=job.lease_id,
            ).update(
                state=ScheduledMessage.State.REFUSED_POLICY,
                lease_id=None,
                lease_expires_at=None,
                retry_after=None,
                retry_attempts=next_attempts,
                failure_reason=detail,
                updated_at=ref,
            )
            if updated:
                logging.getLogger(__name__).warning(
                    f"dispatch_scheduled_dead_letter reason={reason} attempts={next_attempts}",
                )
            return "refused_policy" if updated else "none"
        persisted_attempts = (
            next_attempts
            if count_toward_cap
            else max(job.retry_attempts, min(next_attempts, INFRA_BACKOFF_CAP_ATTEMPTS))
        )
        retry_after = ref + timedelta(seconds=_retry_delay_seconds(persisted_attempts))
        updated = ScheduledMessage.objects.filter(
            pk=job.id,
            state=ScheduledMessage.State.IN_FLIGHT,
            lease_id=job.lease_id,
        ).update(
            state=ScheduledMessage.State.PENDING,
            lease_id=None,
            lease_expires_at=None,
            retry_after=retry_after,
            retry_attempts=persisted_attempts,
            failure_reason=reason[:128],
            updated_at=ref,
        )
    return "retryable" if updated else "none"


def _process_claimed_scheduled_job(
    *,
    job: ClaimedScheduledJob,
    matrix_client: Any,
    mid_flight_hook: Callable[[ClaimedScheduledJob, str], None] | None,
    counts: dict[str, int],
    skipped_ids: set[UUID],
) -> None:
    if job.channel_id is None:
        with transaction.atomic():
            updated = ScheduledMessage.objects.filter(
                pk=job.id,
                state=ScheduledMessage.State.IN_FLIGHT,
                lease_id=job.lease_id,
            ).update(
                state=ScheduledMessage.State.REFUSED_POLICY,
                lease_id=None,
                lease_expires_at=None,
                retry_after=None,
                failure_reason="channel_binding_required",
                updated_at=timezone.now(),
            )
        if updated:
            counts["refused_policy"] += 1
        return

    # Always resolve the authoritative Matrix room ID for `job.channel_id` (partner agreement
    # or Synapse room directory `#kodera-ch-<channel_id>:<domain>`); never trust `job.room_id`
    # as an independent destination. Keep partner-derived and Synapse-derived rooms separate so
    # post-send verification re-validates active partner agreements freshly inside the commit tx.
    partner_room = partner_channel_matrix_room_id(channel_id=job.channel_id)
    target_room_id = partner_room or ""
    resolved_synapse_room_id: str | None = None
    if not target_room_id:
        if matrix_directory_resolver_available(matrix_client):
            try:
                resolved = matrix_client.resolve_channel_room(job.channel_id)
            except MatrixTransportError as exc:
                if exc.retryable:
                    outcome = _release_scheduled_lease(job, reason=exc.code, count_toward_cap=False)
                    if outcome == "retryable":
                        counts["retryable"] += 1
                        skipped_ids.add(job.id)
                    elif outcome == "refused_policy":
                        counts["refused_policy"] += 1
                    return
                resolved = None
            if isinstance(resolved, str) and resolved:
                target_room_id = resolved
                resolved_synapse_room_id = resolved

    if target_room_id and job.room_id and job.room_id != target_room_id:
        with transaction.atomic():
            updated = ScheduledMessage.objects.filter(
                pk=job.id,
                state=ScheduledMessage.State.IN_FLIGHT,
                lease_id=job.lease_id,
            ).update(
                state=ScheduledMessage.State.REFUSED_POLICY,
                lease_id=None,
                lease_expires_at=None,
                retry_after=None,
                failure_reason="channel_room_mismatch",
                updated_at=timezone.now(),
            )
        if updated:
            counts["refused_policy"] += 1
        return

    if not target_room_id:
        now_unready = timezone.now()
        next_attempts = job.retry_attempts + 1
        with transaction.atomic():
            row = ScheduledMessage.objects.select_for_update().filter(pk=job.id).first()
            if (
                row is not None
                and row.state == ScheduledMessage.State.IN_FLIGHT
                and row.lease_id == job.lease_id
            ):
                verdict, reason, _ = _evaluate_delivery_authority(row=row, now=now_unready)
                if verdict == "obsolete":
                    ScheduledMessage.objects.filter(
                        pk=job.id,
                        state=ScheduledMessage.State.IN_FLIGHT,
                        lease_id=job.lease_id,
                    ).update(
                        state=ScheduledMessage.State.OBSOLETE,
                        lease_id=None,
                        lease_expires_at=None,
                        retry_after=None,
                        failure_reason=reason,
                        updated_at=now_unready,
                    )
                    counts["obsoleted"] += 1
                else:
                    infra_attempts = max(
                        job.retry_attempts, min(next_attempts, INFRA_BACKOFF_CAP_ATTEMPTS)
                    )
                    ScheduledMessage.objects.filter(
                        pk=job.id,
                        state=ScheduledMessage.State.IN_FLIGHT,
                        lease_id=job.lease_id,
                    ).update(
                        state=ScheduledMessage.State.PENDING,
                        lease_id=None,
                        lease_expires_at=None,
                        retry_after=now_unready
                        + timedelta(seconds=_retry_delay_seconds(infra_attempts)),
                        retry_attempts=infra_attempts,
                        failure_reason="room_unready",
                        updated_at=now_unready,
                    )
                    counts["retryable"] += 1
                    skipped_ids.add(job.id)
        return

    try:
        event_id = matrix_client.send_message(
            room_id=target_room_id,
            txn_id=job.matrix_txn_id,
            content=_build_matrix_content(job),
        )
    except MatrixTransportError as exc:
        now_err = timezone.now()
        next_attempts = job.retry_attempts + 1
        with transaction.atomic():
            row = ScheduledMessage.objects.select_for_update().filter(pk=job.id).first()
            if (
                row is not None
                and row.state == ScheduledMessage.State.IN_FLIGHT
                and row.lease_id == job.lease_id
            ):
                verdict, reason, _ = _evaluate_delivery_authority(row=row, now=now_err)
                if verdict == "obsolete":
                    ScheduledMessage.objects.filter(
                        pk=job.id,
                        state=ScheduledMessage.State.IN_FLIGHT,
                        lease_id=job.lease_id,
                    ).update(
                        state=ScheduledMessage.State.OBSOLETE,
                        lease_id=None,
                        lease_expires_at=None,
                        retry_after=None,
                        failure_reason=reason,
                        updated_at=now_err,
                    )
                    counts["obsoleted"] += 1
                elif exc.retryable:
                    infra_attempts = max(
                        job.retry_attempts, min(next_attempts, INFRA_BACKOFF_CAP_ATTEMPTS)
                    )
                    ScheduledMessage.objects.filter(
                        pk=job.id,
                        state=ScheduledMessage.State.IN_FLIGHT,
                        lease_id=job.lease_id,
                    ).update(
                        state=ScheduledMessage.State.PENDING,
                        lease_id=None,
                        lease_expires_at=None,
                        retry_after=now_err
                        + timedelta(seconds=_retry_delay_seconds(infra_attempts)),
                        retry_attempts=infra_attempts,
                        failure_reason=exc.code,
                        updated_at=now_err,
                    )
                    counts["retryable"] += 1
                    skipped_ids.add(job.id)
                else:
                    ScheduledMessage.objects.filter(
                        pk=job.id,
                        state=ScheduledMessage.State.IN_FLIGHT,
                        lease_id=job.lease_id,
                    ).update(
                        state=ScheduledMessage.State.REFUSED_POLICY,
                        lease_id=None,
                        lease_expires_at=None,
                        retry_after=None,
                        failure_reason=exc.code,
                        updated_at=now_err,
                    )
                    counts["refused_policy"] += 1
        return

    redact_reason: str | None = None
    try:
        if mid_flight_hook is not None:
            mid_flight_hook(job, event_id)
        with transaction.atomic():
            now_post = timezone.now()
            row = ScheduledMessage.objects.select_for_update().filter(pk=job.id).first()
            if row is None:
                redact_reason = "erasure_purged"
                counts["obsoleted"] += 1
            elif row.state == ScheduledMessage.State.DELIVERED:
                # Replacement worker already delivered the idempotent Matrix txn_id: never redact
                # the legitimately delivered event! Only compensate if a distinct event_id exists.
                if row.matrix_event_id and row.matrix_event_id != event_id:
                    redact_reason = "duplicate_event_id"
            elif row.state == ScheduledMessage.State.PENDING or (
                row.state == ScheduledMessage.State.IN_FLIGHT and row.lease_id != job.lease_id
            ):
                # Replacement worker owns this lease or returned it to PENDING for an idempotent
                # retry with the same Matrix txn_id: do NOT redact the shared Matrix event!
                pass
            elif row.state == ScheduledMessage.State.IN_FLIGHT and row.lease_id == job.lease_id:
                verdict, reason, author_uid = _evaluate_delivery_authority(
                    row=row,
                    now=now_post,
                    resolved_synapse_room_id=resolved_synapse_room_id,
                    check_synapse_binding=True,
                    expected_room_id=target_room_id,
                )
                if verdict == "obsolete":
                    ScheduledMessage.objects.filter(
                        pk=job.id,
                        state=ScheduledMessage.State.IN_FLIGHT,
                        lease_id=job.lease_id,
                    ).update(
                        state=ScheduledMessage.State.OBSOLETE,
                        lease_id=None,
                        lease_expires_at=None,
                        retry_after=None,
                        failure_reason=reason,
                        updated_at=now_post,
                    )
                    redact_reason = reason
                    counts["obsoleted"] += 1
                elif verdict == "refused_policy":
                    # Re-check erasure cutoff in case it arrived simultaneously
                    cutoff = privacy_cutoff_reason(
                        organisation_id=row.organisation_id, user_id=author_uid
                    )
                    if cutoff is not None:
                        ScheduledMessage.objects.filter(
                            pk=job.id,
                            state=ScheduledMessage.State.IN_FLIGHT,
                            lease_id=job.lease_id,
                        ).update(
                            state=ScheduledMessage.State.OBSOLETE,
                            lease_id=None,
                            lease_expires_at=None,
                            retry_after=None,
                            failure_reason=cutoff,
                            updated_at=now_post,
                        )
                        redact_reason = cutoff
                        counts["obsoleted"] += 1
                    else:
                        ScheduledMessage.objects.filter(
                            pk=job.id,
                            state=ScheduledMessage.State.IN_FLIGHT,
                            lease_id=job.lease_id,
                        ).update(
                            state=ScheduledMessage.State.REFUSED_POLICY,
                            lease_id=None,
                            lease_expires_at=None,
                            retry_after=None,
                            failure_reason=reason,
                            updated_at=now_post,
                        )
                        redact_reason = reason
                        counts["refused_policy"] += 1
                else:
                    if author_uid is not None:
                        lock_erasure_cutoff_fences(
                            organisation_id=row.organisation_id, user_id=author_uid
                        )
                    cutoff_after_fence = privacy_cutoff_reason(
                        organisation_id=row.organisation_id, user_id=author_uid
                    )
                    if cutoff_after_fence is not None:
                        ScheduledMessage.objects.filter(
                            pk=job.id,
                            state=ScheduledMessage.State.IN_FLIGHT,
                            lease_id=job.lease_id,
                        ).update(
                            state=ScheduledMessage.State.OBSOLETE,
                            lease_id=None,
                            lease_expires_at=None,
                            retry_after=None,
                            failure_reason=cutoff_after_fence,
                            updated_at=now_post,
                        )
                        redact_reason = cutoff_after_fence
                        counts["obsoleted"] += 1
                    else:
                        ScheduledMessage.objects.filter(
                            pk=job.id,
                            state=ScheduledMessage.State.IN_FLIGHT,
                            lease_id=job.lease_id,
                        ).update(
                            state=ScheduledMessage.State.DELIVERED,
                            matrix_event_id=event_id,
                            room_id=target_room_id,
                            lease_id=None,
                            lease_expires_at=None,
                            retry_after=None,
                            failure_reason="",
                            updated_at=now_post,
                        )
                        counts["delivered"] += 1
            else:
                redact_reason = f"state_{row.state}"
    except Exception as exc:  # noqa: BLE001 - Matrix already emitted event_id; reconcile lease before compensating
        err_code = f"commit_{type(exc).__name__}"[:128]
        logging.getLogger(__name__).error(
            "dispatch_scheduled_messages post_send job=%s failed=%s",
            job.id,
            type(exc).__name__,
        )
        # Reconcile durable lease ownership BEFORE redacting so we never redact an event that a
        # replacement worker (or an already-committed transaction) legitimately marked DELIVERED.
        updated = 0
        try:
            with transaction.atomic():
                updated = ScheduledMessage.objects.filter(
                    pk=job.id,
                    state=ScheduledMessage.State.IN_FLIGHT,
                    lease_id=job.lease_id,
                ).update(
                    state=ScheduledMessage.State.REFUSED_POLICY,
                    lease_id=None,
                    lease_expires_at=None,
                    retry_after=None,
                    failure_reason=err_code,
                    updated_at=timezone.now(),
                )
        except Exception:  # noqa: BLE001 - DB unreachable; cannot confirm lease ownership safely
            logging.getLogger(__name__).error(
                "dispatch_scheduled_messages post_send_refusal job=%s failed",
                job.id,
            )
            return
        if updated:
            counts["refused_policy"] += 1
            try_compensating_redact(
                matrix_client,
                room_id=target_room_id,
                event_id=event_id,
                txn_id=f"{job.matrix_txn_id}-redact",
                reason=err_code,
            )
            counts["redacted_compensating"] += 1
        return

    if redact_reason is not None:
        try_compensating_redact(
            matrix_client,
            room_id=target_room_id,
            event_id=event_id,
            txn_id=f"{job.matrix_txn_id}-redact",
            reason=redact_reason,
        )
        counts["redacted_compensating"] += 1


def dispatch_scheduled_messages(
    *,
    matrix_client: Any,
    organisation_id: UUID | None = None,
    max_jobs: int = 25,
    budget_s: float | None = None,
    mid_flight_hook: Callable[[ClaimedScheduledJob, str], None] | None = None,
) -> dict[str, int]:
    """Drain up to `max_jobs` due scheduled messages without holding DB locks across Matrix HTTP."""
    if connection.in_atomic_block:
        raise RuntimeError(
            "dispatch_scheduled_messages must run outside an enclosing atomic transaction"
        )
    if type(max_jobs) is not int or not 1 <= max_jobs <= 100:
        raise ValueError("max_jobs must be between 1 and 100")
    if budget_s is not None and (
        isinstance(budget_s, bool)
        or not isinstance(budget_s, (int, float))
        or not math.isfinite(budget_s)
        or not 0 < budget_s <= 300
    ):
        raise ValueError("budget_s must be greater than 0 and at most 300 seconds")

    deadline = _monotonic() + float(budget_s) if budget_s is not None else None
    skipped_ids: set[UUID] = set()
    counts = {
        "delivered": 0,
        "refused_policy": 0,
        "obsoleted": 0,
        "retryable": 0,
        "redacted_compensating": 0,
    }

    for _ in range(max_jobs):
        if deadline is not None and _monotonic() >= deadline:
            break
        status, job = _claim_next(organisation_id=organisation_id, exclude_ids=skipped_ids)
        if status == "empty":
            break
        if status in ("obsoleted", "refused_policy"):
            counts[status] += 1
            continue
        if job is None or connection.in_atomic_block:
            raise RuntimeError("claimed scheduled job invariant violated")

        try:
            _process_claimed_scheduled_job(
                job=job,
                matrix_client=matrix_client,
                mid_flight_hook=mid_flight_hook,
                counts=counts,
                skipped_ids=skipped_ids,
            )
        except Exception as exc:  # noqa: BLE001 - isolate single poison-pill row with durable backoff
            logging.getLogger(__name__).error(
                f"dispatch_scheduled_messages_failed error={type(exc).__name__}",
            )
            outcome = _release_scheduled_lease(
                job, reason=f"unexpected_{type(exc).__name__}", count_toward_cap=True
            )
            if outcome == "retryable":
                counts["retryable"] += 1
                skipped_ids.add(job.id)
            elif outcome == "refused_policy":
                counts["refused_policy"] += 1

    return counts
