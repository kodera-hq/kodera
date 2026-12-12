"""The operator's `matrix_session_exchange` command (SRV-ADR-0027).

Real staff identities and grants, the real command as `manage.py` parses it, the disposable
PostgreSQL test database. Every refusal is checked to have written nothing: no flag, no host, no
override, no member set, no command and no audit row.
"""

import json
import os
import subprocess
import sys
from datetime import UTC, datetime, timedelta
from io import StringIO

import pytest
import time_machine
from django.core.management import call_command, load_command_class
from django.core.management.base import CommandError
from django.db import IntegrityError, transaction
from django.utils import timezone
from psycopg.errors import CheckViolation
from test_agent_enrolment import staff
from test_deploy_operator_profile import loaded, probe
from test_reserved_tenant_platform_labels import organisation

from apps.audit.models import AuditEvent
from apps.engine_intents import services as engine
from apps.engine_intents.models import EngineCommand, EngineMemberSet
from apps.identity.models import StaffRole
from apps.orgs.management import operator
from apps.orgs.models import Organisation, SlugReservation
from apps.orgs.realm_bootstrap import principal_for
from apps.tenancy import operator_exchange
from apps.tenancy.models import Tenant

pytestmark = pytest.mark.django_db

SUFFIX = "staging.example.test"
T = datetime(2030, 1, 1, tzinfo=UTC)
MINUTE = timedelta(minutes=1)
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


@pytest.fixture(autouse=True)
def staging_suffix(settings):
    settings.KODERA_MATRIX_DOMAIN_SUFFIX = SUFFIX


def tenant(owner, slug, **overrides):
    fields = dict(
        realm=owner.realm,
        status="active",
        status_changed_at=timezone.now(),
        pack_code="workspace",
        capacity_tier_code="S",
        apps=["messaging"],
    )
    return Tenant.objects.create(organisation=owner, slug=slug, name=slug, **(fields | overrides))


@pytest.fixture
def w():
    class World:
        pass

    world = World()
    world.org = organisation()
    world.alpine = tenant(world.org, "alpine")
    world.valley = tenant(world.org, "valley")
    world.operator = staff("exchange-operator")
    world.reader = staff("exchange-reader", roles=("staff_support",))
    return world


def run(capsys, *argv):
    """The command as `manage.py` runs it: (exit status, out, err)."""
    command = load_command_class("apps.tenancy", "matrix_session_exchange")
    options = vars(
        command.create_parser("manage.py", "matrix_session_exchange").parse_args(list(argv))
    )
    positional = options.pop("args", ())
    capsys.readouterr()
    try:
        command.execute(*positional, **options)
        code = 0
    except CommandError as error:
        sys.stderr.write(f"CommandError: {error}\n")
        code = error.returncode
    out, err = capsys.readouterr()
    return code, out, err


def host(row):
    return f"https://api.{row.slug}.{SUFFIX}"


def enable(capsys, w, row, *, identity=None, client_api_host=None):
    return run(
        capsys,
        "enable",
        "--staff-identity",
        str((identity or w.operator).id),
        "--tenant",
        str(row.id),
        "--client-api-host",
        client_api_host or host(row),
    )


def disable(capsys, w, row, *, identity=None):
    return run(
        capsys,
        "disable",
        "--staff-identity",
        str((identity or w.operator).id),
        "--tenant",
        str(row.id),
    )


def override(capsys, w, row, *, identity=None, reason="agent host lost; stopped by hand"):
    return run(
        capsys,
        "override-stop",
        "--staff-identity",
        str((identity or w.operator).id),
        "--tenant",
        str(row.id),
        "--reason",
        reason,
    )


def rows(row):
    return list(
        AuditEvent.objects.filter(target_urn=f"urn:kodera:tenant:{row.id}")
        .order_by("occurred_at", "id")
        .values_list("action", "actor_type", "actor_id", "metadata")
    )


