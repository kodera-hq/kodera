"""Permanent deletion, live category inheritance and delegated replacement boundaries."""

import json
from uuid import uuid4

import pytest
from customer_http_fixtures import http_signer as http_signer
from django.db import IntegrityError, transaction
from test_access_tokens import frozen_clock as frozen_clock
from test_h2_3_governance import governed as governed, proposal
from test_workspace_onboarding import call
from workspace_safety.test_moderation import world as world
from workspace_safety.test_moderation_http import http as http

from apps.audit.models import AuditEvent
from apps.workspaces import administration, channel_access, governance, iam
from apps.workspaces.models import (
    Category,
    Channel,
    ResourcePolicy,
    WorkspaceCategoryRoleOverride,
    WorkspaceChannelRoleOverride,
    WorkspaceRole,
)
from apps.workspaces.moderation import RefusalError

pytestmark = pytest.mark.django_db(transaction=True)
ROOT = "/organisations/{organisation_id}/workspace"


@pytest.fixture
def category_world(world):
    org, workspace, members, tokens = world
    policy = ResourcePolicy.objects.create(workspace=workspace, visibility="organisation")
    workspace.default_policy = policy
    workspace.save(update_fields=["default_policy", "updated_at"])
    category = Category.objects.create(workspace=workspace, name="Projects", position=0)
    channels = [
        Channel.objects.create(
            workspace=workspace,
            category=category,
            name=kind.title(),
            kind=kind,
            position=index,
            lifecycle="active",
        )
        for index, kind in enumerate(["text", "audio"])
    ]
    role = WorkspaceRole.objects.create(
        workspace=workspace, organisation_id=org.id, name="Builders", slug="builders", position=1
    )
    return org, workspace, members, tokens, category, channels, role


def owner_args(world):
    return {"verified": world[3][0], "organisation_id": world[0].id, "request_id": str(uuid4())}


@pytest.mark.parametrize("actor", [0, 1])
def test_delete_releases_positions_and_category_and_profile(category_world, http, actor):
    org, workspace, _, _, category, channels, role = category_world
    client, credentials = http
    headers = {"HTTP_AUTHORIZATION": "Bearer " + credentials[actor]}
    base = f"/api/v1/organisations/{org.id}/workspace"
    workspace.default_channel_id = channels[0].id
    workspace.rules_channel_id = channels[0].id
    workspace.save(update_fields=["default_channel_id", "rules_channel_id", "updated_at"])
    WorkspaceChannelRoleOverride.objects.create(workspace=workspace, channel=channels[0], role=role)
    for channel in channels:
        response = client.delete(base + f"/channels/{channel.id}", **headers)
        call(response, ROOT + "/channels/{channel_id}", "delete")
        assert response.status_code == 204, response.content
        assert not response.content
        channel.refresh_from_db()
        assert channel.lifecycle == "deleted" and channel.category_id is None
        assert channel.template_key is None and channel.position == 0
    workspace.refresh_from_db()
    assert workspace.default_channel_id is None and workspace.rules_channel_id is None
    assert not WorkspaceChannelRoleOverride.objects.exists()
    assert AuditEvent.objects.filter(action="workspace.channel_deleted").count() == 2
    assert client.delete(base + f"/categories/{category.id}", **headers).status_code == 204
    # Tombstones also coexist with a live uncategorised position zero.
    Channel.objects.create(workspace=workspace, name="Replacement", kind="text", position=0)
    assert client.delete(base + f"/channels/{channels[0].id}", **headers).status_code == 404


@pytest.mark.parametrize("actor,tag,status", [(2, None, 403), (3, None, 403), (0, '"stale"', 412)])
def test_delete_authority_and_preconditions(category_world, http, actor, tag, status):
    org, _, _, _, _, channels, _ = category_world
    client, credentials = http
    response = client.delete(
        f"/api/v1/organisations/{org.id}/workspace/channels/{channels[0].id}",
        HTTP_AUTHORIZATION="Bearer " + credentials[actor],
        **({"HTTP_IF_MATCH": tag} if tag else {}),
    )
    assert response.status_code == status
    channels[0].refresh_from_db()
    assert channels[0].lifecycle != "deleted"


