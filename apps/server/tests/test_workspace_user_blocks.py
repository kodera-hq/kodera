# ruff: noqa: S101
"""Member blocks: the caller's own list, organisation scope, isolation, replay and erasure."""

import json
from contextlib import contextmanager
from dataclasses import replace
from uuid import UUID, uuid4

import pytest
from customer_http_fixtures import http_signer as http_signer
from django.db import IntegrityError, connection, transaction
from django.utils import timezone
from test_access_tokens import frozen_clock as frozen_clock
from test_account_erasure import admit, transfer
from test_b10_sender_resolver import _create_member, resolver_world as resolver_world
from test_core_erasure import begin
from test_intake_writer_role import INSUFFICIENT_PRIVILEGE, acting_as, refused
from test_workspace_onboarding import call
from test_workspace_writer_role import _role
from workspace_safety.test_moderation import world as world

from apps.audit.models import AuditEvent
from apps.identity.models import Identity, User
from apps.orgs.account_erasure_services import purge_account_core
from apps.orgs.erasure_services import purge_core
from apps.orgs.models import Membership, Organisation
from apps.tenancy.models import Tenant
from apps.workspaces import blocks
from apps.workspaces.matrix_senders import matrix_server_name, matrix_user_ids_by_user
from apps.workspaces.models import WorkspaceModerator, WorkspaceUserBlock

pytestmark = pytest.mark.django_db(transaction=True)

LIST_PATH = "/organisations/{organisation_id}/workspace/blocks"
DETAIL_PATH = "/organisations/{organisation_id}/workspace/blocks/{membership_id}"
ROLES = ["owner", "admin", "billing", "member"]


def _bearer(w, who):
    return "Bearer " + w["bearer_for"](w[who][1].issuer, w[who][1].subject)


def _url(w, membership_id=None):
    base = f"/api/v1/organisations/{w['org'].id}/workspace/blocks"
    return base if membership_id is None else f"{base}/{membership_id}"


def _block(w, who, target, *, key=None, body=None):
    payload = {"membershipId": str(target)} if body is None else body
    return w["client"].post(
        _url(w),
        data=payload if isinstance(payload, str) else json.dumps(payload),
        content_type="application/json",
        HTTP_AUTHORIZATION=_bearer(w, who),
        HTTP_IDEMPOTENCY_KEY=key or str(uuid4()),
    )


def _list(w, who, query=""):
    return w["client"].get(_url(w) + query, HTTP_AUTHORIZATION=_bearer(w, who))


def _unblock(w, who, target):
    return w["client"].delete(_url(w, target), HTTP_AUTHORIZATION=_bearer(w, who))


def _mxid(w, who):
    return f"@{w[who][1].subject.lower()}:{w['domain']}"


@contextmanager
def _refused_by(constraint):
    with pytest.raises(IntegrityError) as error, transaction.atomic():
        yield
    assert error.value.__cause__.sqlstate == "23514"
    assert error.value.__cause__.diag.constraint_name == constraint


@pytest.mark.parametrize("who", ROLES)
def test_every_member_role_blocks_lists_and_unblocks(resolver_world, who):
    w = resolver_world
    target = w["colleague"][2].id

    created = _block(w, who, target)
    call(created, LIST_PATH, "post")
    assert created.status_code == 201, created.content
    assert created["Cache-Control"] == "no-store"
    body = created.json()
    assert set(body) == {"id", "membershipId", "matrixUserId", "createdAt"}
    assert body["membershipId"] == str(target)
    assert body["matrixUserId"] == _mxid(w, "colleague")
    assert UUID(body["id"]).version == 7

    listed = _list(w, who)
    call(listed, LIST_PATH, "get")
    assert listed.status_code == 200
    assert listed.json() == {"data": [body], "has_more": False, "next_cursor": None}

    removed = _unblock(w, who, target)
    call(removed, DETAIL_PATH, "delete")
    assert (removed.status_code, removed.content) == (204, b"")
    assert _list(w, who).json()["data"] == []
    again = _unblock(w, who, target)
    call(again, DETAIL_PATH, "delete")
    assert again.status_code == 404


