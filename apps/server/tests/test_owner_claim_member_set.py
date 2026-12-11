"""The first member set of a first owner's claim (ADR-0027 IC-4, the claim half).

A dedicated-realm organisation's claim records, last in its own transaction and under the claim's
exact column role, a member set that lists the new owner active; the organisation's agent receives
it, whether it was enrolled before the claim or after. A shared-realm organisation or the
canonical community records nothing. A claim that fails leaves no set, and the claim's role still
cannot rewrite what an emission or an agent wrote. A head or credential another transaction holds
answers the claim with consume's non-stored `503` and `Retry-After`, never a wait; and a consume
role provisioned before the set joined the claim is upgraded in place by its own grant helper.
"""

import json
import time
import uuid
from contextlib import contextmanager

import psycopg
import pytest
from django.db import DatabaseError, connection, transaction
from django.test import Client
from test_intake_writer_role import acting_as
from test_owner_claim_consume_fixture import consume_db as consume_db, request, scoped

from dev.api_writer_role import grant_statements

pytestmark = pytest.mark.django_db(transaction=True)


@contextmanager
def api_writer():
    """The Agent API's own role, `kodera_api`'s grants (`core/db/api_writer_role.py`)."""
    role = f"agent_writer_{uuid.uuid4().hex[:12]}"
    with connection.cursor() as cursor:
        cursor.execute(f'CREATE ROLE "{role}" NOLOGIN NOINHERIT')
        for statement in grant_statements(role):
            cursor.execute(statement)
    try:
        with acting_as(role):
            yield
    finally:
        with connection.cursor() as cursor:
            cursor.execute("RESET ROLE")
            cursor.execute(f'DROP OWNED BY "{role}"')
            cursor.execute(f'DROP ROLE "{role}"')


def pull(token):
    answer = Client().get(
        "/agent/v1/commands?kinds=engine_set_member_subjects",
        HTTP_AUTHORIZATION=f"Bearer {token}",
    )
    assert answer.status_code == 200, answer.content
    return answer.json()["commands"]


def owner_subject(record):
    from apps.identity.models import Identity

    return Identity.objects.get(id=record["identity_id"]).subject


def recorded(organisation_id):
    from apps.engine_intents.models import EngineMemberSet, EngineMemberSetHead

    return (
        list(EngineMemberSet.objects.filter(organisation_id=organisation_id)),
        EngineMemberSetHead.objects.filter(organisation_id=organisation_id).exists(),
    )


def test_a_claimed_dedicated_organisation_lists_its_owner_and_a_later_agent_receives_it(
    consume_db,
):
    from apps.engine_intents import services
    from apps.engine_intents.models import EngineMemberSetHead
    from apps.orgs.models import Membership

    _, world, role, _ = consume_db
    record = world["cases"]["success"]
    organisation_id = record["organisation_id"]
    with scoped(role):
        assert request(world).status_code == 200
    # Claimed and never joined: the owner is the organisation's only member.
    assert Membership.objects.filter(organisation_id=organisation_id).count() == 1
    [member_set], _ = recorded(organisation_id)
    owner = owner_subject(record)
    assert member_set.reason == "owner_claimed"
    assert member_set.active_subjects == [owner]
    assert member_set.inactive_subjects == member_set.released_subjects == []
    assert EngineMemberSetHead.objects.get(organisation_id=organisation_id).revision == (
        member_set.revision
    )
    # Recorded at the claim's own authority revision: no poll owes a rebuild.
    assert not services.member_set_refresh_due(organisation_id=organisation_id)

    # An agent enrolled after the claim: the head is past revision 0, so `_ensure_latest`
    # issues it the set on its first pull, served by the Agent API's own role.
    _, token = services.issue_credential(organisation_id=organisation_id)
    with api_writer():
        [command] = pull(token)
        assert pull(token) == []  # delivered once, not issued again
    assert command["kind"] == "engine_set_member_subjects"
    assert command["payload"]["revision"] == member_set.revision
    assert command["payload"]["active_subjects"] == [owner]


def test_an_agent_enrolled_before_the_claim_is_issued_the_set_in_the_claim(consume_db):
    from apps.engine_intents import services
    from apps.engine_intents.models import EngineCommand

    c, world, role, _ = consume_db
    record = world["cases"]["success"]
    credential_id, token = services.issue_credential(organisation_id=record["organisation_id"])
    shapes = []
    with scoped(role), connection.execute_wrapper(c.insert_shape_capture(shapes)):
        assert request(world).status_code == 200
    c.assert_insert_shapes(shapes, agents=1)
    [member_set], _ = recorded(record["organisation_id"])
    [issued] = EngineCommand.objects.filter(credential_id=credential_id)
    assert issued.member_set_id == member_set.id and issued.state == "pending"
    with api_writer():
        [command] = pull(token)
    assert command["command_id"] == str(issued.id)
    assert command["payload"]["active_subjects"] == [owner_subject(record)]


