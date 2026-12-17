# ruff: noqa: S101
"""Per-channel `can_invite` and workspace caller capabilities on `GET /workspace` (Core 0.76.0).

Verifies that:
1. Every capability exposed on `GET /api/v1/organisations/{organisation_id}/workspace`
   (`WorkspaceChannel.can_invite`, `Workspace.can_invite`, `Workspace.can_create_channel`,
   `Workspace.can_manage_workspace`) is derived from the single authoritative helper module
   (`apps/workspaces/capabilities.py`) shared with `createWorkspaceInviteLink`, `createChannel`,
   and workspace administration, so UI visibility and server authorization never diverge.
2. All capabilities fail closed (`false`) when restricted, inactive, archived, paused, or
   unauthorized across every role (`org_owner`, `org_admin`, `org_member`, `org_billing`,
   moderators, guests, partner orgs) and channel type (public, private, confidential, archived,
   audio, partner-bridged).
3. `GET /workspace` incurs zero N+1 database queries as channel count scales.
"""

from __future__ import annotations

import json
from datetime import timedelta
from uuid import uuid4

import pytest
from customer_http_fixtures import configure, http_signer as http_signer, token, trust_entry
from django.db import connection, transaction
from django.test import Client
from django.test.utils import CaptureQueriesContext
from django.utils import timezone
from test_access_tokens import frozen_clock as frozen_clock
from test_workspace_onboarding import call

from apps.identity.models import Identity, User
from apps.orgs.actor_selectors import TenantCaller
from apps.orgs.models import Membership, Organisation, SlugReservation
from apps.tenancy.models import Tenant
from apps.workspaces.capabilities import (
    can_create_channel,
    can_invite_to_channel,
    can_invite_to_workspace,
    can_manage_workspace,
)
from apps.workspaces.models import (
    Category,
    Channel,
    PartnerChannelAgreement,
    ResourcePolicy,
    ResourcePolicyRule,
    SingleChannelGuestGrant,
    Workspace,
    WorkspaceMemberRestriction,
    WorkspaceMemberRole,
    WorkspaceModerator,
    WorkspaceRole,
)

pytestmark = pytest.mark.django_db(transaction=True)

WORKSPACE_CONTRACT_PATH = "/organisations/{organisation_id}/workspace"


def _create_member(
    org: Organisation,
    *,
    role: str,
    subject: str,
    state: str = "active",
) -> tuple[User, Identity, Membership]:
    user = User.objects.create(
        email=f"{subject.lower()}@cap.customer.test",
        display_name=f"Member {subject}",
    )
    identity = Identity.objects.create(
        user=user,
        organisation=org,
        issuer=org.issuer,
        realm=org.realm,
        subject=subject,
        email=user.email,
        enabled=True,
    )
    membership = Membership.objects.create(
        user=user,
        organisation=org,
        role=role,
        state=state,
        accepted_at=timezone.now() if state in {"active", "suspended"} else None,
    )
    return user, identity, membership


def _all_channels(body: dict) -> dict[str, dict]:
    items = list(body["uncategorised_channels"])
    for category in body["categories"]:
        items.extend(category["channels"])
    return {item["id"]: item for item in items}


def _get_workspace(client: Client, org_id, bearer: str, *, if_none_match: str | None = None):
    headers: dict[str, str] = {"Authorization": f"Bearer {bearer}"}
    if if_none_match is not None:
        headers["If-None-Match"] = if_none_match
    return client.get(f"/api/v1/organisations/{org_id}/workspace", headers=headers)


def _create_invite_link(client: Client, org_id, bearer: str, *, channel_id=None):
    payload: dict[str, object] = {
        "expiresAt": (timezone.now() + timedelta(hours=1)).isoformat(),
        "maxUses": 5,
    }
    if channel_id is not None:
        payload["channelId"] = str(channel_id)
    return client.post(
        f"/api/v1/organisations/{org_id}/workspace/invite-links",
        data=json.dumps(payload),
        content_type="application/json",
        HTTP_AUTHORIZATION=f"Bearer {bearer}",
        HTTP_IDEMPOTENCY_KEY=f"cap-invite-{uuid4().hex}",
    )


def _create_channel(client: Client, org_id, bearer: str, *, name: str):
    return client.post(
        f"/api/v1/organisations/{org_id}/workspace/channels",
        data=json.dumps({"category_id": None, "name": name, "kind": "text"}),
        content_type="application/json",
        HTTP_AUTHORIZATION=f"Bearer {bearer}",
        HTTP_IDEMPOTENCY_KEY=f"cap-chan-{uuid4().hex}",
    )


