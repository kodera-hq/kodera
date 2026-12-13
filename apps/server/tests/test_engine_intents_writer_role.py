"""The API writer role's Agent API grants are enough, and no more: ADR-0016, `dev/api_writer_role.py`.

A role holding exactly `dev/api_writer_role.py`'s grants serves the member-set command loop through
the real views: it authenticates the agent, issues and delivers the latest set, records an ack and
a boot id, records a retryable failure and issues the next attempt, records a success with its
audit row, and sends the set again a day later. It is then refused, by privilege, any change to a
recorded member set or subject, or to the head's organisation, and their deletion; any change to a
credential beyond what a request tells of the agent; any change to a command's set, credential or
attempt; and every change to the audit row a result wrote. The membership operations record sets as
the same role in tests/test_membership_writer_role.py.
"""

import json
import uuid
from datetime import timedelta
from io import StringIO

import pytest
import time_machine
from django.db import connection
from django.test import Client
from django.utils import timezone
from test_engine_intents import credential, emit, org as org, person
from test_intake_writer_role import INSUFFICIENT_PRIVILEGE, acting_as, current_user, refused

from apps.audit.models import AuditEvent
from apps.engine_intents.models import EngineAgentCredential, EngineCommand
from apps.tenancy.models import Tenant
from dev.api_writer_role import grant_statements

pytestmark = pytest.mark.django_db(transaction=True)


@pytest.fixture
def writer(org):
    role = f"agent_writer_{uuid.uuid4().hex[:12]}"
    with connection.cursor() as cursor:
        cursor.execute(f'CREATE ROLE "{role}" NOLOGIN NOINHERIT')
        for statement in grant_statements(role):
            cursor.execute(statement)
    try:
        yield role
    finally:
        with connection.cursor() as cursor:
            cursor.execute("RESET ROLE")
            cursor.execute(f'DROP OWNED BY "{role}"')
            cursor.execute(f'DROP ROLE "{role}"')


class Agent:
    def __init__(self, token):
        self.client = Client()
        self.auth = {"HTTP_AUTHORIZATION": f"Bearer {token}"}

    def pull(self, kind="engine_set_member_subjects"):
        answer = self.client.get(f"/agent/v1/commands?kinds={kind}", **self.auth)
        assert answer.status_code == 200, answer.content
        return [command["command_id"] for command in answer.json()["commands"]]

    def post(self, command_id, action, body):
        answer = self.client.post(
            f"/agent/v1/commands/{command_id}/{action}",
            json.dumps(body),
            content_type="application/json",
            **self.auth,
        )
        assert answer.status_code == 200, answer.content
        return answer.json()

    def ack(self, command_id):
        accepted_at = "2026-01-01T00:00:00Z"
        return self.post(command_id, "ack", {"accepted_at": accepted_at, "boot_id": "boot-1"})

    def result(self, command_id, status, **fields):
        body = {"command_id": command_id, "status": status, "reported_at": "2026-01-01T00:00:01Z"}
        return self.post(command_id, "result", body | fields)


def test_the_writer_role_serves_the_agent_command_loop(org, writer):
    person(org)
    emit(org)
    credential_row, token = credential(org)  # issued after the set: the pull issues it a command
    agent = Agent(token)

    with acting_as(writer):
        assert current_user() == writer
        [first] = agent.pull()
        assert agent.ack(first)["status"] == "accepted"
        failed = agent.result(first, "failed", error_code="service_unhealthy")
        assert failed["recorded"] is True
        retry = EngineCommand.objects.get(credential_id=credential_row.id, state="pending")
        with time_machine.travel(retry.not_before + timedelta(seconds=1)):
            [second] = agent.pull()
            agent.ack(second)
            done = agent.result(second, "succeeded", artefacts={"revision_applied": 1})
        assert done == {"command_id": second, "recorded": True, "status": "succeeded"}
        with time_machine.travel(timezone.now() + timedelta(days=1, minutes=5)):
            [third] = agent.pull()
    assert len({first, second, third}) == 3
    seen = EngineAgentCredential.objects.get(pk=credential_row.pk)
    assert seen.last_boot_id == "boot-1" and seen.last_seen_at is not None
    actions = AuditEvent.objects.filter(action__startswith="engine_member_set.")
    assert sorted(actions.values_list("action", flat=True)) == [
        "engine_member_set.applied",
        "engine_member_set.failed",
        "engine_member_set.issued",
    ]