def test_a_shared_realm_claim_records_no_member_set(consume_db):
    from apps.audit.models import AuditEvent
    from apps.orgs.models import Organisation

    c, world, role, _ = consume_db
    organisation_id = world["cases"]["success"]["organisation_id"]
    Organisation.objects.filter(id=organisation_id).update(shared_realm=True)
    shapes = []
    with scoped(role), connection.execute_wrapper(c.insert_shape_capture(shapes)):
        assert request(world).status_code == 200
    assert recorded(organisation_id) == ([], False)
    assert not any(shape["table"].startswith("engine_intents_") for shape in shapes)
    assert not AuditEvent.objects.filter(action__startswith="engine_member_set.").exists()


@pytest.mark.parametrize("kind", ["community", "dedicated"])
def test_the_claim_hook_records_nothing_for_the_community(kind):
    """The canonical community's owner comes from its bootstrap command, never a claim; were the
    hook reached for it, it records nothing. The dedicated control proves the hook can record."""
    from django.utils import timezone

    from apps.identity.models import Identity, User
    from apps.orgs import member_set_hooks
    from apps.orgs.models import Membership, Organisation, SlugReservation

    slug = "community" if kind == "community" else "claimed-dedicated"
    with transaction.atomic():
        organisation = Organisation.objects.create(
            slug=slug,
            realm=slug,
            issuer=f"https://identity.synthetic.test/realms/{slug}",
            name="Synthetic " + kind,
            state="active",
            is_default_community=kind == "community",
            plan_tier="community" if kind == "community" else "sovereign",
        )
        SlugReservation.objects.create(
            organisation=organisation, slug=slug, state="permanent", protected_at=timezone.now()
        )
        user = User.objects.create(email=f"owner-{kind}@customer.test")
        Identity.objects.create(
            user=user,
            organisation=organisation,
            issuer=organisation.issuer,
            realm=organisation.realm,
            subject=f"owner-{kind}",
            email=user.email,
        )
        Membership.objects.create(
            user=user,
            organisation=organisation,
            role="org_owner",
            state="active",
            accepted_at=timezone.now(),
        )
        member_set_hooks.owner_claimed(organisation_id=organisation.id)
    sets, head = recorded(organisation.id)
    if kind == "community":
        assert (sets, head) == ([], False)
    else:
        assert [s.active_subjects for s in sets] == [["owner-dedicated"]] and head


def test_a_claim_that_fails_after_its_set_was_written_rolls_the_set_back(consume_db):
    from psycopg import sql

    from apps.orgs.models import Membership, OwnerClaim

    c, world, role, _ = consume_db
    record = world["cases"]["success"]
    executed = []

    def written(execute, statement, parameters, many, context):
        result = execute(statement, parameters, many, context)
        if statement.startswith('INSERT INTO "engine_intents_member_set"'):
            executed.append(statement)
        return result

    # The receipt is the claim's last write, after the set: without its grant the claim fails.
    receipt = sql.SQL(",").join(map(sql.Identifier, c.CONSUME_INSERT_COLUMNS["idempotency_record"]))
    with connection.cursor() as cursor:
        cursor.execute(
            sql.SQL("REVOKE INSERT ({}) ON idempotency_record FROM {}").format(
                receipt, sql.Identifier(role)
            )
        )
    with scoped(role), connection.execute_wrapper(written):
        assert request(world).status_code == 500
    assert executed, "the set was written inside the claim before it failed"
    assert recorded(record["organisation_id"]) == ([], False)
    assert not Membership.objects.filter(organisation_id=record["organisation_id"]).exists()
    assert OwnerClaim.objects.get(id=record["claim_id"]).state == "issued"

    # The retry, once the grant is back, records exactly one set.
    with connection.cursor() as cursor:
        cursor.execute(
            sql.SQL("GRANT INSERT ({}) ON idempotency_record TO {}").format(
                receipt, sql.Identifier(role)
            )
        )
    with scoped(role):
        assert request(world, key="0000000000000002").status_code == 200
    [member_set], _ = recorded(record["organisation_id"])
    assert member_set.active_subjects == [owner_subject(record)]


