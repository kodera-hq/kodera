# ruff: noqa: S101
"""Verified Matrix sender -> Core membershipId resolver (B10) HTTP & security acceptance tests."""

import json
from datetime import timedelta
from uuid import uuid4

import pytest
from customer_http_fixtures import configure, http_signer as http_signer, token, trust_entry
from django.db import transaction
from django.test import Client
from django.utils import timezone
from test_access_tokens import frozen_clock as frozen_clock
from test_workspace_onboarding import call

from apps.identity.models import Identity, User
from apps.orgs.membership_selectors import PRIVATE_MEMBER_FACTS
from apps.orgs.models import Membership, Organisation, SlugReservation
from apps.tenancy.models import Tenant
from apps.workspaces.matrix_senders import MAX_RESOLVE_SENDERS, subject_to_membership_maps
from apps.workspaces.models import (
    Channel,
    ResourcePolicy,
    ResourcePolicyRule,
    Workspace,
    WorkspaceMemberRestriction,
)
from core.idempotency.models import IdempotencyRecord

pytestmark = pytest.mark.django_db(transaction=True)

CONTRACT_PATH = "/organisations/{organisation_id}/workspace/reports/resolve-senders"


def _create_member(
    org: Organisation,
    *,
    role: str,
    subject: str,
    state: str = "active",
    accepted: bool = True,
    identity_enabled: bool = True,
) -> tuple[User, Identity, Membership]:
    user = User.objects.create(
        email=f"{subject.lower()}@private.customer.test",
        display_name=f"Member {subject}",
    )
    identity = Identity.objects.create(
        user=user,
        organisation=org,
        issuer=org.issuer,
        realm=org.realm,
        subject=subject,
        email=user.email,
        enabled=identity_enabled,
    )
    membership = Membership.objects.create(
        user=user,
        organisation=org,
        role=role,
        state=state,
        accepted_at=timezone.now() if accepted else None,
    )
    return user, identity, membership


