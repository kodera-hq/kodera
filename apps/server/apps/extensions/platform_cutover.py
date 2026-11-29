"""Marketplace-owned operations for an explicit operator Stripe platform cutover."""

from datetime import datetime
from uuid import UUID

from django.db.models import QuerySet

from apps.orgs.selectors import closed_organisation_ids, erased_organisation_ids

from .models import MarketplaceEntitlement


def _unbound_entitlements() -> QuerySet[MarketplaceEntitlement]:
    return (
        MarketplaceEntitlement.objects.filter(
            stripe_account_id__isnull=True,
            stripe_livemode__isnull=True,
        )
        .exclude(organisation_id__in=erased_organisation_ids())
        .exclude(organisation_id__in=closed_organisation_ids())
    )


def revoke_unbound_pending_checkouts(*, apply: bool, now: datetime) -> int:
    """Count eligible unpaid checkouts and optionally revoke them in the caller's transaction."""
    rows = _unbound_entitlements().filter(state="pending", payment_intent_id__isnull=True)
    count = rows.count()
    if apply and count:
        rows.update(state="revoked", revoked_at=now, checkout_url=None, updated_at=now)
    return count


def backfill_unbound_checkouts(*, apply: bool, platform_account_id: str, livemode: bool) -> int:
    """Bind only paid marketplace listings after the caller verifies the unchanged platform."""
    rows = _unbound_entitlements().filter(listing__pricing_mode="one_time")
    count = rows.count()
    if apply and count:
        rows.update(stripe_account_id=platform_account_id, stripe_livemode=livemode)
    return count


def has_connect_account_activity(*, workspace_id: UUID, connect_account_id: str) -> bool:
    """Settled or outstanding marketplace activity prevents resetting a seller account."""
    return (
        MarketplaceEntitlement.objects.filter(
            listing__workspace_id=workspace_id,
            listing__seller_connect_account_id=connect_account_id,
        )
        .exclude(state="revoked", payment_intent_id__isnull=True)
        .exists()
    )