def test_category_http_inheritance_precedence_and_sync(category_world, http):
    org, workspace, _, _, category, channels, role = category_world
    client, credentials = http
    headers = {"HTTP_AUTHORIZATION": "Bearer " + credentials[0]}
    base = f"/api/v1/organisations/{org.id}/workspace/categories/{category.id}"
    entry = {
        "role_id": str(role.id),
        "allow": ["channel.view"],
        "deny": ["message.post", "media.speak"],
    }
    response = client.put(
        base + "/overrides",
        data=json.dumps({"overrides": [entry]}),
        content_type="application/json",
        **headers,
    )
    call(response, ROOT + "/categories/{category_id}/overrides", "put")
    assert response.status_code == 200, response.content
    assert client.get(base + "/overrides", **headers).json() == {"data": [entry]}
    text, audio = [channel_access.resolve(channel.id) for channel in channels]
    assert text.channel_overrides == ((str(role.id), ("channel.view",), ("message.post",)),)
    assert set(audio.channel_overrides[0][2]) == {"message.post", "media.speak"}
    WorkspaceChannelRoleOverride.objects.create(
        workspace=workspace,
        channel=channels[0],
        role=role,
        allow=["message.post"],
        deny=["channel.view"],
    )
    assert channel_access.resolve(channels[0].id).channel_overrides == (
        (str(role.id), ("message.post",), ("channel.view",)),
    )
    explicit = ResourcePolicy.objects.create(workspace=workspace, visibility="restricted")
    Channel.objects.filter(id=channels[1].id).update(
        policy_mode="explicit", explicit_policy=explicit
    )
    assert not channel_access.resolve(channels[1].id).channel_overrides
    response = client.post(
        base + "/actions/sync-channels",
        data=b"",
        content_type="application/json",
        HTTP_IDEMPOTENCY_KEY=str(uuid4()),
        **headers,
    )
    call(response, ROOT + "/categories/{category_id}/actions/sync-channels", "post")
    assert response.status_code == 200, response.content
    assert response.json()["synced_channels"] == 2
    channels[1].refresh_from_db()
    assert channels[1].policy_mode == "inherit" and channels[1].explicit_policy_id is None
    assert channel_access.resolve(channels[0].id).channel_overrides == text.channel_overrides
    assert channel_access.resolve_all(workspace.id)[channels[0].id][0] == channel_access.resolve(
        channels[0].id
    )
    assert channel_access.resolve_channels(workspace.id, [c.id for c in channels])[
        channels[1].id
    ] == channel_access.resolve(channels[1].id)


def test_category_replacement_and_sync_enforce_existing_and_new_ceilings(category_world):
    org, workspace, members, tokens, category, channels, role = category_world
    manager = iam.create_role(
        **owner_args(category_world),
        data={
            "name": "Managers",
            "slug": "managers",
            "position": 20,
            "permissions": ["manage_roles", "channel.view"],
        },
    )
    iam.assign_roles(
        **owner_args(category_world), membership_id=members[2].id, role_ids=[manager["id"]]
    )
    delegate = {"verified": tokens[2], "organisation_id": org.id, "category_id": category.id}
    entry = {"role_id": str(role.id), "allow": ["message.post"], "deny": []}
    with pytest.raises(RefusalError) as failure:
        governance.category_overrides(**delegate, data=[entry])
    assert failure.value.status == 403
    governance.category_overrides(
        **owner_args(category_world), category_id=category.id, data=[entry]
    )
    for action in [
        lambda: governance.category_overrides(**delegate, data=[]),
        lambda: governance.sync_category_overrides(**delegate),
        lambda: iam.assign_roles(
            verified=tokens[2],
            organisation_id=org.id,
            membership_id=members[3].id,
            role_ids=[str(role.id)],
            request_id=str(uuid4()),
        ),
    ]:
        with pytest.raises(RefusalError) as failure:
            action()
        assert failure.value.status == 403
    governance.category_overrides(**owner_args(category_world), category_id=category.id, data=[])
    WorkspaceChannelRoleOverride.objects.create(
        workspace=workspace, channel=channels[0], role=role, allow=["media.connect"]
    )
    with pytest.raises(RefusalError) as failure:
        governance.sync_category_overrides(**delegate)
    assert failure.value.status == 403
    assert WorkspaceCategoryRoleOverride.objects.count() == 0
    assert WorkspaceChannelRoleOverride.objects.count() == 1