def test_blocking_oneself_is_refused_by_the_service_and_the_table(resolver_world):
    w = resolver_world
    me = w["member"][2]
    response = _block(w, "member", me.id)
    call(response, LIST_PATH, "post")
    assert response.status_code == 422
    with _refused_by("workspace_user_block_no_self"):
        WorkspaceUserBlock.objects.create(workspace=w["workspace"], blocker=me, blocked=me)
    assert not WorkspaceUserBlock.objects.exists()


@pytest.mark.parametrize(
    "body",
    [
        {},
        {"membershipId": None},
        {"membershipId": 7},
        {"membershipId": "not-a-uuid"},
        {"membershipId": "01950000-0000-7000-8000-0000000000A2"},
        {"membershipId": "01950000000070008000000000000001"},
        {"membershipId": str(uuid4()), "reason": "extra"},
    ],
)
def test_only_one_canonical_membership_id_is_accepted(resolver_world, body):
    response = _block(resolver_world, "member", None, body=body)
    assert response.status_code == 422
    assert not WorkspaceUserBlock.objects.exists()


def test_malformed_json_is_refused(resolver_world):
    assert _block(resolver_world, "member", None, body="{").status_code == 400


def test_a_foreign_member_is_indistinguishable_from_an_unknown_one(resolver_world):
    w = resolver_world
    foreign = _block(w, "member", w["other_member"][2].id)
    unknown = _block(w, "member", uuid4())
    assert foreign.status_code == unknown.status_code == 404

    def shape(response):
        return {k: v for k, v in response.json().items() if k != "request_id"}

    assert shape(foreign) == shape(unknown)
    assert not WorkspaceUserBlock.objects.exists()


@pytest.mark.parametrize("who", ["suspended", "removed", "invited"])
def test_a_member_who_is_not_active_cannot_be_blocked(resolver_world, who):
    w = resolver_world
    assert _block(w, "member", w[who][2].id).status_code == 404


def test_the_database_refuses_either_side_from_another_organisation(resolver_world):
    w = resolver_world
    mine, foreign = w["member"][2].id, w["other_member"][2].id
    for blocker, blocked in ((mine, foreign), (foreign, mine)):
        with _refused_by("workspace_user_block_same_org"), connection.cursor() as cursor:
            cursor.execute(
                "INSERT INTO workspaces_workspaceuserblock"
                " (id, created_at, updated_at, workspace_id, blocker_id, blocked_id)"
                " VALUES (%s, now(), now(), %s, %s, %s)",
                [uuid4(), w["workspace"].id, blocker, blocked],
            )
    assert not WorkspaceUserBlock.objects.exists()


def test_a_stored_block_cannot_be_pointed_at_someone_else(resolver_world):
    w = resolver_world
    assert _block(w, "member", w["colleague"][2].id).status_code == 201
    row = WorkspaceUserBlock.objects.get()
    for change in ({"blocked": w["admin"][2]}, {"blocker": w["admin"][2]}, {"id": uuid4()}):
        with pytest.raises(IntegrityError, match="binding immutable"), transaction.atomic():
            WorkspaceUserBlock.objects.filter(pk=row.pk).update(**change)


def test_nobody_else_sees_or_removes_a_members_blocks(resolver_world):
    w = resolver_world
    target = w["colleague"][2].id
    assert _block(w, "member", target).status_code == 201
    for other in ("owner", "admin", "billing", "colleague"):
        assert _list(w, other).json()["data"] == []
        assert _unblock(w, other, target).status_code == 404
    # The blocked member learns nothing by trying to remove the block by its author's id either.
    assert _unblock(w, "colleague", w["member"][2].id).status_code == 404
    assert len(_list(w, "member").json()["data"]) == 1