def test_a_set_the_emitter_cannot_write_fails_the_claim_closed(consume_db):
    from psycopg import sql

    from apps.orgs.models import Membership, Organisation, OwnerClaim

    c, world, role, _ = consume_db
    record = world["cases"]["success"]
    columns = sql.SQL(",").join(
        map(sql.Identifier, c.CONSUME_INSERT_COLUMNS["engine_intents_member_set"])
    )
    with connection.cursor() as cursor:
        cursor.execute(
            sql.SQL("REVOKE INSERT ({}) ON engine_intents_member_set FROM {}").format(
                columns, sql.Identifier(role)
            )
        )
    with scoped(role):
        assert request(world).status_code == 500
    assert recorded(record["organisation_id"]) == ([], False)
    assert not Membership.objects.filter(organisation_id=record["organisation_id"]).exists()
    assert OwnerClaim.objects.get(id=record["claim_id"]).state == "issued"
    assert Organisation.objects.get(id=record["organisation_id"]).state == "prospect"


@pytest.mark.parametrize(
    "statement",
    [
        "UPDATE engine_intents_member_set SET active_subjects = '[]' WHERE false",
        "DELETE FROM engine_intents_member_set WHERE false",
        "UPDATE engine_intents_known_subject SET erased_at = now() WHERE false",
        "UPDATE engine_intents_known_subject SET subject = 'other' WHERE false",
        "DELETE FROM engine_intents_known_subject WHERE false",
        "UPDATE engine_intents_head SET organisation_id = gen_random_uuid() WHERE false",
        "DELETE FROM engine_intents_head WHERE false",
        "UPDATE engine_intents_channel_head SET organisation_id = gen_random_uuid() WHERE false",
        "INSERT INTO engine_intents_channel_set (id) VALUES (gen_random_uuid())",
        "INSERT INTO engine_intents_credential (id) VALUES (gen_random_uuid())",
        "UPDATE engine_intents_credential SET state = 'active', revoked_at = NULL WHERE false",
        "UPDATE engine_intents_credential SET secret_hash = 'x' WHERE false",
        "UPDATE engine_intents_credential SET organisation_id = gen_random_uuid() WHERE false",
        "UPDATE engine_intents_command SET member_set_id = member_set_id WHERE false",
        "UPDATE engine_intents_command SET credential_id = credential_id WHERE false",
        "UPDATE engine_intents_command SET attempt = 2 WHERE false",
        "UPDATE engine_intents_command SET not_before = now() WHERE false",
        "DELETE FROM engine_intents_command WHERE false",
        "TRUNCATE engine_intents_member_set CASCADE",
    ],
)
def test_the_claim_role_cannot_rewrite_what_an_emission_or_an_agent_wrote(consume_db, statement):
    _, _, role, _ = consume_db
    with scoped(role), pytest.raises(DatabaseError) as refused, transaction.atomic():
        with connection.cursor() as cursor:
            cursor.execute(statement)
    assert refused.value.__cause__.sqlstate == "42501", statement


def test_the_agent_api_role_needs_no_new_grant_to_deliver_the_claimed_set(consume_db):
    """`kodera_api` already holds every engine grant: the claim's set is delivered, acknowledged
    and recorded applied through the real views with `core/db/api_writer_role.py` unchanged."""
    from apps.engine_intents import services

    _, world, role, _ = consume_db
    record = world["cases"]["success"]
    with scoped(role):
        assert request(world).status_code == 200
    [member_set], _ = recorded(record["organisation_id"])
    _, token = services.issue_credential(organisation_id=record["organisation_id"])
    auth = {"HTTP_AUTHORIZATION": f"Bearer {token}"}
    with api_writer():
        [command] = pull(token)
        for action, body in (
            ("ack", {"accepted_at": "2026-01-01T00:00:00Z", "boot_id": "boot-1"}),
            (
                "result",
                {
                    "command_id": command["command_id"],
                    "status": "succeeded",
                    "reported_at": "2026-01-01T00:00:01Z",
                    "artefacts": {"revision_applied": member_set.revision},
                },
            ),
        ):
            answer = Client().post(
                f"/agent/v1/commands/{command['command_id']}/{action}",
                json.dumps(body),
                content_type="application/json",
                **auth,
            )
            assert answer.status_code == 200, answer.content
    assert answer.json()["status"] == "succeeded"


def blocker():
    connection.ensure_connection()
    info = connection.connection.info
    return psycopg.connect(info.dsn, password=info.password, autocommit=False)


