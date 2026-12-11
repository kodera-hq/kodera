"""Add desired state and Core receipt times, then claim enabled realms concurrently."""

from django.db import migrations, models

INDEX = "tenancy_exchange_realm_unique"
HOST_CHECK = "tenancy_exchange_host_required"


def forwards(apps, schema_editor):
    # A failed concurrent build can leave the columns and an invalid index behind.
    # Rebuilding only the invalid index preserves a completed claim on retry.
    connection = schema_editor.connection
    with connection.cursor() as cursor:
        cursor.execute("SHOW lock_timeout")
        (lock_timeout,) = cursor.fetchone()
        cursor.execute("SHOW statement_timeout")
        (statement_timeout,) = cursor.fetchone()
        try:
            cursor.execute("SET lock_timeout = '5s'")
            cursor.execute("SET statement_timeout = '30s'")
            cursor.execute(
                "ALTER TABLE tenancy_tenant "
                "ADD COLUMN IF NOT EXISTS matrix_session_exchange boolean NOT NULL DEFAULT false, "
                "ADD COLUMN IF NOT EXISTS matrix_client_api_host text, "
                "ADD COLUMN IF NOT EXISTS matrix_session_exchange_disabled_at timestamptz, "
                "ADD COLUMN IF NOT EXISTS matrix_session_exchange_stopped_at timestamptz, "
                "ADD COLUMN IF NOT EXISTS matrix_session_exchange_reported_at timestamptz, "
                "ADD COLUMN IF NOT EXISTS matrix_session_exchange_socket_serving boolean"
            )
            cursor.execute(
                "SELECT 1 FROM pg_constraint WHERE conrelid = 'tenancy_tenant'::regclass "
                "AND conname = %s",
                [HOST_CHECK],
            )
            if cursor.fetchone() is None:
                cursor.execute(
                    "ALTER TABLE tenancy_tenant "
                    "ADD CONSTRAINT tenancy_exchange_host_required "
                    "CHECK (NOT matrix_session_exchange OR matrix_client_api_host IS NOT NULL) "
                    "NOT VALID"
                )
            cursor.execute(
                "ALTER TABLE tenancy_tenant VALIDATE CONSTRAINT tenancy_exchange_host_required"
            )
            cursor.execute(
                "SELECT indisvalid FROM pg_index WHERE indexrelid = to_regclass(%s)", [INDEX]
            )
            if cursor.fetchone() == (False,):
                if connection.in_atomic_block:
                    cursor.execute("DROP INDEX tenancy_exchange_realm_unique")
                else:
                    cursor.execute("DROP INDEX CONCURRENTLY tenancy_exchange_realm_unique")
            # Historical migration tests can already be in an outer transaction.
            if connection.in_atomic_block:
                cursor.execute(
                    "CREATE UNIQUE INDEX IF NOT EXISTS tenancy_exchange_realm_unique "
                    "ON tenancy_tenant (realm) "
                    "WHERE matrix_session_exchange AND realm IS NOT NULL AND status <> 'deleted'"
                )
            else:
                cursor.execute(
                    "CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS tenancy_exchange_realm_unique "
                    "ON tenancy_tenant (realm) "
                    "WHERE matrix_session_exchange AND realm IS NOT NULL AND status <> 'deleted'"
                )
        finally:
            # Raw cursor errors can abort PostgreSQL before Django marks the transaction
            # (libpq PQTRANS_INERROR == 3).
            if not connection.needs_rollback and connection.connection.info.transaction_status != 3:
                cursor.execute(
                    "SELECT set_config('lock_timeout', %s, false), set_config('statement_timeout', %s, false)",
                    [lock_timeout, statement_timeout],
                )


def backwards(apps, schema_editor):
    # Dropping the columns also removes the dependent partial index.
    connection = schema_editor.connection
    with connection.cursor() as cursor:
        cursor.execute("SHOW lock_timeout")
        (lock_timeout,) = cursor.fetchone()
        cursor.execute("SHOW statement_timeout")
        (statement_timeout,) = cursor.fetchone()
        try:
            cursor.execute("SET lock_timeout = '5s'")
            cursor.execute("SET statement_timeout = '30s'")
            cursor.execute(
                "ALTER TABLE tenancy_tenant "
                "DROP COLUMN matrix_session_exchange, "
                "DROP COLUMN matrix_client_api_host, "
                "DROP COLUMN matrix_session_exchange_disabled_at, "
                "DROP COLUMN matrix_session_exchange_stopped_at, "
                "DROP COLUMN matrix_session_exchange_reported_at, "
                "DROP COLUMN matrix_session_exchange_socket_serving"
            )
        finally:
            # Raw cursor errors can abort PostgreSQL before Django marks the transaction
            # (libpq PQTRANS_INERROR == 3).
            if not connection.needs_rollback and connection.connection.info.transaction_status != 3:
                cursor.execute(
                    "SELECT set_config('lock_timeout', %s, false), set_config('statement_timeout', %s, false)",
                    [lock_timeout, statement_timeout],
                )


class Migration(migrations.Migration):
    atomic = False
    dependencies = [("tenancy", "0007_shared_realm_tenant_slug_release")]
    operations = [
        migrations.SeparateDatabaseAndState(
            database_operations=[migrations.RunPython(forwards, backwards, atomic=False)],
            state_operations=[
                migrations.AddField(
                    model_name="tenant",
                    name="matrix_session_exchange",
                    field=models.BooleanField(default=False, db_default=False),
                ),
                migrations.AddField(
                    model_name="tenant",
                    name="matrix_client_api_host",
                    field=models.TextField(null=True, blank=True),
                ),
                migrations.AddField(
                    model_name="tenant",
                    name="matrix_session_exchange_disabled_at",
                    field=models.DateTimeField(null=True, blank=True),
                ),
                migrations.AddField(
                    model_name="tenant",
                    name="matrix_session_exchange_stopped_at",
                    field=models.DateTimeField(null=True, blank=True),
                ),
                migrations.AddField(
                    model_name="tenant",
                    name="matrix_session_exchange_reported_at",
                    field=models.DateTimeField(null=True, blank=True),
                ),
                migrations.AddField(
                    model_name="tenant",
                    name="matrix_session_exchange_socket_serving",
                    field=models.BooleanField(null=True, blank=True),
                ),
                migrations.AddConstraint(
                    model_name="tenant",
                    constraint=models.UniqueConstraint(
                        name=INDEX,
                        fields=["realm"],
                        condition=models.Q(matrix_session_exchange=True, realm__isnull=False)
                        & ~models.Q(status="deleted"),
                    ),
                ),
                migrations.AddConstraint(
                    model_name="tenant",
                    constraint=models.CheckConstraint(
                        name=HOST_CHECK,
                        condition=models.Q(matrix_session_exchange=False)
                        | models.Q(matrix_client_api_host__isnull=False),
                    ),
                ),
            ],
        ),
    ]