def test_the_audit_log_never_names_the_blocked_member(resolver_world):
    w = resolver_world
    target = w["colleague"][2].id
    block_id = _block(w, "member", target).json()["id"]
    assert _block(w, "member", target).status_code == 200
    assert _unblock(w, "member", target).status_code == 204
    events = AuditEvent.objects.filter(action__startswith="workspace.user_block.").order_by(
        "occurred_at"
    )
    assert [event.action for event in events] == [
        "workspace.user_block.created",
        "workspace.user_block.deleted",
    ]
    for event in events:
        assert event.target_urn.endswith(block_id)
        recorded = f"{event.target_urn} {event.actor_label} {json.dumps(event.metadata)}"
        assert str(target) not in recorded
        assert w["colleague"][1].subject not in recorded


@pytest.mark.parametrize("who", ["suspended", "removed", "invited", "kicked_target"])
def test_callers_without_current_access_are_refused(resolver_world, who):
    w = resolver_world
    target = w["colleague"][2].id
    for response in (_block(w, who, target), _list(w, who), _unblock(w, who, target)):
        assert response.status_code in {403, 404}
    assert not WorkspaceUserBlock.objects.exists()


def test_banned_foreign_staff_and_anonymous_callers_are_refused(resolver_world):
    w = resolver_world
    target = w["colleague"][2].id
    assert _block(w, "banned_target", target).status_code == 403
    assert _block(w, "other_member", target).status_code in {403, 404}
    assert _list(w, "other_member").status_code in {403, 404}

    staff = "Bearer " + w["bearer_for"](
        w["staff_issuer"], "staff-operator-1", azp="staff-console", amr=["mfa"]
    )
    for method, url in (("get", _url(w)), ("post", _url(w)), ("delete", _url(w, target))):
        send = getattr(w["client"], method)
        body = (
            {"data": json.dumps({"membershipId": str(target)}), "content_type": "application/json"}
            if method == "post"
            else {}
        )
        refused_staff = send(
            url, HTTP_AUTHORIZATION=staff, HTTP_IDEMPOTENCY_KEY=str(uuid4()), **body
        )
        assert refused_staff.status_code == 403
        assert send(url, HTTP_IDEMPOTENCY_KEY=str(uuid4()), **body).status_code == 401
    assert not WorkspaceUserBlock.objects.exists()


def test_a_muted_member_can_still_block(resolver_world):
    w = resolver_world
    assert _block(w, "muted_target", w["colleague"][2].id).status_code == 201


def test_one_key_replays_and_a_second_key_returns_the_existing_block(resolver_world):
    w = resolver_world
    target = w["colleague"][2].id
    key = str(uuid4())
    first = _block(w, "member", target, key=key)
    replay = _block(w, "member", target, key=key)
    assert (first.status_code, replay.status_code) == (201, 201)
    assert replay.content == first.content
    assert replay["Idempotency-Replayed"] == "true"

    second = _block(w, "member", target)
    call(second, LIST_PATH, "post")
    assert second.status_code == 200
    assert second.json() == first.json()
    assert WorkspaceUserBlock.objects.count() == 1

    reused = _block(w, "member", w["admin"][2].id, key=key)
    call(reused, LIST_PATH, "post")
    assert reused.status_code == 409
    assert reused.json()["type"] == "https://kodera.io/problems/idempotency-key-reuse"
    assert WorkspaceUserBlock.objects.count() == 1


def test_a_replay_after_an_unblock_does_not_block_again(resolver_world):
    w = resolver_world
    target = w["colleague"][2].id
    key = str(uuid4())
    first = _block(w, "member", target, key=key)
    assert first.status_code == 201
    assert _unblock(w, "member", target).status_code == 204

    replay = _block(w, "member", target, key=key)
    call(replay, LIST_PATH, "post")
    assert (replay.status_code, replay.content) == (201, first.content)
    assert replay["Idempotency-Replayed"] == "true"
    assert not WorkspaceUserBlock.objects.exists()
    assert _list(w, "member").json()["data"] == []
    created = AuditEvent.objects.filter(action="workspace.user_block.created")
    assert created.count() == 1

    # A new key is a new request, so it blocks again.
    again = _block(w, "member", target)
    assert again.status_code == 201
    assert again.json()["id"] != first.json()["id"]


