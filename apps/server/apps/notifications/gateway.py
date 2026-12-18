"""Outbox-backed Sygnal-compatible Matrix Push Gateway (`POST /_matrix/push/v1/notify`).

Strictly enforces DEC-3 zero-plaintext relay and ADR-0003 credential isolation:
- The API process never holds APNs or FCM credentials and never performs synchronous outbound
  provider calls inside the HTTP request handler.
- Every eligible, non-suppressed native subscription is enqueued into `PushOutbox` with strictly
  allowlisted opaque wakeup metadata (`event_id`, `room_id`, `unread_count`, `priority`) for
  asynchronous delivery by the isolated `dispatch_push` worker.
"""

from __future__ import annotations

import hmac
import json
import logging
from dataclasses import dataclass
from typing import Any, Literal
from uuid import UUID

from django.conf import settings
from django.db import IntegrityError, transaction
from django.utils import timezone

from apps.media.context import RefusalError

from . import validation
from .models import PushOutbox, PushSubscription
from .services import (
    MOBILE_PUSH_PLATFORMS,
    has_active_foreground_presence,
    native_subscription_data,
    pushkey_digest,
    seal_key,
    subscription_gateway_status,
)

log = logging.getLogger(__name__)

MAX_GATEWAY_BODY_BYTES = 65_536
MAX_AUTH_HEADER_BYTES = 512
MAX_DEVICES_PER_NOTIFY = 100
MAX_CANDIDATES_PER_DEVICE = 16
MAX_EVENT_ID_LENGTH = 255
MAX_ROOM_ID_LENGTH = 255
MAX_TYPE_LENGTH = 128
MAX_PUSHKEY_LENGTH = 2048
MAX_UNREAD_COUNT = 1_000_000


@dataclass(frozen=True, slots=True)
class GatewayDevice:
    app_id: str
    pushkey: str
    organisation_id: UUID | None = None


def _has_control_chars(value: str) -> bool:
    return any(ord(ch) < 32 or ord(ch) == 127 for ch in value)


