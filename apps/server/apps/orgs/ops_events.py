"""Enqueue aggregate-only operational events in the caller's transaction."""

import json
from uuid import UUID

from django.db import connection

from core.db.ids import new_uuid7

EVENTS = frozenset(
    {
        "workspace.created",
        "workspace.deleted",
        "workspace.auto_purged_inactive",
        "workspace.creation_burst_alert",
    }
)


def enqueue_event(
    event_type: str,
    organisation_id: UUID,
    *,
    dedup_key: str | None = None,
    count: int | None = None,
) -> None:
    if event_type not in EVENTS or not connection.in_atomic_block:
        raise ValueError("operational event requires a known type and caller transaction")
    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT plan_tier, shared_realm, slug FROM orgs_organisation WHERE id=%s",
            [organisation_id],
        )
        row = cursor.fetchone()
        if row is None:
            raise ValueError("operational event organisation missing")
        payload = {
            "event_type": event_type,
            "organisation_id": str(organisation_id),
            "plan_tier": row[0],
            "shared_realm": row[1],
        }
        if count is not None:
            payload["count"] = count
        cursor.execute(
            "INSERT INTO orgs_opswebhookdelivery (id,event_type,dedup_key,organisation_id,payload) "
            "VALUES (%s,%s,%s,%s,%s::jsonb) ON CONFLICT (dedup_key) DO NOTHING",
            [
                new_uuid7(),
                event_type,
                dedup_key or f"{event_type}:{organisation_id}",
                organisation_id,
                json.dumps(payload),
            ],
        )


def enqueue_created(organisation_id: UUID) -> None:
    enqueue_event("workspace.created", organisation_id)
    # One short global lock makes the threshold observation and hourly dedup deterministic.
    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT pg_advisory_xact_lock(hashtextextended('workspace.creation_burst',0))"
        )
        cursor.execute("SELECT clock_timestamp()")
        now = cursor.fetchone()[0]
        cursor.execute(
            "SELECT count(*) FROM orgs_organisation WHERE plan_tier='freemium_pme' AND created_at >= clock_timestamp() - interval '1 hour'",
        )
        count = cursor.fetchone()[0]
        cursor.execute(
            "SELECT EXISTS(SELECT 1 FROM orgs_opswebhookdelivery WHERE dedup_key LIKE %s)",
            [f"workspace.creation_burst_alert:%:{now:%Y%m%d%H}"],
        )
        if count >= 10 and not cursor.fetchone()[0]:
            enqueue_event(
                "workspace.creation_burst_alert",
                organisation_id,
                dedup_key=f"workspace.creation_burst_alert:{organisation_id}:{now:%Y%m%d%H}",
                count=count,
            )
