"""Record an operator's audited stop override for a disabled exchange (SRV-ADR-0027).

The three columns are nullable without a default, so adding them rewrites no row. Every existing
row holds three NULLs, so both checks validate on a scan of a table that holds one row per tenant;
the short lock timeout fails the migration, in either direction, rather than queueing traffic
behind it.

The deployed API role never holds UPDATE on the override columns. It clears a void override only
through one definer function, whose predicate repeats the service's, and a trigger refuses a row
that is created already overridden, since the role's INSERT on the table covers every column.
The same statement that clears a void override also resets the stop interval, so a standalone call
can never leave a stop recorded before the override to confirm without its floor.
"""

from django.db import migrations, models

CLEAR_SIGNATURE = "public.tenancy_clear_exchange_stop_override(uuid, timestamp with time zone)"

CLEAR_SQL = f"""
CREATE OR REPLACE FUNCTION public.tenancy_clear_exchange_stop_override(
  p_tenant_id uuid, p_received_at timestamp with time zone
) RETURNS void
LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, public, pg_temp AS $$
UPDATE public.tenancy_tenant
SET matrix_session_exchange_stop_override_at = NULL,
    matrix_session_exchange_stop_override_by = NULL,
    matrix_session_exchange_stop_override_reason = NULL,
    matrix_session_exchange_stopped_at = NULL
WHERE id = p_tenant_id
  AND matrix_session_exchange_stop_override_at IS NOT NULL
  AND (
    matrix_session_exchange_stop_override_at <= p_received_at
    OR (
      matrix_session_exchange_disabled_at IS NOT NULL
      AND matrix_session_exchange_disabled_at <= p_received_at
    )
  );
$$;
REVOKE ALL ON FUNCTION {CLEAR_SIGNATURE} FROM PUBLIC;
DO $grant$ BEGIN
IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'kodera_api') THEN
GRANT EXECUTE ON FUNCTION {CLEAR_SIGNATURE} TO kodera_api;
END IF;
END $grant$;

CREATE OR REPLACE FUNCTION public.tenancy_exchange_stop_override_insert_guard() RETURNS trigger
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, public, pg_temp AS $$
BEGIN
  IF NEW.matrix_session_exchange_stop_override_at IS NOT NULL
     OR NEW.matrix_session_exchange_stop_override_by IS NOT NULL
     OR NEW.matrix_session_exchange_stop_override_reason IS NOT NULL THEN
    RAISE EXCEPTION 'Stop override cannot be set on tenant creation'
      USING ERRCODE = '23514', CONSTRAINT = 'tenancy_exchange_stop_override_insert_empty';
  END IF;
  RETURN NEW;
END
$$;
CREATE TRIGGER tenancy_exchange_stop_override_insert_empty
BEFORE INSERT ON public.tenancy_tenant
FOR EACH ROW EXECUTE FUNCTION public.tenancy_exchange_stop_override_insert_guard();
"""

UNCLEAR_SQL = f"""
DROP TRIGGER IF EXISTS tenancy_exchange_stop_override_insert_empty ON public.tenancy_tenant;
DROP FUNCTION IF EXISTS public.tenancy_exchange_stop_override_insert_guard();
DROP FUNCTION IF EXISTS {CLEAR_SIGNATURE};
"""


class Migration(migrations.Migration):
    dependencies = [("tenancy", "0009_exchange_sweep_status")]
    operations = [
        migrations.RunSQL(
            "SET LOCAL lock_timeout = '5s'; SET LOCAL statement_timeout = '30s'",
            migrations.RunSQL.noop,
        ),
        migrations.AddField(
            model_name="tenant",
            name="matrix_session_exchange_stop_override_at",
            field=models.DateTimeField(blank=True, null=True),
        ),
        migrations.AddField(
            model_name="tenant",
            name="matrix_session_exchange_stop_override_by",
            field=models.UUIDField(blank=True, null=True),
        ),
        migrations.AddField(
            model_name="tenant",
            name="matrix_session_exchange_stop_override_reason",
            field=models.TextField(blank=True, null=True),
        ),
        migrations.AddConstraint(
            model_name="tenant",
            constraint=models.CheckConstraint(
                condition=models.Q(
                    matrix_session_exchange_stop_override_at__isnull=True,
                    matrix_session_exchange_stop_override_by__isnull=True,
                    matrix_session_exchange_stop_override_reason__isnull=True,
                )
                | models.Q(
                    matrix_session_exchange_stop_override_at__isnull=False,
                    matrix_session_exchange_stop_override_by__isnull=False,
                    matrix_session_exchange_stop_override_reason__isnull=False,
                ),
                name="tenancy_exchange_stop_override_complete",
            ),
        ),
        migrations.AddConstraint(
            model_name="tenant",
            constraint=models.CheckConstraint(
                condition=models.Q(matrix_session_exchange_stop_override_reason__isnull=True)
                | models.Q(matrix_session_exchange_stop_override_reason__length__range=(1, 500)),
                name="tenancy_exchange_stop_override_reason_valid",
            ),
        ),
        migrations.RunSQL(CLEAR_SQL, UNCLEAR_SQL),
        # Last forwards, so first when unapplied: the reversal drops its trigger, functions,
        # constraints and columns under the same timeouts.
        migrations.RunSQL(
            migrations.RunSQL.noop,
            "SET LOCAL lock_timeout = '5s'; SET LOCAL statement_timeout = '30s'",
        ),
    ]
