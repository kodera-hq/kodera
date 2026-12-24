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
from django.db import IntegrityError, InterfaceError, OperationalError, connection, transaction
from django.db.models import Case, Q, Value, When
from django.db.models.functions import Coalesce
from django.utils import timezone

from apps.e2ee.services import has_confidential_room
from apps.orgs.selectors import (
    lock_erasure_cutoff_fences,
    membership_delivery_state,
    organisation_delivery_state,
    privacy_cutoff_condition,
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
# Lost connections, failovers, lock and statement timeouts, deadlocks, serialization failures.
# `IntegrityError`, `DataError` and `ProgrammingError` are deterministic and stay fail-closed.
TRANSIENT_DB_ERRORS = (OperationalError, InterfaceError)
_monotonic: Callable[[], float] = time.monotonic


def _retry_delay_seconds(attempts: int) -> int:
    exponent = min(max(attempts - 1, 0), 5)
    return min(RETRY_BASE_DELAY_SECONDS * (2**exponent), RETRY_MAX_DELAY_SECONDS)


def _uncapped_attempts(attempts: int) -> int:
    """Next attempt count for a failure that lengthens the backoff but never exhausts the cap."""
    return max(attempts, min(attempts + 1, INFRA_BACKOFF_CAP_ATTEMPTS))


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
        if (
            isinstance(answer, dict)
            and isinstance(answer.get("event_id"), str)
            and answer["event_id"]
        ):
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
) -> bool:
    """Best-effort Matrix redaction when authority or GDPR erasure revokes a mid-flight send.

    Return whether the homeserver accepted the redaction; a skipped or failed one is logged.
    """
    redact_fn = getattr(matrix_client, "redact_message", None)
    if not room_id or not event_id or not callable(redact_fn):
        logging.getLogger(__name__).warning(
            f"compensating_scheduled_redaction_skipped room_id={room_id} event_id={event_id}",
        )
        return False
    try:
        redaction_id = redact_fn(room_id=room_id, event_id=event_id, txn_id=txn_id, reason=reason)
    except Exception:  # noqa: BLE001 - best-effort compensating redaction before refusing
        logging.getLogger(__name__).warning(
            f"compensating_scheduled_redaction_failed room_id={room_id} event_id={event_id}",
        )
        return False
    if not isinstance(redaction_id, str) or not redaction_id:
        logging.getLogger(__name__).warning(
            f"compensating_scheduled_redaction_unconfirmed room_id={room_id} event_id={event_id}",
        )
        return False
    return True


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
    # Set when Matrix accepted the message on an earlier attempt whose commit was lost.
    matrix_event_id: str = ""


