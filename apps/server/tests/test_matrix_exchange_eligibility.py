"""Dark acceptance tests for the tenant flag and the IC-2 realm handoff."""

from concurrent.futures import ThreadPoolExecutor
from datetime import UTC, datetime, timedelta
from importlib import import_module
from queue import Queue
from threading import Barrier
from uuid import UUID

import pytest
import time_machine
from django.db import IntegrityError, connection, connections, transaction
from django.utils import timezone
from psycopg.errors import CheckViolation, UniqueViolation
from test_customer_persistence_concurrency import blocked_by, session
from test_reserved_tenant_platform_labels import organisation

from apps.orgs.models import Organisation, SlugReservation
from apps.tenancy import matrix_exchange
from apps.tenancy.matrix_exchange import (
    ExchangeEligibilityError,
    set_matrix_session_exchange,
    validate_client_api_host,
)
from apps.tenancy.models import Tenant
from apps.tenancy.services import delete_ordered_tenant, record_exchange_status

SUFFIX = "staging.example.test"
SERVER = f"alpine.{SUFFIX}"
T = datetime(2030, 1, 1, tzinfo=UTC)
MINUTE = timedelta(minutes=1)


@pytest.mark.parametrize(
    "value, expected",
    [
        (SERVER.upper(), SERVER),
        (f"HTTPS://{SERVER.upper()}", SERVER),
        (f"https://API.EU.{SERVER}", f"api.eu.{SERVER}"),
    ],
)
def test_host_is_stored_as_a_normalized_bare_name(value, expected):
    assert validate_client_api_host(value, slug="ALPINE", suffix=SUFFIX.upper()) == expected


@pytest.mark.parametrize(
    "value",
    [
        "",
        f"http://{SERVER}",
        f"//{SERVER}",
        f"https://{SERVER}/",
        f"{SERVER}/path",
        f"{SERVER}?",
        f"{SERVER}#fragment",
        f"{SERVER}:443",
        f"{SERVER}:",
        f"user@{SERVER}",
        f"elsewhere.{SUFFIX}",
        SUFFIX,
        f"not{SERVER}",
        f"{SERVER}.example.org",
        f"{SERVER}.",
        f"api..{SERVER}",
        f".{SERVER}",
        f"-api.{SERVER}",
        f"api-.{SERVER}",
        f"{'x' * 64}.{SERVER}",
        ".".join(["x" * 60] * 4 + [SERVER]),
        f"K.{SERVER}",
        f"api\n.{SERVER}",
        f"https://outside.test\\@{SERVER}",
        f"https://outside.test\\{SERVER}",
        f" {SERVER}",
        f"{SERVER} ",
        f"\t{SERVER}",
        f"{SERVER}\t",
        f"https://{SERVER}:443",
        f"https://user@{SERVER}",
        "https://[::1]",
        f"https://%61pi.{SERVER}",
        f"https://https://{SERVER}",
        "127.0.0.1",
        "[::1]",
    ],
)
def test_host_refuses_other_origins_and_malformed_labels(value):
    with pytest.raises(ExchangeEligibilityError):
        validate_client_api_host(value, slug="alpine", suffix=SUFFIX)


@pytest.mark.parametrize("label", ["xn--0", "aa--bb", "xn--80ak6aa92e"])
def test_disallowed_hyphen_positions_in_either_host_or_server_name(label):
    for host, suffix in (
        (f"{label}.alpine.kodera.io", "kodera.io"),
        (f"alpine.{label}.kodera.io", f"{label}.kodera.io"),
    ):
        with pytest.raises(ExchangeEligibilityError):
            validate_client_api_host(f"https://{host}", slug="alpine", suffix=suffix)


def test_minimal_runtime_accepts_only_plain_ascii_dns_labels(monkeypatch):
    monkeypatch.setattr(matrix_exchange, "idna", None)
    label = "a" * 63
    assert (
        validate_client_api_host(f"{label}.{SERVER}", slug="alpine", suffix=SUFFIX)
        == f"{label}.{SERVER}"
    )
    for invalid in ("xn--80ak6aa92e", "aa--bb", "é", label + "a"):
        with pytest.raises(ExchangeEligibilityError):
            validate_client_api_host(f"{invalid}.{SERVER}", slug="alpine", suffix=SUFFIX)