@pytest.fixture
def cap_world(http_signer, frozen_clock, settings):
    with transaction.atomic():
        org_slug = "cap-" + uuid4().hex[:10]
        tenant_slug = "capt-" + uuid4().hex[:10]
        org = Organisation.objects.create(
            slug=org_slug,
            realm=org_slug,
            name="Capabilities Org",
            issuer=f"https://identity.example.org/realms/{org_slug}",
            state="active",
        )
        SlugReservation.objects.create(
            organisation=org,
            slug=org_slug,
            namespace="organisation",
            state="permanent",
            protected_at=timezone.now(),
        )
        Tenant.objects.create(
            organisation=org,
            slug=tenant_slug,
            name="Capabilities Tenant",
            status="active",
            status_changed_at=timezone.now(),
            pack_code="visio",
            capacity_tier_code="S",
            apps=["messaging"],
        )

        workspace = Workspace.objects.create(
            organisation=org,
            allow_member_channel_creation=False,
            allow_member_invites=True,
            invites_paused=False,
        )
        default_policy = ResourcePolicy.objects.create(
            workspace=workspace,
            visibility=ResourcePolicy.Visibility.ORGANISATION,
        )
        workspace.default_policy = default_policy
        workspace.save(update_fields=["default_policy"])

        owner = _create_member(org, role="org_owner", subject=f"Owner-{uuid4().hex[:8]}")
        admin = _create_member(org, role="org_admin", subject=f"Admin-{uuid4().hex[:8]}")
        member = _create_member(org, role="org_member", subject=f"Member-{uuid4().hex[:8]}")
        moderator = _create_member(org, role="org_member", subject=f"Mod-{uuid4().hex[:8]}")
        billing = _create_member(org, role="org_billing", subject=f"Billing-{uuid4().hex[:8]}")
        banned = _create_member(org, role="org_member", subject=f"Banned-{uuid4().hex[:8]}")
        kicked = _create_member(org, role="org_member", subject=f"Kicked-{uuid4().hex[:8]}")
        banned_admin = _create_member(
            org, role="org_admin", subject=f"BannedAdmin-{uuid4().hex[:8]}"
        )
        kicked_admin = _create_member(
            org, role="org_admin", subject=f"KickedAdmin-{uuid4().hex[:8]}"
        )

        WorkspaceModerator.objects.create(workspace=workspace, membership=moderator[2])
        custom_role = WorkspaceRole.objects.create(
            workspace=workspace,
            organisation_id=org.id,
            name="Leads",
            slug="leads",
            position=10,
            permissions=["channel.view", "message.post", "manage_roles"],
        )
        WorkspaceMemberRole.objects.create(
            workspace=workspace, membership=moderator[2], role=custom_role
        )
        WorkspaceMemberRestriction.objects.create(
            workspace=workspace, membership=banned[2], banned=True
        )
        WorkspaceMemberRestriction.objects.create(
            workspace=workspace, membership=kicked[2], kicked=True
        )
        WorkspaceMemberRestriction.objects.create(
            workspace=workspace, membership=banned_admin[2], banned=True
        )
        WorkspaceMemberRestriction.objects.create(
            workspace=workspace, membership=kicked_admin[2], kicked=True
        )

        general_cat = Category.objects.create(
            workspace=workspace, name="General", template_key="general", position=0
        )

        # Public text + audio channels (organisation visibility).
        public_text = Channel.objects.create(
            workspace=workspace,
            category=general_cat,
            name="general",
            kind=Channel.Kind.TEXT,
            lifecycle=Channel.Lifecycle.ACTIVE,
            policy_mode=Channel.PolicyMode.INHERIT,
            position=0,
        )
        public_audio = Channel.objects.create(
            workspace=workspace,
            category=general_cat,
            name="lounge",
            kind=Channel.Kind.AUDIO,
            lifecycle=Channel.Lifecycle.ACTIVE,
            policy_mode=Channel.PolicyMode.INHERIT,
            position=1,
        )

        # Private channel visible to owner + admin + member.
        private_visible_policy = ResourcePolicy.objects.create(
            workspace=workspace, visibility=ResourcePolicy.Visibility.RESTRICTED
        )
        for person in (owner, admin, member):
            ResourcePolicyRule.objects.create(
                policy=private_visible_policy,
                kind=ResourcePolicyRule.Kind.ALLOW_MEMBER,
                membership=person[2],
            )
        private_visible = Channel.objects.create(
            workspace=workspace,
            category=general_cat,
            name="private-shared",
            kind=Channel.Kind.TEXT,
            lifecycle=Channel.Lifecycle.ACTIVE,
            policy_mode=Channel.PolicyMode.EXPLICIT,
            explicit_policy=private_visible_policy,
            position=2,
        )

        # Private channel visible ONLY to owner (hidden from admin & member).
        private_owner_policy = ResourcePolicy.objects.create(
            workspace=workspace, visibility=ResourcePolicy.Visibility.RESTRICTED
        )
        ResourcePolicyRule.objects.create(
            policy=private_owner_policy,
            kind=ResourcePolicyRule.Kind.ALLOW_MEMBER,
            membership=owner[2],
        )
        private_owner_only = Channel.objects.create(
            workspace=workspace,
            category=None,
            name="owner-vault",
            kind=Channel.Kind.TEXT,
            lifecycle=Channel.Lifecycle.ACTIVE,
            policy_mode=Channel.PolicyMode.EXPLICIT,
            explicit_policy=private_owner_policy,
            position=0,
        )

        # Confidential active channel.
        confidential_active = Channel.objects.create(
            workspace=workspace,
            category=None,
            name="sec-confidential",
            kind=Channel.Kind.TEXT,
            lifecycle=Channel.Lifecycle.ACTIVE,
            policy_mode=Channel.PolicyMode.INHERIT,
            is_confidential=True,
            position=1,
        )

        # Archived channels (public text, audio, confidential).
        archived_text = Channel.objects.create(
            workspace=workspace,
            category=None,
            name="old-text",
            kind=Channel.Kind.TEXT,
            lifecycle=Channel.Lifecycle.ARCHIVED,
            policy_mode=Channel.PolicyMode.INHERIT,
            position=2,
        )
        archived_confidential = Channel.objects.create(
            workspace=workspace,
            category=None,
            name="old-confidential",
            kind=Channel.Kind.TEXT,
            lifecycle=Channel.Lifecycle.ARCHIVED,
            policy_mode=Channel.PolicyMode.INHERIT,
            is_confidential=True,
            position=3,
        )

        # Partner organisation + active PartnerChannelAgreement + single-channel guest.
        partner_slug = "partner-" + uuid4().hex[:8]
        partner_org = Organisation.objects.create(
            slug=partner_slug,
            realm=partner_slug,
            name="Partner Org",
            issuer=f"https://identity.example.org/realms/{partner_slug}",
            state="active",
        )
        SlugReservation.objects.create(
            organisation=partner_org,
            slug=partner_slug,
            namespace="organisation",
            state="permanent",
            protected_at=timezone.now(),
        )
        partner_ws = Workspace.objects.create(organisation=partner_org)
        partner_policy = ResourcePolicy.objects.create(
            workspace=partner_ws, visibility=ResourcePolicy.Visibility.ORGANISATION
        )
        partner_ws.default_policy = partner_policy
        partner_ws.save(update_fields=["default_policy"])
        partner_owner = _create_member(
            partner_org, role="org_owner", subject=f"PartnerOwner-{uuid4().hex[:8]}"
        )
        local_partner_channel = Channel.objects.create(
            workspace=workspace,
            category=None,
            name="partner-bridge",
            kind=Channel.Kind.TEXT,
            lifecycle=Channel.Lifecycle.ACTIVE,
            policy_mode=Channel.PolicyMode.INHERIT,
            position=4,
        )
        remote_partner_channel = Channel.objects.create(
            workspace=partner_ws,
            category=None,
            name="partner-bridge-remote",
            kind=Channel.Kind.TEXT,
            lifecycle=Channel.Lifecycle.ACTIVE,
            policy_mode=Channel.PolicyMode.INHERIT,
            position=0,
        )
        agreement = PartnerChannelAgreement.objects.create(
            organisation=org,
            partner_organisation=partner_org,
            channel=local_partner_channel,
            partner_channel=remote_partner_channel,
            matrix_room_id=f"!partner{uuid4().hex[:10]}:{tenant_slug}.kodera.io",
            local_homeserver=f"{tenant_slug}.kodera.io",
            partner_homeserver=f"{partner_slug}.kodera.io",
            state="proposed",
        )
        agreement.state = "active"
        agreement.revision = 2
        agreement.save(update_fields=["state", "revision", "updated_at"])

        # Pure single-channel guest (enabled identity, NO organisation membership).
        guest_subject = f"guest-{uuid4().hex[:8]}"
        guest_user = User.objects.create(
            email=f"{guest_subject}@guest.customer.test",
            display_name="Single Channel Guest",
        )
        guest_identity = Identity.objects.create(
            user=guest_user,
            organisation=org,
            issuer=org.issuer,
            realm=org.realm,
            subject=guest_subject,
            email=guest_user.email,
            enabled=True,
        )
        SingleChannelGuestGrant.objects.create(
            organisation=org,
            guest_identity=guest_identity,
            single_channel=public_text,
            matrix_user_id=f"@{guest_subject}:{tenant_slug}.kodera.io",
            matrix_room_id=f"!guest{uuid4().hex[:10]}:{tenant_slug}.kodera.io",
            expires_at=timezone.now() + timedelta(days=7),
        )

    configure(
        settings,
        [
            trust_entry(http_signer, org.issuer),
            trust_entry(http_signer, partner_org.issuer),
        ],
    )
    settings.KODERA_CONSOLE_CLIENT_ID = "synthetic-console"

    def bearer_for(issuer: str, subject: str) -> str:
        return token(
            http_signer,
            issuer,
            subject=subject,
            azp="synthetic-console",
            email_verified=True,
        )

    return {
        "client": Client(HTTP_HOST="127.0.0.1"),
        "org": org,
        "workspace": workspace,
        "general_cat": general_cat,
        "owner": owner,
        "admin": admin,
        "member": member,
        "moderator": moderator,
        "billing": billing,
        "banned": banned,
        "kicked": kicked,
        "banned_admin": banned_admin,
        "kicked_admin": kicked_admin,
        "guest_identity": guest_identity,
        "partner_org": partner_org,
        "partner_owner": partner_owner,
        "public_text": public_text,
        "public_audio": public_audio,
        "private_visible": private_visible,
        "private_owner_only": private_owner_only,
        "confidential_active": confidential_active,
        "archived_text": archived_text,
        "archived_confidential": archived_confidential,
        "partner_channel": local_partner_channel,
        "bearer_for": bearer_for,
    }