def test_the_writer_role_records_and_serves_a_channel_set(org, writer):
    from test_engine_channel_sets import channel, emit_channels

    _, token = credential(org)
    agent = Agent(token)
    with acting_as(writer):
        channel_set = emit_channels(org, [channel(), channel(kind="audio", listen_only=True)])
        [command_id] = agent.pull("engine_set_channel_members")
        agent.ack(command_id)
        done = agent.result(
            command_id, "succeeded", artefacts={"revision_applied": channel_set.revision}
        )
    assert done["recorded"] is True
    assert sorted(
        AuditEvent.objects.filter(action__startswith="engine_channel_set.").values_list(
            "action", flat=True
        )
    ) == ["engine_channel_set.applied", "engine_channel_set.issued"]


@pytest.mark.parametrize(
    "statement",
    [
        "UPDATE engine_intents_member_set SET inactive_subjects = '[]'",
        "DELETE FROM engine_intents_member_set",
        "DELETE FROM engine_intents_known_subject",
        "UPDATE engine_intents_known_subject SET subject = 'other'",
        "UPDATE engine_intents_head SET organisation_id = gen_random_uuid()",
        "UPDATE engine_intents_channel_set SET channels = '[]'",
        "DELETE FROM engine_intents_channel_set",
        "DELETE FROM engine_intents_channel_head",
        "UPDATE engine_intents_channel_head SET organisation_id = gen_random_uuid()",
        "UPDATE engine_intents_command SET channel_set_id = NULL",
        "DELETE FROM engine_intents_head",
        "UPDATE engine_intents_known_subject SET organisation_id = gen_random_uuid()",
        "UPDATE engine_intents_member_set SET unnamed_leavers = 0, malformed_subjects = 0",
        "TRUNCATE engine_intents_member_set CASCADE",
        "INSERT INTO engine_intents_credential (id) VALUES (gen_random_uuid())",
        "UPDATE engine_intents_credential SET state = 'active', revoked_at = NULL",
        "UPDATE engine_intents_credential SET secret_hash = 'x'",
        "UPDATE engine_intents_credential SET organisation_id = gen_random_uuid()",
        "DELETE FROM engine_intents_credential",
        "UPDATE engine_intents_command SET attempt = attempt + 1",
        "UPDATE engine_intents_command SET member_set_id = member_set_id",
        "UPDATE engine_intents_command SET credential_id = credential_id",
        "UPDATE engine_intents_command SET not_before = now()",
        "DELETE FROM engine_intents_command",
        "TRUNCATE engine_intents_command CASCADE",
        "UPDATE audit_auditevent SET action = 'x' WHERE action LIKE 'engine_member_set.%'",
        "DELETE FROM audit_auditevent WHERE action LIKE 'engine_member_set.%'",
    ],
)
def test_the_writer_role_cannot_rewrite_what_emission_or_a_result_wrote(org, writer, statement):
    person(org)
    emit(org)
    _, token = credential(org)
    agent = Agent(token)
    with acting_as(writer):
        [command_id] = agent.pull()
        agent.ack(command_id)
        agent.result(command_id, "succeeded", artefacts={"revision_applied": 1})
        assert refused(statement) == INSUFFICIENT_PRIVILEGE, statement
    # Control: the schema owner is not refused by privilege, so the refusal above is the role's.
    assert refused(statement) != INSUFFICIENT_PRIVILEGE, statement