def test_a_missing_idempotency_key_is_refused(resolver_world):
    w = resolver_world
    response = w["client"].post(
        _url(w),
        data=json.dumps({"membershipId": str(w["colleague"][2].id)}),
        content_type="application/json",
        HTTP_AUTHORIZATION=_bearer(w, "member"),
    )
    assert response.status_code == 400
    assert not WorkspaceUserBlock.objects.exists()


def test_pages_are_newest_first_and_survive_an_unblock_between_them(resolver_world):
    w = resolver_world
    order = ["owner", "admin", "billing", "colleague", "muted_target"]
    for who in order:
        assert _block(w, "member", w[who][2].id).status_code == 201
    expected = [str(w[who][2].id) for who in reversed(order)]

    seen, query = [], "?limit=2"
    while True:
        page = _list(w, "member", query)
        call(page, LIST_PATH, "get")
        body = page.json()
        seen += [item["membershipId"] for item in body["data"]]
        assert body["has_more"] is (body["next_cursor"] is not None)
        if not body["has_more"]:
            break
        # The row the cursor was cut at disappears before the next page is read.
        assert _unblock(w, "member", body["data"][-1]["membershipId"]).status_code == 204
        query = f"?limit=2&cursor={body['next_cursor']}"
    assert seen == expected


def test_equal_timestamps_page_by_id(resolver_world, monkeypatch):
    w = resolver_world
    instant = timezone.now()
    # A context of its own: undoing the shared one would also release the frozen token clock.
    with monkeypatch.context() as patch:
        patch.setattr("django.utils.timezone.now", lambda: instant)
        for who in ("owner", "admin", "colleague"):
            WorkspaceUserBlock.objects.create(
                workspace=w["workspace"], blocker=w["member"][2], blocked=w[who][2]
            )
    assert WorkspaceUserBlock.objects.values("created_at").distinct().count() == 1
    first = _list(w, "member", "?limit=2").json()
    rest = _list(w, "member", f"?limit=2&cursor={first['next_cursor']}").json()
    ids = [item["id"] for item in first["data"] + rest["data"]]
    assert ids == sorted(ids, reverse=True) and len(ids) == 3


def test_a_cursor_belongs_to_the_member_it_was_given_to(resolver_world):
    w = resolver_world
    for who in ("owner", "admin"):
        assert _block(w, "member", w[who][2].id).status_code == 201
    cursor = _list(w, "member", "?limit=1").json()["next_cursor"]
    assert _list(w, "colleague", f"?cursor={cursor}").status_code == 400


@pytest.mark.parametrize(
    "query",
    [
        "?limit=0",
        "?limit=201",
        "?limit=x",
        "?cursor=",
        "?cursor=x",
        "?status=all",
        "?limit=1&limit=2",
    ],
)
def test_bad_page_parameters_are_refused(resolver_world, query):
    assert _list(resolver_world, "member", query).status_code == 400


def test_a_departed_member_stays_listed_and_can_be_unblocked(resolver_world):
    w = resolver_world
    target = w["colleague"][2]
    assert _block(w, "member", target.id).status_code == 201
    Membership.objects.filter(pk=target.id).update(state="removed")
    (item,) = _list(w, "member").json()["data"]
    # Their past messages stay in timelines, so clients still need the sender.
    assert item["matrixUserId"] == _mxid(w, "colleague")
    assert _unblock(w, "member", target.id).status_code == 204


def _second_tenant(w, status):
    return Tenant.objects.create(
        organisation=w["org"],
        slug="tnt-" + uuid4().hex[:10],
        name="Second Tenant",
        status=status,
        status_changed_at=timezone.now(),
        pack_code="visio",
        capacity_tier_code="S",
        apps=["messaging"],
    )