def state(row):
    row.refresh_from_db()
    return (
        row.matrix_session_exchange,
        row.matrix_client_api_host,
        row.matrix_session_exchange_disabled_at,
        row.matrix_session_exchange_stop_override_at,
        row.matrix_session_exchange_stop_override_by,
        row.matrix_session_exchange_stop_override_reason,
    )


def nothing_written(w, *, before=None):
    for row in (w.alpine, w.valley):
        if before is None:
            assert state(row) == (False, None, None, None, None, None)
        assert not AuditEvent.objects.filter(target_urn=f"urn:kodera:tenant:{row.id}").exists()
    assert not EngineMemberSet.objects.exists()
    assert not EngineCommand.objects.exists()


def refused(result, reason):
    code, out, err = result
    assert code == 1, out
    assert "outcome=refused" in out
    assert reason in err and err.rstrip().endswith("; nothing written"), err


# --- the operator profile and the grant ----------------------------------------------------------


def test_a_non_operator_profile_is_refused_before_anything_is_read(capsys, w, monkeypatch):
    installed = operator.registry.is_installed
    monkeypatch.setattr(
        operator.registry, "is_installed", lambda app: app != "apps.outbox" and installed(app)
    )
    code, out, err = enable(capsys, w, w.alpine)
    assert code == 1 and out == ""
    assert "config.settings.job_queue; nothing written" in err
    nothing_written(w)


@pytest.mark.parametrize("action", ["enable", "disable", "override-stop"])
def test_an_identity_without_a_staff_operator_grant_writes_nothing(capsys, w, action):
    call = {"enable": enable, "disable": disable, "override-stop": override}[action]
    refused(call(capsys, w, w.alpine, identity=w.reader), "staff_operator")
    nothing_written(w)


def test_a_grant_revoked_after_the_preamble_is_seen_by_the_locked_read(w):
    principal = principal_for(w.operator.id)
    StaffRole.objects.filter(identity=w.operator).update(revoked_at=timezone.now())
    with pytest.raises(operator_exchange.ExchangeRefusedError, match="no current staff_operator"):
        operator_exchange.enable_exchange(
            principal=principal,
            tenant_id=w.alpine.id,
            client_api_host=host(w.alpine),
            suffix=SUFFIX,
        )
    nothing_written(w)


def test_an_unknown_tenant_is_refused(capsys, w):
    w.alpine.id = "00000000-0000-4000-8000-000000000999"
    refused(enable(capsys, w, w.alpine), "no tenant has that id")


# --- enable ---------------------------------------------------------------------------------------


def test_enable_records_host_flag_member_set_command_and_audit_row(capsys, w):
    credential_id, _ = engine.issue_credential(organisation_id=w.org.id, tenant_ref=w.alpine.id)
    code, out, err = enable(capsys, w, w.alpine, client_api_host=host(w.alpine).upper())
    assert (code, err) == (0, ""), out
    assert out.strip() == (
        f"matrix_session_exchange tenant={w.alpine.id} staff_identity={w.operator.id} "
        "outcome=enabled"
    )
    assert state(w.alpine)[:2] == (True, f"api.alpine.{SUFFIX}")
    member_set = EngineMemberSet.objects.get(organisation_id=w.org.id)
    assert member_set.reason == "matrix_session_exchange_enabled"
    command = EngineCommand.objects.get()
    assert command.member_set_id == member_set.id
    assert command.credential_id == credential_id and command.state == "pending"
    assert rows(w.alpine) == [
        (
            "tenant.matrix_exchange_enabled",
            "staff",
            w.operator.id,
            {"client_api_host": f"api.alpine.{SUFFIX}", "member_set_revision": member_set.revision},
        )
    ]
    event = AuditEvent.objects.get(action="tenant.matrix_exchange_enabled")
    assert event.organisation_id == w.org.id
    assert event.actor_label == f"urn:kodera:identity:{w.operator.id}"
    assert event.retention_class == "standard"