@dataclass(frozen=True, slots=True)
class RevokedEmission:
    """An event Matrix accepted earlier whose row was refused or erased before it was committed."""

    room_id: str
    event_id: str
    matrix_txn_id: str
    reason: str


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
) -> tuple[str, ClaimedScheduledJob | RevokedEmission | None]:
    """Claim one due scheduled message or transition it immediately if revoked/erased.

    A revoked row whose event Matrix already accepted also returns that event for redaction, which
    the caller performs after this transaction has committed. Once an erasure cutoff exists, such a
    row is claimed first and without waiting for `retry_after`: Core purge deletes the row, and with
    it the only record of the event to redact.
    """
    ref = timezone.now() if now is None else now
    erased_emission = (
        Q(state=ScheduledMessage.State.PENDING)
        & ~Q(matrix_event_id="")
        & privacy_cutoff_condition(organisation_ref="organisation_id", membership_ref="author_id")
    )
    with transaction.atomic():
        qs = ScheduledMessage.objects.select_for_update(skip_locked=True).filter(
            (
                Q(state=ScheduledMessage.State.PENDING, deliver_at__lte=ref)
                & (Q(retry_after__isnull=True) | Q(retry_after__lte=ref))
            )
            | Q(state=ScheduledMessage.State.IN_FLIGHT, lease_expires_at__lte=ref)
            | erased_emission
        )
        if organisation_id is not None:
            qs = qs.filter(organisation_id=organisation_id)
        if exclude_ids:
            qs = qs.exclude(pk__in=exclude_ids)
        row = qs.order_by(
            Case(When(erased_emission, then=Value(0)), default=Value(1)),
            Coalesce("retry_after", "lease_expires_at", "deliver_at"),
            "deliver_at",
            "id",
        ).first()
        if row is None:
            return "empty", None

        verdict, reason, _ = _evaluate_delivery_authority(row=row, now=ref)
        revoked: RevokedEmission | None = None
        if verdict != "ok" and row.matrix_event_id:
            revoked = RevokedEmission(
                room_id=row.room_id,
                event_id=row.matrix_event_id,
                matrix_txn_id=row.matrix_txn_id,
                reason=reason,
            )
        if verdict == "obsolete":
            # `retry_after` stays as it is: after an erasure cutoff the database refuses this
            # transition if any column beyond state, lease, reason and timestamp changes.
            ScheduledMessage.objects.filter(pk=row.pk).update(
                state=ScheduledMessage.State.OBSOLETE,
                lease_id=None,
                lease_expires_at=None,
                failure_reason=reason,
                updated_at=ref,
            )
            return "obsoleted", revoked
        if verdict == "refused_policy":
            ScheduledMessage.objects.filter(pk=row.pk).update(
                state=ScheduledMessage.State.REFUSED_POLICY,
                lease_id=None,
                lease_expires_at=None,
                retry_after=None,
                failure_reason=reason,
                updated_at=ref,
            )
            return "refused_policy", revoked

        reclaimed_expired_lease = row.state == ScheduledMessage.State.IN_FLIGHT
        # An event Matrix already accepted must end up delivered or redacted, so a lost lease on it
        # never counts toward the attempt cap.
        counts_toward_cap = reclaimed_expired_lease and not row.matrix_event_id
        effective_attempts = row.retry_attempts
        if counts_toward_cap:
            effective_attempts = row.retry_attempts + 1
        elif reclaimed_expired_lease:
            effective_attempts = _uncapped_attempts(row.retry_attempts)
        if counts_toward_cap and effective_attempts >= MAX_RETRY_ATTEMPTS:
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
                matrix_event_id=row.matrix_event_id,
            ),
        )


def _finish_lease(
    job: ClaimedScheduledJob,
    *,
    state: str,
    reason: str,
    now: datetime,
    retry_after: datetime | None = None,
    **fields: Any,
) -> bool:
    """Move `job` out of `IN_FLIGHT` and clear its lease; `False` when the lease is not ours."""
    updated = ScheduledMessage.objects.filter(
        pk=job.id,
        state=ScheduledMessage.State.IN_FLIGHT,
        lease_id=job.lease_id,
    ).update(
        state=state,
        lease_id=None,
        lease_expires_at=None,
        retry_after=retry_after,
        failure_reason=reason[:128],
        updated_at=now,
        **fields,
    )
    return bool(updated)


def _release_scheduled_lease(
    job: ClaimedScheduledJob,
    *,
    reason: str,
    now: datetime | None = None,
    count_toward_cap: bool = True,
    **fields: Any,
) -> str:
    """Return `job` to `PENDING` with backoff, or refuse it once its counted attempts run out."""
    ref = timezone.now() if now is None else now
    next_attempts = job.retry_attempts + 1
    exhausted = count_toward_cap and next_attempts >= MAX_RETRY_ATTEMPTS
    with transaction.atomic():
        if exhausted:
            updated = _finish_lease(
                job,
                state=ScheduledMessage.State.REFUSED_POLICY,
                reason=f"max_retries_exceeded:{reason}",
                now=ref,
                retry_attempts=next_attempts,
                **fields,
            )
            if updated:
                logging.getLogger(__name__).warning(
                    f"dispatch_scheduled_dead_letter reason={reason} attempts={next_attempts}",
                )
            return "refused_policy" if updated else "none"
        persisted_attempts = (
            next_attempts if count_toward_cap else _uncapped_attempts(job.retry_attempts)
        )
        retry_after = ref + timedelta(seconds=_retry_delay_seconds(persisted_attempts))
        updated = _finish_lease(
            job,
            state=ScheduledMessage.State.PENDING,
            reason=reason,
            now=ref,
            retry_after=retry_after,
            retry_attempts=persisted_attempts,
            **fields,
        )
    return "retryable" if updated else "none"