@pytest.fixture
def resolver_world(http_signer, frozen_clock, settings):
    with transaction.atomic():
        org_slug = "org-" + uuid4().hex[:12]
        tenant_slug = "tnt-" + uuid4().hex[:10]
        org = Organisation.objects.create(
            slug=org_slug,
            realm=org_slug,
            name="Resolver Org",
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
            name="Resolver Tenant",
            status="active",
            status_changed_at=timezone.now(),
            pack_code="visio",
            capacity_tier_code="S",
            apps=["messaging"],
        )
        workspace = Workspace.objects.create(organisation=org)
        default_policy = ResourcePolicy.objects.create(
            workspace=workspace,
            visibility=ResourcePolicy.Visibility.ORGANISATION,
        )
        workspace.default_policy = default_policy
        workspace.save(update_fields=["default_policy"])

        owner = _create_member(org, role="org_owner", subject=f"Owner-{uuid4().hex[:8]}")
        admin = _create_member(org, role="org_admin", subject=f"Admin-{uuid4().hex[:8]}")
        billing = _create_member(org, role="org_billing", subject=f"Billing-{uuid4().hex[:8]}")
        member = _create_member(org, role="org_member", subject=f"Member-{uuid4().hex[:8]}")
        colleague = _create_member(org, role="org_member", subject=f"Colleague-{uuid4().hex[:8]}")
        kicked_target = _create_member(org, role="org_member", subject=f"Kicked-{uuid4().hex[:8]}")
        WorkspaceMemberRestriction.objects.create(
            workspace=workspace,
            membership=kicked_target[2],
            kicked=True,
        )
        banned_target = _create_member(org, role="org_member", subject=f"Banned-{uuid4().hex[:8]}")
        WorkspaceMemberRestriction.objects.create(
            workspace=workspace,
            membership=banned_target[2],
            banned=True,
        )
        muted_target = _create_member(org, role="org_member", subject=f"Muted-{uuid4().hex[:8]}")
        WorkspaceMemberRestriction.objects.create(
            workspace=workspace,
            membership=muted_target[2],
            muted_until=timezone.now() + timedelta(hours=1),
        )
        suspended = _create_member(
            org, role="org_member", subject=f"Suspended-{uuid4().hex[:8]}", state="suspended"
        )
        removed = _create_member(
            org, role="org_member", subject=f"Removed-{uuid4().hex[:8]}", state="removed"
        )
        invited = _create_member(
            org,
            role="org_member",
            subject=f"Invited-{uuid4().hex[:8]}",
            state="invited",
            accepted=False,
        )
        disabled_id = _create_member(
            org,
            role="org_member",
            subject=f"Disabled-{uuid4().hex[:8]}",
            identity_enabled=False,
        )

        # Public channel visible to all active org members.
        public_channel = Channel.objects.create(
            workspace=workspace,
            name="General",
            kind=Channel.Kind.TEXT,
            lifecycle=Channel.Lifecycle.ACTIVE,
            policy_mode=Channel.PolicyMode.INHERIT,
            position=0,
        )

        # Private channel explicitly allowing only owner and member (NOT admin or colleague).
        private_policy = ResourcePolicy.objects.create(
            workspace=workspace,
            visibility=ResourcePolicy.Visibility.RESTRICTED,
        )
        ResourcePolicyRule.objects.create(
            policy=private_policy,
            kind=ResourcePolicyRule.Kind.ALLOW_MEMBER,
            membership=owner[2],
        )
        ResourcePolicyRule.objects.create(
            policy=private_policy,
            kind=ResourcePolicyRule.Kind.ALLOW_MEMBER,
            membership=member[2],
        )
        private_channel = Channel.objects.create(
            workspace=workspace,
            name="Secret Room",
            kind=Channel.Kind.TEXT,
            lifecycle=Channel.Lifecycle.ACTIVE,
            policy_mode=Channel.PolicyMode.EXPLICIT,
            explicit_policy=private_policy,
            position=1,
        )

        # Deleted channel (must never resolve).
        deleted_channel = Channel.objects.create(
            workspace=workspace,
            name="Gone",
            kind=Channel.Kind.TEXT,
            lifecycle=Channel.Lifecycle.DELETED,
            policy_mode=Channel.PolicyMode.INHERIT,
            position=2,
        )

        # Second organisation for cross-tenant isolation tests.
        other_slug = "other-" + uuid4().hex[:10]
        other_org = Organisation.objects.create(
            slug=other_slug,
            realm=other_slug,
            name="Other Org",
            issuer=f"https://identity.example.org/realms/{other_slug}",
            state="active",
        )
        SlugReservation.objects.create(
            organisation=other_org,
            slug=other_slug,
            namespace="organisation",
            state="permanent",
            protected_at=timezone.now(),
        )
        other_member = _create_member(
            other_org, role="org_owner", subject=f"Foreign-{uuid4().hex[:8]}"
        )

    staff_issuer = settings.KODERA_STAFF_ISSUER
    configure(
        settings,
        [
            trust_entry(http_signer, org.issuer),
            trust_entry(http_signer, other_org.issuer),
            trust_entry(http_signer, staff_issuer, lane="staff"),
        ],
    )
    settings.KODERA_CONSOLE_CLIENT_ID = "synthetic-console"
    settings.KODERA_MATRIX_DOMAIN_SUFFIX = "kodera.io"

    def bearer_for(issuer: str, subject: str, *, azp: str = "synthetic-console", amr=None) -> str:
        extra = {"amr": amr} if amr is not None else {}
        return token(
            http_signer,
            issuer,
            subject=subject,
            azp=azp,
            email_verified=True,
            **extra,
        )

    return {
        "client": Client(HTTP_HOST="127.0.0.1"),
        "org": org,
        "org_slug": org_slug,
        "tenant_slug": tenant_slug,
        "domain": f"{tenant_slug}.kodera.io",
        "workspace": workspace,
        "public_channel": public_channel,
        "private_channel": private_channel,
        "deleted_channel": deleted_channel,
        "owner": owner,
        "admin": admin,
        "billing": billing,
        "member": member,
        "colleague": colleague,
        "kicked_target": kicked_target,
        "banned_target": banned_target,
        "muted_target": muted_target,
        "suspended": suspended,
        "removed": removed,
        "invited": invited,
        "disabled_id": disabled_id,
        "other_org": other_org,
        "other_member": other_member,
        "staff_issuer": staff_issuer,
        "bearer_for": bearer_for,
        "url": f"/api/v1/organisations/{org.id}/workspace/reports/resolve-senders",
    }


