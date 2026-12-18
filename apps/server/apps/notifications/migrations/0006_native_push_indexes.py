"""Create native push lookup and active-event deduplication indexes concurrently (zero-downtime)."""

from django.contrib.postgres.operations import AddIndexConcurrently
from django.db import migrations, models

CREATE_ACTIVE_EVENT_UNIQUE_SQL = (
    "CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS push_outbox_active_event_unique "
    "ON notifications_pushoutbox (subscription_id, subscription_version, event_id) "
    "WHERE (state IN ('pending', 'in_flight') AND NOT (event_id = ''));"
)
DROP_ACTIVE_EVENT_UNIQUE_SQL = "DROP INDEX CONCURRENTLY IF EXISTS push_outbox_active_event_unique;"


class Migration(migrations.Migration):
    atomic = False

    dependencies = [
        ("notifications", "0005_native_push_subscriptions"),
    ]

    operations = [
        AddIndexConcurrently(
            model_name="pushsubscription",
            index=models.Index(
                fields=["pushkey_digest", "app_id"],
                name="push_sub_pushkey_app_idx",
            ),
        ),
        AddIndexConcurrently(
            model_name="pushoutbox",
            index=models.Index(
                fields=["subscription", "event_id"],
                name="push_outbox_sub_event_idx",
            ),
        ),
        migrations.SeparateDatabaseAndState(
            database_operations=[
                migrations.RunSQL(
                    CREATE_ACTIVE_EVENT_UNIQUE_SQL,
                    reverse_sql=DROP_ACTIVE_EVENT_UNIQUE_SQL,
                ),
            ],
            state_operations=[
                migrations.AddConstraint(
                    model_name="pushoutbox",
                    constraint=models.UniqueConstraint(
                        condition=models.Q(
                            ("state__in", ["pending", "in_flight"]),
                            models.Q(("event_id", ""), _negated=True),
                        ),
                        fields=("subscription", "subscription_version", "event_id"),
                        name="push_outbox_active_event_unique",
                    ),
                ),
            ],
        ),
    ]