def test_pure_capability_evaluators_fail_closed():
    def make_caller(role: str, state: str = "active") -> TenantCaller:
        return TenantCaller(
            organisation_id=uuid4(),
            organisation_state=state,
            issuer="https://identity.example.org/realms/demo",
            authority_revision=1,
            identity_id=uuid4(),
            membership_id=uuid4(),
            role=role,
        )

    for role in ("org_owner", "org_admin"):
        active = make_caller(role, "active")
        assert can_manage_workspace(caller=active) is True
        assert can_manage_workspace(caller=active, lane="staff") is False
        assert can_manage_workspace(caller=active, direct_tenant_access=False) is False
        assert can_create_channel(caller=active, allow_member_channel_creation=False) is True
        assert (
            can_create_channel(caller=active, allow_member_channel_creation=True, lane="staff")
            is False
        )
        assert (
            can_create_channel(
                caller=active, allow_member_channel_creation=True, direct_tenant_access=False
            )
            is False
        )
        assert can_invite_to_workspace(caller=active, invites_paused=False) is True
        assert can_invite_to_workspace(caller=active, invites_paused=True) is False
        assert can_invite_to_workspace(caller=active, invites_paused=False, lane="staff") is False
        assert (
            can_invite_to_channel(
                caller=active,
                invites_paused=False,
                channel_lifecycle="active",
                caller_can_view_channel=True,
            )
            is True
        )
        assert (
            can_invite_to_channel(
                caller=active,
                invites_paused=False,
                channel_lifecycle="active",
                caller_can_view_channel=True,
                lane="staff",
            )
            is False
        )
        assert (
            can_invite_to_channel(
                caller=active,
                invites_paused=False,
                channel_lifecycle="provisioning",
                caller_can_view_channel=True,
            )
            is True
        )
        for bad_lifecycle in ("archived", "deletion_pending", "deleted", "unknown"):
            assert (
                can_invite_to_channel(
                    caller=active,
                    invites_paused=False,
                    channel_lifecycle=bad_lifecycle,
                    caller_can_view_channel=True,
                )
                is False
            )
        assert (
            can_invite_to_channel(
                caller=active,
                invites_paused=False,
                channel_lifecycle="active",
                caller_can_view_channel=False,
            )
            is False
        )
        suspended = make_caller(role, "suspended")
        assert can_manage_workspace(caller=suspended) is False
        assert can_create_channel(caller=suspended, allow_member_channel_creation=True) is False
        assert can_invite_to_workspace(caller=suspended, invites_paused=False) is False
        assert (
            can_invite_to_channel(
                caller=suspended,
                invites_paused=False,
                channel_lifecycle="active",
                caller_can_view_channel=True,
            )
            is False
        )

    member = make_caller("org_member", "active")
    assert can_manage_workspace(caller=member) is False
    assert can_create_channel(caller=member, allow_member_channel_creation=False) is False
    assert can_create_channel(caller=member, allow_member_channel_creation=True) is True
    assert (
        can_create_channel(caller=member, allow_member_channel_creation=True, lane="staff") is False
    )
    assert (
        can_create_channel(
            caller=member, allow_member_channel_creation=True, direct_tenant_access=False
        )
        is False
    )
    assert can_invite_to_workspace(caller=member, invites_paused=False) is False
    assert (
        can_invite_to_channel(
            caller=member,
            invites_paused=False,
            channel_lifecycle="active",
            caller_can_view_channel=True,
        )
        is False
    )

    billing = make_caller("org_billing", "active")
    assert can_manage_workspace(caller=billing) is False
    assert can_create_channel(caller=billing, allow_member_channel_creation=True) is False
    assert can_invite_to_workspace(caller=billing, invites_paused=False) is False
    assert (
        can_invite_to_channel(
            caller=billing,
            invites_paused=False,
            channel_lifecycle="active",
            caller_can_view_channel=True,
        )
        is False
    )