@pytest.mark.parametrize("slug", ["xn--80ak6aa92e", "ADMIN", "ret-alpine"])
def test_host_refuses_a_reserved_tenant_slug(slug):
    with pytest.raises(ExchangeEligibilityError):
        validate_client_api_host(f"{slug}.{SUFFIX}", slug=slug, suffix=SUFFIX)


@pytest.mark.parametrize(
    "name",
    [
        "127.0.0.1",
        "0177.0.0.1",
        "0x7f.0.0.1",
        "256.0.0.1",
        "088.0.0.1",
        "127.0.0.1.1",
        "alpine.example.123",
        "alpine.example.0x1",
        "alpine.example.0x",
    ],
)
def test_even_an_ip_matching_the_configured_server_name_is_refused(name):
    slug, _, suffix = name.partition(".")
    for host in (name, f"api.{name}"):
        with pytest.raises(ExchangeEligibilityError, match="IP address"):
            validate_client_api_host(host, slug=slug, suffix=suffix)


def tenant(owner, slug, **overrides):
    fields = dict(
        realm=owner.realm,
        status_changed_at=timezone.now(),
        pack_code="workspace",
        capacity_tier_code="S",
        apps=["messaging"],
    )
    return Tenant.objects.create(organisation=owner, slug=slug, name=slug, **(fields | overrides))


def enable(row):
    set_matrix_session_exchange(
        tenant_id=row.pk,
        enabled=True,
        suffix=SUFFIX,
        client_api_host=f"https://api.{row.slug}.{SUFFIX}",
    )


def disable(row):
    set_matrix_session_exchange(tenant_id=row.pk, enabled=False, suffix=SUFFIX)


@pytest.fixture
def pair(db):
    org = organisation()
    return tenant(org, "alpine"), tenant(org, "valley")


@pytest.mark.django_db
@pytest.mark.parametrize(
    "case, message",
    [
        ("shared", "shared realm"),
        ("community", "default community"),
        ("deleted", "deleted"),
        ("no realm", "dedicated realm"),
        ("another realm", "dedicated realm"),
    ],
)
def test_ineligible_target_never_acquires_flag_or_host(case, message):
    owner = organisation()
    if case == "shared":
        type(owner).objects.filter(pk=owner.pk).update(shared_realm=True)
    row = tenant(
        owner,
        "community" if case == "community" else "alpine",
        is_default_community=case == "community",
        realm={"no realm": None, "another realm": "unrelated"}.get(case, owner.realm),
        status="deleted" if case == "deleted" else "active",
    )
    with pytest.raises(ExchangeEligibilityError, match=message):
        enable(row)
    disable(row)
    row.refresh_from_db()
    assert row.matrix_session_exchange_disabled_at is None
    assert row.matrix_session_exchange is False
    assert row.matrix_client_api_host is None


@pytest.mark.django_db
def test_default_community_organisation_cannot_enable_an_ordinary_tenant():
    owner = Organisation.objects.create(
        slug="community",
        is_default_community=True,
        realm="community",
        issuer="https://identity.customer.test/realms/community",
        name="Community",
    )
    SlugReservation.objects.create(
        namespace="organisation", slug=owner.slug, organisation=owner, state="provisional"
    )
    row = tenant(owner, "alpine", is_default_community=False)
    with pytest.raises(ExchangeEligibilityError, match="default community"):
        enable(row)
    row.refresh_from_db()
    assert not row.matrix_session_exchange and row.matrix_client_api_host is None


def test_disabling_a_newly_shared_realm_preserves_all_existing_timestamps(pair):
    old, _ = pair
    enable(old)
    Organisation.objects.filter(pk=old.organisation_id).update(shared_realm=True)
    Tenant.objects.filter(pk=old.pk).update(
        matrix_session_exchange_disabled_at=T,
        matrix_session_exchange_stopped_at=T + MINUTE,
        matrix_session_exchange_reported_at=T + 2 * MINUTE,
        matrix_session_exchange_socket_serving=False,
    )
    disable(old)
    old.refresh_from_db()
    assert not old.matrix_session_exchange and old.matrix_client_api_host is None
    assert old.matrix_session_exchange_disabled_at == T
    assert old.matrix_session_exchange_stopped_at == T + MINUTE
    assert old.matrix_session_exchange_reported_at == T + 2 * MINUTE
    assert old.matrix_session_exchange_socket_serving is False


