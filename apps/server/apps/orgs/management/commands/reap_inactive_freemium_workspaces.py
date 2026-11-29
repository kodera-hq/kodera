"""Warn inactive shared freemium owners and resume durable workspace erasure."""

import hashlib
import time
from datetime import timedelta
from typing import Any
from urllib.parse import quote

from django.conf import settings
from django.core.management.base import BaseCommand, CommandError, CommandParser
from django.db import DatabaseError, connection, transaction

from apps.identity.lifecycle_queries import first_active_workspace_identity_id
from apps.orgs.activity import COALESCE_INTERVAL
from apps.orgs.erasure_services import advance_erasure, database_now
from apps.orgs.lifecycle_models import WorkspaceActivity, WorkspaceDeletionRequest
from apps.orgs.management.operator import require_operator_profile
from apps.orgs.models import Membership, Organisation
from apps.orgs.ops_events import enqueue_event
from apps.orgs.privacy_models import PrivacyErasure
from apps.outbox.lifecycle_queries import warning_delivery_outcomes
from apps.outbox.sender import MessageRefusedError, SenderUnavailableError, enqueue_message
from apps.tenancy.lifecycle_queries import inactivity_warning_locale
from apps.workspaces.lifecycle_queries import workspace_has_channels
from core.db.ids import new_uuid7


def commercial_hold(organisation_id) -> bool:
    with connection.cursor() as cursor:
        # Statutory holds additionally exclude automated inactivity erasure.
        cursor.execute(
            "SELECT workspace_commercial_hold(%s,true)",
            [organisation_id],
        )
        return bool(cursor.fetchone()[0])