@pytest.mark.parametrize(
    ("actor_key", "expected_manage", "expected_create", "expected_ws_invite"),
    [
        ("owner", True, True, True),
        ("admin", True, True, True),
        ("member", False, False, False),
        ("moderator", False, False, False),
        ("billing", False, False, False),
    ],
)
def test_workspace_and_channel_capabilities_match_live_http_endpoints(
    cap_world, actor_key, expected_manage, expected_create, expected_ws_invite
):
    client = cap_world["client"]
    org = cap_world["org"]
    _, identity, _ = cap_world[actor_key]
    bearer = cap_world["bearer_for"](org.issuer, identity.subject)

    response = _get_workspace(client, org.id, bearer)
    assert response.status_code == 200
    call(response, WORKSPACE_CONTRACT_PATH, "get")
    body = response.json()

    assert body["can_manage_workspace"] is expected_manage
    assert body["can_create_channel"] is expected_create
    assert body["can_invite"] is expected_ws_invite

    # Verify workspace-level invite creation matches `Workspace.can_invite`.
    ws_invite_resp = _create_invite_link(client, org.id, bearer)
    assert ws_invite_resp.status_code == (201 if expected_ws_invite else 403)

    # Verify channel creation matches `Workspace.can_create_channel`.
    create_ch_resp = _create_channel(client, org.id, bearer, name=f"chan-{actor_key}")
    assert create_ch_resp.status_code == (201 if expected_create else 403)

    channels = _all_channels(body)

    # Active visible channels match `createWorkspaceInviteLink` 201 vs 403.
    for key in ("public_text", "public_audio", "confidential_active", "partner_channel"):
        ch = cap_world[key]
        cid = str(ch.id)
        assert cid in channels
        assert channels[cid]["can_invite"] is expected_ws_invite
        invite_resp = _create_invite_link(client, org.id, bearer, channel_id=ch.id)
        assert invite_resp.status_code == (201 if expected_ws_invite else 403)

    # Archived channels (ordinary & confidential) always emit `can_invite: false`
    # and fail closed on `createWorkspaceInviteLink` (404 for admins, 403 for non-admins).
    for key in ("archived_text", "archived_confidential"):
        ch = cap_world[key]
        cid = str(ch.id)
        assert cid in channels
        assert channels[cid]["lifecycle"] == "archived"
        assert channels[cid]["can_invite"] is False
        invite_resp = _create_invite_link(client, org.id, bearer, channel_id=ch.id)
        assert invite_resp.status_code == (404 if expected_ws_invite else 403)

    # Private channel visible to owner, admin, member (hidden from moderator, billing).
    priv_vis_id = str(cap_world["private_visible"].id)
    if actor_key in {"owner", "admin", "member"}:
        assert priv_vis_id in channels
        assert channels[priv_vis_id]["can_invite"] is expected_ws_invite
        invite_resp = _create_invite_link(
            client, org.id, bearer, channel_id=cap_world["private_visible"].id
        )
        assert invite_resp.status_code == (201 if expected_ws_invite else 403)
    else:
        assert priv_vis_id not in channels
        invite_resp = _create_invite_link(
            client, org.id, bearer, channel_id=cap_world["private_visible"].id
        )
        assert invite_resp.status_code == 403

    # Private channel visible ONLY to owner: absent for admin (404 on invite link).
    priv_owner_id = str(cap_world["private_owner_only"].id)
    if actor_key == "owner":
        assert priv_owner_id in channels
        assert channels[priv_owner_id]["can_invite"] is True
        assert (
            _create_invite_link(
                client, org.id, bearer, channel_id=cap_world["private_owner_only"].id
            ).status_code
            == 201
        )
    else:
        assert priv_owner_id not in channels
        expected_refusal = 404 if actor_key == "admin" else 403
        assert (
            _create_invite_link(
                client, org.id, bearer, channel_id=cap_world["private_owner_only"].id
            ).status_code
            == expected_refusal
        )