def test_the_writer_role_records_an_explicit_erasure(org, writer):
    from django.db import transaction
    from test_engine_intents import leave

    from apps.engine_intents import services

    membership, subject = person(org)
    leave(org, membership)
    with acting_as(writer):
        with transaction.atomic():
            marked = services.mark_erased(
                organisation_id=org.organisation.pk, user_id=membership.user_id
            )
        assert marked == 1
        erased = emit(org)
    assert erased.erased_subjects == [subject]


@pytest.mark.urls("config.customer_urls")
def test_configured_api_role_can_only_write_the_exchange_report(monkeypatch, org):
    import secrets

    from django.core.management import call_command
    from django.db import DatabaseError, transaction
    from psycopg import sql
    from test_agent_exchange_status import post
    from test_api_database_boundary import database_url
    from test_matrix_exchange_eligibility import tenant

    from apps.engine_intents.services import issue_credential

    row = tenant(org.organisation, "alpine")
    Tenant.objects.filter(pk=row.pk).update(matrix_session_exchange_disabled_at=timezone.now())
    cred_id, token = issue_credential(organisation_id=row.organisation_id, tenant_ref=row.pk)
    monkeypatch.setenv(
        "KODERA_API_DATABASE_URL", database_url("kodera_api", secrets.token_urlsafe(32))
    )
    # Roll back the fixed login and its grants with this test.
    with transaction.atomic():
        call_command("configure_api_role")
        for field in (
            "reported_at",
            "socket_serving",
            "sweep_failing",
            "last_sweep_at",
            "stopped_at",
        ):
            column = sql.Identifier("matrix_session_exchange_" + field)
            with connection.cursor() as cursor:
                cursor.execute(
                    sql.SQL("REVOKE UPDATE ({}) ON tenancy_tenant FROM kodera_api").format(column)
                )
            with (
                acting_as("kodera_api"),
                pytest.raises(DatabaseError) as denied,
                transaction.atomic(),
            ):
                post(token)
            assert denied.value.__cause__.sqlstate == INSUFFICIENT_PRIVILEGE
            row.refresh_from_db()
            assert (
                row.matrix_session_exchange_reported_at
                is row.matrix_session_exchange_stopped_at
                is None
            )
            assert EngineAgentCredential.objects.get(pk=cred_id).last_seen_at is None
            with connection.cursor() as cursor:
                cursor.execute(
                    sql.SQL("GRANT UPDATE ({}) ON tenancy_tenant TO kodera_api").format(column)
                )
        with acting_as("kodera_api"):
            assert post(token).status_code == 204
            for column in (
                "matrix_session_exchange",
                "matrix_session_exchange_disabled_at",
                "matrix_client_api_host",
                "slug",
            ):
                assert (
                    refused(
                        sql.SQL("UPDATE tenancy_tenant SET {} = DEFAULT").format(
                            sql.Identifier(column)
                        )
                    )
                    == INSUFFICIENT_PRIVILEGE
                )
        row.refresh_from_db()
        assert row.matrix_session_exchange_stopped_at == row.matrix_session_exchange_reported_at
        assert row.matrix_session_exchange_sweep_failing is True
        transaction.set_rollback(True)


@pytest.fixture
def configured_api_role(monkeypatch):
    """Provision `kodera_api` with its deployed grants; the caller rolls them back."""
    import secrets

    from django.core.management import call_command
    from test_api_database_boundary import database_url

    monkeypatch.setenv(
        "KODERA_API_DATABASE_URL", database_url("kodera_api", secrets.token_urlsafe(32))
    )
    return lambda: call_command("configure_api_role", stdout=StringIO())