@pytest.mark.parametrize(
    "change",
    [
        {"status": "ordered"},
        {"status": "provisioning"},
        {"status": "failed"},
        {"status": "decommissioning"},
        {"status": "deleted"},
        {"apps": ["visio"]},
        {"profile_ref": "espace-shared-v1"},
    ],
    ids=str,
)
def test_matrix_user_id_is_null_without_a_provisioned_homeserver(resolver_world, change):
    w = resolver_world
    Tenant.objects.filter(organisation=w["org"]).update(**change)
    created = _block(w, "member", w["colleague"][2].id)
    call(created, LIST_PATH, "post")
    assert created.status_code == 201
    assert created.json()["matrixUserId"] is None
    listed = _list(w, "member")
    call(listed, LIST_PATH, "get")
    assert [item["matrixUserId"] for item in listed.json()["data"]] == [None]


@pytest.mark.parametrize("status", ["ready", "active", "upgrading", "maintenance", "suspended"])
def test_a_provisioned_homeserver_is_named_in_every_state_it_keeps_its_data(resolver_world, status):
    w = resolver_world
    Tenant.objects.filter(organisation=w["org"]).update(status=status)
    assert matrix_server_name(w["org"].id) == w["domain"]


@pytest.mark.parametrize("kind", ["shared_realm", "default_community"])
def test_shared_and_community_homeservers_require_provisioned_messaging_tenant(
    resolver_world, settings, kind
):
    from apps.tenancy.community import provision_community_tenant

    w = resolver_world
    settings.KODERA_SYNAPSE_SERVER_NAME = "matrix.community.kodera.io"
    if kind == "shared_realm":
        org = w["org"]
        Organisation.objects.filter(pk=org.id).update(shared_realm=True)
        Tenant.objects.filter(organisation=org).update(
            profile_ref="espace-shared-v1", status="provisioning", apps=["messaging"]
        )
    else:
        from apps.orgs.models import SlugReservation

        with transaction.atomic():
            org = Organisation.objects.create(
                slug="community",
                realm="community",
                issuer="https://identity.example.org/realms/community",
                name="Kodera Community",
                is_default_community=True,
                plan_tier="community",
            )
            SlugReservation.objects.create(
                organisation=org,
                slug="community",
                state="permanent",
                protected_at=timezone.now(),
            )
        provision_community_tenant(organisation_id=org.id)
    # Unprovisioned (provisioning) -> must return None rather than synthesizing an MXID.
    assert matrix_server_name(org.id) is None
    # Once provisioned and active -> returns the configured operator homeserver.
    Tenant.objects.filter(organisation=org).update(status="ready")
    assert matrix_server_name(org.id) == "matrix.community.kodera.io"
    # Adding a second provisioned dedicated messaging tenant makes the homeserver ambiguous -> None.
    Tenant.objects.create(
        organisation=org,
        slug="tnt-" + uuid4().hex[:10],
        name="Dedicated Tenant",
        status="ready",
        status_changed_at=timezone.now(),
        pack_code="visio",
        capacity_tier_code="S",
        apps=["messaging"],
    )
    assert matrix_server_name(org.id) is None


def test_matrix_user_id_is_null_while_there_are_several_homeservers(resolver_world):
    w = resolver_world
    second = _second_tenant(w, "active")
    created = _block(w, "member", w["colleague"][2].id)
    call(created, LIST_PATH, "post")
    assert created.status_code == 201
    assert created.json()["matrixUserId"] is None
    assert _list(w, "member").json()["data"][0]["matrixUserId"] is None

    # A tenant with no homeserver yet, or no longer, leaves the other one unambiguous.
    for status in ("ordered", "deleted"):
        Tenant.objects.filter(pk=second.pk).update(status=status)
        (item,) = _list(w, "member").json()["data"]
        assert item["matrixUserId"] == _mxid(w, "colleague")


def _person(org, subject):
    user = User.objects.create(email=f"{uuid4().hex}@private.customer.test")
    Identity.objects.create(
        user=user,
        organisation=org,
        issuer=org.issuer,
        realm=org.realm,
        subject=subject,
        email=user.email,
    )
    return user.id