def test_enable_without_an_agent_still_records_the_member_set(capsys, w):
    assert enable(capsys, w, w.alpine)[0] == 0
    assert EngineMemberSet.objects.filter(organisation_id=w.org.id).count() == 1
    assert not EngineCommand.objects.exists()


def test_enabling_again_moves_the_host_without_another_member_set(capsys, w):
    assert enable(capsys, w, w.alpine)[0] == 0
    code, out, _ = enable(capsys, w, w.alpine, client_api_host=f"alpine.{SUFFIX}")
    assert code == 0 and out.rstrip().endswith("outcome=host_updated")
    assert state(w.alpine)[:2] == (True, f"alpine.{SUFFIX}")
    assert EngineMemberSet.objects.count() == 1
    assert rows(w.alpine)[1] == (
        "tenant.matrix_exchange_host_updated",
        "staff",
        w.operator.id,
        {"from": f"api.alpine.{SUFFIX}", "to": f"alpine.{SUFFIX}"},
    )


@pytest.mark.parametrize(
    ("again", "reason"),
    [
        (None, "the tenant's exchange is already enabled on that host"),
        (f"API.ALPINE.{SUFFIX.upper()}", "the tenant's exchange is already enabled on that host"),
        (f"HTTPS://api.alpine.{SUFFIX}", "the tenant's exchange is already enabled on that host"),
        (f"api.alpine.{SUFFIX}.", "under the tenant's server name"),
    ],
)
def test_enabling_again_on_the_same_host_is_refused_and_writes_nothing(capsys, w, again, reason):
    assert enable(capsys, w, w.alpine)[0] == 0
    before = (state(w.alpine), rows(w.alpine), list(EngineMemberSet.objects.values_list("id")))

    refused(enable(capsys, w, w.alpine, client_api_host=again), reason)

    assert (state(w.alpine), rows(w.alpine), list(EngineMemberSet.objects.values_list("id"))) == (
        before
    )
    assert not AuditEvent.objects.filter(action="tenant.matrix_exchange_host_updated").exists()


@pytest.mark.parametrize(
    ("case", "reason"),
    [
        ("invalid host", "under the tenant's server name"),
        ("production suffix", "under the tenant's server name"),
        ("another tenant's host", "under the tenant's server name"),
        ("shared realm", "A shared realm is ineligible"),
        ("community", "The default community is ineligible"),
        ("deleted", "The tenant is deleted"),
        ("active rival", "Another tenant has the exchange enabled"),
        ("member set refused", "member set of organisation"),
    ],
)
def test_a_refused_enable_rolls_everything_back(capsys, w, monkeypatch, case, reason):
    client_api_host, target = None, w.alpine
    if case == "invalid host":
        client_api_host = f"http://api.alpine.{SUFFIX}"
    elif case == "production suffix":
        client_api_host = "api.alpine.kodera.io"
    elif case == "another tenant's host":
        client_api_host = host(w.valley)
    elif case == "shared realm":
        type(w.org).objects.filter(pk=w.org.pk).update(shared_realm=True)
    elif case == "community":
        community = Organisation.objects.create(
            slug="community",
            is_default_community=True,
            realm="community",
            issuer="https://identity.customer.test/realms/community",
            name="Community",
        )
        SlugReservation.objects.create(
            namespace="organisation", slug="community", organisation=community, state="provisional"
        )
        target = tenant(community, "hamlet")
    elif case == "deleted":
        Tenant.objects.filter(pk=w.alpine.pk).update(status="deleted")
    elif case == "active rival":
        assert enable(capsys, w, w.valley)[0] == 0
    elif case == "member set refused":
        engine.issue_credential(organisation_id=w.org.id, tenant_ref=w.alpine.id)

        def refuse(*, organisation_id, reason):
            raise engine.MemberSetRefusedError(organisation_id, reason, "bound exceeded")

        monkeypatch.setattr(operator_exchange, "emit_member_set", refuse)
    before = (
        list(AuditEvent.objects.values_list("id", flat=True)),
        list(EngineMemberSet.objects.values_list("id", flat=True)),
        list(EngineCommand.objects.values_list("id", flat=True)),
    )

    refused(enable(capsys, w, target, client_api_host=client_api_host), reason)

    assert state(target) == (False, None, None, None, None, None)
    assert before == (
        list(AuditEvent.objects.values_list("id", flat=True)),
        list(EngineMemberSet.objects.values_list("id", flat=True)),
        list(EngineCommand.objects.values_list("id", flat=True)),
    )