def _post(
    world,
    bearer: str | None,
    body: object,
    *,
    query: str = "",
    content_type: str = "application/json",
):
    headers = {}
    if bearer is not None:
        headers["HTTP_AUTHORIZATION"] = "Bearer " + bearer
    raw = body if isinstance(body, (str, bytes)) else json.dumps(body)
    return world["client"].post(
        world["url"] + query,
        data=raw,
        content_type=content_type,
        **headers,
    )


@pytest.mark.parametrize("caller_key", ["owner", "admin", "billing", "member"])
def test_happy_path_resolves_visible_active_members_matching_create_abuse_report_roles(
    resolver_world, caller_key
):
    """Matches createAbuseReport (`workspace_report:create`) admitting all active org roles."""
    w = resolver_world
    caller = w[caller_key]
    bearer = w["bearer_for"](w["org"].issuer, caller[1].subject)
    colleague_mxid = f"@{w['colleague'][1].subject.lower()}:{w['domain']}"
    owner_mxid_matrix_prefix = f"@{w['owner'][1].subject}:matrix.{w['domain']}"
    response = _post(
        w,
        bearer,
        {
            "channelId": str(w["public_channel"].id),
            "matrixUserIds": [colleague_mxid, colleague_mxid, owner_mxid_matrix_prefix],
        },
    )
    call(response, CONTRACT_PATH, "post")
    assert response.status_code == 200, response.content
    assert response["Cache-Control"] == "no-store"
    assert response["Content-Type"] == "application/json"
    assert response["X-Request-Id"]
    payload = response.json()
    assert payload == {
        "channelId": str(w["public_channel"].id),
        "members": {
            colleague_mxid: str(w["colleague"][2].id),
            owner_mxid_matrix_prefix: str(w["owner"][2].id),
        },
    }
    # Current-authority read: takes no Idempotency-Key and stores no replay row.
    assert IdempotencyRecord.objects.count() == 0


def test_anti_spoofing_rejects_foreign_lookalike_org_slug_and_port_domains(resolver_world):
    w = resolver_world
    bearer = w["bearer_for"](w["org"].issuer, w["member"][1].subject)
    sub = w["colleague"][1].subject.lower()
    valid_mxid = f"@{sub}:{w['domain']}"
    spoofed_evil = f"@{sub}:evil.example"
    spoofed_lookalike = f"@{sub}:{w['domain']}.evil"
    spoofed_org_slug = f"@{sub}:{w['org_slug']}.kodera.io"
    spoofed_port = f"@{sub}:{w['domain']}:8448"

    response = _post(
        w,
        bearer,
        {
            "channelId": str(w["public_channel"].id),
            "matrixUserIds": [
                valid_mxid,
                spoofed_evil,
                spoofed_lookalike,
                spoofed_org_slug,
                spoofed_port,
            ],
        },
    )
    call(response, CONTRACT_PATH, "post")
    assert response.status_code == 200, response.content
    assert response["Cache-Control"] == "no-store"
    assert response.json()["members"] == {valid_mxid: str(w["colleague"][2].id)}


