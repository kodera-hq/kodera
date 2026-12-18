"""Pure validation helpers and DEC-3 wakeup metadata for native push subscriptions and gateway."""

from __future__ import annotations

import ipaddress
import re
import time
from dataclasses import dataclass
from typing import Any, Literal
from urllib.parse import urlsplit

from apps.media import outbound, preview_guard

_DEFAULT_OUTBOUND_ADDRESSES = outbound.addresses

APP_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,127}\Z")
APNS_TOKEN_RE = re.compile(r"^[0-9a-fA-F]{64,256}\Z")
FCM_TOKEN_RE = re.compile(r"^[!-~]{16,512}\Z")
# ICANN/RFC 1123 TLD rule: strictly alphabetic or valid punycode (`xn--...`).
# Rejects numeric/octal/hex/short IPv4 pseudo-hostnames (`127.1`, `0177.0.0.1`, `0x7f.0.0.1`).
VALID_TLD_RE = re.compile(r"^(?:[a-z]{2,63}|xn--[a-z0-9-]{2,59})\Z")


class NativeSubscriptionError(ValueError):
    """Raised when native push subscription material fails validation."""

    def __init__(self, message: str = "native push subscription refused") -> None:
        super().__init__(message)


@dataclass(frozen=True, slots=True)
class PushWakeupMetadata:
    """Strict DEC-3 allowlisted wakeup metadata; never carries message plaintext, sender or room name."""

    event_id: str | None = None
    room_id: str | None = None
    unread: int | None = None
    prio: Literal["high", "low"] = "high"


def validate_app_id(value: Any) -> str:
    if not isinstance(value, str) or APP_ID_RE.fullmatch(value) is None:
        raise NativeSubscriptionError("invalid appId")
    return value


def validate_apns_token(value: Any) -> str:
    if not isinstance(value, str) or APNS_TOKEN_RE.fullmatch(value) is None:
        raise NativeSubscriptionError("invalid APNs token")
    return value


def validate_apns_environment(value: Any) -> Literal["production", "sandbox"]:
    if value is None or value == "production":
        return "production"
    if value == "sandbox":
        return "sandbox"
    raise NativeSubscriptionError("invalid apnsEnvironment")


def validate_fcm_token(value: Any) -> str:
    if not isinstance(value, str) or FCM_TOKEN_RE.fullmatch(value) is None:
        raise NativeSubscriptionError("invalid FCM token")
    return value


def _reject_ip_or_noncanonical_host(host: str) -> None:
    """Refuse every IP literal (IPv4/IPv6/mapped) and non-canonical numeric/octal/hex hostname."""
    try:
        ipaddress.ip_address(host)
    except ValueError:
        pass
    else:
        raise NativeSubscriptionError("IP literal UnifiedPush endpoint refused")
    labels = host.split(".")
    if len(labels) < 2 or VALID_TLD_RE.fullmatch(labels[-1]) is None:
        raise NativeSubscriptionError("non-canonical or numeric UnifiedPush host refused")


def validate_unifiedpush_endpoint(endpoint: Any, *, resolve: bool = True) -> str:
    if not isinstance(endpoint, str):
        raise NativeSubscriptionError("invalid UnifiedPush endpoint")
    destination = outbound.target(endpoint, https_only=True)
    if urlsplit(endpoint).fragment:
        raise NativeSubscriptionError("UnifiedPush endpoint fragment refused")
    _reject_ip_or_noncanonical_host(destination.host)
    if resolve:
        with outbound.request_lane():
            with preview_guard.cluster_lane(preview_guard.PUSH_LOCK):
                if outbound.addresses is _DEFAULT_OUTBOUND_ADDRESSES:
                    outbound.addresses(destination, time.monotonic() + 3, pool="push")
                else:
                    outbound.addresses(destination, time.monotonic() + 3)
    return destination.url


def canonicalize_pushkey_for_lookup(pushkey: str) -> str:
    """Canonicalize UnifiedPush HTTPS pushkeys to match `validate_unifiedpush_endpoint` storage."""
    if pushkey.lower().startswith("https://"):
        try:
            return validate_unifiedpush_endpoint(pushkey, resolve=False)
        except (NativeSubscriptionError, outbound.BlockedTargetError, ValueError):
            return pushkey
    return pushkey
