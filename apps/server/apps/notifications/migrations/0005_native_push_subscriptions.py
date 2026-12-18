"""Add native push transport, app_id, and blinded pushkey_digest to PushSubscription."""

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
        migrations.AddIndex(
            model_name="pushsubscription",
            index=models.Index(
                fields=["pushkey_digest", "app_id"],
                name="push_sub_pushkey_app_idx",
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
        migrations.RunSQL(
            migrations.RunSQL.noop,
            reverse_sql="SET LOCAL lock_timeout = '5s'; SET LOCAL statement_timeout = '30s';",
        ),
    ]
