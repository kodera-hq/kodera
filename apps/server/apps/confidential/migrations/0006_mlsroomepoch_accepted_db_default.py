"""Persist a fail-closed PostgreSQL DEFAULT false on MlsRoomEpoch.accepted for rollback safety."""

from django.db import migrations, models

TIMEOUTS = "SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';"


class Migration(migrations.Migration):
    atomic = True

    dependencies = [
        ("confidential", "0005_relay_operation"),
    ]

    operations = [
        migrations.RunSQL(TIMEOUTS, reverse_sql=migrations.RunSQL.noop),
        migrations.AlterField(
            model_name="mlsroomepoch",
            name="accepted",
            field=models.BooleanField(db_default=False, default=False),
        ),
        migrations.RunSQL(migrations.RunSQL.noop, reverse_sql=TIMEOUTS),
    ]