def claimed_nothing(record):
    from apps.audit.models import AuditEvent
    from apps.orgs.models import Membership, Organisation, OwnerClaim
    from core.idempotency.models import IdempotencyRecord

    assert not Membership.objects.filter(organisation_id=record["organisation_id"]).exists()
    assert OwnerClaim.objects.get(id=record["claim_id"]).state == "issued"
    assert Organisation.objects.get(id=record["organisation_id"]).state == "prospect"
    assert not AuditEvent.objects.filter(
        organisation_id=record["organisation_id"],
        action__in=(
            "owner_claim.consumed",
            "membership.created",
            "organisation.activated",
            "engine_member_set.issued",
            "authz.denied",
        ),
    ).exists()
    assert not IdempotencyRecord.objects.exists()


@pytest.mark.parametrize("held", ["credential", "head"])
def test_a_held_engine_row_answers_the_claim_with_a_retry_and_the_same_key_then_succeeds(
    consume_db, held
):
    """An agent's pull holds its credential row; the emitter takes it, and both heads, `NOWAIT`.
    The claim fails at once with `55P03`, consume's documented non-stored `503` and `Retry-After`,
    and rolls back whole instead of holding its locks until `statement_timeout` (`57014`, `500`)."""
    from apps.engine_intents import services
    from apps.engine_intents.models import EngineCommand, EngineMemberSetHead

    _, world, role, _ = consume_db
    record = world["cases"]["success"]
    organisation_id = record["organisation_id"]
    credential_id, _ = services.issue_credential(organisation_id=organisation_id)
    if held == "head":
        EngineMemberSetHead.objects.create(organisation_id=organisation_id, revision=0)
    statement = {
        "credential": "SELECT id FROM engine_intents_credential WHERE id=%s FOR UPDATE",
        "head": "SELECT revision FROM engine_intents_head WHERE organisation_id=%s FOR UPDATE",
    }[held]
    with blocker() as other:
        other.execute(statement, [credential_id if held == "credential" else organisation_id])
        with scoped(role):
            response = request(world)
        assert response.status_code == 503, response.content
        assert response.json()["retry_after_s"] == 1 and response["Retry-After"] == "1"
        assert response["Cache-Control"] == "no-store"
        assert "Idempotency-Replayed" not in response
        other.rollback()
    claimed_nothing(record)
    sets, _ = recorded(organisation_id)
    assert sets == [] and not EngineCommand.objects.exists()

    with scoped(role):
        assert request(world).status_code == 200
    [member_set], _ = recorded(organisation_id)
    assert member_set.active_subjects == [owner_subject(record)]
    [issued] = EngineCommand.objects.filter(credential_id=credential_id)
    assert issued.member_set_id == member_set.id


def timed_busy_claim(world, role):
    """The claim, under the deployed 2 s `statement_timeout`: consume's non-stored `503` with
    `Retry-After`, answered well before that timeout could fire."""
    from django.conf import settings
    from django.urls import resolve

    with connection.cursor() as cursor:
        cursor.execute("SHOW statement_timeout")
        assert cursor.fetchone()[0] == "2s"
    # Imported before the clock starts: the time measured is the claim's, not a first import.
    resolve("/api/v1/owner-claims/actions/consume", urlconf=settings.ROOT_URLCONF)
    started = time.perf_counter()
    with scoped(role):
        response = request(world)
    elapsed = time.perf_counter() - started
    assert response.status_code == 503, response.content
    assert response.json()["retry_after_s"] == 1 and response["Retry-After"] == "1"
    assert response["Cache-Control"] == "no-store"
    assert "Idempotency-Replayed" not in response
    assert elapsed < 0.5, f"the claim waited {elapsed:.3f} s"


