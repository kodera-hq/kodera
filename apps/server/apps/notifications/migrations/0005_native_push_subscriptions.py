"""Add native push fields to PushSubscription and opaque DEC-3 wakeup metadata to PushOutbox."""

from django.db import migrations, models


class Migration(migrations.Migration):
    dependencies = [
        ("notifications", "0004_personal_reminders"),
    ]

    operations = [
        migrations.RunSQL(
            "SET LOCAL lock_timeout = '5s'; SET LOCAL statement_timeout = '30s';",
            reverse_sql=migrations.RunSQL.noop,
        ),
        migrations.AddField(
            model_name="pushsubscription",
            name="transport",
            field=models.TextField(default="webpush"),
        ),
        migrations.AddField(
            model_name="pushsubscription",
            name="app_id",
            field=models.TextField(blank=True, default=""),
        ),
        migrations.AddField(
            model_name="pushsubscription",
            name="pushkey_digest",
            field=models.TextField(blank=True, default=""),
        ),
        migrations.AddField(
            model_name="pushoutbox",
            name="event_id",
            field=models.TextField(blank=True, default=""),
        ),
        migrations.AddField(
            model_name="pushoutbox",
            name="room_id",
            field=models.TextField(blank=True, default=""),
        ),
        migrations.AddField(
            model_name="pushoutbox",
            name="unread_count",
            field=models.IntegerField(blank=True, null=True),
        ),
        migrations.AddField(
            model_name="pushoutbox",
            name="priority",
            field=models.TextField(default="high"),
        ),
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
            model_name="pushsubscription",
            constraint=models.CheckConstraint(
                condition=models.Q(("transport__in", ["webpush", "apns", "fcm", "unifiedpush"])),
                name="push_subscription_transport_valid",
            ),
        ),
        migrations.AddConstraint(
            model_name="pushsubscription",
            constraint=models.CheckConstraint(
                condition=models.Q(("app_id__length__lte", 128)),
                name="push_subscription_app_id_bound",
            ),
        ),
        migrations.AddConstraint(
            model_name="pushsubscription",
            constraint=models.CheckConstraint(
                condition=models.Q(
                    models.Q(
                        ("app_id", ""),
                        ("pushkey_digest", ""),
                        ("transport", "webpush"),
                    ),
                    models.Q(
                        models.Q(("transport", "webpush"), _negated=True),
                        models.Q(("app_id", ""), _negated=True),
                        ("pushkey_digest__regex", "^[a-f0-9]{64}$"),
                    ),
                    _connector="OR",
                ),
                name="push_subscription_transport_fields_valid",
            ),
        ),
        migrations.AddConstraint(
            model_name="pushoutbox",
            constraint=models.CheckConstraint(
                condition=models.Q(("event_id__length__lte", 255)),
                name="push_outbox_event_id_bound",
            ),
        ),
        migrations.AddConstraint(
            model_name="pushoutbox",
            constraint=models.CheckConstraint(
                condition=models.Q(("room_id__length__lte", 255)),
                name="push_outbox_room_id_bound",
            ),
        ),
        migrations.AddConstraint(
            model_name="pushoutbox",
            constraint=models.CheckConstraint(
                condition=models.Q(
                    ("unread_count__isnull", True),
                    models.Q(("unread_count__gte", 0), ("unread_count__lte", 1000000)),
                    _connector="OR",
                ),
                name="push_outbox_unread_count_bound",
            ),
        ),
        migrations.AddConstraint(
            model_name="pushoutbox",
            constraint=models.CheckConstraint(
                condition=models.Q(("priority__in", ["high", "low"])),
                name="push_outbox_priority_valid",
            ),
        ),
        migrations.RunSQL(
            migrations.RunSQL.noop,
            reverse_sql="SET LOCAL lock_timeout = '5s'; SET LOCAL statement_timeout = '30s';",
        ),
    ]