def test_anti_enumeration_omits_invisible_inactive_removed_disabled_cross_org_and_malformed_senders(
    resolver_world,
):
    w = resolver_world
    bearer = w["bearer_for"](w["org"].issuer, w["member"][1].subject)
    dom = w["domain"]
    owner_mxid = f"@{w['owner'][1].subject.lower()}:{dom}"
    colleague_mxid = f"@{w['colleague'][1].subject.lower()}:{dom}"  # cannot view private_channel
    admin_mxid = f"@{w['admin'][1].subject.lower()}:{dom}"  # cannot view private_channel
    suspended_mxid = f"@{w['suspended'][1].subject.lower()}:{dom}"
    removed_mxid = f"@{w['removed'][1].subject.lower()}:{dom}"
    invited_mxid = f"@{w['invited'][1].subject.lower()}:{dom}"
    disabled_mxid = f"@{w['disabled_id'][1].subject.lower()}:{dom}"
    other_org_mxid = f"@{w['other_member'][1].subject.lower()}:{dom}"
    unknown_mxid = f"@nobody-here:{dom}"

    response = _post(
        w,
        bearer,
        {
            "channelId": str(w["private_channel"].id),
            "matrixUserIds": [
                owner_mxid,
                colleague_mxid,
                admin_mxid,
                suspended_mxid,
                removed_mxid,
                invited_mxid,
                disabled_mxid,
                other_org_mxid,
                unknown_mxid,
                "not-an-mxid",
                "",
                "@onlylocal",
                f"@:{dom}",
                f"@bad\x00user:{dom}",
            ],
        },
    )
    call(response, CONTRACT_PATH, "post")
    assert response.status_code == 200, response.content
    assert response.json() == {
        "channelId": str(w["private_channel"].id),
        "members": {owner_mxid: str(w["owner"][2].id)},
    }


def test_banned_and_kicked_targets_are_omitted_while_muted_target_remains_resolvable(
    resolver_world,
):
    """Matches `channel_sets.py:107-112`: banned and kicked members are excluded from channel
    visibility and omitted, whereas muted (non-banned, non-kicked) active members remain visible
    and resolvable."""
    w = resolver_world
    member_bearer = w["bearer_for"](w["org"].issuer, w["member"][1].subject)
    kicked_mxid = f"@{w['kicked_target'][1].subject.lower()}:{w['domain']}"
    banned_mxid = f"@{w['banned_target'][1].subject.lower()}:{w['domain']}"
    muted_mxid = f"@{w['muted_target'][1].subject.lower()}:{w['domain']}"
    response = _post(
        w,
        member_bearer,
        {
            "channelId": str(w["public_channel"].id),
            "matrixUserIds": [kicked_mxid, banned_mxid, muted_mxid],
        },
    )
    call(response, CONTRACT_PATH, "post")
    assert response.status_code == 200, response.content
    assert response.json()["members"] == {muted_mxid: str(w["muted_target"][2].id)}

    # Conversely, kicked or banned callers are refused 403.
    for key in ("kicked_target", "banned_target"):
        restricted_bearer = w["bearer_for"](w["org"].issuer, w[key][1].subject)
        refused = _post(
            w,
            restricted_bearer,
            {"channelId": str(w["public_channel"].id), "matrixUserIds": [muted_mxid]},
        )
        assert refused.status_code == 403
        assert refused["Cache-Control"] == "no-store"


def test_synapse_server_name_is_not_trusted_for_ineligible_or_tenantless_orgs(
    resolver_world, settings
):
    """P1: KODERA_SYNAPSE_SERVER_NAME is trusted ONLY for default community or shared-realm orgs,
    never unconditionally for dedicated or tenantless organisations."""
    w = resolver_world
    settings.KODERA_SYNAPSE_SERVER_NAME = "shared.kodera.io"
    member_bearer = w["bearer_for"](w["org"].issuer, w["member"][1].subject)
    colleague_sub = w["colleague"][1].subject.lower()
    shared_mxid = f"@{colleague_sub}:shared.kodera.io"
    dedicated_mxid = f"@{colleague_sub}:{w['domain']}"

    # 1. Dedicated org with live tenant must NOT trust KODERA_SYNAPSE_SERVER_NAME.
    resp = _post(
        w,
        member_bearer,
        {
            "channelId": str(w["public_channel"].id),
            "matrixUserIds": [shared_mxid, dedicated_mxid],
        },
    )
    assert resp.status_code == 200
    assert resp.json()["members"] == {dedicated_mxid: str(w["colleague"][2].id)}

    # 2. Org with NO live tenant (deleted tenant) and not community/shared must resolve nothing.
    Tenant.objects.filter(organisation=w["org"]).update(status="deleted")
    tenantless = _post(
        w,
        member_bearer,
        {
            "channelId": str(w["public_channel"].id),
            "matrixUserIds": [shared_mxid, dedicated_mxid],
        },
    )
    assert tenantless.status_code == 200
    assert tenantless.json()["members"] == {}

    # 3. Shared-realm org IS eligible for KODERA_SYNAPSE_SERVER_NAME.
    Organisation.objects.filter(pk=w["org"].pk).update(shared_realm=True)
    shared_ok = _post(
        w,
        member_bearer,
        {"channelId": str(w["public_channel"].id), "matrixUserIds": [shared_mxid]},
    )
    assert shared_ok.status_code == 200
    assert shared_ok.json()["members"] == {shared_mxid: str(w["colleague"][2].id)}


