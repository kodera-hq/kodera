"""A leased outbox whose only provider effect is a body-free device wakeup."""

from collections.abc import Callable
from dataclasses import dataclass
from datetime import timedelta
from typing import Literal
from uuid import UUID, uuid4

from cryptography.hazmat.primitives.asymmetric import ec
from django.db import transaction
from django.db.models import Q
from django.utils import timezone

from apps.media import outbound
from apps.media.context import RefusalError

from . import providers, push
from .models import PushOutbox, PushSubscription
from .services import (
    MOBILE_PUSH_PLATFORMS,
    NATIVE_PUSH_TRANSPORTS,
    has_active_foreground_presence,
    is_subscription_eligible,
    native_subscription_data,
    public_key,
    subscription_data,
)

# Either an already loaded VAPID key or a loader that only Web Push delivery may call. A loader
# reports an unusable key as `OSError` or `ValueError`, which retries that Web Push job alone.
VapidKey = ec.EllipticCurvePrivateKey | Callable[[], ec.EllipticCurvePrivateKey]


@dataclass(frozen=True)
class Claim:
    id: UUID
    lease: UUID
    subscription_id: UUID
    version: UUID
    event_id: str = ""
    room_id: str = ""
    unread_count: int | None = None
    priority: Literal["high", "low"] = "high"


@transaction.atomic
def claim() -> Claim | None:
    now = timezone.now()
    PushOutbox.objects.filter(
        state="in_flight", lease_expires_at__lte=now, attempts__gte=10
    ).update(
        state="failed",
        lease_id=None,
        lease_expires_at=None,
        updated_at=now,
    )
    row = (
        PushOutbox.objects.select_for_update(skip_locked=True)
        .filter(
            Q(state="pending", available_at__lte=now)
            | Q(state="in_flight", lease_expires_at__lte=now),
            attempts__lt=10,
        )
        .order_by("available_at", "id")
        .first()
    )
    if row is None:
        return None
    row.state, row.lease_id = "in_flight", uuid4()
    row.lease_expires_at = now + timedelta(seconds=30)
    row.attempts += 1
    row.save(update_fields=["state", "lease_id", "lease_expires_at", "attempts", "updated_at"])
    prio: Literal["high", "low"] = "low" if row.priority == "low" else "high"
    return Claim(
        row.id,
        row.lease_id,
        row.subscription_id,
        row.subscription_version,
        row.event_id,
        row.room_id,
        row.unread_count,
        prio,
    )


def eligible(subscription: PushSubscription) -> bool:
    return is_subscription_eligible(subscription)


@transaction.atomic
def finish(job: Claim, result: push.Result) -> None:
    row = (
        PushOutbox.objects.select_for_update()
        .filter(pk=job.id, state="in_flight", lease_id=job.lease)
        .first()
    )
    if row is None:
        return  # A reclaimed lease owns the result now.
    now = timezone.now()
    current = PushSubscription.objects.filter(
        pk=job.subscription_id, version=job.version, revoked_at__isnull=True
    )
    if not current.exists() or result.outcome == "obsolete":
        row.state = "obsolete"
    elif result.outcome == "dead":
        # A replacement subscription cannot be revoked by this old request's response.
        current.update(revoked_at=now, version=uuid4(), updated_at=now)
        row.state = "obsolete"
    elif result.outcome == "delivered":
        row.state = "delivered"
    elif result.outcome == "retry" and row.attempts < 10:
        row.state = "pending"
        row.available_at = now + timedelta(seconds=max(1, min(3600, result.retry_after)))
    else:
        row.state = "failed"
    row.lease_id = row.lease_expires_at = None
    row.save(update_fields=["state", "available_at", "lease_id", "lease_expires_at", "updated_at"])


def dispatch_claim(
    job: Claim,
    private_key: VapidKey,
    subject: str,
    *,
    registry: providers.PushProviderRegistry | None = None,
) -> None:
    subscription = PushSubscription.objects.filter(
        pk=job.subscription_id, version=job.version, revoked_at__isnull=True
    ).first()
    result = push.Result("obsolete")
    try:
        if subscription is not None and eligible(subscription):
            if subscription.platform in MOBILE_PUSH_PLATFORMS and has_active_foreground_presence(
                organisation_id=subscription.organisation_id,
                membership_id=subscription.membership_id,
            ):
                result = push.Result("obsolete")
            elif subscription.transport in NATIVE_PUSH_TRANSPORTS:
                material = native_subscription_data(subscription)
                active_registry = registry or providers.default_registry()
                native_result = active_registry.dispatch(
                    transport=subscription.transport,
                    material=material,
                    app_id=subscription.app_id,
                    wakeup=providers.PushWakeupMetadata(
                        event_id=job.event_id or None,
                        room_id=job.room_id or None,
                        unread=job.unread_count,
                        prio=job.priority,
                    ),
                )
                result = push.Result(native_result.outcome, native_result.retry_after)
            else:
                signer = (
                    private_key
                    if isinstance(private_key, ec.EllipticCurvePrivateKey)
                    else private_key()
                )
                if push.public_key(signer) != public_key():
                    raise RefusalError(503, "service-unavailable")
                data = subscription_data(subscription)
                result = push.send(data["endpoint"], signer, subject)
    except outbound.BlockedTargetError:
        result = push.Result("refused")
    except (outbound.FetchError, OSError, RefusalError, ValueError):
        result = push.Result("retry", 60)
    finish(job, result)


def dispatch_one(
    private_key: VapidKey,
    subject: str,
    *,
    registry: providers.PushProviderRegistry | None = None,
) -> bool:
    job = claim()
    if job is None:
        return False
    dispatch_claim(job, private_key, subject, registry=registry)
    return True