def test_allow_member_channel_creation_flips_only_org_member_and_never_billing_or_invite(cap_world):
    client = cap_world["client"]
    org = cap_world["org"]
    ws = cap_world["workspace"]
    Workspace.objects.filter(pk=ws.pk).update(allow_member_channel_creation=True)

    member_bearer = cap_world["bearer_for"](org.issuer, cap_world["member"][1].subject)
    member_resp = _get_workspace(client, org.id, member_bearer)
    assert member_resp.status_code == 200
    member_body = member_resp.json()
    assert member_body["can_create_channel"] is True
    assert member_body["can_manage_workspace"] is False
    assert member_body["can_invite"] is False
    assert all(ch["can_invite"] is False for ch in _all_channels(member_body).values())
    assert _create_channel(client, org.id, member_bearer, name="member-created").status_code == 201
    assert (
        _create_invite_link(
            client, org.id, member_bearer, channel_id=cap_world["public_text"].id
        ).status_code
        == 403
    )

    billing_bearer = cap_world["bearer_for"](org.issuer, cap_world["billing"][1].subject)
    billing_resp = _get_workspace(client, org.id, billing_bearer)
    assert billing_resp.status_code == 200
    billing_body = billing_resp.json()
    assert billing_body["can_create_channel"] is False
    assert billing_body["can_manage_workspace"] is False
    assert billing_body["can_invite"] is False
    assert _create_channel(client, org.id, billing_bearer, name="billing-denied").status_code == 403


def test_invites_paused_forces_all_can_invite_false_and_invalidates_etag(cap_world):
    client = cap_world["client"]
    org = cap_world["org"]
    ws = cap_world["workspace"]
    owner_bearer = cap_world["bearer_for"](org.issuer, cap_world["owner"][1].subject)

    before = _get_workspace(client, org.id, owner_bearer)
    assert before.status_code == 200
    before_etag = before.headers["ETag"]
    assert before.json()["can_invite"] is True
    assert _all_channels(before.json())[str(cap_world["public_text"].id)]["can_invite"] is True

    Workspace.objects.filter(pk=ws.pk).update(invites_paused=True)

    after = _get_workspace(client, org.id, owner_bearer, if_none_match=before_etag)
    assert after.status_code == 200, "pausing invites must invalidate ETag and never return 304"
    assert after.headers["ETag"] != before_etag
    body = after.json()
    assert body["can_invite"] is False
    assert body["can_create_channel"] is True
    assert body["can_manage_workspace"] is True
    assert all(ch["can_invite"] is False for ch in _all_channels(body).values())
    assert (
        _create_invite_link(
            client, org.id, owner_bearer, channel_id=cap_world["public_text"].id
        ).status_code
        == 403
    )