def test_matrix_user_id_is_never_guessed(resolver_world, monkeypatch):
    w = resolver_world
    org = w["org"]
    plain, one, two, erased, malformed = (
        _person(org, subject)
        for subject in ("Plain-1", "Shared-1", "shared-1", "erased:0", "not:a:localpart")
    )
    people = {plain, one, two, erased, malformed}
    assert matrix_user_ids_by_user(org.id, people) == {plain: f"@plain-1:{w['domain']}"}

    def whole_realm(**_):
        pytest.fail("a page of blocks read every identity in the organisation")

    # The other holder of a shared localpart counts even when nobody asked about them.
    monkeypatch.setattr("apps.workspaces.matrix_senders.realm_subjects", whole_realm)
    assert matrix_user_ids_by_user(org.id, {one}) == {}


def test_a_person_with_several_subjects_needs_exactly_one_usable(resolver_world, monkeypatch):
    w = resolver_world
    one = uuid4()
    subjects = ((one, "old", False), (one, "new", True))
    monkeypatch.setattr(
        "apps.workspaces.matrix_senders.subjects_of_users",
        lambda *, organisation_id, user_ids: subjects,
    )
    monkeypatch.setattr(
        "apps.workspaces.matrix_senders.users_by_lowered_subject",
        lambda *, organisation_id, lowered_subjects: {name: {one} for name in lowered_subjects},
    )
    assert matrix_user_ids_by_user(w["org"].id, {one}) == {one: f"@new:{w['domain']}"}
    subjects = ((one, "old", True), (one, "new", True))
    assert matrix_user_ids_by_user(w["org"].id, {one}) == {}


def test_a_shared_realm_uses_only_the_configured_homeserver(resolver_world, settings, monkeypatch):
    org_id = resolver_world["org"].id
    assert matrix_server_name(org_id) == resolver_world["domain"]
    Tenant.objects.filter(organisation=resolver_world["org"]).update(
        profile_ref="espace-shared-v1", status="ready", apps=["messaging"]
    )
    monkeypatch.setattr(
        "apps.workspaces.matrix_senders.organisation_plan_tier_state",
        lambda *, organisation_id: (True, "freemium_pme", False),
    )
    settings.KODERA_SYNAPSE_SERVER_NAME = ""
    assert matrix_server_name(org_id) is None
    settings.KODERA_SYNAPSE_SERVER_NAME = "chat.example.test"
    assert matrix_server_name(org_id) == "chat.example.test"


@pytest.mark.parametrize("parent", ["blocker", "blocked"])
def test_deleting_either_membership_removes_the_block(resolver_world, parent):
    w = resolver_world
    with transaction.atomic():
        pair = {
            side: _create_member(w["org"], role="org_member", subject=f"{side}-{uuid4().hex[:8]}")[
                2
            ]
            for side in ("blocker", "blocked")
        }
    WorkspaceUserBlock.objects.create(workspace=w["workspace"], **pair)
    pair[parent].delete()
    assert not WorkspaceUserBlock.objects.exists()


def test_deleting_the_workspace_removes_its_blocks(world):
    _, workspace, members, _ = world
    WorkspaceUserBlock.objects.create(workspace=workspace, blocker=members[0], blocked=members[1])
    # Clear fixture rows that hold RESTRICT references on the workspace.
    WorkspaceModerator.objects.filter(workspace=workspace).delete()
    from apps.workspaces.models import WorkspaceQuota

    WorkspaceQuota.objects.filter(workspace=workspace).delete()
    workspace.delete()
    assert not WorkspaceUserBlock.objects.exists()


def _seed_blocks(world):
    _, workspace, members, _ = world
    for blocker, blocked in ((0, 1), (1, 0), (1, 2)):
        WorkspaceUserBlock.objects.create(
            workspace=workspace, blocker=members[blocker], blocked=members[blocked]
        )