def test_delegate_sync_preserves_explicit_policy_and_skips_deleted_children(category_world):
    org, workspace, members, tokens, category, channels, role = category_world
    manager = iam.create_role(
        **owner_args(category_world),
        data={
            "name": "Managers",
            "slug": "managers",
            "position": 20,
            "permissions": ["manage_roles", "channel.view"],
        },
    )
    iam.assign_roles(
        **owner_args(category_world), membership_id=members[2].id, role_ids=[manager["id"]]
    )
    policy = ResourcePolicy.objects.create(workspace=workspace, visibility="restricted")
    Channel.objects.filter(id=channels[1].id).update(policy_mode="explicit", explicit_policy=policy)
    deleted = Channel.objects.create(
        workspace=workspace,
        category=category,
        name="Deleted",
        kind="text",
        position=0,
        lifecycle="deleted",
    )
    entry = {"role_id": str(role.id), "allow": [], "deny": ["channel.view"]}
    governance.category_overrides(
        **owner_args(category_world), category_id=category.id, data=[entry]
    )
    with pytest.raises(RefusalError) as hidden_refusal:
        governance.sync_category_overrides(
            verified=tokens[2], organisation_id=org.id, category_id=category.id
        )
    assert hidden_refusal.value.status == 403
    from apps.workspaces.models import ResourcePolicyRule

    ResourcePolicyRule.objects.create(policy=policy, kind="allow_member", membership=members[2])
    result = governance.sync_category_overrides(
        verified=tokens[2], organisation_id=org.id, category_id=category.id
    )
    assert result == {"synced_channels": 2, "data": [entry]}
    channels[1].refresh_from_db()
    assert channels[1].policy_mode == "explicit" and channels[1].explicit_policy_id == policy.id
    assert not WorkspaceChannelRoleOverride.objects.filter(channel=deleted).exists()
    assert WorkspaceChannelRoleOverride.objects.filter(
        channel=channels[1], deny=["channel.view"]
    ).exists()


def test_delegate_cannot_write_category_overrides_with_hidden_inheriting_child_and_admin_records_self_grant(
    category_world,
):
    from apps.workspaces.models import ChannelNotice

    org, workspace, members, tokens, category, channels, role = category_world
    manager = iam.create_role(
        **owner_args(category_world),
        data={
            "name": "Managers",
            "slug": "managers-self-grant",
            "position": 20,
            "permissions": ["manage_roles", "channel.view"],
        },
    )
    iam.assign_roles(
        **owner_args(category_world), membership_id=members[2].id, role_ids=[manager["id"]]
    )
    iam.assign_roles(
        **owner_args(category_world), membership_id=members[0].id, role_ids=[str(role.id)]
    )
    restricted_cat_policy = ResourcePolicy.objects.create(
        workspace=workspace, visibility="restricted"
    )
    category.default_policy = restricted_cat_policy
    category.save(update_fields=["default_policy"])
    entry = {"role_id": str(role.id), "allow": ["channel.view"], "deny": []}
    with pytest.raises(RefusalError) as failure:
        governance.category_overrides(
            verified=tokens[2], organisation_id=org.id, category_id=category.id, data=[entry]
        )
    assert failure.value.status == 403
    governance.category_overrides(
        **owner_args(category_world), category_id=category.id, data=[entry]
    )
    assert ChannelNotice.objects.filter(
        channel_id=channels[0].id, membership_id=members[0].id
    ).exists()
    event = (
        AuditEvent.objects.filter(action="workspace.category.overrides_updated")
        .order_by("-occurred_at")
        .first()
    )
    assert event is not None and event.metadata == {"self_grant": True}


def test_migration_0025_reverses_cleanly_with_multiple_deleted_channels(governed):
    from django.db import connection
    from django.db.migrations.executor import MigrationExecutor

    world, _, channels = governed
    leaf_targets = list(MigrationExecutor(connection).loader.graph.leaf_nodes())
    second = Channel.objects.create(
        workspace=world[1], name="Second", kind="text", position=5, lifecycle="active"
    )
    with transaction.atomic():
        write = administration.begin(**owner_args(world))
        administration.delete_channel(write=write, channel_id=channels[0].id, if_match=None)
    with transaction.atomic():
        write = administration.begin(**owner_args(world))
        administration.delete_channel(write=write, channel_id=second.id, if_match=None)
    try:
        MigrationExecutor(connection).migrate([("workspaces", "0024_matrix_v12_room_id_guards")])
        MigrationExecutor(connection).migrate(leaf_targets)
    finally:
        MigrationExecutor(connection).migrate(leaf_targets)