@pytest.mark.parametrize("table", ["engine_intents_head", "engine_intents_channel_head"])
def test_an_uncommitted_head_update_answers_the_claim_with_a_retry(consume_db, table):
    """A head another transaction has updated and not yet committed: the emitter never runs its
    `INSERT ... ON CONFLICT` on an existing head, whose conflict check would wait for that
    transaction until `statement_timeout` (`57014`, `500`); its `NOWAIT` lock fails at once."""
    from apps.engine_intents.models import (
        EngineChannelSetHead,
        EngineCommand,
        EngineMemberSetHead,
    )

    _, world, role, _ = consume_db
    record = world["cases"]["success"]
    organisation_id = record["organisation_id"]
    EngineMemberSetHead.objects.create(organisation_id=organisation_id, revision=0)
    EngineChannelSetHead.objects.create(organisation_id=organisation_id, revision=0)
    with blocker() as other:
        other.execute(
            f"UPDATE {table} SET revision = revision + 1 WHERE organisation_id=%s",  # noqa: S608
            [organisation_id],
        )
        timed_busy_claim(world, role)
        claimed_nothing(record)
        assert recorded(organisation_id) == ([], True)
        assert not EngineCommand.objects.exists()
        other.commit()
    # The writer committed: both heads as it left them, and the retry records the set.
    revisions = {
        "engine_intents_head": EngineMemberSetHead.objects.get(
            organisation_id=organisation_id
        ).revision,
        "engine_intents_channel_head": EngineChannelSetHead.objects.get(
            organisation_id=organisation_id
        ).revision,
    }
    assert revisions == {name: int(name == table) for name in revisions}
    with scoped(role):
        assert request(world).status_code == 200
    [member_set], _ = recorded(organisation_id)
    assert member_set.active_subjects == [owner_subject(record)]
    assert member_set.revision > revisions["engine_intents_head"]


@pytest.mark.parametrize("table", ["engine_intents_head", "engine_intents_channel_head"])
def test_a_head_another_transaction_is_creating_answers_the_claim_with_a_retry(consume_db, table):
    """No committed head yet, and another transaction has inserted it without committing: the
    claim's own insert waits on that transaction's outcome only for the emitter's short
    `lock_timeout`, then fails with `55P03` and rolls back whole."""
    from apps.engine_intents.models import EngineChannelSetHead, EngineCommand

    _, world, role, _ = consume_db
    record = world["cases"]["success"]
    organisation_id = record["organisation_id"]
    with blocker() as other:
        other.execute(
            f"INSERT INTO {table} (organisation_id, revision) VALUES (%s, 0)",  # noqa: S608
            [organisation_id],
        )
        timed_busy_claim(world, role)
        claimed_nothing(record)
        assert recorded(organisation_id) == ([], False)
        assert not EngineChannelSetHead.objects.filter(organisation_id=organisation_id).exists()
        assert not EngineCommand.objects.exists()
        other.rollback()
    with scoped(role):
        assert request(world).status_code == 200
    [member_set], head = recorded(organisation_id)
    assert head and member_set.active_subjects == [owner_subject(record)]
    assert EngineChannelSetHead.objects.filter(organisation_id=organisation_id).exists()


def test_creating_a_head_without_waiting_restores_the_lock_timeout():
    """The short `lock_timeout` bounds only the head's own insert: the transaction's later
    statements run under the setting it had before."""
    from apps.engine_intents.services import lock_heads

    organisation_id = uuid.uuid4()
    with transaction.atomic(), connection.cursor() as cursor:
        cursor.execute("SET LOCAL lock_timeout = '1234ms'")
        member, channel = lock_heads(organisation_id, nowait=True)
        assert (member.revision, channel.revision) == (0, 0)
        cursor.execute("SHOW lock_timeout")
        assert cursor.fetchone()[0] == "1234ms"
        # Both heads now exist and are held by this transaction: locking them again creates
        # nothing and leaves the setting alone.
        lock_heads(organisation_id, nowait=True)
        cursor.execute("SHOW lock_timeout")
        assert cursor.fetchone()[0] == "1234ms"
        transaction.set_rollback(True)


def test_an_owner_claim_past_the_bound_with_no_agent_is_recorded_and_reported(
    consume_db, monkeypatch
):
    """The bound is the emitter's, as for every membership change: with no agent to receive it,
    the set is recorded and the lag alert reports its size (`engine_member_sets_lag`)."""
    from apps.engine_intents import services

    _, world, role, _ = consume_db
    record = world["cases"]["success"]
    monkeypatch.setattr(services, "MAX_SUBJECTS", 0)
    monkeypatch.setattr(services, "WARN_SUBJECTS", 0)
    with scoped(role):
        assert request(world).status_code == 200
    [member_set], _ = recorded(record["organisation_id"])
    assert member_set.active_subjects == [owner_subject(record)]
    assert [a.problem for a in services.anomalies()] == ["1 of 0 subjects"]


