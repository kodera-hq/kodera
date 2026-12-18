"""Sygnal-compatible Matrix Push Gateway (`POST /_matrix/push/v1/notify`) with strict DEC-3 zero-plaintext relay."""

from __future__ import annotations

import hmac
import json
import logging
from dataclasses import dataclass
from typing import Any, Literal
from uuid import uuid4

from django.conf import settings
from django.db import DatabaseError, IntegrityError, transaction
from django.utils import timezone

from apps.media.context import RefusalError

from . import providers
from .models import PushSubscription
from .services import (
    MOBILE_PUSH_PLATFORMS,
    has_active_foreground_presence,
    is_subscription_eligible,
    native_subscription_data,
    pushkey_digest,
    seal_key,
)

log = logging.getLogger(__name__)

MAX_GATEWAY_BODY_BYTES = 65_536
MAX_AUTH_HEADER_BYTES = 512
MAX_DEVICES_PER_NOTIFY = 100
MAX_EVENT_ID_LENGTH = 255
MAX_ROOM_ID_LENGTH = 255
MAX_TYPE_LENGTH = 128
MAX_PUSHKEY_LENGTH = 2048
MAX_UNREAD_COUNT = 1_000_000


@dataclass(frozen=True, slots=True)
class GatewayDevice:
    app_id: str
    pushkey: str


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


def parse_notify_request(
    raw_body: bytes,
) -> tuple[providers.PushWakeupMetadata, tuple[GatewayDevice, ...]]:
    """Parse a Matrix Push Gateway v1 request and strip every DEC-3 plaintext/metadata field."""
    if not 0 < len(raw_body) <= MAX_GATEWAY_BODY_BYTES:
        raise RefusalError(400, "malformed-request")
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
    # `room_alias`, `tweaks`, and any other fields are deliberately ignored and never forwarded.
    event_id = _optional_opaque_string(notification, "event_id", max_length=MAX_EVENT_ID_LENGTH)
    room_id = _optional_opaque_string(notification, "room_id", max_length=MAX_ROOM_ID_LENGTH)
    # Validate optional Matrix event type shape if provided, but never forward message content.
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
            app_id = providers.validate_app_id(raw_app_id)
        except providers.NativeSubscriptionError:
            raise RefusalError(400, "malformed-request") from None
        if (
            not isinstance(raw_pushkey, str)
            or not 1 <= len(raw_pushkey) <= MAX_PUSHKEY_LENGTH
            or _has_control_chars(raw_pushkey)
        ):
            raise RefusalError(400, "malformed-request")
        devices.append(GatewayDevice(app_id=app_id, pushkey=raw_pushkey))

    return providers.PushWakeupMetadata(
        event_id=event_id,
        room_id=room_id,
        unread=unread,
        prio=prio,
    ), tuple(devices)


def _stored_pushkey(transport: str, material: dict[str, str]) -> str:
    if transport in ("apns", "fcm"):
        return material["token"]
    return material["endpoint"]


def _revoke_dead_subscriptions(matches: list[tuple[PushSubscription, dict[str, str]]]) -> None:
    """Version-guarded durable revocation so a concurrent replacement cannot be revoked."""
    now = timezone.now()
    for row, _ in matches:
        try:
            with transaction.atomic():
                PushSubscription.objects.filter(
                    pk=row.id,
                    version=row.version,
                    revoked_at__isnull=True,
                ).update(
                    revoked_at=now,
                    version=uuid4(),
                    updated_at=now,
                )
        except (IntegrityError, DatabaseError) as exc:
            # Erasure cutoff race: row is already being purged; still report rejected to Synapse.
            log.warning(
                "push gateway revocation skipped exception=%s",
                type(exc).__name__,
            )


def notify_gateway(
    raw_body: bytes,
    *,
    registry: providers.PushProviderRegistry | None = None,
) -> dict[str, list[str]]:
    """Process a Matrix Push Gateway v1 notify call and return exact Sygnal `{\"rejected\": [...]}`."""
    key = seal_key()
    wakeup, devices = parse_notify_request(raw_body)
    active_registry = registry or providers.default_registry()

    rejected: list[str] = []
    rejected_seen: set[str] = set()
    processed_pairs: set[tuple[str, str]] = set()

    def mark_rejected(pushkey: str) -> None:
        if pushkey not in rejected_seen:
            rejected_seen.add(pushkey)
            rejected.append(pushkey)

    for device in devices:
        pair = (device.app_id, device.pushkey)
        if pair in processed_pairs:
            continue
        processed_pairs.add(pair)

        digest = pushkey_digest(key, device.pushkey)
        candidates = list(
            PushSubscription.objects.filter(
                pushkey_digest=digest,
                app_id=device.app_id,
                revoked_at__isnull=True,
            ).exclude(transport="webpush")
        )

        eligible_matches: list[tuple[PushSubscription, dict[str, str]]] = []
        saw_unseal_error = False
        for row in candidates:
            if not is_subscription_eligible(row):
                continue
            try:
                material = native_subscription_data(row)
            except RefusalError:
                saw_unseal_error = True
                continue
            stored = _stored_pushkey(row.transport, material)
            if hmac.compare_digest(stored.encode("utf-8"), device.pushkey.encode("utf-8")):
                eligible_matches.append((row, material))

        if not eligible_matches:
            if not saw_unseal_error:
                mark_rejected(device.pushkey)
            continue

        now = timezone.now()
        unsuppressed = [
            (row, material)
            for row, material in eligible_matches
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
            # Ephemeral desktop/web foreground presence suppresses delivery without rejecting the pusher.
            continue

        primary_row, primary_material = unsuppressed[0]
        result = active_registry.dispatch(
            transport=primary_row.transport,
            material=primary_material,
            app_id=device.app_id,
            wakeup=wakeup,
        )
        if result.outcome == "dead":
            _revoke_dead_subscriptions(eligible_matches)
            mark_rejected(device.pushkey)

    return {"rejected": rejected}
