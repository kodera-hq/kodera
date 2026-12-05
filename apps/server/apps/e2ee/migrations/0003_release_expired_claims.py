"""A claim whose package expired no longer holds its target's slot at that epoch.

Forward-only schema change, with no data rewrite: the partial unique index that allows one claim
of a target per room and epoch now leaves out claims whose bytes were discarded at or after the
package's own expiry. Existing rows keep their columns; any that already match are released.
"""

from django.db import migrations, models


class Migration(migrations.Migration):
    dependencies = [("e2ee", "0002_scope_and_privacy")]

    operations = [
        migrations.RemoveConstraint(
            model_name="keypackage", name="e2ee_package_epoch_claim_unique"
        ),
        migrations.AddConstraint(
            model_name="keypackage",
            constraint=models.UniqueConstraint(
                fields=["claimed_for", "device", "claimed_epoch"],
                condition=models.Q(claimed_at__isnull=False)
                & (
                    models.Q(discarded_at__isnull=True)
                    | models.Q(discarded_at__lt=models.F("expires_at"))
                ),
                name="e2ee_package_epoch_claim_unique",
            ),
        ),
    ]