@pytest.mark.parametrize(
    "data", [None, {}, ["invalid"], [{"role_id": "invalid", "allow": [], "deny": []}]]
)
def test_category_invalid_replacement_is_atomic(category_world, data):
    category = category_world[4]
    with pytest.raises(RefusalError):
        governance.category_overrides(
            **owner_args(category_world), category_id=category.id, data=data
        )
    assert not WorkspaceCategoryRoleOverride.objects.exists()


def test_category_guards_scope_disjointness_and_capabilities(category_world):
    org, workspace, _, _, category, _, role = category_world
    from apps.orgs.models import Organisation, SlugReservation
    from apps.workspaces.models import Workspace

    with transaction.atomic():
        foreign_org = Organisation.objects.create(
            slug="foreign",
            realm="foreign",
            name="Foreign",
            issuer="https://identity.example.org/realms/foreign",
            state="prospect",
        )
        foreign = Workspace.objects.create(organisation=foreign_org)
        SlugReservation.objects.create(
            organisation=foreign_org, slug="foreign", namespace="organisation", state="provisional"
        )
    foreign_role = WorkspaceRole.objects.create(
        workspace=foreign, organisation_id=foreign_org.id, name="Foreign", slug="foreign"
    )
    for overrides in [
        dict(role=foreign_role, allow=[], deny=[]),
        dict(role=role, allow=["channel.view"], deny=["channel.view"]),
        dict(role=role, allow=["manage_roles"], deny=[]),
    ]:
        with pytest.raises(IntegrityError), transaction.atomic():
            WorkspaceCategoryRoleOverride.objects.create(
                workspace=workspace, category=category, **overrides
            )
    entry = {"role_id": str(role.id), "allow": ["channel.view"], "deny": []}
    for invalid in [
        [entry, entry],
        [{**entry, "deny": ["channel.view"]}],
        [{**entry, "allow": ["manage_roles"]}],
    ]:
        with pytest.raises(RefusalError):
            governance.category_overrides(
                **owner_args(category_world), category_id=category.id, data=invalid
            )
    assert not WorkspaceCategoryRoleOverride.objects.exists()


def test_live_category_decisions_match_document_sql_and_workspace_reads(category_world):
    from django.db import connection

    from apps.docs.models import Document
    from apps.identity.models import Identity
    from apps.workspaces.administration import read_caller
    from apps.workspaces.models import WorkspaceMemberRole
    from apps.workspaces.structure import _visible_structure

    org, workspace, members, tokens, category, channels, role = category_world
    WorkspaceMemberRole.objects.create(workspace=workspace, membership=members[3], role=role)
    document = Document.objects.create(
        workspace=workspace,
        channel=channels[0],
        creator=members[0],
        title="Project brief",
        visibility="workspace",
    )
    identity = Identity.objects.get(user=members[3].user)

    def document_role():
        with connection.cursor() as cursor:
            cursor.execute(
                "SELECT docs_document_role(%s,%s,%s,%s,%s,%s)",
                [
                    document.id,
                    org.id,
                    members[3].id,
                    identity.id,
                    identity.issuer,
                    identity.subject,
                ],
            )
            return cursor.fetchone()[0]

    assert document_role() == "editor"
    entry = {"role_id": str(role.id), "allow": [], "deny": ["channel.view"]}
    governance.category_overrides(
        **owner_args(category_world), category_id=category.id, data=[entry]
    )
    assert document_role() is None
    with transaction.atomic():
        caller = read_caller(tokens[3], org.id)
        shown, loose = _visible_structure(
            caller,
            workspace.id,
            org.id,
            workspace.default_policy_id,
            arrivals_id=None,
            invites_paused=workspace.invites_paused,
            lane="customer",
        )
    assert not loose and not any(item.channels for item in shown)
    WorkspaceChannelRoleOverride.objects.create(
        workspace=workspace, channel=channels[0], role=role, allow=["channel.view"]
    )
    assert document_role() == "editor"
    # Live replacement changes inheritance without requiring a sync.
    governance.category_overrides(
        **owner_args(category_world),
        category_id=category.id,
        data=[{**entry, "deny": ["message.post"]}],
    )
    assert document_role() == "viewer"
    batch = channel_access.resolve_all(workspace.id)
    assert (
        batch[channels[0].id][0].channel_overrides
        == channel_access.resolve(channels[0].id).channel_overrides
    )