def test_same_404_for_unknown_deleted_or_caller_invisible_channel_even_with_invalid_senders(
    resolver_world,
):
    w = resolver_world
    colleague_bearer = w["bearer_for"](w["org"].issuer, w["colleague"][1].subject)
    owner_bearer = w["bearer_for"](w["org"].issuer, w["owner"][1].subject)
    owner_mxid = f"@{w['owner'][1].subject.lower()}:{w['domain']}"

    for bad_ids in ([owner_mxid], [], [123], [f"@u{i}:{w['domain']}" for i in range(51)]):
        hidden = _post(
            w,
            colleague_bearer,
            {"channelId": str(w["private_channel"].id), "matrixUserIds": bad_ids},
        )
        deleted = _post(
            w,
            owner_bearer,
            {"channelId": str(w["deleted_channel"].id), "matrixUserIds": bad_ids},
        )
        missing = _post(
            w,
            owner_bearer,
            {"channelId": str(uuid4()), "matrixUserIds": bad_ids},
        )

        for resp in (hidden, deleted, missing):
            call(resp, CONTRACT_PATH, "post")
            assert resp.status_code == 404
            assert resp["Cache-Control"] == "no-store"
            assert resp.json()["type"] == "https://kodera.io/problems/not-found"


def test_auth_fencing_and_query_string_ordering(resolver_world, settings):
    w = resolver_world
    body = {
        "channelId": str(w["public_channel"].id),
        "matrixUserIds": [f"@{w['owner'][1].subject.lower()}:{w['domain']}"],
    }

    # Unauthenticated -> 401 with Bearer challenge EVEN when a query string is present.
    unauth = _post(w, None, body, query="?leaked=1")
    call(unauth, CONTRACT_PATH, "post")
    assert unauth.status_code == 401
    assert unauth["WWW-Authenticate"] == "Bearer"
    assert unauth["Cache-Control"] == "no-store"

    # Staff token -> 403 EVEN when a query string is present.
    staff_bearer = w["bearer_for"](
        w["staff_issuer"], "staff-operator-1", azp="staff-console", amr=["mfa"]
    )
    staff_resp = _post(w, staff_bearer, body, query="?leaked=1")
    call(staff_resp, CONTRACT_PATH, "post")
    assert staff_resp.status_code == 403
    assert staff_resp["Cache-Control"] == "no-store"

    # AI / service tokens -> 403 EVEN with empty body or query string.
    ai_subject_bearer = w["bearer_for"](w["org"].issuer, "ai-caption-worker")
    ai_resp = _post(w, ai_subject_bearer, {}, query="?leaked=1")
    assert ai_resp.status_code == 403
    assert ai_resp["Cache-Control"] == "no-store"

    settings.KODERA_AI_ACTOR_SUBJECTS = ("custom-service-principal",)
    configured_ai_sub = w["bearer_for"](w["org"].issuer, "custom-service-principal")
    assert _post(w, configured_ai_sub, {}, query="?leaked=1").status_code == 403

    settings.KODERA_AI_CLIENT_IDS = ("synthetic-console",)
    ai_client_bearer = w["bearer_for"](w["org"].issuer, w["member"][1].subject)
    assert _post(w, ai_client_bearer, body).status_code == 403
    settings.KODERA_AI_CLIENT_IDS = ()

    # Unknown identity in customer realm -> 403 identity-unknown.
    unknown_bearer = w["bearer_for"](w["org"].issuer, f"unbound-{uuid4().hex[:8]}")
    unknown_resp = _post(w, unknown_bearer, body, query="?leaked=1")
    call(unknown_resp, CONTRACT_PATH, "post")
    assert unknown_resp.status_code == 403
    assert unknown_resp.json()["type"].endswith("/identity-unknown")
    assert unknown_resp["Cache-Control"] == "no-store"

    # Non-member from another org -> 404.
    other_bearer = w["bearer_for"](w["other_org"].issuer, w["other_member"][1].subject)
    other_resp = _post(w, other_bearer, body, query="?leaked=1")
    call(other_resp, CONTRACT_PATH, "post")
    assert other_resp.status_code == 404
    assert other_resp["Cache-Control"] == "no-store"

    # Admitted member with query string -> 400 (strictly after auth/membership admission).
    member_bearer = w["bearer_for"](w["org"].issuer, w["member"][1].subject)
    query_refused = _post(w, member_bearer, body, query="?matrixUserIds=@a:b")
    assert query_refused.status_code == 400
    assert query_refused["Cache-Control"] == "no-store"

    # Unsupported HTTP method -> 405 with Allow: POST and no-store.
    get_resp = w["client"].get(w["url"], HTTP_AUTHORIZATION="Bearer " + member_bearer)
    assert get_resp.status_code == 405
    assert get_resp["Allow"] == "POST"
    assert get_resp["Cache-Control"] == "no-store"


