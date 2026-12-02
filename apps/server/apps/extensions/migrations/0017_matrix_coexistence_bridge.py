"""Admit controlled external Matrix bridges; remove their replay state on downgrade."""

from django.db import migrations, models
from django.db.models import Q


class Migration(migrations.Migration):
    dependencies = [("extensions", "0016_markdown_import_source")]
    operations = [
        migrations.RunSQL(
            "SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';",
            reverse_sql=migrations.RunSQL.noop,
        ),
        migrations.RemoveConstraint(
            model_name="coexistencebridge", name="extension_coexistence_source"
        ),
        migrations.RemoveConstraint(
            model_name="coexistencebridge", name="extension_coexistence_ext_ids"
        ),
        migrations.AddConstraint(
            model_name="coexistencebridge",
            constraint=models.CheckConstraint(
                name="extension_coexistence_source",
                condition=Q(source__in=("slack", "discord", "matrix")),
            ),
        ),
        migrations.AddConstraint(
            model_name="coexistencebridge",
            constraint=models.CheckConstraint(
                name="extension_coexistence_ext_ids",
                condition=(
                    Q(source__in=("slack", "discord"))
                    & Q(external_workspace_id__regex=r"^[A-Za-z0-9_.-]{1,128}$")
                    & Q(external_channel_id__regex=r"^[A-Za-z0-9_.-]{1,128}$")
                )
                | (
                    Q(source="matrix")
                    & Q(external_workspace_id__regex=r"^[a-z0-9.-]{1,120}(?::[0-9]{1,5})?$")
                    & Q(
                        external_channel_id__regex=r"^(?=.{1,128}$)![A-Za-z0-9_./=-]{1,64}:[a-z0-9.-]{1,60}(?::[0-9]{1,5})?$"
                    )
                ),
            ),
        ),
        migrations.RunSQL(
            migrations.RunSQL.noop,
            reverse_sql="""
            SET LOCAL lock_timeout='5s';
            SET LOCAL statement_timeout='30s';
            ALTER TABLE extensions_coexistencereplayguard DISABLE TRIGGER USER;
            ALTER TABLE extensions_coexistencebridge DISABLE TRIGGER USER;
            DELETE FROM extensions_coexistencereplayguard WHERE bridge_id IN
                (SELECT id FROM extensions_coexistencebridge WHERE source='matrix');
            DELETE FROM extensions_coexistencebridge WHERE source='matrix';
            -- Flush deferred foreign-key checks before altering the tables again.
            SET CONSTRAINTS ALL IMMEDIATE;
            ALTER TABLE extensions_coexistencebridge ENABLE TRIGGER USER;
            ALTER TABLE extensions_coexistencereplayguard ENABLE TRIGGER USER;
        """,
        ),
    ]
