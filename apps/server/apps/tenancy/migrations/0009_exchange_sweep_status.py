"""Store the latest sweep and allow the deployed API role to record a tenant report."""

from django.db import migrations, models

COLUMNS = (
    "matrix_session_exchange_reported_at, matrix_session_exchange_socket_serving, "
    "matrix_session_exchange_sweep_failing, matrix_session_exchange_last_sweep_at, "
    "matrix_session_exchange_stopped_at"
)
IF_ROLE = """
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'kodera_api') THEN
        %s;
    END IF;
END $$;
"""


class Migration(migrations.Migration):
    dependencies = [("tenancy", "0008_matrix_session_exchange")]
    operations = [
        migrations.RunSQL(
            "SET LOCAL lock_timeout = '5s'; SET LOCAL statement_timeout = '30s'",
            migrations.RunSQL.noop,
        ),
        migrations.AddField(
            model_name="tenant",
            name="matrix_session_exchange_sweep_failing",
            field=models.BooleanField(null=True, blank=True),
        ),
        migrations.AddField(
            model_name="tenant",
            name="matrix_session_exchange_last_sweep_at",
            field=models.DateTimeField(null=True, blank=True),
        ),
        migrations.RunSQL(
            IF_ROLE % f"GRANT UPDATE ({COLUMNS}) ON public.tenancy_tenant TO kodera_api",
            IF_ROLE % f"REVOKE UPDATE ({COLUMNS}) ON public.tenancy_tenant FROM kodera_api",
        ),
    ]