def test_account_erasure_purges_blocks_in_both_directions_and_keeps_the_others(world):
    transfer(world)
    _, workspace, members, _ = world
    _seed_blocks(world)
    row = admit(world)
    # From the cutoff on, neither side of a new block may be the person being erased.
    for blocker, blocked in ((0, 3), (3, 0)):
        with pytest.raises(IntegrityError, match="durable account cutoff"), transaction.atomic():
            WorkspaceUserBlock.objects.create(
                workspace=workspace, blocker=members[blocker], blocked=members[blocked]
            )
    result = purge_account_core(row.id)
    assert result["counts"]["user_blocks"] == 2
    (left,) = WorkspaceUserBlock.objects.all()
    assert (left.blocker_id, left.blocked_id) == (members[1].id, members[2].id)
    assert purge_account_core(row.id)["counts"] == result["counts"]


@pytest.mark.parametrize("erased", ["blocker", "blocked"])
def test_a_cutoff_on_either_person_is_not_found(world, monkeypatch, erased):
    org, _, members, tokens = world
    person = {"blocker": members[3], "blocked": members[2]}[erased].user_id
    monkeypatch.setattr(
        blocks, "has_privacy_cutoff", lambda *, organisation_id, user_id: user_id == person
    )
    with pytest.raises(blocks.RefusalError) as refusal:
        blocks.create_block(
            verified=tokens[3],
            organisation_id=org.id,
            target_id=members[2].id,
            request_id=str(uuid4()),
        )
    assert refusal.value.status == 404
    assert not WorkspaceUserBlock.objects.exists()


@pytest.mark.parametrize("race", ["blocker_erased", "blocked_erased", "org_erased", "target_gone"])
def test_a_change_after_the_checks_is_not_found_rather_than_an_error(world, monkeypatch, race):
    transfer(world)
    org, _, members, tokens = world
    blocker, blocked = {"blocker_erased": (0, 3), "blocked_erased": (3, 0)}.get(race, (3, 2))
    # What the service reads before the change commits.
    with transaction.atomic():
        workspace, caller, target = blocks._target_context(
            tokens[blocker], org.id, members[blocked].id
        )
        author = blocks._target(workspace, caller.membership_id)
    if race == "org_erased":
        begin(org)
    elif race == "target_gone":
        target = replace(target, id=uuid4())
    else:
        admit(world)
    monkeypatch.setattr(blocks, "_target_context", lambda *_: (workspace, caller, target))
    monkeypatch.setattr(blocks, "_target", lambda *_: author)
    monkeypatch.setattr(blocks, "has_privacy_cutoff", lambda **_: False)

    with pytest.raises(blocks.RefusalError) as refusal:
        blocks.create_block(
            verified=tokens[blocker],
            organisation_id=org.id,
            target_id=target.id,
            request_id=str(uuid4()),
        )
    assert refusal.value.status == 404
    assert not WorkspaceUserBlock.objects.exists()


def test_organisation_erasure_purges_every_block(world):
    org, workspace, members, _ = world
    _seed_blocks(world)
    row = begin(org)
    with pytest.raises(IntegrityError, match="durable erasure cutoff"), transaction.atomic():
        WorkspaceUserBlock.objects.create(
            workspace=workspace, blocker=members[2], blocked=members[3]
        )
    assert purge_core(row.id)["user_blocks"] == 3
    assert not WorkspaceUserBlock.objects.exists()


@pytest.fixture
def writer(world):
    yield from _role()


def test_the_api_role_can_block_and_unblock_but_never_rewrite_a_block(world, writer):
    org, _, members, tokens = world
    arguments = {"verified": tokens[3], "organisation_id": org.id, "target_id": members[2].id}
    with transaction.atomic(), acting_as(writer):
        _, created = blocks.create_block(**arguments, request_id=str(uuid4()))
        assert created
        page = blocks.list_blocks(verified=tokens[3], organisation_id=org.id, cursor=None, limit=50)
        assert [item["membershipId"] for item in page["data"]] == [str(members[2].id)]
        assert (
            refused("UPDATE workspaces_workspaceuserblock SET updated_at = now()")
            == INSUFFICIENT_PRIVILEGE
        )
        blocks.delete_block(**arguments, request_id=str(uuid4()))
    assert not WorkspaceUserBlock.objects.exists()
