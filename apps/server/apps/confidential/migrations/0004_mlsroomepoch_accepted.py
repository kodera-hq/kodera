"""Mark accepted-commit evidence apart from rosters backfilled from participant history."""

from django.db import migrations, models


class Migration(migrations.Migration):
    dependencies = [
        ("confidential", "0003_key_backup_archive"),
    ]

    operations = [
        migrations.RunSQL(
            "SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';",
            reverse_sql=migrations.RunSQL.noop,
        ),
        # Every row present now was either backfilled by 0002 (a reconstruction from participant
        # rows) or written before rosters were served: none is marked as accepted history.
        migrations.AddField(
            model_name="mlsroomepoch",
            name="accepted",
            field=models.BooleanField(default=False),
        ),
        migrations.AlterField(
            model_name="mlsroomepoch",
            name="accepted",
            field=models.BooleanField(default=True),
        ),
    ]