def reap_one(organisation_id) -> str:
    with transaction.atomic():
        # Same lock order as admission and writes; recheck everything under the fence.
        with connection.cursor() as cursor:
            cursor.execute(
                "SELECT pg_advisory_xact_lock(hashtextextended('privacy_erasure_cutoff:' || %s, 0))",
                [str(organisation_id)],
            )
        org = (
            Organisation.objects.select_for_update()
            .filter(
                pk=organisation_id,
                plan_tier="freemium_pme",
                shared_realm=True,
                is_default_community=False,
                state="active",
                deleted_at__isnull=True,
            )
            .exclude(slug="community")
            .first()
        )
        if org is None or commercial_hold(org.id):
            return "skipped"
        if workspace_has_channels(org.id) and not getattr(
            settings, "KODERA_GOVERNANCE_AUTHORITY_CONFIGURED", False
        ):
            # Internal Matrix rooms support clients without Core callbacks. Their
            # silence is not inactivity evidence, so automated erasure stays held.
            return "skipped"
        activity, _ = WorkspaceActivity.objects.select_for_update().get_or_create(
            organisation=org, defaults={"last_activity_at": database_now()}
        )
        now = database_now()
        last_active = activity.last_activity_at
        activity.last_reaper_attempt_at = now
        activity.save(update_fields=["last_reaper_attempt_at"])
        delivery_ids = activity.warning_delivery_ids or (
            [str(activity.warning_delivery_id)] if activity.warning_delivery_id else []
        )
        deliveries = warning_delivery_outcomes(delivery_ids)
        delivery = next(
            (
                d
                for d in deliveries
                if d.status == "succeeded"
                and d.finished_at is not None
                and d.finished_at <= now - timedelta(days=7)
            ),
            None,
        )
        if deliveries and all(d.status == "failed" for d in deliveries):
            activity.inactivity_warning_sent_at = None
            activity.warning_cycle_activity_at = None
            activity.warning_delivery_id = None
            activity.warning_delivery_ids = []
            activity.save(
                update_fields=[
                    "inactivity_warning_sent_at",
                    "warning_cycle_activity_at",
                    "warning_delivery_id",
                    "warning_delivery_ids",
                ]
            )
        if (
            activity.inactivity_warning_sent_at is not None
            and activity.warning_cycle_activity_at is not None
            and last_active > activity.warning_cycle_activity_at
        ):
            activity.inactivity_warning_sent_at = None
            activity.warning_cycle_activity_at = None
            activity.warning_delivery_id = None
            activity.warning_delivery_ids = []
            activity.save(
                update_fields=[
                    "inactivity_warning_sent_at",
                    "warning_cycle_activity_at",
                    "warning_delivery_id",
                    "warning_delivery_ids",
                ]
            )
        if last_active > now - timedelta(days=23) - COALESCE_INTERVAL:
            return "skipped"
        owners = (
            Membership.objects.filter(
                organisation=org,
                role="org_owner",
                state="active",
                accepted_at__isnull=False,
                deleted_at__isnull=True,
                user__enabled=True,
                user__deleted_at__isnull=True,
            )
            .exclude(user__email__startswith="erased:")
            .select_related("user")
            .order_by("id")
        )
        if activity.inactivity_warning_sent_at is None:
            locale = inactivity_warning_locale(org.id)
            recipients = set()
            for owner in owners:
                if owner.user.email in recipients:
                    continue
                delivery_id = enqueue_message(
                    organisation_id=org.id,
                    template_id="freemium_inactivity_warning",
                    locale=locale,
                    recipient=owner.user.email,
                    params={
                        "organisation_name": org.name,
                        "organisation_slug": org.slug,
                        "deletion_date": max(
                            last_active + timedelta(days=30) + COALESCE_INTERVAL,
                            now + timedelta(days=7),
                        )
                        .date()
                        .isoformat(),
                        "workspace_url": f"{getattr(settings, 'KODERA_APP_ORIGIN', None) or 'https://app.kodera.io'}/{quote(org.slug)}/workspace",
                    },
                    expires_at=now + timedelta(days=6),
                )
                if activity.warning_delivery_id is None:
                    activity.warning_delivery_id = delivery_id
                activity.warning_delivery_ids.append(str(delivery_id))
                recipients.add(owner.user.email)
            if not recipients:
                return "skipped"
            activity.inactivity_warning_sent_at = now
            activity.warning_cycle_activity_at = last_active
            activity.save(
                update_fields=[
                    "inactivity_warning_sent_at",
                    "warning_cycle_activity_at",
                    "warning_delivery_id",
                    "warning_delivery_ids",
                ]
            )
            return "warned"
        if (
            activity.warning_delivery_id is not None
            and delivery is not None
            and delivery.status == "succeeded"
            and delivery.finished_at is not None
            and delivery.finished_at <= now - timedelta(days=7)
            and last_active <= now - timedelta(days=30) - COALESCE_INTERVAL
            and activity.inactivity_warning_sent_at <= now - timedelta(days=7)
            and activity.warning_cycle_activity_at is not None
            and last_active <= activity.warning_cycle_activity_at
        ):
            initiating_owner = owners.first()
            if initiating_owner is None:
                return "skipped"
            with connection.cursor() as cursor:
                cursor.execute(
                    "SELECT privacy_workspace_cutoff(%s,%s,'INACT-1',%s,%s,%s)",
                    [
                        new_uuid7(),
                        org.id,
                        hashlib.sha256(
                            f"inactive:{org.id}:{last_active.isoformat()}".encode()
                        ).hexdigest(),
                        now,
                        first_active_workspace_identity_id(
                            user_id=initiating_owner.user_id, organisation_id=org.id
                        ),
                    ],
                )
            return "cutoff"
        return "skipped"


