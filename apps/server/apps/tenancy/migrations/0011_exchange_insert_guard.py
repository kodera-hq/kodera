"""Refuse non-default Matrix Session Exchange columns on tenant creation.

The deployed API role holds table-wide INSERT on ``public.tenancy_tenant``. A separate
trigger already refuses stop-override columns at insert time; this migration extends the
same ``BEFORE INSERT`` barrier to the exchange toggle, client API host, disablement timestamp,
receipt status columns, and sweep status columns so a new row always starts with the exchange
disabled and unreported.
"""

from django.db import migrations

GUARD_SQL = """
CREATE OR REPLACE FUNCTION public.tenancy_exchange_state_insert_guard() RETURNS trigger
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, public, pg_temp AS $$
BEGIN
  IF NEW.matrix_session_exchange IS NOT FALSE
     OR NEW.matrix_client_api_host IS NOT NULL
     OR NEW.matrix_session_exchange_disabled_at IS NOT NULL
     OR NEW.matrix_session_exchange_stopped_at IS NOT NULL
     OR NEW.matrix_session_exchange_reported_at IS NOT NULL
     OR NEW.matrix_session_exchange_socket_serving IS NOT NULL
     OR NEW.matrix_session_exchange_sweep_failing IS NOT NULL
     OR NEW.matrix_session_exchange_last_sweep_at IS NOT NULL THEN
    RAISE EXCEPTION 'Exchange state cannot be set on tenant creation'
      USING ERRCODE = '23514', CONSTRAINT = 'tenancy_exchange_state_insert_default';
  END IF;
  RETURN NEW;
END
$$;
DROP TRIGGER IF EXISTS tenancy_exchange_state_insert_default ON public.tenancy_tenant;
CREATE TRIGGER tenancy_exchange_state_insert_default
BEFORE INSERT ON public.tenancy_tenant
FOR EACH ROW EXECUTE FUNCTION public.tenancy_exchange_state_insert_guard();
"""

UNGUARD_SQL = """
DROP TRIGGER IF EXISTS tenancy_exchange_state_insert_default ON public.tenancy_tenant;
DROP FUNCTION IF EXISTS public.tenancy_exchange_state_insert_guard();
"""


class Migration(migrations.Migration):
    dependencies = [("tenancy", "0010_exchange_stop_override")]
    operations = [
        migrations.RunSQL(
            "SET LOCAL lock_timeout = '5s'; SET LOCAL statement_timeout = '30s'",
            migrations.RunSQL.noop,
        ),
        migrations.RunSQL(GUARD_SQL, reverse_sql=UNGUARD_SQL),
        # Last forwards, so first when unapplied: the reversal drops its trigger and guard
        # function under the same timeouts.
        migrations.RunSQL(
            migrations.RunSQL.noop,
            "SET LOCAL lock_timeout = '5s'; SET LOCAL statement_timeout = '30s'",
        ),
    ]