def test_an_owner_claim_past_the_bound_with_an_agent_fails_closed(consume_db, monkeypatch):
    """With an agent that would receive it, a set past the bound is refused, never truncated, and
    the claim rolls back with it."""
    from apps.engine_intents import services
    from apps.engine_intents.models import EngineCommand

    _, world, role, _ = consume_db
    record = world["cases"]["success"]
    services.issue_credential(organisation_id=record["organisation_id"])
    monkeypatch.setattr(services, "MAX_SUBJECTS", 0)
    with scoped(role):
        assert request(world).status_code == 500
    claimed_nothing(record)
    assert recorded(record["organisation_id"]) == ([], False)
    assert not EngineCommand.objects.exists()


# What a consume role provisioned before the first member set joined the claim did not hold.
PRE_MEMBER_SET_MISSING_SELECT = {
    "orgs_organisation": ("shared_realm", "is_default_community"),
    "orgs_membership": ("created_at", "updated_at"),
}


def provision_pre_member_set_grants(c, cursor, role):
    """Brings the installed role back to the earlier release's exact grants: the organisation's
    realm flags, the membership timestamps and every engine column withdrawn."""
    from psycopg import sql

    for table, columns in PRE_MEMBER_SET_MISSING_SELECT.items():
        cursor.execute(
            sql.SQL("REVOKE SELECT ({}) ON {} FROM {}").format(
                sql.SQL(",").join(map(sql.Identifier, columns)),
                sql.Identifier(table),
                sql.Identifier(role),
            )
        )
    for table in {
        *c.CONSUME_ENGINE_SELECT_COLUMNS,
        *c.CONSUME_ENGINE_UPDATE_COLUMNS,
        *c.CONSUME_ENGINE_INSERT_COLUMNS,
    }:
        cursor.execute(
            sql.SQL("REVOKE ALL ON {} FROM {}").format(sql.Identifier(table), sql.Identifier(role))
        )


def test_a_consume_role_provisioned_before_the_member_set_is_upgraded_in_place(consume_db):
    from apps.orgs.models import OwnerClaim

    c, world, role, database = consume_db
    record = world["cases"]["success"]
    with connection.cursor() as cursor:
        provision_pre_member_set_grants(c, cursor, role)
        with pytest.raises(AssertionError, match="consume role policy refused"):
            c.assert_consume_role_policy(cursor, role, database)
    # The earlier grants cannot serve this release's claim: it fails closed, and records nothing.
    with scoped(role):
        assert request(world).status_code == 500
    assert OwnerClaim.objects.get(id=record["claim_id"]).state == "issued"
    assert recorded(record["organisation_id"]) == ([], False)

    # The upgrade: the installer's own grants on the existing role, twice to show they are
    # idempotent. The role is not recreated, and its policy is then exactly the current one.
    with connection.cursor() as cursor:
        for _ in range(2):
            c.apply_consume_role_grants(cursor, role, database)
        c.assert_consume_role_policy(cursor, role, database)
    with scoped(role):
        assert request(world, key="0000000000000002").status_code == 200
    [member_set], _ = recorded(record["organisation_id"])
    assert member_set.active_subjects == [owner_subject(record)]


def test_the_grant_helper_refuses_a_role_that_does_not_exist(consume_db):
    c, _, _, database = consume_db
    with connection.cursor() as cursor, pytest.raises(AssertionError, match="consume role refused"):
        c.apply_consume_role_grants(cursor, "synthetic_consume_absent", database)


def test_upgrading_a_role_leaves_public_database_privileges_alone(consume_db):
    """`apply_consume_role_grants` is per-role: upgrading the claim's role never revokes the
    `CREATE` or `TEMP` that `PUBLIC` holds on the database for every other login. That
    database-wide hardening is the installer's, and the policy check still refuses the role
    until it holds."""
    from psycopg import sql

    c, _, role, database = consume_db
    probe = "SELECT has_database_privilege('public', %s, 'TEMP'), has_database_privilege('public', %s, 'CREATE')"
    with connection.cursor() as cursor:
        cursor.execute(probe, [database, database])
        assert cursor.fetchone() == (False, False)  # the installer revoked them
        cursor.execute(
            sql.SQL("GRANT CREATE, TEMP ON DATABASE {} TO PUBLIC").format(sql.Identifier(database))
        )
        try:
            c.apply_consume_role_grants(cursor, role, database)
            cursor.execute(probe, [database, database])
            assert cursor.fetchone() == (True, True)
            with pytest.raises(AssertionError, match="consume role policy refused"):
                c.assert_consume_role_policy(cursor, role, database)
        finally:
            cursor.execute(
                sql.SQL("REVOKE CREATE, TEMP ON DATABASE {} FROM PUBLIC").format(
                    sql.Identifier(database)
                )
            )
        c.assert_consume_role_policy(cursor, role, database)