def test_suspended_organisation_forces_all_capabilities_false(cap_world):
    client = cap_world["client"]
    org = cap_world["org"]
    Organisation.objects.filter(pk=org.pk).update(state="suspended")

    owner_bearer = cap_world["bearer_for"](org.issuer, cap_world["owner"][1].subject)
    response = _get_workspace(client, org.id, owner_bearer)
    assert response.status_code == 200
    body = response.json()
    assert body["can_invite"] is False
    assert body["can_create_channel"] is False
    assert body["can_manage_workspace"] is False
    assert all(ch["can_invite"] is False for ch in _all_channels(body).values())
    assert (
        _create_invite_link(
            client, org.id, owner_bearer, channel_id=cap_world["public_text"].id
        ).status_code
        == 403
    )
    assert _create_channel(client, org.id, owner_bearer, name="suspended-denied").status_code == 403


def test_restricted_members_and_admins_guest_and_partner_callers_fail_closed(cap_world):
    client = cap_world["client"]
    org = cap_world["org"]

    for restricted_key in ("banned", "kicked", "banned_admin", "kicked_admin"):
        bearer = cap_world["bearer_for"](org.issuer, cap_world[restricted_key][1].subject)
        assert _get_workspace(client, org.id, bearer).status_code == 404
        assert _create_invite_link(client, org.id, bearer).status_code == 403
        assert (
            _create_channel(client, org.id, bearer, name=f"denied-{restricted_key}").status_code
            == 403
        )

    guest_bearer = cap_world["bearer_for"](org.issuer, cap_world["guest_identity"].subject)
    assert _get_workspace(client, org.id, guest_bearer).status_code == 404
    assert _create_invite_link(client, org.id, guest_bearer).status_code == 404
    assert _create_channel(client, org.id, guest_bearer, name="denied-guest").status_code == 404

    partner_bearer = cap_world["bearer_for"](
        cap_world["partner_org"].issuer, cap_world["partner_owner"][1].subject
    )
    assert _get_workspace(client, org.id, partner_bearer).status_code == 404
    assert _create_invite_link(client, org.id, partner_bearer).status_code == 404
    assert _create_channel(client, org.id, partner_bearer, name="denied-partner").status_code == 404