def test_request_validation_bounds_exact_keys_and_no_store_on_errors(resolver_world):
    w = resolver_world
    bearer = w["bearer_for"](w["org"].issuer, w["member"][1].subject)
    channel_id = str(w["public_channel"].id)
    valid_mxid = f"@{w['colleague'][1].subject.lower()}:{w['domain']}"

    # Empty list -> 422.
    empty = _post(w, bearer, {"channelId": channel_id, "matrixUserIds": []})
    assert empty.status_code == 422
    assert empty["Cache-Control"] == "no-store"

    # Exact 50 items -> 200; 51 items -> 422.
    fifty = [f"@u{i}:{w['domain']}" for i in range(MAX_RESOLVE_SENDERS)]
    fifty[0] = valid_mxid
    ok_fifty = _post(w, bearer, {"channelId": channel_id, "matrixUserIds": fifty})
    call(ok_fifty, CONTRACT_PATH, "post")
    assert ok_fifty.status_code == 200
    assert ok_fifty.json()["members"] == {valid_mxid: str(w["colleague"][2].id)}

    too_many = _post(
        w, bearer, {"channelId": channel_id, "matrixUserIds": [*fifty, f"@overflow:{w['domain']}"]}
    )
    assert too_many.status_code == 422
    assert too_many["Cache-Control"] == "no-store"

    # Non-string element, > 255 chars, or non-list -> 422.
    for bad_list in ([123], [None], ["@" + "a" * 255], valid_mxid):
        resp = _post(w, bearer, {"channelId": channel_id, "matrixUserIds": bad_list})
        assert resp.status_code == 422
        assert resp["Cache-Control"] == "no-store"

    # Unknown body key / missing key -> 422.
    unknown_key = _post(
        w, bearer, {"channelId": channel_id, "matrixUserIds": [valid_mxid], "extra": True}
    )
    assert unknown_key.status_code == 422
    assert unknown_key["Cache-Control"] == "no-store"
    assert _post(w, bearer, {"channelId": channel_id}).status_code == 422

    # Invalid / non-canonical channelId -> 422.
    for bad_channel in ("not-a-uuid", channel_id.upper(), w["public_channel"].id.hex, 42):
        resp = _post(w, bearer, {"channelId": bad_channel, "matrixUserIds": [valid_mxid]})
        assert resp.status_code == 422
        assert resp["Cache-Control"] == "no-store"

    # Duplicate JSON keys, wrong content type, oversized body -> 400.
    dup = f'{{"channelId":"{channel_id}","channelId":"{channel_id}","matrixUserIds":["{valid_mxid}"]}}'
    dup_resp = _post(w, bearer, dup)
    assert dup_resp.status_code == 400
    assert dup_resp["Cache-Control"] == "no-store"

    bad_ct = _post(
        w,
        bearer,
        {"channelId": channel_id, "matrixUserIds": [valid_mxid]},
        content_type="application/merge-patch+json",
    )
    assert bad_ct.status_code == 400
    assert bad_ct["Cache-Control"] == "no-store"

    oversized = json.dumps({"channelId": channel_id, "matrixUserIds": ["x" * 33000]})
    oversized_resp = _post(w, bearer, oversized)
    assert oversized_resp.status_code == 400
    assert oversized_resp["Cache-Control"] == "no-store"


