"""Add desired state and Core receipt times, then claim enabled realms concurrently."""

from django.db import migrations, models, transaction

INDEX = "tenancy_exchange_realm_unique"
COLUMNS: dict[str, tuple[str, models.Field]] = {
    "matrix_session_exchange": (
        "boolean NOT NULL DEFAULT false",
        models.BooleanField(default=False, db_default=False),
    ),
    "matrix_client_api_host": ("text", models.TextField(null=True, blank=True)),
    "matrix_session_exchange_disabled_at": (
        "timestamptz",
        models.DateTimeField(null=True, blank=True),
    ),
    "matrix_session_exchange_stopped_at": (
        "timestamptz",
        models.DateTimeField(null=True, blank=True),
    ),
    "matrix_session_exchange_reported_at": (
        "timestamptz",
        models.DateTimeField(null=True, blank=True),
    ),
    "matrix_session_exchange_socket_serving": (
        "boolean",
        models.BooleanField(null=True, blank=True),
    ),
}


def forwards(apps, schema_editor):
    # A failed concurrent build can leave the columns and an invalid index behind.
    # Rebuilding only the invalid index preserves a completed claim on retry.
    connection = schema_editor.connection
    concurrent = "" if connection.in_atomic_block else "CONCURRENTLY "
    with connection.cursor() as cursor:
        cursor.execute("SHOW lock_timeout")
        (lock_timeout,) = cursor.fetchone()
        cursor.execute("SHOW statement_timeout")
        (statement_timeout,) = cursor.fetchone()
        try:
            cursor.execute("SET lock_timeout = '5s'")
            cursor.execute("SET statement_timeout = '30s'")
            columns = ", ".join(
                f"ADD COLUMN IF NOT EXISTS {name} {sql}" for name, (sql, _) in COLUMNS.items()
            )
            cursor.execute(f"ALTER TABLE tenancy_tenant {columns}")
            cursor.execute(
                "SELECT indisvalid FROM pg_index WHERE indexrelid = to_regclass(%s)", [INDEX]
            )
            if cursor.fetchone() == (False,):
                cursor.execute(f"DROP INDEX {concurrent}{INDEX}")
            # Historical migration tests can already be in an outer transaction.
            cursor.execute(
                f"CREATE UNIQUE INDEX {concurrent}IF NOT EXISTS {INDEX} ON tenancy_tenant (realm) "
                "WHERE matrix_session_exchange AND realm IS NOT NULL AND status <> 'deleted'"
            )
        finally:
            cursor.execute(
                "SELECT set_config('lock_timeout', %s, false), set_config('statement_timeout', %s, false)",
                [lock_timeout, statement_timeout],
            )


def backwards(apps, schema_editor):
    # Dropping the columns also removes the dependent partial index.
    with transaction.atomic(using=schema_editor.connection.alias):
        with schema_editor.connection.cursor() as cursor:
            cursor.execute("SET LOCAL lock_timeout = '5s'")
            cursor.execute("SET LOCAL statement_timeout = '30s'")
            cursor.execute(
                "ALTER TABLE tenancy_tenant " + ", ".join(f"DROP COLUMN {name}" for name in COLUMNS)
            )


class Migration(migrations.Migration):
    atomic = False
    dependencies = [("tenancy", "0007_shared_realm_tenant_slug_release")]
    operations = [
        migrations.SeparateDatabaseAndState(
            database_operations=[migrations.RunPython(forwards, backwards, atomic=False)],
            state_operations=[
                *(
                    migrations.AddField(model_name="tenant", name=name, field=field)
                    for name, (_, field) in COLUMNS.items()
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
            ],
        ),
    ]