@pytest.mark.parametrize("out_of_order", [False, True])
def test_configured_api_role_voids_a_stop_override_through_the_definer_function(
    configured_api_role, org, out_of_order
):
    from django.db import transaction
    from test_matrix_exchange_eligibility import OPERATOR_ID, at, override_fields, report, tenant

    from apps.tenancy import matrix_exchange

    row = tenant(org.organisation, "alpine")
    Tenant.objects.filter(pk=row.pk).update(
        matrix_session_exchange_disabled_at=at(0),
        matrix_session_exchange_stop_override_at=at(1),
        matrix_session_exchange_stop_override_by=OPERATOR_ID,
        matrix_session_exchange_stop_override_reason="agent host lost",
    )
    with transaction.atomic():
        configured_api_role()
        with acting_as("kodera_api"):
            # A serving receipt from before both the disable and the override voids nothing,
            # and neither does the role calling the function directly with such a receipt.
            report(row, at(-1), serving=True)
            with connection.cursor() as cursor:
                cursor.execute(
                    "SELECT public.tenancy_clear_exchange_stop_override(%s, %s)", [row.pk, at(-1)]
                )
            assert override_fields(row) == (at(1), uuid.UUID(OPERATOR_ID), "agent host lost")
            if out_of_order:
                report(row, at(15, 30), serving=False)
            report(row, at(15), serving=True)
            assert override_fields(row) == (None, None, None)
        assert matrix_exchange._confirmed_stopped(row, at(16)) is False
        transaction.set_rollback(True)


@pytest.mark.parametrize("out_of_order", [False, True])
def test_configured_api_role_voids_an_override_on_a_receipt_between_disable_and_override(
    configured_api_role, org, out_of_order
):
    from django.db import transaction
    from test_matrix_exchange_eligibility import OPERATOR_ID, at, override_fields, report, tenant

    row = tenant(org.organisation, "alpine")
    Tenant.objects.filter(pk=row.pk).update(
        matrix_session_exchange_disabled_at=at(0),
        matrix_session_exchange_stop_override_at=at(1),
        matrix_session_exchange_stop_override_by=OPERATOR_ID,
        matrix_session_exchange_stop_override_reason="agent host lost",
    )
    with transaction.atomic():
        configured_api_role()
        with acting_as("kodera_api"):
            if out_of_order:
                report(row, at(0, 45), serving=False)
            # Before the override but after the disable: only the disable arm voids it.
            report(row, at(0, 30), serving=True)
            assert override_fields(row) == (None, None, None)
            assert row.matrix_session_exchange_stopped_at is None
            # Without an override to void, the function leaves an active stop interval alone.
            report(row, at(2), serving=False)
            row.refresh_from_db()
            assert row.matrix_session_exchange_stopped_at == at(2)
            with connection.cursor() as cursor:
                cursor.execute(
                    "SELECT public.tenancy_clear_exchange_stop_override(%s, %s)", [row.pk, at(3)]
                )
            row.refresh_from_db()
            assert row.matrix_session_exchange_stopped_at == at(2)
        transaction.set_rollback(True)


@pytest.mark.parametrize("received_at", [(16,), (0, 30)])
def test_a_standalone_definer_call_cannot_confirm_a_stop_from_before_the_override(
    configured_api_role, org, received_at
):
    from django.db import transaction
    from test_matrix_exchange_eligibility import OPERATOR_ID, at, override_fields, tenant

    from apps.tenancy import matrix_exchange

    row = tenant(org.organisation, "alpine")
    Tenant.objects.filter(pk=row.pk).update(
        matrix_session_exchange_disabled_at=at(0),
        matrix_session_exchange_stopped_at=at(1),
        matrix_session_exchange_socket_serving=False,
        matrix_session_exchange_reported_at=at(14),
        matrix_session_exchange_stop_override_at=at(15),
        matrix_session_exchange_stop_override_by=OPERATOR_ID,
        matrix_session_exchange_stop_override_reason="agent host lost",
    )
    row.refresh_from_db()
    assert matrix_exchange._confirmed_stopped(row, at(16)) is False
    with transaction.atomic():
        configured_api_role()
        with acting_as("kodera_api"), connection.cursor() as cursor:
            cursor.execute(
                "SELECT public.tenancy_clear_exchange_stop_override(%s, %s)",
                [row.pk, at(*received_at)],
            )
        assert override_fields(row) == (None, None, None)
        # Had the stop from before the override survived, it would confirm at once.
        assert row.matrix_session_exchange_stopped_at is None
        assert matrix_exchange._confirmed_stopped(row, at(16)) is False
        transaction.set_rollback(True)


