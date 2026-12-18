"""Create native push lookup and active-event deduplication indexes concurrently (zero-downtime)."""

from typing import Any

from django.db import migrations, models

SET_SESSION_TIMEOUTS = "SET lock_timeout = '5s'; SET statement_timeout = '30s';"
RESET_SESSION_TIMEOUTS = "RESET lock_timeout; RESET statement_timeout;"
SET_LOCAL_TIMEOUTS = "SET LOCAL lock_timeout = '5s'; SET LOCAL statement_timeout = '30s';"

CREATE_PUSHKEY_INDEX_CONCURRENTLY = (
    "CREATE INDEX CONCURRENTLY IF NOT EXISTS push_sub_pushkey_app_idx "
    "ON notifications_pushsubscription (pushkey_digest, app_id);"
)
DROP_PUSHKEY_INDEX_CONCURRENTLY = "DROP INDEX CONCURRENTLY IF EXISTS push_sub_pushkey_app_idx;"
CREATE_PUSHKEY_INDEX_IN_TX = (
    "CREATE INDEX IF NOT EXISTS push_sub_pushkey_app_idx "
    "ON notifications_pushsubscription (pushkey_digest, app_id);"
)
DROP_PUSHKEY_INDEX_IN_TX = "DROP INDEX IF EXISTS push_sub_pushkey_app_idx;"

CREATE_OUTBOX_EVENT_INDEX_CONCURRENTLY = (
    "CREATE INDEX CONCURRENTLY IF NOT EXISTS push_outbox_sub_event_idx "
    "ON notifications_pushoutbox (subscription_id, event_id);"
)
DROP_OUTBOX_EVENT_INDEX_CONCURRENTLY = (
    "DROP INDEX CONCURRENTLY IF EXISTS push_outbox_sub_event_idx;"
)
CREATE_OUTBOX_EVENT_INDEX_IN_TX = (
    "CREATE INDEX IF NOT EXISTS push_outbox_sub_event_idx "
    "ON notifications_pushoutbox (subscription_id, event_id);"
)
DROP_OUTBOX_EVENT_INDEX_IN_TX = "DROP INDEX IF EXISTS push_outbox_sub_event_idx;"

CREATE_ACTIVE_EVENT_UNIQUE_CONCURRENTLY = (
    "CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS push_outbox_active_event_unique "
    "ON notifications_pushoutbox (subscription_id, subscription_version, event_id) "
    "WHERE (state IN ('pending', 'in_flight') AND NOT (event_id = ''));"
)
DROP_ACTIVE_EVENT_UNIQUE_CONCURRENTLY = (
    "DROP INDEX CONCURRENTLY IF EXISTS push_outbox_active_event_unique;"
)
CREATE_ACTIVE_EVENT_UNIQUE_IN_TX = (
    "CREATE UNIQUE INDEX IF NOT EXISTS push_outbox_active_event_unique "
    "ON notifications_pushoutbox (subscription_id, subscription_version, event_id) "
    "WHERE (state IN ('pending', 'in_flight') AND NOT (event_id = ''));"
)
DROP_ACTIVE_EVENT_UNIQUE_IN_TX = "DROP INDEX IF EXISTS push_outbox_active_event_unique;"


def _forwards(apps: Any, schema_editor: Any) -> None:
    del apps
    if schema_editor.connection.in_atomic_block:
        schema_editor.execute(SET_LOCAL_TIMEOUTS)
        schema_editor.execute(CREATE_PUSHKEY_INDEX_IN_TX)
        schema_editor.execute(CREATE_OUTBOX_EVENT_INDEX_IN_TX)
        schema_editor.execute(CREATE_ACTIVE_EVENT_UNIQUE_IN_TX)
        return
    schema_editor.execute(SET_SESSION_TIMEOUTS)
    try:
        schema_editor.execute(CREATE_PUSHKEY_INDEX_CONCURRENTLY)
        schema_editor.execute(CREATE_OUTBOX_EVENT_INDEX_CONCURRENTLY)
        schema_editor.execute(CREATE_ACTIVE_EVENT_UNIQUE_CONCURRENTLY)
    finally:
        schema_editor.execute(RESET_SESSION_TIMEOUTS)


def _backwards(apps: Any, schema_editor: Any) -> None:
    del apps
    if schema_editor.connection.in_atomic_block:
        schema_editor.execute(SET_LOCAL_TIMEOUTS)
        schema_editor.execute(DROP_ACTIVE_EVENT_UNIQUE_IN_TX)
        schema_editor.execute(DROP_OUTBOX_EVENT_INDEX_IN_TX)
        schema_editor.execute(DROP_PUSHKEY_INDEX_IN_TX)
        return
    schema_editor.execute(SET_SESSION_TIMEOUTS)
    try:
        schema_editor.execute(DROP_ACTIVE_EVENT_UNIQUE_CONCURRENTLY)
        schema_editor.execute(DROP_OUTBOX_EVENT_INDEX_CONCURRENTLY)
        schema_editor.execute(DROP_PUSHKEY_INDEX_CONCURRENTLY)
    finally:
        schema_editor.execute(RESET_SESSION_TIMEOUTS)


class Migration(migrations.Migration):
    atomic = False

    dependencies = [
        ("notifications", "0005_native_push_subscriptions"),
    ]

    operations = [
        migrations.RunPython(_forwards, _backwards),
        migrations.SeparateDatabaseAndState(
            database_operations=[],
            state_operations=[
                migrations.AddIndex(
                    model_name="pushsubscription",
                    index=models.Index(
                        fields=["pushkey_digest", "app_id"],
                        name="push_sub_pushkey_app_idx",
                    ),
                ),
                migrations.AddIndex(
                    model_name="pushoutbox",
                    index=models.Index(
                        fields=["subscription", "event_id"],
                        name="push_outbox_sub_event_idx",
                    ),
                ),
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