class Command(BaseCommand):
    help = "Warn at 23 inactive days, purge after 30 days and at least seven days of notice."

    def add_arguments(self, parser: CommandParser) -> None:
        parser.add_argument("--once", action="store_true")
        parser.add_argument("--limit", type=int, default=50)
        parser.add_argument("--budget-s", type=float, default=10)

    def handle(self, *args: Any, **options: Any) -> None:
        require_operator_profile()
        budget = options["budget_s"]
        if not 0 < budget <= 10:
            raise CommandError("--budget-s must be greater than zero and at most 10")
        deadline = time.monotonic() + budget
        limit = options["limit"]
        if not 1 <= limit <= 1000:
            raise CommandError("--limit must be 1 to 1000")
        counts = {"warned": 0, "cutoff": 0, "skipped": 0, "resumed": 0, "held": 0}
        from apps.orgs.workspace_deletion import advance_workspace_deletion

        for request_id in (
            WorkspaceDeletionRequest.objects.filter(
                status="queued", created_at__lte=database_now() - timedelta(days=1)
            )
            .order_by("created_at")
            .values_list("id", flat=True)[:limit]
        ):
            if time.monotonic() >= deadline:
                break
            try:
                advance_workspace_deletion(request_id)
            except DatabaseError:
                counts["held"] += 1
        # Include resumed activity so warning cycles reset even before the next 23-day boundary.
        with connection.cursor() as cursor:
            cursor.execute(
                "SELECT o.id FROM orgs_organisation o LEFT JOIN orgs_workspaceactivity a "
                "ON a.organisation_id=o.id WHERE o.plan_tier='freemium_pme' AND o.shared_realm "
                "AND NOT o.is_default_community AND o.slug <> 'community' AND o.state='active' "
                "AND o.deleted_at IS NULL AND NOT workspace_commercial_hold(o.id,true) "
                "AND (coalesce(a.last_activity_at,o.created_at) <= clock_timestamp()-interval '23 days' "
                "OR (a.inactivity_warning_sent_at IS NOT NULL AND a.last_activity_at > a.warning_cycle_activity_at)) "
                "ORDER BY coalesce(a.last_reaper_attempt_at,'-infinity'::timestamptz), a.last_activity_at, o.id LIMIT %s",
                [limit],
            )
            ids = [item[0] for item in cursor.fetchall()]
        for organisation_id in ids:
            if time.monotonic() >= deadline:
                break
            try:
                with transaction.atomic():
                    with connection.cursor() as cursor:
                        cursor.execute("SET LOCAL lock_timeout='3s'")
                        cursor.execute(
                            "SELECT pg_advisory_xact_lock(hashtextextended('privacy_erasure_cutoff:' || %s,0))",
                            [str(organisation_id)],
                        )
                    WorkspaceActivity.objects.get_or_create(organisation_id=organisation_id)
                    WorkspaceActivity.objects.filter(pk=organisation_id).update(
                        last_reaper_attempt_at=database_now()
                    )
                    try:
                        # reap_one owns a savepoint, so a failed warning rolls back only
                        # that candidate's work, retaining its rotation timestamp.
                        counts[reap_one(organisation_id)] += 1
                    except (DatabaseError, MessageRefusedError, SenderUnavailableError):
                        counts["held"] += 1
                        self.stderr.write(
                            f"workspace_warning held organisation_id={organisation_id}"
                        )
            except (DatabaseError, MessageRefusedError, SenderUnavailableError):
                counts["held"] += 1
                self.stderr.write(f"workspace_warning held organisation_id={organisation_id}")
        from apps.orgs.lifecycle_erasure import configured_adapters

        erasures = PrivacyErasure.objects.filter(
            status__in=["cutoff", "core_purged"],
            instruction_ref__in=["OWNER-1", "INACT-1"],
            purge_not_before__lte=database_now(),
        ).order_by("updated_at", "id")[:limit]
        for row in erasures:
            if time.monotonic() >= deadline:
                break
            try:
                # Rotate held journals through the bounded queue rather than allowing
                # the same first page to starve later owner requests indefinitely.
                with connection.cursor() as cursor:
                    cursor.execute("SELECT privacy_mark_lifecycle_attempt(%s)", [row.id])
                # Local cleanup advances independently of a remote provider outage.
                progress = advance_erasure(row.id, {}, deadline=deadline)
                if progress["core_purged"] and row.instruction_ref == "INACT-1":
                    with transaction.atomic():
                        enqueue_event("workspace.auto_purged_inactive", row.organisation_reference)
                counts["resumed"] += 1
                progress = advance_erasure(
                    row.id, configured_adapters(deadline=deadline), deadline=deadline
                )
            except (
                Exception
            ):  # Provider failures hold this journal; the next workspace still progresses.
                counts["held"] += 1
                self.stderr.write(f"workspace_erasure held request_id={row.id}")
                continue
            counts["held"] += int(not progress["complete"])
        self.stdout.write(
            "inactive_workspaces " + " ".join(f"{key}={value}" for key, value in counts.items())
        )