@pytest.mark.django_db(transaction=True)
def test_database_requires_host_even_if_migration_is_retried():
    row = tenant(organisation(), "alpine")
    migration = import_module("apps.tenancy.migrations.0008_matrix_session_exchange")
    with connection.schema_editor(atomic=False) as editor:
        migration.forwards(None, editor)
    with pytest.raises(IntegrityError) as refusal, transaction.atomic():
        Tenant.objects.filter(pk=row.pk).update(matrix_session_exchange=True)
    assert isinstance(refusal.value.__cause__, CheckViolation)
    assert refusal.value.__cause__.diag.constraint_name == "tenancy_exchange_host_required"


@pytest.mark.parametrize("host", [None, f"http://{SERVER}", f"valley.{SUFFIX}"])
def test_setter_validates_host_before_persisting(pair, host):
    row, _ = pair
    with pytest.raises(ExchangeEligibilityError):
        set_matrix_session_exchange(
            tenant_id=row.pk, enabled=True, suffix=SUFFIX, client_api_host=host
        )
    row.refresh_from_db()
    assert not row.matrix_session_exchange and row.matrix_client_api_host is None


def test_repeated_disables_preserve_history_and_reenable_clears_stop(pair):
    old, unused = pair
    disable(unused)
    unused.refresh_from_db()
    assert unused.matrix_session_exchange_disabled_at is None
    enable(old)
    old.refresh_from_db()
    assert old.matrix_client_api_host == f"api.{SERVER}"
    with time_machine.travel(T, tick=False):
        disable(old)
    Tenant.objects.filter(pk=old.pk).update(
        matrix_session_exchange_stopped_at=T,
        matrix_session_exchange_socket_serving=False,
        matrix_session_exchange_reported_at=T,
    )
    with time_machine.travel(T + MINUTE, tick=False):
        disable(old)
    old.refresh_from_db()
    assert not old.matrix_session_exchange and old.matrix_client_api_host is None
    assert old.matrix_session_exchange_disabled_at == old.matrix_session_exchange_stopped_at == T
    enable(old)
    old.refresh_from_db()
    assert old.matrix_session_exchange
    assert old.matrix_session_exchange_disabled_at is old.matrix_session_exchange_stopped_at is None
    assert old.matrix_session_exchange_socket_serving is False
    assert old.matrix_session_exchange_reported_at == T


@pytest.mark.parametrize(
    "age, stopped, serving, reported, allowed",
    [
        (14, 0, False, 14, False),
        (15, 0, False, 10, True),
        (15, 0, False, 15, True),
        (15, 0, False, 9, False),
        (15, None, False, 15, False),
        (15, 0, True, 15, False),
        (15, 0, None, 15, False),
        (15, 0, False, None, False),
        (15, 0, False, 16, False),
        (15, -2, False, 15, False),
        (15, 14, False, 15, False),
    ],
)
def test_handoff_uses_first_stop_and_latest_core_receipt(
    pair, age, stopped, serving, reported, allowed
):
    old, new = pair
    enable(old)
    with time_machine.travel(T - MINUTE, tick=False):
        disable(old)
    # This is C3's persisted state. A later serving report breaks the interval:
    # even after a new not-serving report the 15 minutes start again.
    Tenant.objects.filter(pk=old.pk).update(
        matrix_session_exchange_stopped_at=T + stopped * MINUTE if stopped is not None else None,
        matrix_session_exchange_reported_at=T + reported * MINUTE if reported is not None else None,
        matrix_session_exchange_socket_serving=serving,
    )
    with time_machine.travel(T + age * MINUTE, tick=False):
        if allowed:
            enable(new)
        else:
            with pytest.raises(ExchangeEligibilityError, match="not confirmed"):
                enable(new)
    new.refresh_from_db()
    assert new.matrix_session_exchange is allowed
    assert new.matrix_client_api_host == (f"api.valley.{SUFFIX}" if allowed else None)


def test_handoff_samples_the_clock_after_reading_the_latest_report(pair):
    old, new = pair
    with time_machine.travel(T, tick=False):
        enable(old)
        disable(old)
    receipt = T + 16 * MINUTE
    Tenant.objects.filter(pk=old.pk).update(
        matrix_session_exchange_stopped_at=T,
        matrix_session_exchange_socket_serving=False,
        matrix_session_exchange_reported_at=receipt,
    )
    with time_machine.travel(receipt - timedelta(microseconds=1), tick=False) as clock:

        def finish_history_read(execute, sql, params, many, context):
            result = execute(sql, params, many, context)
            if 'FROM "tenancy_tenant"' in sql and "FOR UPDATE" not in sql:
                clock.move_to(receipt)
            return result

        with connection.execute_wrapper(finish_history_read):
            enable(new)
    new.refresh_from_db()
    assert new.matrix_session_exchange