def test_configured_api_role_cannot_write_a_stop_override_directly(configured_api_role, org):
    from django.db import IntegrityError, transaction
    from test_matrix_exchange_eligibility import OPERATOR_ID, at, tenant

    override = {
        "matrix_session_exchange_stop_override_at": at(1),
        "matrix_session_exchange_stop_override_by": OPERATOR_ID,
        "matrix_session_exchange_stop_override_reason": "agent host lost",
    }
    with transaction.atomic():
        configured_api_role()
        with acting_as("kodera_api"):
            for column in override:
                statement = f"UPDATE tenancy_tenant SET {column} = NULL"  # noqa: S608
                assert refused(statement) == INSUFFICIENT_PRIVILEGE, column
            assert (
                refused(
                    "UPDATE tenancy_tenant SET matrix_session_exchange_stop_override_at = now()"
                )
                == INSUFFICIENT_PRIVILEGE
            )
            with pytest.raises(IntegrityError) as created, transaction.atomic():
                tenant(org.organisation, "valley", **override)
            assert created.value.__cause__.sqlstate == "23514"
            assert (
                created.value.__cause__.diag.constraint_name
                == "tenancy_exchange_stop_override_insert_empty"
            )
            # A tenant created without an override is still the API's to create.
            plain = tenant(org.organisation, "summit")
        assert Tenant.objects.filter(pk=plain.pk).exists()
        assert not Tenant.objects.filter(slug="valley").exists()
        transaction.set_rollback(True)


def test_configured_api_role_cannot_insert_non_default_exchange_state(configured_api_role, org):
    from django.db import IntegrityError, transaction
    from test_matrix_exchange_eligibility import at, tenant

    forbidden = [
        {"matrix_session_exchange": True},
        {"matrix_session_exchange": None},
        {"matrix_session_exchange": True, "matrix_client_api_host": "api.valley.example.test"},
        {"matrix_client_api_host": "api.valley.example.test"},
        {"matrix_session_exchange_disabled_at": at(0)},
        {"matrix_session_exchange_stopped_at": at(0)},
        {"matrix_session_exchange_reported_at": at(0)},
        {"matrix_session_exchange_socket_serving": False},
        {"matrix_session_exchange_sweep_failing": True},
        {"matrix_session_exchange_last_sweep_at": at(0)},
    ]
    with transaction.atomic():
        configured_api_role()
        with acting_as("kodera_api"):
            for index, fields in enumerate(forbidden):
                slug = f"valley-{index}"
                with pytest.raises(IntegrityError) as created, transaction.atomic():
                    tenant(org.organisation, slug, **fields)
                assert created.value.__cause__.sqlstate == "23514", fields
                assert (
                    created.value.__cause__.diag.constraint_name
                    == "tenancy_exchange_state_insert_default"
                ), fields
        assert not Tenant.objects.filter(slug__startswith="valley-").exists()
        transaction.set_rollback(True)


def test_only_the_api_role_executes_the_stop_override_definer_function():
    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT p.prosecdef, p.proconfig, EXISTS(SELECT 1 FROM aclexplode("
            "coalesce(p.proacl, acldefault('f', p.proowner))) a "
            "WHERE a.grantee = 0 AND a.privilege_type = 'EXECUTE') FROM pg_proc p WHERE p.oid = "
            "'public.tenancy_clear_exchange_stop_override(uuid,timestamptz)'::regprocedure"
        )
        definer, config, public_execute = cursor.fetchone()
    assert definer is True
    assert config == ["search_path=pg_catalog, public, pg_temp"]
    assert public_execute is False