# --- disable --------------------------------------------------------------------------------------


def test_disable_clears_the_host_records_the_time_and_an_audit_row(capsys, w):
    assert enable(capsys, w, w.alpine)[0] == 0
    with time_machine.travel(T, tick=False):
        code, out, _ = disable(capsys, w, w.alpine)
    assert code == 0 and out.rstrip().endswith("outcome=disabled")
    assert state(w.alpine) == (False, None, T, None, None, None)
    assert rows(w.alpine)[-1] == (
        "tenant.matrix_exchange_disabled",
        "staff",
        w.operator.id,
        {"disabled_at": T.isoformat()},
    )


def test_disabling_a_disabled_exchange_is_refused(capsys, w):
    refused(disable(capsys, w, w.alpine), "the tenant's exchange is not enabled")
    nothing_written(w)


# --- override-stop and the realm handoff ----------------------------------------------------------


def handed_over(capsys, w):
    """alpine enabled then disabled at T; valley waits for its stop."""
    with time_machine.travel(T - MINUTE, tick=False):
        assert enable(capsys, w, w.alpine)[0] == 0
    with time_machine.travel(T, tick=False):
        assert disable(capsys, w, w.alpine)[0] == 0


def test_another_tenant_waits_while_the_disable_is_unconfirmed(capsys, w):
    handed_over(capsys, w)
    with time_machine.travel(T + 60 * MINUTE, tick=False):
        refused(enable(capsys, w, w.valley), "Another tenant has not confirmed its stop")
    assert state(w.valley) == (False, None, None, None, None, None)
    assert not AuditEvent.objects.filter(target_urn=f"urn:kodera:tenant:{w.valley.id}").exists()
    assert EngineMemberSet.objects.count() == 1  # alpine's own


@pytest.mark.parametrize("override_after", [0, 5])
def test_the_override_still_holds_the_full_floor_from_its_later_time(capsys, w, override_after):
    handed_over(capsys, w)
    overridden_at = T + override_after * MINUTE
    with time_machine.travel(overridden_at, tick=False):
        code, out, _ = override(capsys, w, w.alpine, reason="  agent host lost; stopped by hand ")
    assert code == 0 and out.rstrip().endswith("outcome=stop_overridden")
    assert state(w.alpine) == (
        False,
        None,
        T,
        overridden_at,
        w.operator.id,
        "agent host lost; stopped by hand",
    )
    assert rows(w.alpine)[-1] == (
        "tenant.matrix_exchange_stop_overridden",
        "staff",
        w.operator.id,
        {"disabled_at": T.isoformat(), "reason": "agent host lost; stopped by hand"},
    )
    with time_machine.travel(overridden_at + 15 * MINUTE - timedelta(seconds=1), tick=False):
        refused(enable(capsys, w, w.valley), "Another tenant has not confirmed its stop")
    assert state(w.valley)[0] is False
    with time_machine.travel(overridden_at + 15 * MINUTE, tick=False):
        code, out, _ = enable(capsys, w, w.valley)
    assert code == 0 and out.rstrip().endswith("outcome=enabled")
    assert state(w.valley)[:2] == (True, f"api.valley.{SUFFIX}")


