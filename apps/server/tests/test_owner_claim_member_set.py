"""The first member set of a first owner's claim (ADR-0027 IC-4, the claim half).

A dedicated-realm organisation's claim records, last in its own transaction and under the claim's
exact column role, a member set that lists the new owner active; the organisation's agent receives
it, whether it was enrolled before the claim or after. A shared-realm organisation or the
canonical community records nothing. A claim that fails leaves no set, and the claim's role still
cannot rewrite what an emission or an agent wrote.
"""

import json
import uuid
from contextlib import contextmanager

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
        "UPDATE engine_intents_command SET attempt = attempt + 1 WHERE false",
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
