"""Keep document and realtime channel admission aligned with live category overrides."""

from importlib import import_module

from django.db import migrations

# Reuse the frozen predecessor definitions, preserving all document, device and ancestor fences.
_PREVIOUS = import_module("apps.docs.migrations.0013_document_role_grants").FORWARD
ROLE_FUNCTIONS = _PREVIOUS[_PREVIOUS.index("CREATE OR REPLACE FUNCTION docs_document_role(") :]
TIMEOUTS = "SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';"


class Migration(migrations.Migration):
    dependencies = [
        ("docs", "0013_document_role_grants"),
        ("workspaces", "0025_category_overrides_and_channel_delete"),
    ]
    operations = [
        migrations.RunSQL(
            TIMEOUTS
            + ROLE_FUNCTIONS.replace(
                "public.workspaces_workspacechannelroleoverride",
                "public.workspaces_effectivechannelroleoverride",
            ),
            reverse_sql=TIMEOUTS + ROLE_FUNCTIONS,
        )
    ]