def _unique_object(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in pairs:
        if key in result:
            raise RefusalError(400, "malformed-request")
        result[key] = value
    return result


def gateway_token() -> str:
    value = getattr(settings, "KODERA_PUSH_GATEWAY_TOKEN", None)
    if not isinstance(value, str) or not 32 <= len(value) <= 256 or _has_control_chars(value):
        raise RefusalError(503, "service-unavailable")
    return value


def verify_gateway_bearer(authorization: str) -> None:
    """Fail-closed constant-time bearer verification for the Matrix Push Gateway."""
    expected = gateway_token()
    seal_key()
    if not isinstance(authorization, str) or len(authorization) > MAX_AUTH_HEADER_BYTES:
        raise RefusalError(401, "unauthenticated")
    parts = authorization.split(" ")
    if len(parts) != 2 or parts[0].lower() != "bearer" or not parts[1]:
        raise RefusalError(401, "unauthenticated")
    if not hmac.compare_digest(parts[1].encode("utf-8"), expected.encode("utf-8")):
        raise RefusalError(401, "unauthenticated")


def _optional_opaque_string(container: dict[str, Any], key: str, *, max_length: int) -> str | None:
    value = container.get(key)
    if value is None:
        return None
    if not isinstance(value, str) or not 1 <= len(value) <= max_length or _has_control_chars(value):
        raise RefusalError(400, "malformed-request")
    return value


def _optional_device_organisation_id(item: dict[str, Any]) -> UUID | None:
    data = item.get("data")
    if not isinstance(data, dict):
        return None
    raw_org = data.get("organisation_id")
    if raw_org is None:
        return None
    if not isinstance(raw_org, str):
        raise RefusalError(400, "malformed-request")
    try:
        parsed = UUID(raw_org)
    except ValueError:
        raise RefusalError(400, "malformed-request") from None
    if parsed.int == 0 or str(parsed) != raw_org:
        raise RefusalError(400, "malformed-request")
    return parsed


def parse_notify_request(
    raw_body: bytes,
) -> tuple[validation.PushWakeupMetadata, tuple[GatewayDevice, ...]]:
    """Parse a Matrix Push Gateway v1 request and strip every DEC-3 plaintext/metadata field."""
    if not raw_body:
        raise RefusalError(400, "malformed-request")
    if len(raw_body) > MAX_GATEWAY_BODY_BYTES:
        raise RefusalError(413, "payload-too-large")
    try:
        parsed = json.loads(raw_body.decode("utf-8"), object_pairs_hook=_unique_object)
    except (ValueError, UnicodeError, RecursionError):
        raise RefusalError(400, "malformed-request") from None
    if not isinstance(parsed, dict):
        raise RefusalError(400, "malformed-request")
    notification = parsed.get("notification")
    if not isinstance(notification, dict):
        raise RefusalError(400, "malformed-request")

    # Strict DEC-3 allowlist: `content`, `sender`, `sender_display_name`, `room_name`,
    # `room_alias`, `tweaks`, and any other fields are deliberately ignored and never persisted
    # or forwarded.
    event_id = _optional_opaque_string(notification, "event_id", max_length=MAX_EVENT_ID_LENGTH)
    room_id = _optional_opaque_string(notification, "room_id", max_length=MAX_ROOM_ID_LENGTH)
    _optional_opaque_string(notification, "type", max_length=MAX_TYPE_LENGTH)

    raw_prio = notification.get("prio")
    prio: Literal["high", "low"]
    if raw_prio is None or raw_prio == "high":
        prio = "high"
    elif raw_prio == "low":
        prio = "low"
    else:
        raise RefusalError(400, "malformed-request")

    unread: int | None = None
    counts = notification.get("counts")
    if counts is not None:
        if not isinstance(counts, dict):
            raise RefusalError(400, "malformed-request")
        raw_unread = counts.get("unread")
        if raw_unread is not None:
            if type(raw_unread) is not int or not 0 <= raw_unread <= MAX_UNREAD_COUNT:
                raise RefusalError(400, "malformed-request")
            unread = raw_unread

    raw_devices = notification.get("devices")
    if not isinstance(raw_devices, list) or len(raw_devices) > MAX_DEVICES_PER_NOTIFY:
        raise RefusalError(400, "malformed-request")

    devices: list[GatewayDevice] = []
    for item in raw_devices:
        if not isinstance(item, dict):
            raise RefusalError(400, "malformed-request")
        raw_app_id = item.get("app_id")
        raw_pushkey = item.get("pushkey")
        try:
            app_id = validation.validate_app_id(raw_app_id)
        except validation.NativeSubscriptionError:
            raise RefusalError(400, "malformed-request") from None
        if (
            not isinstance(raw_pushkey, str)
            or not 1 <= len(raw_pushkey) <= MAX_PUSHKEY_LENGTH
            or _has_control_chars(raw_pushkey)
        ):
            raise RefusalError(400, "malformed-request")
        org_filter = _optional_device_organisation_id(item)
        devices.append(
            GatewayDevice(app_id=app_id, pushkey=raw_pushkey, organisation_id=org_filter)
        )

    return validation.PushWakeupMetadata(
        event_id=event_id,
        room_id=room_id,
        unread=unread,
        prio=prio,
    ), tuple(devices)


def _stored_pushkey(transport: str, material: dict[str, str]) -> str:
    if transport in ("apns", "fcm"):
        return material["token"]
    return material["endpoint"]


def _enqueue_outbox_wakeup(
    *,
    subscription: PushSubscription,
    wakeup: validation.PushWakeupMetadata,
) -> bool:
    """Atomically enqueue an opaque wakeup into PushOutbox (deduplicating active event_id jobs)."""
    event_id = wakeup.event_id or ""
    room_id = wakeup.room_id or ""
    now = timezone.now()
    try:
        with transaction.atomic():
            if (
                event_id
                and PushOutbox.objects.filter(
                    subscription=subscription,
                    subscription_version=subscription.version,
                    event_id=event_id,
                    state__in=("pending", "in_flight"),
                ).exists()
            ):
                return False
            PushOutbox.objects.create(
                subscription=subscription,
                subscription_version=subscription.version,
                available_at=now,
                event_id=event_id,
                room_id=room_id,
                unread_count=wakeup.unread,
                priority=wakeup.prio,
            )
            return True
    except IntegrityError:
        if (
            event_id
            and PushOutbox.objects.filter(
                subscription=subscription,
                subscription_version=subscription.version,
                event_id=event_id,
                state__in=("pending", "in_flight"),
            ).exists()
        ):
            return False
        raise


def notify_gateway(raw_body: bytes) -> dict[str, list[str]]:
    """Admit a Matrix Push Gateway v1 notify call, enqueue PushOutbox jobs, and return rejected pushkeys.

    Database errors propagate cleanly so the HTTP layer returns 503 and Synapse retries rather than
    silently dropping notifications or falsely rejecting valid pushers.
    """
    key = seal_key()
    wakeup, devices = parse_notify_request(raw_body)

    rejected_candidates: list[tuple[str, str]] = []
    rejected_candidate_seen: set[str] = set()
    saw_non_rejected: set[str] = set()
    processed_keys: set[tuple[str, str, UUID | None]] = set()
    enqueued_count = 0
    suppressed_count = 0
    transient_count = 0

    for device in devices:
        lookup_pushkey = validation.canonicalize_pushkey_for_lookup(device.pushkey)
        dedup_key = (device.app_id, lookup_pushkey, device.organisation_id)
        if dedup_key in processed_keys:
            continue
        processed_keys.add(dedup_key)

        digest = pushkey_digest(key, lookup_pushkey)
        qs = (
            PushSubscription.objects.filter(
                pushkey_digest=digest,
                app_id=device.app_id,
                revoked_at__isnull=True,
            )
            .exclude(transport="webpush")
            .order_by("id")
        )
        if device.organisation_id is not None:
            qs = qs.filter(organisation_id=device.organisation_id)
        raw_candidates = list(qs[: MAX_CANDIDATES_PER_DEVICE + 1])
        truncated = len(raw_candidates) > MAX_CANDIDATES_PER_DEVICE
        candidates = raw_candidates[:MAX_CANDIDATES_PER_DEVICE]

        eligible_matches: list[PushSubscription] = []
        saw_transient = False
        saw_unseal_error = False
        for row in candidates:
            try:
                material = native_subscription_data(row)
            except RefusalError:
                saw_unseal_error = True
                continue
            stored = _stored_pushkey(row.transport, material)
            if not hmac.compare_digest(stored.encode("utf-8"), lookup_pushkey.encode("utf-8")):
                continue
            status = subscription_gateway_status(row)
            if status == "eligible":
                eligible_matches.append(row)
            elif status == "transient":
                saw_transient = True

        if not eligible_matches:
            if saw_transient or saw_unseal_error or truncated:
                transient_count += 1
                saw_non_rejected.add(lookup_pushkey)
            elif device.pushkey not in rejected_candidate_seen:
                rejected_candidate_seen.add(device.pushkey)
                rejected_candidates.append((device.pushkey, lookup_pushkey))
            continue

        saw_non_rejected.add(lookup_pushkey)
        now = timezone.now()
        unsuppressed = [
            row
            for row in eligible_matches
            if not (
                row.platform in MOBILE_PUSH_PLATFORMS
                and has_active_foreground_presence(
                    organisation_id=row.organisation_id,
                    membership_id=row.membership_id,
                    now=now,
                )
            )
        ]
        if not unsuppressed:
            suppressed_count += 1
            continue

        if _enqueue_outbox_wakeup(subscription=unsuppressed[0], wakeup=wakeup):
            enqueued_count += 1

    rejected = [
        raw_pushkey
        for raw_pushkey, canonical_pushkey in rejected_candidates
        if canonical_pushkey not in saw_non_rejected
    ]
    log.info(
        "matrix_push_gateway_processed devices=%d enqueued=%d suppressed=%d transient=%d rejected=%d",
        len(devices),
        enqueued_count,
        suppressed_count,
        transient_count,
        len(rejected),
    )
    return {"rejected": rejected}
