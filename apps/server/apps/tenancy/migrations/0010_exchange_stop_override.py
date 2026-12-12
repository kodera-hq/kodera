"""Record an operator's audited stop override for a disabled exchange (SRV-ADR-0027).

The three columns are nullable without a default, so adding them rewrites no row. Every existing
row holds three NULLs, so both checks validate on a scan of a table that holds one row per tenant;
the short lock timeout fails the migration, in either direction, rather than queueing traffic
behind it.
"""

from django.db import migrations, models


class Migration(migrations.Migration):
    dependencies = [("tenancy", "0009_exchange_sweep_status")]
    operations = [
        migrations.RunSQL(
            "SET LOCAL lock_timeout = '5s'; SET LOCAL statement_timeout = '30s'",
            migrations.RunSQL.noop,
        ),
        migrations.AddField(
            model_name="tenant",
            name="matrix_session_exchange_stop_override_at",
            field=models.DateTimeField(blank=True, null=True),
        ),
        migrations.AddField(
            model_name="tenant",
            name="matrix_session_exchange_stop_override_by",
            field=models.UUIDField(blank=True, null=True),
        ),
        migrations.AddField(
            model_name="tenant",
            name="matrix_session_exchange_stop_override_reason",
            field=models.TextField(blank=True, null=True),
        ),
        migrations.AddConstraint(
            model_name="tenant",
            constraint=models.CheckConstraint(
                condition=models.Q(
                    matrix_session_exchange_stop_override_at__isnull=True,
                    matrix_session_exchange_stop_override_by__isnull=True,
                    matrix_session_exchange_stop_override_reason__isnull=True,
                )
                | models.Q(
                    matrix_session_exchange_stop_override_at__isnull=False,
                    matrix_session_exchange_stop_override_by__isnull=False,
                    matrix_session_exchange_stop_override_reason__isnull=False,
                ),
                name="tenancy_exchange_stop_override_complete",
            ),
        ),
        migrations.AddConstraint(
            model_name="tenant",
            constraint=models.CheckConstraint(
                condition=models.Q(matrix_session_exchange_stop_override_reason__isnull=True)
                | models.Q(matrix_session_exchange_stop_override_reason__length__range=(1, 500)),
                name="tenancy_exchange_stop_override_reason_valid",
            ),
        ),
        # Last forwards, so first when unapplied: the reversal drops its constraints and columns
        # under the same timeouts.
        migrations.RunSQL(
            migrations.RunSQL.noop,
            "SET LOCAL lock_timeout = '5s'; SET LOCAL statement_timeout = '30s'",
        ),
    ]