@pytest.mark.parametrize(
    ("case", "reason"),
    [
        ("enabled", "the tenant's exchange is enabled; disable it first"),
        ("never enabled", "the tenant's exchange was never disabled"),
        ("empty reason", "--reason must be 1 to 500 printable characters"),
        ("long reason", "--reason must be 1 to 500 printable characters"),
        ("control character", "--reason must be 1 to 500 printable characters"),
        ("already overridden", "a stop override is already recorded for this disable"),
    ],
)
def test_a_refused_override_writes_nothing(capsys, w, case, reason):
    text = "agent host lost"
    if case == "enabled":
        assert enable(capsys, w, w.alpine)[0] == 0
    elif case != "never enabled":
        handed_over(capsys, w)
        text = {"empty reason": "   ", "long reason": "x" * 501, "control character": "a\x00b"}.get(
            case, text
        )
        if case == "already overridden":
            assert override(capsys, w, w.alpine)[0] == 0
    before_state = state(w.alpine)
    before_rows = rows(w.alpine)
    refused(override(capsys, w, w.alpine, reason=text), reason)
    assert state(w.alpine) == before_state
    assert rows(w.alpine) == before_rows


def test_a_reason_of_exactly_500_characters_is_recorded(capsys, w):
    handed_over(capsys, w)
    assert override(capsys, w, w.alpine, reason="r" * 500)[0] == 0
    assert state(w.alpine)[5] == "r" * 500


def test_enable_and_disable_each_clear_an_earlier_override(capsys, w):
    handed_over(capsys, w)
    with time_machine.travel(T + MINUTE, tick=False):
        assert override(capsys, w, w.alpine)[0] == 0
    # Re-enabled, then disabled again: the old override does not confirm the new disable.
    with time_machine.travel(T + 2 * MINUTE, tick=False):
        assert enable(capsys, w, w.alpine)[0] == 0
    assert state(w.alpine)[3:] == (None, None, None)
    with time_machine.travel(T + 3 * MINUTE, tick=False):
        assert disable(capsys, w, w.alpine)[0] == 0
    assert state(w.alpine)[2:] == (T + 3 * MINUTE, None, None, None)
    with time_machine.travel(T + 60 * MINUTE, tick=False):
        refused(enable(capsys, w, w.valley), "Another tenant has not confirmed its stop")
    # A stale override row left by an older writer is cleared by the disable as well.
    assert enable(capsys, w, w.alpine)[0] == 0
    Tenant.objects.filter(pk=w.alpine.pk).update(
        matrix_session_exchange_stop_override_at=T,
        matrix_session_exchange_stop_override_by=w.operator.id,
        matrix_session_exchange_stop_override_reason="stale",
    )
    assert disable(capsys, w, w.alpine)[0] == 0
    assert state(w.alpine)[3:] == (None, None, None)


@pytest.mark.parametrize(
    "fields",
    [
        {"matrix_session_exchange_stop_override_at": T},
        {
            "matrix_session_exchange_stop_override_at": T,
            "matrix_session_exchange_stop_override_reason": "x",
        },
        {
            "matrix_session_exchange_stop_override_by": "00000000-0000-4000-8000-000000000001",
            "matrix_session_exchange_stop_override_reason": "x",
        },
    ],
)
def test_the_database_requires_all_or_none_of_the_override(w, fields):
    with pytest.raises(IntegrityError) as refusal, transaction.atomic():
        Tenant.objects.filter(pk=w.alpine.pk).update(**fields)
    assert isinstance(refusal.value.__cause__, CheckViolation)
    assert refusal.value.__cause__.diag.constraint_name == "tenancy_exchange_stop_override_complete"


@pytest.mark.parametrize("reason", ["", "x" * 501])
def test_the_database_bounds_the_override_reason(w, reason):
    with pytest.raises(IntegrityError) as refusal, transaction.atomic():
        Tenant.objects.filter(pk=w.alpine.pk).update(
            matrix_session_exchange_stop_override_at=T,
            matrix_session_exchange_stop_override_by=w.operator.id,
            matrix_session_exchange_stop_override_reason=reason,
        )
    assert isinstance(refusal.value.__cause__, CheckViolation)
    assert (
        refusal.value.__cause__.diag.constraint_name
        == "tenancy_exchange_stop_override_reason_valid"
    )