@pytest.mark.parametrize("skew", [-10, 10])
def test_agent_clock_cannot_move_the_handoff_boundary(pair, skew):
    old, new = pair
    with time_machine.travel(T, tick=False):
        enable(old)
        disable(old)
    Tenant.objects.filter(pk=old.pk).update(
        matrix_session_exchange_stopped_at=T,
        matrix_session_exchange_socket_serving=False,
        matrix_session_exchange_reported_at=T + 14 * MINUTE,
    )
    with time_machine.travel(T + 14 * MINUTE, tick=False):
        # C1 accepts no caller-supplied time. C3 owns the conversion of an
        # incoming report to the receipt timestamps above.
        with pytest.raises(TypeError, match="unexpected keyword argument 'now'"):
            set_matrix_session_exchange(
                tenant_id=new.pk,
                enabled=True,
                suffix=SUFFIX,
                client_api_host=f"{new.slug}.{SUFFIX}",
                **{"now": timezone.now() + skew * MINUTE},
            )
        with pytest.raises(ExchangeEligibilityError, match="not confirmed"):
            enable(new)
    with time_machine.travel(T + 15 * MINUTE, tick=False):
        enable(new)


@pytest.mark.parametrize("disabled_first", [False, True])
def test_deletion_retains_the_claim_and_report_history(pair, disabled_first):
    old, new = pair
    enable(old)
    with time_machine.travel(T, tick=False):
        if disabled_first:
            disable(old)
        Tenant.objects.filter(pk=old.pk).update(
            matrix_session_exchange_stopped_at=T if disabled_first else None,
            matrix_session_exchange_socket_serving=not disabled_first,
            matrix_session_exchange_reported_at=T,
        )
        with transaction.atomic():
            assert delete_ordered_tenant(tenant_id=old.pk)
    old.refresh_from_db()
    assert old.status == "deleted"
    assert old.matrix_session_exchange is (not disabled_first)
    assert old.matrix_session_exchange_disabled_at == (T if disabled_first else None)
    assert old.matrix_session_exchange_stopped_at == (T if disabled_first else None)
    assert old.matrix_session_exchange_reported_at == T
    assert old.matrix_session_exchange_socket_serving is (not disabled_first)
    with time_machine.travel(T + 15 * MINUTE, tick=False):
        with pytest.raises(ExchangeEligibilityError, match="not confirmed|enabled"):
            enable(new)
        if disabled_first:
            Tenant.objects.filter(pk=old.pk).update(
                matrix_session_exchange_reported_at=timezone.now()
            )
            enable(new)
        else:
            disable(old)
            old.refresh_from_db()
            assert not old.matrix_session_exchange and old.matrix_client_api_host is None
            assert old.matrix_session_exchange_disabled_at == timezone.now()
            assert old.matrix_session_exchange_socket_serving is True
            assert old.matrix_session_exchange_reported_at == T
            with pytest.raises(ExchangeEligibilityError, match="not confirmed"):
                enable(new)
            Tenant.objects.filter(pk=old.pk).update(
                matrix_session_exchange_stopped_at=timezone.now(),
                matrix_session_exchange_socket_serving=False,
                matrix_session_exchange_reported_at=timezone.now(),
            )
            with pytest.raises(ExchangeEligibilityError, match="not confirmed"):
                enable(new)
    if not disabled_first:
        with time_machine.travel(T + 30 * MINUTE, tick=False):
            Tenant.objects.filter(pk=old.pk).update(
                matrix_session_exchange_reported_at=timezone.now()
            )
            enable(new)