def _compensate(
    matrix_client: Any,
    *,
    room_id: str,
    event_id: str,
    matrix_txn_id: str,
    reason: str,
    counts: dict[str, int],
) -> None:
    if try_compensating_redact(
        matrix_client,
        room_id=room_id,
        event_id=event_id,
        txn_id=f"{matrix_txn_id}-redact",
        reason=reason,
    ):
        counts["redacted_compensating"] += 1


def _refuse_after_failed_commit(
    job: ClaimedScheduledJob, *, state: str, reason: str, counts: dict[str, int]
) -> str | None:
    """Fail closed after a post-send error; return the redaction reason if the lease was ours.

    The lease is settled BEFORE any redaction so an event that a replacement worker (or an
    already-committed transaction) legitimately marked `DELIVERED` is never redacted.
    """
    try:
        connection.close_if_unusable_or_obsolete()
        with transaction.atomic():
            updated = _finish_lease(job, state=state, reason=reason, now=timezone.now())
    except Exception:  # noqa: BLE001 - DB unreachable; cannot confirm lease ownership safely
        logging.getLogger(__name__).error(
            "dispatch_scheduled_messages post_send_refusal job=%s failed",
            job.id,
        )
        return None
    if not updated:
        return None
    counts["obsoleted" if state == ScheduledMessage.State.OBSOLETE else "refused_policy"] += 1
    return reason