def test_partner_agreement_refuses_delete_without_any_effect(governed):
    world, _, channels = governed
    proposal(governed)
    before = channels[0].version
    with pytest.raises(administration.StructureConflictError), transaction.atomic():
        write = administration.begin(**owner_args(world))
        administration.delete_channel(write=write, channel_id=channels[0].id, if_match=None)
    channels[0].refresh_from_db()
    assert channels[0].lifecycle == "active" and channels[0].version == before
    assert not AuditEvent.objects.filter(action="workspace.channel_deleted").exists()


def test_delete_revokes_live_single_channel_guests(governed):
    from datetime import timedelta

    from django.utils import timezone

    from apps.identity.models import Identity, User
    from apps.workspaces import bridges
    from apps.workspaces.models import SingleChannelGuestGrant

    world, _, channels = governed
    org = world[0]
    user = User.objects.create(email="guest@example.org")
    identity = Identity.objects.create(
        user=user,
        organisation=org,
        issuer=org.issuer,
        realm=org.realm,
        subject="guest",
        email=user.email,
    )
    grant = bridges.grant_guest(
        **owner_args(world),
        body={
            "guestIdentityId": str(identity.id),
            "matrixUserId": "@guest:local.example.org",
            "channelId": str(channels[0].id),
            "matrixRoomId": "!guest:local.example.org",
            "expiresAt": (timezone.now() + timedelta(hours=1)).isoformat(),
            "allowCalls": False,
        },
    )
    with transaction.atomic():
        write = administration.begin(**owner_args(world))
        administration.delete_channel(write=write, channel_id=channels[0].id, if_match=None)
    assert SingleChannelGuestGrant.objects.get(id=grant["id"]).revoked_at is not None


def test_least_privilege_writer_can_replace_sync_and_delete(category_world):
    from django.db import connection
    from test_intake_writer_role import acting_as

    from core.db.api_writer_role import grant_statements

    org, workspace, _, _, category, channels, role = category_world
    writer_role = "category_writer_" + uuid4().hex[:12]
    with connection.cursor() as cursor:
        cursor.execute(f'CREATE ROLE "{writer_role}" NOLOGIN NOINHERIT')
        for statement in grant_statements(writer_role):
            cursor.execute(statement)
    try:
        with acting_as(writer_role):
            entry = {"role_id": str(role.id), "allow": ["channel.view"], "deny": []}
            assert governance.category_overrides(
                **owner_args(category_world), category_id=category.id, data=[entry]
            ) == {"data": [entry]}
            assert (
                governance.sync_category_overrides(
                    **owner_args(category_world), category_id=category.id
                )["synced_channels"]
                == 2
            )
            with connection.cursor() as cursor:
                cursor.execute(
                    "SELECT count(*) FROM workspaces_effectivechannelroleoverride WHERE workspace_id=%s",
                    [workspace.id],
                )
                assert cursor.fetchone()[0] == 2
            with transaction.atomic():
                write = administration.begin(**owner_args(category_world))
                administration.delete_channel(write=write, channel_id=channels[0].id, if_match=None)
    finally:
        with connection.cursor() as cursor:
            cursor.execute("RESET ROLE")
            cursor.execute(f'DROP OWNED BY "{writer_role}"')
            cursor.execute(f'DROP ROLE "{writer_role}"')


def test_category_inventory_retains_unknown_objects_and_refuses_missing_cutoff():
    from workspace_safety.iam_schema_inventory import (
        CATEGORY_OVERRIDE_REQUIRED,
        CATEGORY_OVERRIDE_TABLE,
        without_category_overrides,
    )

    unknown = ("trigger", "workspaces_workspace", "unrelated_guard")
    objects = {key: ("known",) for key in CATEGORY_OVERRIDE_REQUIRED}
    objects[unknown] = ("untouched",)
    assert without_category_overrides(objects) == {unknown: ("untouched",)}
    del objects[("trigger", CATEGORY_OVERRIDE_TABLE, "aa_privacy_cutoff")]
    with pytest.raises(AssertionError, match="category override inventory is incomplete"):
        without_category_overrides(objects)
