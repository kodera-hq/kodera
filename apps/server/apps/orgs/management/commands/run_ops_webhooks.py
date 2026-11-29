"""Drain aggregate operational notifications with bounded, SSRF-safe delivery."""

import json
import time
from datetime import timedelta
from typing import Any

from django.conf import settings
from django.core.management.base import BaseCommand, CommandError, CommandParser
from django.db import connection, transaction
from django.db.models import DateTimeField, F, Func
from django.db.models.functions import Coalesce, Greatest

from apps.media import outbound
from apps.orgs.lifecycle_models import OpsWebhookDelivery
from apps.orgs.management.operator import require_operator_profile
from config.environment import ops_discord_webhook_url

# Claims share admission; cooldown publication briefly excludes new claims. Always
# acquire this before delivery row locks so independent responses cannot deadlock.
OPS_WEBHOOK_LOCK = 0x4B4F50535748


def discord_payload(row: OpsWebhookDelivery) -> bytes:
    # Render only fixed fields; stored user-chosen text can never reach the transport.
    content = f"{row.event_type} organisation_id={row.organisation_id} plan_tier={row.payload['plan_tier']} shared_realm={row.payload['shared_realm']}"
    if "count" in row.payload:
        content += f" count={row.payload['count']}"
    return json.dumps({"content": content[:1900], "allowed_mentions": {"parse": []}}).encode()


class Command(BaseCommand):
    help = "Send pending operational notifications; unconfigured webhooks leave rows pending."

    def add_arguments(self, parser: CommandParser) -> None:
        parser.add_argument("--once", action="store_true")
        parser.add_argument("--budget-s", type=float, default=10)

    def handle(self, *args: Any, **options: Any) -> None:
        require_operator_profile()
        budget = options["budget_s"]
        if not 0 < budget <= 60:
            raise CommandError("--budget-s must be greater than 0 and at most 60")
        url = ops_discord_webhook_url(
            {
                "KODERA_OPS_DISCORD_WEBHOOK_URL": getattr(
                    settings, "KODERA_OPS_DISCORD_WEBHOOK_URL", None
                )
                or ""
            }
        )
        if url is None:
            self.stdout.write("ops_webhooks skipped=unconfigured")
            return
        destination = outbound.target(url, https_only=True)
        deadline = time.monotonic() + budget
        sent = failed = 0
        db_now = Func(function="clock_timestamp", output_field=DateTimeField())
        while time.monotonic() < deadline:
            with transaction.atomic():
                with connection.cursor() as cursor:
                    cursor.execute("SELECT pg_advisory_xact_lock_shared(%s)", [OPS_WEBHOOK_LOCK])
                row = (
                    OpsWebhookDelivery.objects.select_for_update(skip_locked=True)
                    .filter(status="pending", next_attempt_at__lte=db_now)
                    .extra(
                        where=[
                            "NOT EXISTS (SELECT 1 FROM orgs_opswebhookdelivery t "
                            "WHERE t.throttled_until > clock_timestamp())"
                        ]
                    )
                    .order_by("next_attempt_at", "id")
                    .first()
                )
                if row is None:
                    break
                if row.attempts >= 10:
                    row.status = "failed"
                    row.save(update_fields=["status"])
                    failed += 1
                    continue
                row.attempts += 1
                # Durable lease: network I/O happens after this transaction commits.
                OpsWebhookDelivery.objects.filter(pk=row.pk).update(
                    attempts=row.attempts, next_attempt_at=db_now + timedelta(seconds=120)
                )
            if time.monotonic() >= deadline:
                break
            status = None
            retry_after = 0.0
            transport = None
            response = None
            try:
                transport, response = outbound.request(
                    destination,
                    deadline=min(deadline, time.monotonic() + 10),
                    method="POST",
                    body=discord_payload(row),
                    headers={"Content-Type": "application/json"},
                    pool="webhook",
                )
                status = response.status
                if status in {429, 503}:
                    try:
                        retry_after = min(
                            86400.0, max(0.0, float(response.getheader("Retry-After", "0")))
                        )
                    except ValueError:
                        retry_after = 0.0
            except (outbound.FetchError, outbound.BlockedTargetError, OSError):
                pass
            finally:
                if response is not None:
                    response.close()
                if transport is not None:
                    transport.close()
            success = status in {200, 204}
            permanent = status is not None and 400 <= status < 500 and status != 429
            state = (
                "sent" if success else "failed" if permanent or row.attempts >= 10 else "pending"
            )
            with transaction.atomic():
                if status in {429, 503}:
                    with connection.cursor() as cursor:
                        cursor.execute("SELECT pg_advisory_xact_lock(%s)", [OPS_WEBHOOK_LOCK])
                cooldown = (
                    db_now + timedelta(seconds=max(retry_after, 30))
                    if status in {429, 503}
                    else None
                )
                OpsWebhookDelivery.objects.filter(
                    pk=row.pk, attempts=row.attempts, status="pending"
                ).update(
                    status=state,
                    throttled_until=(
                        Greatest(Coalesce(F("throttled_until"), cooldown), cooldown)
                        if cooldown is not None
                        else F("throttled_until")
                    ),
                    sent_at=db_now if success else None,
                    next_attempt_at=db_now
                    + timedelta(seconds=max(retry_after, min(86400, 30 * 2 ** (row.attempts - 1)))),
                )
            if status in {429, 503}:
                break
            sent += int(success)
            failed += int(state == "failed")
        self.stdout.write(f"ops_webhooks sent={sent} failed={failed}")