def _requeue_after_transient_error(
    job: ClaimedScheduledJob,
    *,
    reason: str,
    event_id: str,
    room_id: str,
    counts: dict[str, int],
    skipped_ids: set[UUID],
) -> str | None:
    """Keep an accepted Matrix event and retry only its commit; return a reason to redact, if any.

    The database being unavailable says nothing about the author's authority. The event and its
    room are stored so that the retry does not send again, and so that a refusal found by a later
    claim can still redact it. If the database is still unavailable, the lease expires and a
    replacement worker repeats the send with the same Matrix transaction ID.

    An erasure cutoff that already exists is settled here instead of being parked in backoff.
    """
    purged = False
    cutoff: str | None = None
    outcome = "none"
    try:
        # A failover during the Matrix call leaves a dead connection behind: reconnect first.
        connection.close_if_unusable_or_obsolete()
        with transaction.atomic():
            row = ScheduledMessage.objects.select_for_update().filter(pk=job.id).first()
            if row is None:
                purged = True
            elif row.state == ScheduledMessage.State.IN_FLIGHT and row.lease_id == job.lease_id:
                member = membership_delivery_state(
                    membership_id=row.author_id, organisation_id=row.organisation_id
                )
                cutoff = privacy_cutoff_reason(
                    organisation_id=row.organisation_id,
                    user_id=member[0] if member is not None else None,
                )
                if cutoff is None:
                    outcome = _release_scheduled_lease(
                        job,
                        reason=reason,
                        count_toward_cap=False,
                        matrix_event_id=event_id,
                        room_id=room_id,
                    )
    except IntegrityError:
        # The erasure-cutoff and confidential-channel triggers refuse a deliverable row. That is a
        # definite refusal, and `OBSOLETE` is the terminal state both triggers accept.
        return _refuse_after_failed_commit(
            job,
            state=ScheduledMessage.State.OBSOLETE,
            reason="delivery_guard_refused",
            counts=counts,
        )
    except TRANSIENT_DB_ERRORS:
        logging.getLogger(__name__).error(
            "dispatch_scheduled_messages post_send_release job=%s failed",
            job.id,
        )
        # `None` lets the lease expire for a replay; a cutoff already read still redacts now.
        return cutoff
    except Exception as exc:  # noqa: BLE001 - deterministic: a retry would fail the same way
        logging.getLogger(__name__).error(
            "dispatch_scheduled_messages post_send_release job=%s refused=%s",
            job.id,
            type(exc).__name__,
        )
        return _refuse_after_failed_commit(
            job,
            state=ScheduledMessage.State.REFUSED_POLICY,
            reason=f"requeue_{type(exc).__name__}",
            counts=counts,
        )
    if purged:
        counts["obsoleted"] += 1
        return "erasure_purged"
    if cutoff is not None:
        # The cutoff trigger only accepts `OBSOLETE` with the event and room columns unchanged.
        # The cutoff is durable, so redact even if this write is lost.
        _refuse_after_failed_commit(
            job, state=ScheduledMessage.State.OBSOLETE, reason=cutoff, counts=counts
        )
        return cutoff
    if outcome == "retryable":
        counts["retryable"] += 1
        skipped_ids.add(job.id)
    return None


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
            updated = _finish_lease(
                job,
                state=ScheduledMessage.State.REFUSED_POLICY,
                reason="channel_binding_required",
                now=timezone.now(),
            )
        if updated:
            counts["refused_policy"] += 1
            if job.matrix_event_id:
                _compensate(
                    matrix_client,
                    room_id=job.room_id,
                    event_id=job.matrix_event_id,
                    matrix_txn_id=job.matrix_txn_id,
                    reason="channel_binding_required",
                    counts=counts,
                )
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
            updated = _finish_lease(
                job,
                state=ScheduledMessage.State.REFUSED_POLICY,
                reason="channel_room_mismatch",
                now=timezone.now(),
            )
        if updated:
            counts["refused_policy"] += 1
            if job.matrix_event_id:
                _compensate(
                    matrix_client,
                    room_id=job.room_id,
                    event_id=job.matrix_event_id,
                    matrix_txn_id=job.matrix_txn_id,
                    reason="channel_room_mismatch",
                    counts=counts,
                )
        return

    if not target_room_id:
        now_unready = timezone.now()
        revoked_reason: str | None = None
        with transaction.atomic():
            row = ScheduledMessage.objects.select_for_update().filter(pk=job.id).first()
            if (
                row is not None
                and row.state == ScheduledMessage.State.IN_FLIGHT
                and row.lease_id == job.lease_id
            ):
                verdict, reason, _ = _evaluate_delivery_authority(row=row, now=now_unready)
                if verdict == "obsolete":
                    _finish_lease(
                        job,
                        state=ScheduledMessage.State.OBSOLETE,
                        reason=reason,
                        now=now_unready,
                    )
                    counts["obsoleted"] += 1
                    revoked_reason = reason
                else:
                    _release_scheduled_lease(
                        job, reason="room_unready", now=now_unready, count_toward_cap=False
                    )
                    counts["retryable"] += 1
                    skipped_ids.add(job.id)
        if revoked_reason is not None and job.matrix_event_id:
            _compensate(
                matrix_client,
                room_id=job.room_id,
                event_id=job.matrix_event_id,
                matrix_txn_id=job.matrix_txn_id,
                reason=revoked_reason,
                counts=counts,
            )
        return

    if job.matrix_event_id:
        # Matrix accepted this message on an earlier attempt and only the database commit is
        # outstanding. Sending again would post a duplicate once the homeserver has forgotten the
        # transaction ID, so go straight to the post-send authority check.
        event_id = job.matrix_event_id
    else:
        try:
            event_id = matrix_client.send_message(
                room_id=target_room_id,
                txn_id=job.matrix_txn_id,
                content=_build_matrix_content(job),
            )
        except MatrixTransportError as exc:
            now_err = timezone.now()
            with transaction.atomic():
                row = ScheduledMessage.objects.select_for_update().filter(pk=job.id).first()
                if (
                    row is not None
                    and row.state == ScheduledMessage.State.IN_FLIGHT
                    and row.lease_id == job.lease_id
                ):
                    verdict, reason, _ = _evaluate_delivery_authority(row=row, now=now_err)
                    if verdict == "obsolete":
                        _finish_lease(
                            job,
                            state=ScheduledMessage.State.OBSOLETE,
                            reason=reason,
                            now=now_err,
                        )
                        counts["obsoleted"] += 1
                    elif exc.retryable:
                        _release_scheduled_lease(
                            job, reason=exc.code, now=now_err, count_toward_cap=False
                        )
                        counts["retryable"] += 1
                        skipped_ids.add(job.id)
                    else:
                        _finish_lease(
                            job,
                            state=ScheduledMessage.State.REFUSED_POLICY,
                            reason=exc.code,
                            now=now_err,
                        )
                        counts["refused_policy"] += 1
            return

    redact_reason: str | None = None
    final_state: str | None = None
    committed: str | None = None
    try:
        if mid_flight_hook is not None:
            mid_flight_hook(job, event_id)
        with transaction.atomic():
            now_post = timezone.now()
            row = ScheduledMessage.objects.select_for_update().filter(pk=job.id).first()
            if row is None:
                redact_reason = "erasure_purged"
                committed = "obsoleted"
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
                if verdict != "ok":
                    # Record the refusal before any further query: a later read, write or commit
                    # that fails must not turn a proven refusal back into a retry.
                    redact_reason = reason
                    final_state = (
                        ScheduledMessage.State.OBSOLETE
                        if verdict == "obsolete"
                        else ScheduledMessage.State.REFUSED_POLICY
                    )
                elif author_uid is not None:
                    lock_erasure_cutoff_fences(
                        organisation_id=row.organisation_id, user_id=author_uid
                    )
                if verdict != "obsolete":
                    # Re-check the erasure cutoff in case it arrived during the evaluation.
                    cutoff = privacy_cutoff_reason(
                        organisation_id=row.organisation_id, user_id=author_uid
                    )
                    if cutoff is not None:
                        verdict, reason = "obsolete", cutoff
                        redact_reason = cutoff
                        final_state = ScheduledMessage.State.OBSOLETE

                if final_state is None:
                    _finish_lease(
                        job,
                        state=ScheduledMessage.State.DELIVERED,
                        reason="",
                        now=now_post,
                        matrix_event_id=event_id,
                        room_id=target_room_id,
                    )
                    committed = "delivered"
                else:
                    committed = "obsoleted" if verdict == "obsolete" else "refused_policy"
                    _finish_lease(job, state=final_state, reason=reason, now=now_post)
            else:
                redact_reason = f"state_{row.state}"
    except Exception as exc:  # noqa: BLE001 - Matrix already emitted event_id; reconcile lease before compensating
        logging.getLogger(__name__).error(
            "dispatch_scheduled_messages post_send job=%s failed=%s",
            job.id,
            type(exc).__name__,
        )
        if redact_reason is not None:
            # Revocation was proven under the row lock, so redact even if the refusal cannot be
            # stored now; the expired lease is then re-evaluated by the next claim.
            _refuse_after_failed_commit(
                job,
                state=final_state or ScheduledMessage.State.REFUSED_POLICY,
                reason=redact_reason,
                counts=counts,
            )
        elif isinstance(exc, TRANSIENT_DB_ERRORS):
            redact_reason = _requeue_after_transient_error(
                job,
                reason=f"commit_{type(exc).__name__}",
                event_id=event_id,
                room_id=target_room_id,
                counts=counts,
                skipped_ids=skipped_ids,
            )
        else:
            redact_reason = _refuse_after_failed_commit(
                job,
                state=ScheduledMessage.State.REFUSED_POLICY,
                reason=f"commit_{type(exc).__name__}",
                counts=counts,
            )
    else:
        # Count only what actually committed.
        if committed is not None:
            counts[committed] += 1

    if redact_reason is not None:
        _compensate(
            matrix_client,
            room_id=target_room_id,
            event_id=event_id,
            matrix_txn_id=job.matrix_txn_id,
            reason=redact_reason,
            counts=counts,
        )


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
            if isinstance(job, RevokedEmission):
                _compensate(
                    matrix_client,
                    room_id=job.room_id,
                    event_id=job.event_id,
                    matrix_txn_id=job.matrix_txn_id,
                    reason=job.reason,
                    counts=counts,
                )
            continue
        if not isinstance(job, ClaimedScheduledJob) or connection.in_atomic_block:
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
            # A job that already carries an accepted event is never dead-lettered: that would leave
            # the event in the room, neither delivered nor redacted.
            outcome = _release_scheduled_lease(
                job,
                reason=f"unexpected_{type(exc).__name__}",
                count_toward_cap=not job.matrix_event_id,
            )
            if outcome == "retryable":
                counts["retryable"] += 1
                skipped_ids.add(job.id)
            elif outcome == "refused_policy":
                counts["refused_policy"] += 1

    return counts
