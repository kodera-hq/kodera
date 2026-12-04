"""Public acceptance evidence only; no MLS group secret is admitted here."""

from django.db import models

from core.db.models import StoredModel


class MlsRoomEpoch(StoredModel):
    room = models.ForeignKey("e2ee.Room", on_delete=models.RESTRICT)
    epoch = models.BigIntegerField()
    commit_sequence = models.BigIntegerField()
    commit_digest = models.TextField()
    device_ids = models.JSONField(default=list)
    # True only for rows written by `accept_epoch` from the signed commit in the relay transaction.
    # Rows backfilled from participant history are False and are never served as a roster.
    accepted = models.BooleanField(default=True)

    class Meta:
        constraints = [
            models.UniqueConstraint(fields=["room", "epoch"], name="mls_room_epoch_unique"),
            models.CheckConstraint(
                condition=models.Q(epoch__gte=0, commit_sequence__gte=0),
                name="mls_epoch_nonnegative",
            ),
        ]


class DeviceVerificationBundle(StoredModel):
    device = models.OneToOneField("e2ee.Device", on_delete=models.RESTRICT)
    revision = models.BigIntegerField()
    public_bundle = models.JSONField()

    class Meta:
        constraints = [
            models.CheckConstraint(
                condition=models.Q(revision__gte=1), name="verification_revision_positive"
            ),
        ]


class KeyBackupArchive(StoredModel):
    organisation = models.ForeignKey("orgs.Organisation", on_delete=models.RESTRICT)
    membership = models.OneToOneField("orgs.Membership", on_delete=models.RESTRICT)
    source_device = models.ForeignKey("e2ee.Device", on_delete=models.RESTRICT)
    backup_epoch = models.BigIntegerField()
    kdf_kind = models.TextField()
    iterations = models.IntegerField()
    capsule_sha256 = models.TextField()
    capsule = models.BinaryField(null=True)
    discarded_at = models.DateTimeField(null=True)

    class Meta:
        constraints = [
            models.CheckConstraint(
                condition=models.Q(backup_epoch__gte=1),
                name="key_backup_epoch_positive",
            ),
            models.CheckConstraint(
                condition=(
                    models.Q(kdf_kind="recovery-key", iterations=0)
                    | models.Q(
                        kdf_kind="passphrase",
                        iterations__gte=600_000,
                        iterations__lte=2_000_000,
                    )
                ),
                name="key_backup_kdf_valid",
            ),
            models.CheckConstraint(
                condition=models.Q(capsule_sha256__regex=r"^[0-9a-f]{64}$"),
                name="key_backup_sha256_hex",
            ),
            models.CheckConstraint(
                condition=(
                    models.Q(capsule__isnull=False, discarded_at__isnull=True)
                    | models.Q(capsule__isnull=True, discarded_at__isnull=False)
                ),
                name="key_backup_discard_state",
            ),
        ]


class RelayOperation(StoredModel):
    """The first outcome of one device's commit or KeyPackage claim, by its operation ID.

    Written in the transaction that ran the operation and never updated, so Core can answer
    "what happened to this operation" after its idempotency replay window has passed. A refusal
    is recorded only once the caller's device and room are resolved; the first record wins, so a
    late copy of a refused operation is refused again. Identifiers and digests only: no
    KeyPackage, commit body or other ciphertext is kept here.
    """

    organisation = models.ForeignKey("orgs.Organisation", on_delete=models.RESTRICT)
    room = models.ForeignKey("e2ee.Room", on_delete=models.RESTRICT)
    device = models.ForeignKey(
        "e2ee.Device", on_delete=models.RESTRICT, related_name="relay_operations"
    )
    operation_id = models.UUIDField()
    kind = models.TextField()
    base_epoch = models.BigIntegerField()
    outcome = models.TextField()
    refusal_status = models.SmallIntegerField(null=True)
    refusal_kind = models.TextField(default="")
    result_epoch = models.BigIntegerField(null=True)
    commit_sequence = models.BigIntegerField(null=True)
    commit_sha256 = models.TextField(default="")
    device_ids = models.JSONField(null=True)
    key_package = models.ForeignKey(
        "e2ee.KeyPackage", on_delete=models.RESTRICT, null=True, related_name="+"
    )
    target_device = models.ForeignKey(
        "e2ee.Device", on_delete=models.RESTRICT, null=True, related_name="+"
    )

    class Meta:
        constraints = [
            models.UniqueConstraint(
                fields=["device", "operation_id"], name="relay_operation_unique"
            ),
            models.CheckConstraint(
                condition=models.Q(kind__in=["commit", "claim"], base_epoch__gte=0),
                name="relay_operation_kind",
            ),
            models.CheckConstraint(
                condition=models.Q(
                    outcome="refused",
                    refusal_status__gte=400,
                    refusal_status__lte=499,
                    result_epoch__isnull=True,
                    commit_sequence__isnull=True,
                    commit_sha256="",
                    device_ids__isnull=True,
                    key_package__isnull=True,
                    target_device__isnull=True,
                )
                | models.Q(
                    outcome="accepted",
                    kind="commit",
                    refusal_status__isnull=True,
                    refusal_kind="",
                    result_epoch__gte=1,
                    commit_sequence__gte=1,
                    commit_sha256__regex=r"^[0-9a-f]{64}$",
                    device_ids__isnull=False,
                    key_package__isnull=True,
                    target_device__isnull=True,
                )
                | models.Q(
                    outcome="accepted",
                    kind="claim",
                    refusal_status__isnull=True,
                    refusal_kind="",
                    result_epoch__gte=0,
                    commit_sequence__isnull=True,
                    commit_sha256="",
                    device_ids__isnull=True,
                    key_package__isnull=False,
                    target_device__isnull=False,
                ),
                name="relay_operation_outcome",
            ),
        ]