# --- the profile's suffix and the migration's reversal --------------------------------------------


@pytest.mark.parametrize("suffix", [None, "", 7])
@pytest.mark.parametrize("action", ["enable", "disable", "override-stop"])
def test_an_operator_profile_without_a_suffix_is_refused_cleanly(
    capsys, w, settings, action, suffix
):
    if suffix is None:
        del settings.KODERA_MATRIX_DOMAIN_SUFFIX
    else:
        settings.KODERA_MATRIX_DOMAIN_SUFFIX = suffix
    argv = {
        "enable": ["--client-api-host", host(w.alpine)],
        "disable": [],
        "override-stop": ["--reason", "agent host lost"],
    }[action]
    result = run(
        capsys, action, "--staff-identity", str(w.operator.id), "--tenant", str(w.alpine.id), *argv
    )
    refused(result, "KODERA_MATRIX_DOMAIN_SUFFIX is not configured")
    nothing_written(w)


def test_unapplying_the_override_migration_sets_its_timeouts_before_any_drop():
    out = StringIO()
    call_command("sqlmigrate", "tenancy", "0010_exchange_stop_override", backwards=True, stdout=out)
    sql = out.getvalue()
    timeouts = sql.index("SET LOCAL lock_timeout = '5s'; SET LOCAL statement_timeout = '30s'")
    drops = [
        sql.index(word)
        for word in ("DROP TRIGGER", "DROP FUNCTION", "DROP CONSTRAINT", "DROP COLUMN")
    ]
    assert timeouts < min(drops), sql
    assert sql.count("DROP CONSTRAINT") == 2 and sql.count("DROP COLUMN") == 3, sql
    assert sql.count("DROP TRIGGER") == 1 and sql.count("DROP FUNCTION") == 2, sql
    # The trigger and the functions go before the columns they name.
    assert sql.rindex("DROP FUNCTION") < sql.index("DROP COLUMN"), sql


# --- the operator profiles read the suffix from the environment -----------------------------------


def job_queue_suffix(extra):
    result = subprocess.run(  # noqa: S603 - a fixed interpreter and script
        [
            sys.executable,
            "-B",
            "-c",
            "import json; from django.conf import settings; "
            "print(json.dumps(settings.KODERA_MATRIX_DOMAIN_SUFFIX))",
        ],
        cwd=ROOT,
        env={
            "PATH": os.environ.get("PATH", ""),
            "PYTHONPATH": ROOT,
            "PYTHONDONTWRITEBYTECODE": "1",
            "DJANGO_SETTINGS_MODULE": "config.settings.job_queue",
            **extra,
        },
        capture_output=True,
        text=True,
        timeout=30,
        check=False,
    )
    return result


@pytest.mark.parametrize(
    ("extra", "expected"),
    [
        ({"KODERA_MATRIX_DOMAIN_SUFFIX": "Staging.Kodera.io"}, "staging.kodera.io"),
        ({}, "kodera.io"),
    ],
)
def test_both_operator_profiles_read_the_suffix_from_the_environment(extra, expected):
    result = job_queue_suffix(extra)
    assert result.returncode == 0, result.stderr
    assert json.loads(result.stdout) == expected
    assert loaded("print(json.dumps(settings.KODERA_MATRIX_DOMAIN_SUFFIX))", extra) == expected


def test_both_operator_profiles_refuse_a_malformed_suffix():
    extra = {"KODERA_MATRIX_DOMAIN_SUFFIX": "kodera"}
    for result in (job_queue_suffix(extra), probe("print('started')", extra)):
        assert result.returncode != 0
        assert "KODERA_MATRIX_DOMAIN_SUFFIX must be a valid" in result.stderr