def test_current_owner_can_change_host_after_former_owner_stops_reporting(pair):
    old, new = pair
    with time_machine.travel(T, tick=False):
        enable(old)
        disable(old)
    with time_machine.travel(T + 15 * MINUTE, tick=False):
        Tenant.objects.filter(pk=old.pk).update(
            matrix_session_exchange_stopped_at=T,
            matrix_session_exchange_socket_serving=False,
            matrix_session_exchange_reported_at=timezone.now(),
        )
        enable(new)
    with time_machine.travel(T + 21 * MINUTE, tick=False):
        host = f"updated.{new.slug}.{SUFFIX}"
        set_matrix_session_exchange(
            tenant_id=new.pk, enabled=True, suffix=SUFFIX, client_api_host=host
        )
    new.refresh_from_db()
    assert new.matrix_session_exchange and new.matrix_client_api_host == host


def test_another_realm_can_enable_while_the_first_is_serving(pair):
    old, _ = pair
    elsewhere = tenant(organisation("other-org"), "coastal")
    enable(old)
    enable(elsewhere)
    assert Tenant.objects.filter(matrix_session_exchange=True).count() == 2


@pytest.mark.django_db(transaction=True)
def test_concurrent_enables_have_one_postgresql_constraint_winner():
    org = organisation()
    tenants = [tenant(org, "alpine"), tenant(org, "valley")]
    writing = Barrier(2, timeout=10)

    def enable_at_barrier(row):
        def synchronize(execute, sql, params, many, context):
            if sql.startswith('UPDATE "tenancy_tenant"'):
                writing.wait()
            return execute(sql, params, many, context)

        try:
            with connection.execute_wrapper(synchronize):
                enable(row)
            return "enabled"
        except ExchangeEligibilityError as error:
            integrity = error.__cause__
            assert isinstance(integrity, IntegrityError)
            assert isinstance(integrity.__cause__, UniqueViolation)
            assert integrity.__cause__.diag.constraint_name == "tenancy_exchange_realm_unique"
            return "refused"
        finally:
            connections.close_all()

    with ThreadPoolExecutor(max_workers=2) as pool:
        assert sorted(pool.map(enable_at_barrier, tenants)) == ["enabled", "refused"]
    assert Tenant.objects.filter(realm=org.realm, matrix_session_exchange=True).count() == 1
    assert Tenant.objects.filter(realm=org.realm, matrix_client_api_host__isnull=True).count() == 1


@pytest.mark.django_db(transaction=True)
def test_waiting_former_owner_reclaims_after_unconfirmed_handoff_rolls_back():
    owner = organisation()
    old, successor = tenant(owner, "alpine"), tenant(owner, "valley")
    enable(old)
    disable(old)
    contender_pid = Queue()

    def reclaim():
        try:
            with connection.cursor() as cursor:
                cursor.execute("SELECT pg_backend_pid()")
                contender_pid.put(cursor.fetchone()[0])
            enable(old)
        finally:
            connections.close_all()

    with connection.cursor() as cursor:
        cursor.execute("SELECT pg_backend_pid()")
        (claimant_pid,) = cursor.fetchone()

    with ThreadPoolExecutor(max_workers=1) as pool, session() as observer:

        def wait_after_claim(execute, sql, params, many, context):
            nonlocal waiting
            result = execute(sql, params, many, context)
            if sql.startswith('UPDATE "tenancy_tenant"'):
                waiting = pool.submit(reclaim)
                blocked_by(observer, contender_pid.get(timeout=5), claimant_pid)
            return result

        waiting = None
        with (
            connection.execute_wrapper(wait_after_claim),
            pytest.raises(ExchangeEligibilityError, match="not confirmed"),
        ):
            enable(successor)
        assert waiting is not None
        waiting.result(timeout=10)
    successor.refresh_from_db()
    old.refresh_from_db()
    assert not successor.matrix_session_exchange and successor.matrix_client_api_host is None
    assert old.matrix_session_exchange and old.matrix_client_api_host == f"api.{SERVER}"


# --- the operator's stop override -----------------------------------------------------------------

NOON = datetime(2030, 1, 1, 12, tzinfo=UTC)
OPERATOR_ID = "00000000-0000-4000-8000-0000000000aa"


def at(minutes, seconds=0):
    return NOON + timedelta(minutes=minutes, seconds=seconds)


def overridden(*, disabled, override, **reports):
    """An unsaved row: disabled, then an audited override, plus whatever the agent reported."""
    return Tenant(
        matrix_session_exchange=False,
        matrix_session_exchange_disabled_at=disabled,
        matrix_session_exchange_stop_override_at=override,
        matrix_session_exchange_stop_override_by=OPERATOR_ID,
        matrix_session_exchange_stop_override_reason="agent host lost",
        **reports,
    )


