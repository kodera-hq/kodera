"""Bounded nonstatutory payload disposal and the approved request-bound retention worker adapter.

These rows are not accounting evidence. External receivers and imported native documents need
separate completeness/erasure proofs; local payload disposal never claims provider absence.
"""

from __future__ import annotations

from datetime import datetime
from uuid import UUID

from django.db import connection, transaction
from django.db.models import Q

from .models import (
    AgentPrincipal,
    CoexistenceBridge,
    CoexistenceReplayGuard,
    CommunityAutomationRule,
    Delivery,
    DeliveryAttempt,
    DigestConsent,
    ExtensionMarketplaceListing,
    ImportBatch,
    ImportedObject,
    Installation,
    MarketplaceEntitlement,
    WidgetActionReceipt,
)
from .wire import ExtensionRefusedError


def database_now() -> datetime:
    with connection.cursor() as cursor:
        cursor.execute("SELECT clock_timestamp()")
        return cursor.fetchone()[0]


@transaction.atomic
def purge_due(*, limit: int = 100, organisation_id: UUID | None = None) -> int:
    if type(limit) is not int or not 1 <= limit <= 1000:
        raise ExtensionRefusedError("extension_purge_bound")
    now = database_now()
    rows = (
        Delivery.objects.select_for_update(skip_locked=True)
        .filter(expires_at__lte=now, purged_at__isnull=True)
        .order_by("expires_at", "id")
    )
    if organisation_id is not None:
        rows = rows.filter(installation__workspace__organisation_id=organisation_id)
    count = 0
    for row in rows[:limit]:
        DeliveryAttempt.objects.filter(delivery=row, outcome="started").update(
            outcome="uncertain", updated_at=now
        )
        row.event = b""
        row.purged_at = now
        if row.state not in {"delivered", "dead_letter", "obsolete"}:
            row.state = "obsolete"
        row.lease_id = row.lease_expires_at = None
        row.save(
            update_fields=[
                "event",
                "purged_at",
                "state",
                "lease_id",
                "lease_expires_at",
                "updated_at",
            ]
        )
        count += 1
    remaining = limit - count
    if remaining > 0:
        replay_rows = (
            CoexistenceReplayGuard.objects.select_for_update(skip_locked=True)
            .filter(expires_at__lte=now)
            .order_by("expires_at", "id")
        )
        if organisation_id is not None:
            replay_rows = replay_rows.filter(bridge__workspace__organisation_id=organisation_id)
        for replay_row in replay_rows[:remaining]:
            replay_row.delete()
            count += 1
    remaining = limit - count
    if remaining > 0:
        widget_rows = (
            WidgetActionReceipt.objects.select_for_update(skip_locked=True)
            .filter(expires_at__lte=now)
            .order_by("expires_at", "id")
        )
        if organisation_id is not None:
            widget_rows = widget_rows.filter(organisation_id=organisation_id)
        for widget_row in widget_rows[:remaining]:
            widget_row.delete()
            count += 1
    return count


def local_payloads_absent(*, organisation_id: UUID) -> bool:
    return (
        not Delivery.objects.filter(installation__workspace__organisation_id=organisation_id)
        .filter(Q(purged_at__isnull=True) | ~Q(event=b""))
        .exists()
        and not CoexistenceBridge.objects.filter(workspace__organisation_id=organisation_id)
        .exclude(sealed_signing_secret=b"")
        .exists()
        and not CoexistenceReplayGuard.objects.filter(
            bridge__workspace__organisation_id=organisation_id,
            sanitized_payload__isnull=False,
        ).exists()
        and not ImportedObject.objects.filter(
            workspace__organisation_id=organisation_id,
            replay_payload__isnull=False,
        ).exists()
        and not MarketplaceEntitlement.objects.filter(organisation_id=organisation_id)
        .exclude(sealed_signing_secret=b"")
        .exists()
        and not WidgetActionReceipt.objects.filter(
            organisation_id=organisation_id,
            response_card__isnull=False,
        ).exists()
    )


def receiver_inventory(*, organisation_id: UUID) -> tuple[str, ...]:
    import hashlib

    install_urns = [
        f"urn:kodera:extension-installation:{row.id}:endpoint-sha256:{hashlib.sha256(row.endpoint.encode()).hexdigest()}"
        for row in Installation.objects.filter(workspace__organisation_id=organisation_id)
    ]
    bridge_urns = [
        f"urn:kodera:coexistence-bridge:{row.id}:endpoint-sha256:{hashlib.sha256(row.outbound_endpoint.encode()).hexdigest()}"
        for row in CoexistenceBridge.objects.filter(workspace__organisation_id=organisation_id)
    ]
    return tuple(sorted(install_urns + bridge_urns))


def metadata_absent(*, organisation_id: UUID) -> bool:
    return not any(
        (
            AgentPrincipal.objects.filter(organisation_id=organisation_id).exists(),
            CommunityAutomationRule.objects.filter(organisation_id=organisation_id).exists(),
            Installation.objects.filter(workspace__organisation_id=organisation_id).exists(),
            CoexistenceBridge.objects.filter(workspace__organisation_id=organisation_id).exists(),
            CoexistenceReplayGuard.objects.filter(
                bridge__workspace__organisation_id=organisation_id
            ).exists(),
            ExtensionMarketplaceListing.objects.filter(organisation_id=organisation_id).exists(),
            MarketplaceEntitlement.objects.filter(organisation_id=organisation_id).exists(),
            WidgetActionReceipt.objects.filter(organisation_id=organisation_id).exists(),
            ImportBatch.objects.filter(workspace__organisation_id=organisation_id).exists(),
            ImportedObject.objects.filter(workspace__organisation_id=organisation_id).exists(),
            DigestConsent.objects.filter(membership__organisation_id=organisation_id).exists(),
        )
    )


def worker_step(
    *,
    erasure_id: UUID,
    organisation_id: UUID,
    cutoff_at: datetime,
    inventory_sha256: str,
    limit: int = 100,
) -> dict:
    """One bound SQL definer call; the processing role receives no raw extension table grants."""
    import json

    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT public.extension_erasure_step(%s,%s,%s,%s,%s)",
            [erasure_id, organisation_id, cutoff_at, inventory_sha256, limit],
        )
        value = cursor.fetchone()[0]
    return json.loads(value) if isinstance(value, str) else value