def test_community_staff_and_cross_realm_capabilities_match_live_http_endpoints(
    http_signer, frozen_clock, settings
):
    """Verify canonical community `GET /workspace` capabilities align 1:1 with live HTTP outcomes
    for staff-lane tokens, cross-realm customer tokens, and direct community-realm tokens."""
    from apps.orgs.community import bootstrap_community_workspace

    community_issuer = "https://identity.example.org/realms/community"
    home_slug = "home-" + uuid4().hex[:10]
    home_issuer = f"https://identity.example.org/realms/{home_slug}"
    staff_issuer = settings.KODERA_STAFF_ISSUER

    configure(
        settings,
        [
            trust_entry(http_signer, community_issuer),
            trust_entry(http_signer, home_issuer),
            trust_entry(http_signer, staff_issuer, lane="staff"),
        ],
    )
    settings.KODERA_DEFAULT_COMMUNITY_ORG_SLUG = "community"
    settings.KODERA_DEFAULT_COMMUNITY_ISSUER = community_issuer
    settings.KODERA_CONSOLE_CLIENT_ID = "synthetic-console"

    with transaction.atomic():
        owner_user = User.objects.create(email="comm-owner@cap.customer.test")
        comm_ws_ref = bootstrap_community_workspace(owner_user_id=owner_user.id)
        comm_ws = Workspace.objects.get(id=comm_ws_ref.id)
        comm_org = comm_ws.organisation
        Workspace.objects.filter(pk=comm_ws.pk).update(allow_member_channel_creation=True)
        active_chan = Channel.objects.filter(
            workspace=comm_ws, lifecycle=Channel.Lifecycle.ACTIVE, kind=Channel.Kind.TEXT
        ).first()
        assert active_chan is not None
        archived_chan = Channel.objects.create(
            workspace=comm_ws,
            category=None,
            name="archived-community",
            kind=Channel.Kind.TEXT,
            lifecycle=Channel.Lifecycle.ARCHIVED,
            policy_mode=Channel.PolicyMode.INHERIT,
            position=99,
        )

        # Direct community-realm admin and member.
        direct_admin = _create_member(
            comm_org, role="org_admin", subject=f"CommAdmin-{uuid4().hex[:8]}"
        )
        direct_member = _create_member(
            comm_org, role="org_member", subject=f"CommMember-{uuid4().hex[:8]}"
        )

        # Staff-lane admin (staff identity + org_admin membership on canonical community).
        staff_subject = f"Staff-{uuid4().hex[:8]}"
        staff_user = User.objects.create(email=f"{staff_subject.lower()}@staff.test")
        Identity.objects.create(
            user=staff_user,
            organisation=None,
            issuer=staff_issuer,
            realm="kodera-staff",
            subject=staff_subject,
            email=staff_user.email,
            enabled=True,
        )
        Membership.objects.create(
            user=staff_user,
            organisation=comm_org,
            role="org_admin",
            state="active",
            accepted_at=timezone.now(),
        )

        # Cross-realm customer callers (home org issuer != community issuer).
        home_org = Organisation.objects.create(
            slug=home_slug,
            realm=home_slug,
            name="Home Org",
            issuer=home_issuer,
            state="active",
        )
        SlugReservation.objects.create(
            organisation=home_org,
            slug=home_slug,
            namespace="organisation",
            state="permanent",
            protected_at=timezone.now(),
        )
        xrealm_admin_user, xrealm_admin_id, _ = _create_member(
            home_org, role="org_owner", subject=f"XAdmin-{uuid4().hex[:8]}"
        )
        Membership.objects.create(
            user=xrealm_admin_user,
            organisation=comm_org,
            role="org_admin",
            state="active",
            accepted_at=timezone.now(),
        )
        xrealm_member_user, xrealm_member_id, _ = _create_member(
            home_org, role="org_member", subject=f"XMember-{uuid4().hex[:8]}"
        )
        Membership.objects.create(
            user=xrealm_member_user,
            organisation=comm_org,
            role="org_member",
            state="active",
            accepted_at=timezone.now(),
        )

    client = Client(HTTP_HOST="127.0.0.1")

    def make_bearer(issuer: str, subject: str, *, extra_claims: dict | None = None) -> str:
        return token(
            http_signer,
            issuer,
            subject=subject,
            azp="synthetic-console",
            email_verified=True,
            **(extra_claims or {}),
        )

    # 1. Staff-lane admin on canonical community: GET 200, ALL write capabilities false (403 on writes).
    staff_bearer = make_bearer(
        staff_issuer,
        staff_subject,
        extra_claims={"amr": ["pwd", "mfa"]},
    )
    staff_resp = _get_workspace(client, comm_org.id, staff_bearer)
    assert staff_resp.status_code == 200
    call(staff_resp, WORKSPACE_CONTRACT_PATH, "get")
    staff_body = staff_resp.json()
    assert staff_body["can_invite"] is False
    assert staff_body["can_create_channel"] is False
    assert staff_body["can_manage_workspace"] is False
    assert all(ch["can_invite"] is False for ch in _all_channels(staff_body).values())
    assert _create_invite_link(client, comm_org.id, staff_bearer).status_code == 403
    assert (
        _create_invite_link(
            client, comm_org.id, staff_bearer, channel_id=active_chan.id
        ).status_code
        == 403
    )
    assert (
        _create_channel(client, comm_org.id, staff_bearer, name="staff-denied").status_code == 403
    )

    # 2. Cross-realm customer admin: moderation (allow_community=True) allows invite links (201),
    #    while administration (allow_community=False) refuses channel creation/management (404).
    xadmin_bearer = make_bearer(home_issuer, xrealm_admin_id.subject)
    xadmin_resp = _get_workspace(client, comm_org.id, xadmin_bearer)
    assert xadmin_resp.status_code == 200
    call(xadmin_resp, WORKSPACE_CONTRACT_PATH, "get")
    xadmin_body = xadmin_resp.json()
    assert xadmin_body["can_invite"] is True
    assert xadmin_body["can_create_channel"] is False
    assert xadmin_body["can_manage_workspace"] is False
    xadmin_channels = _all_channels(xadmin_body)
    assert xadmin_channels[str(active_chan.id)]["can_invite"] is True
    assert xadmin_channels[str(archived_chan.id)]["can_invite"] is False
    assert _create_invite_link(client, comm_org.id, xadmin_bearer).status_code == 201
    assert (
        _create_invite_link(
            client, comm_org.id, xadmin_bearer, channel_id=active_chan.id
        ).status_code
        == 201
    )
    assert (
        _create_invite_link(
            client, comm_org.id, xadmin_bearer, channel_id=archived_chan.id
        ).status_code
        == 404
    )
    assert (
        _create_channel(client, comm_org.id, xadmin_bearer, name="xadmin-denied").status_code == 404
    )

    # 3. Cross-realm customer member (even with allow_member_channel_creation=True): all false.
    xmember_bearer = make_bearer(home_issuer, xrealm_member_id.subject)
    xmember_resp = _get_workspace(client, comm_org.id, xmember_bearer)
    assert xmember_resp.status_code == 200
    xmember_body = xmember_resp.json()
    assert xmember_body["can_invite"] is False
    assert xmember_body["can_create_channel"] is False
    assert xmember_body["can_manage_workspace"] is False
    assert all(ch["can_invite"] is False for ch in _all_channels(xmember_body).values())
    assert _create_invite_link(client, comm_org.id, xmember_bearer).status_code == 403
    assert (
        _create_channel(client, comm_org.id, xmember_bearer, name="xmember-denied").status_code
        == 404
    )

    # 4. Direct community-issuer admin: all true (except archived channel can_invite=false).
    dadmin_bearer = make_bearer(community_issuer, direct_admin[1].subject)
    dadmin_resp = _get_workspace(client, comm_org.id, dadmin_bearer)
    assert dadmin_resp.status_code == 200
    dadmin_body = dadmin_resp.json()
    assert dadmin_body["can_invite"] is True
    assert dadmin_body["can_create_channel"] is True
    assert dadmin_body["can_manage_workspace"] is True
    dadmin_channels = _all_channels(dadmin_body)
    assert dadmin_channels[str(active_chan.id)]["can_invite"] is True
    assert dadmin_channels[str(archived_chan.id)]["can_invite"] is False
    assert (
        _create_invite_link(
            client, comm_org.id, dadmin_bearer, channel_id=active_chan.id
        ).status_code
        == 201
    )
    assert (
        _create_channel(client, comm_org.id, dadmin_bearer, name="dadmin-created").status_code
        == 201
    )

    # 5. Direct community-issuer member with allow_member_channel_creation=True: create=true, invite/manage=false.
    dmember_bearer = make_bearer(community_issuer, direct_member[1].subject)
    dmember_resp = _get_workspace(client, comm_org.id, dmember_bearer)
    assert dmember_resp.status_code == 200
    dmember_body = dmember_resp.json()
    assert dmember_body["can_invite"] is False
    assert dmember_body["can_create_channel"] is True
    assert dmember_body["can_manage_workspace"] is False
    assert all(ch["can_invite"] is False for ch in _all_channels(dmember_body).values())
    assert _create_invite_link(client, comm_org.id, dmember_bearer).status_code == 403
    assert (
        _create_channel(client, comm_org.id, dmember_bearer, name="dmember-created").status_code
        == 201
    )