def test_a_serving_report_after_the_disable_voids_the_override_in_memory():
    row = overridden(
        disabled=at(0),
        override=at(1),
        matrix_session_exchange_socket_serving=True,
        matrix_session_exchange_reported_at=at(15),
    )
    for now in (at(16), at(60)):
        assert matrix_exchange._confirmed_stopped(row, now) is False


def test_a_serving_report_from_before_the_disable_leaves_the_override_standing():
    # The agent host was lost before the disable: its last report still says serving.
    row = overridden(
        disabled=at(0),
        override=at(1),
        matrix_session_exchange_socket_serving=True,
        matrix_session_exchange_reported_at=at(-1),
    )
    assert matrix_exchange._confirmed_stopped(row, at(16, -1)) is False
    assert matrix_exchange._confirmed_stopped(row, at(16)) is True


def test_reports_before_an_override_never_shorten_its_floor():
    row = overridden(
        disabled=at(0),
        override=at(15),
        matrix_session_exchange_stopped_at=at(1),
        matrix_session_exchange_socket_serving=False,
        matrix_session_exchange_reported_at=at(14),
    )
    # Without the override these reports alone would confirm the stop at 12:16.
    assert matrix_exchange._confirmed_stopped(row, at(16)) is False
    assert matrix_exchange._confirmed_stopped(row, at(29, 59)) is False
    assert matrix_exchange._confirmed_stopped(row, at(30)) is True


def test_an_override_stamped_before_the_disable_by_a_clock_step_still_holds_the_floor():
    row = overridden(disabled=at(0), override=at(0, -1))
    assert matrix_exchange._confirmed_stopped(row, at(14, 59)) is False
    assert matrix_exchange._confirmed_stopped(row, at(15)) is True


def report(row, received_at, *, serving):
    assert record_exchange_status(
        tenant_id=row.pk,
        organisation_id=row.organisation_id,
        received_at=received_at,
        socket_serving=serving,
        sweep_failing=False,
        last_sweep_at=received_at,
    )


def override_fields(row):
    row.refresh_from_db()
    return (
        row.matrix_session_exchange_stop_override_at,
        row.matrix_session_exchange_stop_override_by,
        row.matrix_session_exchange_stop_override_reason,
    )


def disabled_and_overridden(old, *, override=1):
    with time_machine.travel(at(-10), tick=False):
        enable(old)
    with time_machine.travel(at(0), tick=False):
        disable(old)
    Tenant.objects.filter(pk=old.pk).update(
        matrix_session_exchange_stop_override_at=at(override),
        matrix_session_exchange_stop_override_by=OPERATOR_ID,
        matrix_session_exchange_stop_override_reason="agent host lost",
    )


@pytest.mark.parametrize("out_of_order", [False, True])
def test_a_serving_report_after_the_disable_clears_the_override_in_the_database(pair, out_of_order):
    old, new = pair
    disabled_and_overridden(old)
    if out_of_order:
        # A later non-serving receipt committed first; the serving one still voids the override.
        report(old, at(15, 30), serving=False)
    report(old, at(15), serving=True)
    assert override_fields(old) == (None, None, None)
    assert matrix_exchange._confirmed_stopped(old, at(16)) is False
    with time_machine.travel(at(16), tick=False):
        with pytest.raises(ExchangeEligibilityError, match="not confirmed"):
            enable(new)
    new.refresh_from_db()
    assert new.matrix_session_exchange is False


def test_a_serving_report_between_a_backdated_override_and_the_disable_clears_it(pair):
    old, _ = pair
    disabled_and_overridden(old, override=-2)
    report(old, at(-1), serving=True)
    assert override_fields(old) == (None, None, None)


def test_a_serving_report_from_before_the_disable_keeps_the_override(pair):
    old, new = pair
    disabled_and_overridden(old)
    report(old, at(-1), serving=True)
    assert override_fields(old) == (at(1), UUID(OPERATOR_ID), "agent host lost")
    with time_machine.travel(at(16), tick=False):
        enable(new)
    new.refresh_from_db()
    assert new.matrix_session_exchange is True


def test_a_non_serving_report_keeps_the_override(pair):
    old, _ = pair
    disabled_and_overridden(old)
    report(old, at(15), serving=False)
    assert override_fields(old) == (at(1), UUID(OPERATOR_ID), "agent host lost")
