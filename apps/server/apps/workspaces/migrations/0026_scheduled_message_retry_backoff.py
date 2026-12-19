"""Add durable retry backoff fields to ScheduledMessage so retryable rows cannot starve the queue."""

from django.db import migrations, models

TIMEOUTS = "SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';"


class Migration(migrations.Migration):
    dependencies = [
        ("workspaces", "0025_category_overrides_and_channel_delete"),
    ]

    operations = [
        migrations.RunSQL(TIMEOUTS, reverse_sql=migrations.RunSQL.noop),
        migrations.AddField(
            model_name="scheduledmessage",
            name="retry_after",
            field=models.DateTimeField(blank=True, null=True),
        ),
        migrations.AddField(
            model_name="scheduledmessage",
            name="retry_attempts",
            field=models.IntegerField(db_default=0, default=0),
        ),
        migrations.AddConstraint(
            model_name="scheduledmessage",
            constraint=models.CheckConstraint(
                condition=models.Q(retry_attempts__gte=0),
                name="scheduled_message_retry_attempts_valid",
            ),
        ),
        migrations.RunSQL(migrations.RunSQL.noop, reverse_sql=TIMEOUTS),
    ]