def test_not_initialised_workspace_omits_initialised_capability_fields(
    http_signer, frozen_clock, settings
):
    with transaction.atomic():
        slug = "uninit-" + uuid4().hex[:10]
        org = Organisation.objects.create(
            slug=slug,
            realm=slug,
            name="Uninitialised Org",
            issuer=f"https://identity.example.org/realms/{slug}",
            state="active",
        )
        SlugReservation.objects.create(
            organisation=org,
            slug=slug,
            namespace="organisation",
            state="permanent",
            protected_at=timezone.now(),
        )
        owner = _create_member(org, role="org_owner", subject=f"Owner-{uuid4().hex[:8]}")

    configure(settings, [trust_entry(http_signer, org.issuer)])
    settings.KODERA_CONSOLE_CLIENT_ID = "synthetic-console"
    bearer = token(
        http_signer,
        org.issuer,
        subject=owner[1].subject,
        azp="synthetic-console",
        email_verified=True,
    )

    client = Client(HTTP_HOST="127.0.0.1")
    response = _get_workspace(client, org.id, bearer)
    assert response.status_code == 200
    call(response, WORKSPACE_CONTRACT_PATH, "get")
    body = response.json()
    assert body["state"] == "not_initialised"
    for field in ("can_invite", "can_create_channel", "can_manage_workspace"):
        assert field not in body


def test_get_workspace_capabilities_incur_zero_n_plus_one_queries(cap_world):
    client = cap_world["client"]
    org = cap_world["org"]
    ws = cap_world["workspace"]
    owner_bearer = cap_world["bearer_for"](org.issuer, cap_world["owner"][1].subject)

    # Warm up once so any connection/import side effects are out of the measurement.
    assert _get_workspace(client, org.id, owner_bearer).status_code == 200

    with CaptureQueriesContext(connection) as baseline:
        first = _get_workspace(client, org.id, owner_bearer)
    assert first.status_code == 200
    baseline_count = len(_all_channels(first.json()))

    # Add 25 diverse channels (public, private, confidential, archived, audio).
    extra_policies = []
    with transaction.atomic():
        for idx in range(25):
            if idx % 5 == 0:
                pol = ResourcePolicy.objects.create(
                    workspace=ws, visibility=ResourcePolicy.Visibility.RESTRICTED
                )
                ResourcePolicyRule.objects.create(
                    policy=pol,
                    kind=ResourcePolicyRule.Kind.ALLOW_MEMBER,
                    membership=cap_world["owner"][2],
                )
                extra_policies.append(pol)
                Channel.objects.create(
                    workspace=ws,
                    category=cap_world["general_cat"],
                    name=f"extra-priv-{idx}",
                    kind=Channel.Kind.TEXT,
                    lifecycle=Channel.Lifecycle.ACTIVE,
                    policy_mode=Channel.PolicyMode.EXPLICIT,
                    explicit_policy=pol,
                    position=10 + idx,
                )
            else:
                Channel.objects.create(
                    workspace=ws,
                    category=cap_world["general_cat"] if idx % 2 == 0 else None,
                    name=f"extra-ch-{idx}",
                    kind=Channel.Kind.AUDIO if idx % 4 == 1 else Channel.Kind.TEXT,
                    lifecycle=(
                        Channel.Lifecycle.ARCHIVED if idx % 3 == 0 else Channel.Lifecycle.ACTIVE
                    ),
                    policy_mode=Channel.PolicyMode.INHERIT,
                    is_confidential=(idx % 4 == 2),
                    position=10 + idx,
                )

    with CaptureQueriesContext(connection) as scaled:
        second = _get_workspace(client, org.id, owner_bearer)
    assert second.status_code == 200
    scaled_channels = _all_channels(second.json())
    assert len(scaled_channels) == baseline_count + 25
    assert len(scaled) == len(baseline), (
        f"N+1 detected on GET /workspace: {len(baseline)} queries for {baseline_count} channels "
        f"vs {len(scaled)} queries for {len(scaled_channels)} channels"
    )
