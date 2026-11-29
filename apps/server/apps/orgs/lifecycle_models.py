"""Narrow customer admission, activity and aggregate operational delivery journals."""

from django.db import models
from django.db.models.functions import Now
from django.utils import timezone

from core.db.ids import new_uuid7
from core.db.models import StoredModel


class WorkspaceDeletionRequest(StoredModel):
    organisation_reference = models.UUIDField(db_index=True)
    erasure_id = models.UUIDField(unique=True, null=True, blank=True)
    requester_user_id = models.UUIDField()
    requester_principal_sha256 = models.CharField(max_length=64)
    requester_audience = models.TextField()
    request_sha256 = models.CharField(max_length=64)
    authorization_sha256 = models.CharField(max_length=64)
    status = models.TextField(default="queued", db_default="queued")
    idempotency_key = models.CharField(max_length=255)
    reason = models.TextField(blank=True)

    class Meta:
        constraints = [
            models.UniqueConstraint(
                fields=["organisation_reference", "idempotency_key"],
                name="workspace_deletion_replay",
            ),
            models.CheckConstraint(
                condition=models.Q(idempotency_key__regex=r"^[!-~]{16,255}$"),
                name="workspace_deletion_key",
            ),
            models.CheckConstraint(
                condition=models.Q(reason__length__lte=500), name="workspace_deletion_reason"
            ),
        ]


class WorkspaceActivity(models.Model):
    organisation = models.OneToOneField(
        "orgs.Organisation", primary_key=True, on_delete=models.RESTRICT
    )
    last_activity_at = models.DateTimeField(default=timezone.now, db_default=Now())
    inactivity_warning_sent_at = models.DateTimeField(null=True, blank=True)
    warning_cycle_activity_at = models.DateTimeField(null=True, blank=True)
    warning_delivery_id = models.UUIDField(null=True, blank=True)
    warning_delivery_ids = models.JSONField(default=list, db_default=[])
    last_reaper_attempt_at = models.DateTimeField(null=True, blank=True)
    updated_at = models.DateTimeField(default=timezone.now, db_default=Now())

    class Meta:
        constraints = [
            models.CheckConstraint(
                condition=models.Q(
                    inactivity_warning_sent_at__isnull=True, warning_cycle_activity_at__isnull=True
                )
                | models.Q(
                    inactivity_warning_sent_at__isnull=False,
                    warning_cycle_activity_at__isnull=False,
                ),
                name="workspace_activity_warning_pair",
            )
        ]

    def __str__(self) -> str:
        return str(self.organisation_id)


class OpsWebhookDelivery(models.Model):
    id = models.UUIDField(primary_key=True, default=new_uuid7, editable=False)
    event_type = models.TextField()
    dedup_key = models.TextField(unique=True)
    organisation_id = models.UUIDField()
    payload = models.JSONField()
    status = models.TextField(default="pending", db_default="pending")
    attempts = models.PositiveSmallIntegerField(default=0, db_default=0)
    next_attempt_at = models.DateTimeField(default=timezone.now, db_default=Now())
    created_at = models.DateTimeField(default=timezone.now, db_default=Now())
    sent_at = models.DateTimeField(null=True, blank=True)
    throttled_until = models.DateTimeField(null=True, blank=True)

    class Meta:
        constraints = [
            models.CheckConstraint(
                condition=models.Q(
                    event_type__in=[
                        "workspace.created",
                        "workspace.deleted",
                        "workspace.auto_purged_inactive",
                        "workspace.creation_burst_alert",
                    ]
                ),
                name="ops_webhook_event_type",
            ),
            models.CheckConstraint(
                condition=models.Q(status__in=["pending", "sent", "failed"]),
                name="ops_webhook_status",
            ),
        ]
        indexes = [models.Index(fields=["status", "next_attempt_at"], name="ops_webhook_due")]

    def __str__(self) -> str:
        return f"{self.event_type}:{self.id}"


class MatrixErasureRoom(StoredModel):
    """Operator-only recovery bindings survive alias removal and uncertain HTTP outcomes."""

    erasure = models.ForeignKey("orgs.PrivacyErasure", on_delete=models.RESTRICT)
    channel_id = models.UUIDField()
    server_name = models.TextField()
    room_id = models.TextField(blank=True)
    deletion_id = models.TextField(blank=True)
    absent_at = models.DateTimeField(null=True, blank=True)
    unverifiable_reason = models.TextField(blank=True)
    local_only_verified = models.BooleanField(default=False)
    state_absent_verified = models.BooleanField(default=False)

    class Meta:
        constraints = [
            models.UniqueConstraint(fields=["erasure", "channel_id"], name="matrix_erasure_channel")
        ]


class ObjectErasureProgress(models.Model):
    """Operator-only resumable deletion cursor bound to the immutable inventory."""

    erasure = models.OneToOneField(
        "orgs.PrivacyErasure", primary_key=True, on_delete=models.RESTRICT
    )
    inventory_sha256 = models.CharField(max_length=64)
    last_deleted_key = models.TextField(blank=True)

    def __str__(self) -> str:
        return str(self.erasure_id)