def test_response_discloses_zero_private_member_facts(resolver_world):
    w = resolver_world
    bearer = w["bearer_for"](w["org"].issuer, w["member"][1].subject)
    targets = (w["owner"], w["admin"], w["colleague"])
    mxids = [f"@{t[1].subject.lower()}:{w['domain']}" for t in targets]
    response = _post(
        w,
        bearer,
        {"channelId": str(w["public_channel"].id), "matrixUserIds": mxids},
    )
    assert response.status_code == 200
    assert response["Cache-Control"] == "no-store"
    payload = response.json()
    assert set(payload) == {"channelId", "members"}
    serialized = json.dumps(payload)
    forbidden_keys = set(PRIVATE_MEMBER_FACTS) | {"subject", "person_id", "display_name"}
    assert not (forbidden_keys & set(payload))
    for user, identity, _ in targets:
        assert user.email not in serialized
        assert str(identity.id) not in serialized
        assert str(user.id) not in serialized
        assert user.display_name not in serialized


def test_subject_to_membership_maps_fails_closed_on_case_collision_and_skips_erased():
    org_id = uuid4()
    u1, u2, u3, u4 = uuid4(), uuid4(), uuid4(), uuid4()
    m1, m2, m3, m4 = uuid4(), uuid4(), uuid4(), uuid4()
    exact, lower = subject_to_membership_maps(
        org_id,
        memberships_by_user_lookup=lambda organisation_id: {u1: m1, u2: m2, u3: m3, u4: m4},
        realm_subjects_lookup=lambda organisation_id: [
            (u1, "Alice", True),
            (u2, "alice", True),
            (u3, "erased:deadbeef", True),
            (u4, "Bob", True),
        ],
    )
    # Ambiguous case-colliding subjects are dropped from BOTH exact_map and lower_map.
    assert exact == {"Bob": m4}
    assert lower == {"bob": m4}
    assert "Alice" not in exact and "alice" not in exact and "alice" not in lower
    assert "erased:deadbeef" not in exact and "erased:deadbeef" not in lower


def test_http_case_colliding_subjects_are_omitted_fail_closed(resolver_world):
    """P2: Neither exact nor lowercased lookup resolves an ambiguous case-colliding localpart."""
    w = resolver_world
    tag = uuid4().hex[:6]
    _create_member(w["org"], role="org_member", subject=f"Collide-{tag}")
    _create_member(w["org"], role="org_member", subject=f"collide-{tag}")
    bearer = w["bearer_for"](w["org"].issuer, w["member"][1].subject)
    upper_mxid = f"@Collide-{tag}:{w['domain']}"
    lower_mxid = f"@collide-{tag}:{w['domain']}"
    unambiguous_mxid = f"@{w['colleague'][1].subject.lower()}:{w['domain']}"

    resp = _post(
        w,
        bearer,
        {
            "channelId": str(w["public_channel"].id),
            "matrixUserIds": [upper_mxid, lower_mxid, unambiguous_mxid],
        },
    )
    call(resp, CONTRACT_PATH, "post")
    assert resp.status_code == 200
    assert resp.json()["members"] == {unambiguous_mxid: str(w["colleague"][2].id)}
