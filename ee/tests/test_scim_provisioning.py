"""RFC 7643 / RFC 7644 SCIM 2.0 provisioning, Okta/Entra lifecycle, & tenant isolation tests."""

from __future__ import annotations

import json
import time
from datetime import UTC, datetime, timedelta
from typing import Any
from uuid import UUID

import pytest
from django.test import Client, override_settings

from ee.scim.schemas import (
    SCIM_ENTERPRISE_USER_SCHEMA,
    SCIM_ERROR_SCHEMA,
    SCIM_GROUP_SCHEMA,
    SCIM_LIST_RESPONSE_SCHEMA,
    SCIM_PATCH_OP_SCHEMA,
    SCIM_SP_CONFIG_SCHEMA,
    SCIM_USER_SCHEMA,
)
from ee.scim.service import default_scim_service
from ee.tests.conftest import ensure_test_organisation

pytestmark = pytest.mark.django_db(transaction=True)


@pytest.fixture
def enterprise_client(monkeypatch: pytest.MonkeyPatch) -> Client:
    monkeypatch.setenv("KODERA_EDITION", "enterprise")
    return Client(raise_request_exception=False, HTTP_HOST="127.0.0.1")


def _auth(token: str, *, tenant_header: str | None = None) -> dict[str, Any]:
    headers: dict[str, Any] = {"HTTP_AUTHORIZATION": f"Bearer {token}"}
    if tenant_header is not None:
        headers["HTTP_X_KODERA_TENANT"] = tenant_header
    return headers


def test_scim_discovery_endpoints_and_token_security(enterprise_client: Client) -> None:
    ensure_test_organisation("acme-corp")
    with override_settings(KODERA_EDITION="enterprise"):
        token_full, rec_full = default_scim_service.tokens.issue_token(
            tenant_slug="acme-corp",
            description="Okta SCIM Connector",
        )
        token_ro, _ = default_scim_service.tokens.issue_token(
            tenant_slug="acme-corp",
            scopes={"scim:users:read"},
        )
        token_expired, _ = default_scim_service.tokens.issue_token(
            tenant_slug="acme-corp",
            expires_at=datetime.now(UTC) - timedelta(seconds=5),
        )

        # Stored secret is strictly 32-byte SHA-256 digest, never plaintext
        assert len(rec_full.secret_sha256) == 32
        assert token_full.encode("utf-8") not in rec_full.secret_sha256

        # Discovery: /ServiceProviderConfig, /Schemas, /ResourceTypes
        spc = enterprise_client.get(
            "/api/v1/ee/scim/v2/ServiceProviderConfig",
            **_auth(token_full),
        )
        assert spc.status_code == 200
        assert spc["Content-Type"] == "application/scim+json"
        assert spc.json()["schemas"] == [SCIM_SP_CONFIG_SCHEMA]
        assert spc.json()["patch"]["supported"] is True

        schemas = enterprise_client.get("/api/v1/ee/scim/v2/Schemas", **_auth(token_full))
        assert schemas.status_code == 200
        assert schemas.json()["totalResults"] == 2
        user_schema = enterprise_client.get(
            f"/api/v1/ee/scim/v2/Schemas/{SCIM_USER_SCHEMA}",
            **_auth(token_full),
        )
        assert user_schema.status_code == 200
        assert user_schema.json()["id"] == SCIM_USER_SCHEMA

        rtypes = enterprise_client.get("/api/v1/ee/scim/v2/ResourceTypes", **_auth(token_full))
        assert rtypes.status_code == 200
        assert {r["id"] for r in rtypes.json()["Resources"]} == {"User", "Group"}

        # Missing / invalid / expired token -> 401 RFC 7644 Error
        for bad_hdr in (
            {},
            _auth("scim_bad.secret"),
            _auth("not-a-scim-token"),
            _auth(token_expired),
        ):
            unauth = enterprise_client.get("/api/v1/ee/scim/v2/Users", **bad_hdr)
            assert unauth.status_code == 401
            assert unauth["Content-Type"] == "application/scim+json"
            assert unauth.json()["schemas"] == [SCIM_ERROR_SCHEMA]

        # Read-only token cannot POST /Users -> 403
        ro_write = enterprise_client.post(
            "/api/v1/ee/scim/v2/Users",
            data=json.dumps({"schemas": [SCIM_USER_SCHEMA], "userName": "bob@acme.fr"}),
            content_type="application/scim+json",
            **_auth(token_ro),
        )
        assert ro_write.status_code == 403
        assert ro_write.json()["schemas"] == [SCIM_ERROR_SCHEMA]

        # Instant token revocation immediately invalidates subsequent requests
        assert default_scim_service.tokens.revoke_token(rec_full.token_id) is True
        revoked_resp = enterprise_client.get("/api/v1/ee/scim/v2/Users", **_auth(token_full))
        assert revoked_resp.status_code == 401
        assert "revoked" in revoked_resp.json()["detail"].lower()


@pytest.mark.django_db(transaction=True)
def test_scim_okta_and_entra_user_group_lifecycle_and_instant_deprovisioning(
    enterprise_client: Client,
) -> None:
    from apps.identity.models import Identity, User
    from apps.orgs.models import Membership, Organisation, SlugReservation
    from django.db import transaction

    with transaction.atomic():
        org = Organisation.objects.create(
            slug="acme-scim-org",
            name="Acme SCIM SAS",
            realm="acme-scim-org",
            issuer="https://sso.kodera.test/realms/acme-scim-org",
        )
        SlugReservation.objects.create(organisation=org, slug=org.slug, state="provisional")

    with override_settings(KODERA_EDITION="enterprise"):
        token, _ = default_scim_service.tokens.issue_token(
            tenant_slug="acme-corp",
            organisation_id=org.id,
        )

        # 1. POST /Users (Okta / Entra provisioning)
        u1_resp = enterprise_client.post(
            "/api/v1/ee/scim/v2/Users",
            data=json.dumps(
                {
                    "schemas": [SCIM_USER_SCHEMA, SCIM_ENTERPRISE_USER_SCHEMA],
                    "userName": "Alice.Martin@acme.fr",
                    "externalId": "okta-00u1",
                    "name": {"givenName": "Alice", "familyName": "Martin"},
                    "displayName": "Alice Martin",
                    "active": True,
                    "emails": [{"value": "alice.martin@acme.fr", "type": "work", "primary": True}],
                    SCIM_ENTERPRISE_USER_SCHEMA: {"department": "Security"},
                }
            ),
            content_type="application/scim+json",
            **_auth(token),
        )
        assert u1_resp.status_code == 201, u1_resp.content
        assert u1_resp["Content-Type"] == "application/scim+json"
        assert u1_resp["Location"].endswith(f"/Users/{u1_resp.json()['id']}")
        assert u1_resp["ETag"]
        u1_id = u1_resp.json()["id"]

        u2_resp = enterprise_client.post(
            "/api/v1/ee/scim/v2/Users",
            data=json.dumps(
                {
                    "schemas": [SCIM_USER_SCHEMA],
                    "userName": "bob@acme.fr",
                    "externalId": "entra-00u2",
                    "displayName": "Bob Dupont",
                    "active": True,
                }
            ),
            content_type="application/scim+json",
            **_auth(token),
        )
        assert u2_resp.status_code == 201
        u2_id = u2_resp.json()["id"]

        # Case-insensitive userName uniqueness -> 409 uniqueness
        dup = enterprise_client.post(
            "/api/v1/ee/scim/v2/Users",
            data=json.dumps({"schemas": [SCIM_USER_SCHEMA], "userName": "alice.martin@acme.fr"}),
            content_type="application/scim+json",
            **_auth(token),
        )
        assert dup.status_code == 409
        assert dup.json()["scimType"] == "uniqueness"

        # 2. Filter & Pagination (`filter=userName eq "..."`, `startIndex`, `count`)
        filtered = enterprise_client.get(
            "/api/v1/ee/scim/v2/Users",
            {"filter": 'userName eq "alice.martin@acme.fr"'},
            **_auth(token),
        )
        assert filtered.status_code == 200
        f_body = filtered.json()
        assert f_body["schemas"] == [SCIM_LIST_RESPONSE_SCHEMA]
        assert f_body["totalResults"] == 1
        assert f_body["Resources"][0]["id"] == u1_id

        page1 = enterprise_client.get(
            "/api/v1/ee/scim/v2/Users",
            {"startIndex": "1", "count": "1"},
            **_auth(token),
        ).json()
        page2 = enterprise_client.get(
            "/api/v1/ee/scim/v2/Users",
            {"startIndex": "2", "count": "1"},
            **_auth(token),
        ).json()
        assert page1["totalResults"] == 2 and page1["itemsPerPage"] == 1
        assert page2["totalResults"] == 2 and page2["itemsPerPage"] == 1
        assert page1["Resources"][0]["id"] != page2["Resources"][0]["id"]

        # 3. Groups lifecycle (`POST /Groups`, `PATCH` add & Entra filter remove, `DELETE`)
        grp_resp = enterprise_client.post(
            "/api/v1/ee/scim/v2/Groups",
            data=json.dumps(
                {
                    "schemas": [SCIM_GROUP_SCHEMA],
                    "displayName": "Security-Admins",
                    "members": [{"value": u1_id}],
                }
            ),
            content_type="application/scim+json",
            **_auth(token),
        )
        assert grp_resp.status_code == 201
        grp_id = grp_resp.json()["id"]

        # Patch Group: add u2
        patch_add = enterprise_client.patch(
            f"/api/v1/ee/scim/v2/Groups/{grp_id}",
            data=json.dumps(
                {
                    "schemas": [SCIM_PATCH_OP_SCHEMA],
                    "Operations": [{"op": "add", "path": "members", "value": [{"value": u2_id}]}],
                }
            ),
            content_type="application/scim+json",
            **_auth(token),
        )
        assert patch_add.status_code == 200
        assert {m["value"] for m in patch_add.json()["members"]} == {u1_id, u2_id}

        # User GET reflects group membership
        u2_detail = enterprise_client.get(
            f"/api/v1/ee/scim/v2/Users/{u2_id}", **_auth(token)
        ).json()
        assert u2_detail["groups"][0]["value"] == grp_id

        # Patch Group: Entra ID style remove `members[value eq "<u2_id>"]`
        patch_rem = enterprise_client.patch(
            f"/api/v1/ee/scim/v2/Groups/{grp_id}",
            data=json.dumps(
                {
                    "schemas": [SCIM_PATCH_OP_SCHEMA],
                    "Operations": [{"op": "Remove", "path": f'members[value eq "{u2_id}"]'}],
                }
            ),
            content_type="application/scim+json",
            **_auth(token),
        )
        assert patch_rem.status_code == 200
        assert [m["value"] for m in patch_rem.json()["members"]] == [u1_id]

        # 4. Bind active sessions to u1 & u2, then trigger Okta & Entra `active: false` instant deprovisioning!
        default_scim_service.register_session("acme-corp", u1_id, "sess-web-01")
        default_scim_service.register_session("acme-corp", u1_id, "sess-mobile-02")
        default_scim_service.register_session("acme-corp", u2_id, "sess-entra-01")
        assert len(default_scim_service.active_sessions("acme-corp", u1_id)) == 2

        # Okta style pathless PatchOp: `{"op": "replace", "value": {"active": false}}`
        okta_deprov = enterprise_client.patch(
            f"/api/v1/ee/scim/v2/Users/{u1_id}",
            data=json.dumps(
                {
                    "schemas": [SCIM_PATCH_OP_SCHEMA],
                    "Operations": [{"op": "replace", "value": {"active": False}}],
                }
            ),
            content_type="application/scim+json",
            **_auth(token),
        )
        assert okta_deprov.status_code == 200
        assert okta_deprov.json()["active"] is False
        assert default_scim_service.active_sessions("acme-corp", u1_id) == frozenset()

        # Verify global User person root remains enabled while tenant Membership + realm access are suspended!
        ident_u1 = Identity.objects.get(organisation=org, email__iexact="alice.martin@acme.fr")
        assert str(UUID(ident_u1.subject)) == ident_u1.subject
        assert User.objects.get(id=ident_u1.user_id).enabled is True
        assert (
            Membership.objects.get(organisation=org, user_id=ident_u1.user_id).state
            == Membership.State.SUSPENDED
        )

        # Microsoft Entra ID style PatchOp: `{"op": "Replace", "path": "active", "value": "False"}`
        entra_deprov = enterprise_client.patch(
            f"/api/v1/ee/scim/v2/Users/{u2_id}",
            data=json.dumps(
                {
                    "schemas": [SCIM_PATCH_OP_SCHEMA],
                    "Operations": [{"op": "Replace", "path": "active", "value": "False"}],
                }
            ),
            content_type="application/scim+json",
            **_auth(token),
        )
        assert entra_deprov.status_code == 200
        assert entra_deprov.json()["active"] is False
        assert default_scim_service.active_sessions("acme-corp", u2_id) == frozenset()

        events = default_scim_service.deprovision_events("acme-corp")
        assert len(events) == 2
        assert "sess-mobile-02" in events[0].revoked_sessions

        # 5. PUT & DELETE User + DELETE Group
        put_u2 = enterprise_client.put(
            f"/api/v1/ee/scim/v2/Users/{u2_id}",
            data=json.dumps(
                {
                    "schemas": [SCIM_USER_SCHEMA],
                    "userName": "bob.updated@acme.fr",
                    "displayName": "Bob Dupont Updated",
                    "active": True,
                }
            ),
            content_type="application/scim+json",
            **_auth(token),
        )
        assert put_u2.status_code == 200
        assert put_u2.json()["active"] is True

        del_u1 = enterprise_client.delete(f"/api/v1/ee/scim/v2/Users/{u1_id}", **_auth(token))
        assert del_u1.status_code == 204
        # Deleting u1 automatically removes u1 from group members
        grp_after = enterprise_client.get(
            f"/api/v1/ee/scim/v2/Groups/{grp_id}",
            **_auth(token),
        ).json()
        assert grp_after["members"] == []

        del_grp = enterprise_client.delete(f"/api/v1/ee/scim/v2/Groups/{grp_id}", **_auth(token))
        assert del_grp.status_code == 204


def test_scim_cross_tenant_bearer_token_isolation(enterprise_client: Client) -> None:
    ensure_test_organisation("tenant-alpha")
    ensure_test_organisation("tenant-beta")
    with override_settings(KODERA_EDITION="enterprise"):
        token_alpha, _ = default_scim_service.tokens.issue_token(tenant_slug="tenant-alpha")
        token_beta, _ = default_scim_service.tokens.issue_token(tenant_slug="tenant-beta")

        beta_user = enterprise_client.post(
            "/api/v1/ee/scim/v2/tenants/tenant-beta/Users",
            data=json.dumps({"schemas": [SCIM_USER_SCHEMA], "userName": "secret@beta.fr"}),
            content_type="application/scim+json",
            **_auth(token_beta),
        )
        assert beta_user.status_code == 201
        beta_uid = beta_user.json()["id"]

        # 1. Tenant Alpha token rejected with 403 on Tenant Beta's explicit SCIM endpoint
        cross_path = enterprise_client.get(
            "/api/v1/ee/scim/v2/tenants/tenant-alpha/../tenant-beta/Users"
            if False
            else "/api/v1/ee/scim/v2/tenants/tenant-beta/Users",
            **_auth(token_alpha),
        )
        assert cross_path.status_code == 403
        assert cross_path.json()["schemas"] == [SCIM_ERROR_SCHEMA]

        # 2. Tenant Alpha token rejected with 403 when spoofing X-Kodera-Tenant: tenant-beta
        cross_hdr = enterprise_client.get(
            "/api/v1/ee/scim/v2/Users",
            **_auth(token_alpha, tenant_header="tenant-beta"),
        )
        assert cross_hdr.status_code == 403

        # 3. Tenant Alpha token sees 0 users in its own scope and gets 404 on Beta's user_id
        alpha_list = enterprise_client.get("/api/v1/ee/scim/v2/Users", **_auth(token_alpha)).json()
        assert alpha_list["totalResults"] == 0

        for method in ("get", "delete"):
            attempt = getattr(enterprise_client, method)(
                f"/api/v1/ee/scim/v2/Users/{beta_uid}",
                **_auth(token_alpha),
            )
            assert attempt.status_code == 404

        patch_attempt = enterprise_client.patch(
            f"/api/v1/ee/scim/v2/Users/{beta_uid}",
            data=json.dumps(
                {
                    "schemas": [SCIM_PATCH_OP_SCHEMA],
                    "Operations": [{"op": "replace", "value": {"active": False}}],
                }
            ),
            content_type="application/scim+json",
            **_auth(token_alpha),
        )
        assert patch_attempt.status_code == 404

        # Confirm Beta's user remains untouched and active!
        still_active = enterprise_client.get(
            f"/api/v1/ee/scim/v2/Users/{beta_uid}",
            **_auth(token_beta),
        )
        assert still_active.status_code == 200 and still_active.json()["active"] is True


def test_scim_filter_and_patch_path_linear_time_no_redos_and_sanitized_errors(
    enterprise_client: Client,
) -> None:
    """Adversarial whitespace SCIM filters & paths must execute in O(n) time with static errors."""
    ensure_test_organisation("acme-corp")
    with override_settings(KODERA_EDITION="enterprise"):
        token, _ = default_scim_service.tokens.issue_token(tenant_slug="acme-corp")
        created = enterprise_client.post(
            "/api/v1/ee/scim/v2/Users",
            data=json.dumps(
                {
                    "schemas": [SCIM_USER_SCHEMA],
                    "userName": "alice@acme.fr",
                    "externalId": "ext-alice-1",
                    "displayName": "Alice Martin",
                    "active": True,
                }
            ),
            content_type="application/scim+json",
            **_auth(token),
        ).json()
        uid = created["id"]

        # Valid compound linear filter (`sw` + `eq` boolean + `pr`)
        compound = enterprise_client.get(
            "/api/v1/ee/scim/v2/Users",
            {"filter": 'userName sw "alice@" and active eq true and externalId pr'},
            **_auth(token),
        )
        assert compound.status_code == 200
        assert compound.json()["totalResults"] == 1

        # Adversarial whitespace / repeated-clause filters must fail fast without ReDoS or echo
        adversarial_filters = [
            "userName" + (" " * 495) + "!",
            ('userName eq "x" and ' * 24) + "!",
            "userName" + (" " * 50_000) + 'eq "alice@acme.fr"',
            'userName eq "unterminated' + (" " * 450),
        ]
        for bad_filter in adversarial_filters:
            started = time.perf_counter()
            resp = enterprise_client.get(
                "/api/v1/ee/scim/v2/Users",
                {"filter": bad_filter},
                **_auth(token),
            )
            elapsed = time.perf_counter() - started
            assert elapsed < 0.20
            assert resp.status_code == 400
            err = resp.json()
            assert err["schemas"] == [SCIM_ERROR_SCHEMA]
            assert err["scimType"] == "invalidFilter"
            assert "unterminated" not in err["detail"]
            assert "Traceback" not in err["detail"]

        # Adversarial bracketed PATCH path rejects cleanly in O(n) with static error detail
        started_patch = time.perf_counter()
        bad_patch = enterprise_client.patch(
            f"/api/v1/ee/scim/v2/Users/{uid}",
            data=json.dumps(
                {
                    "schemas": [SCIM_PATCH_OP_SCHEMA],
                    "Operations": [
                        {
                            "op": "replace",
                            "path": "emails[" + (" " * 220) + "type!]",
                            "value": "x@acme.fr",
                        }
                    ],
                }
            ),
            content_type="application/scim+json",
            **_auth(token),
        )
        assert (time.perf_counter() - started_patch) < 0.20
        assert bad_patch.status_code == 400
        assert bad_patch.json()["scimType"] == "invalidPath"
        assert "type!" not in bad_patch.json()["detail"]


@pytest.mark.parametrize("local_state", ["suspended", "demoted"])
def test_local_suspension_or_demotion_caps_patch_reactivation_and_later_put(
    enterprise_client, local_state
):
    from apps.identity.models import Identity
    from apps.orgs.models import Membership

    org_id = ensure_test_organisation("sec2b-scim")
    with override_settings(KODERA_EDITION="enterprise"):
        token, _ = default_scim_service.tokens.issue_token(
            tenant_slug="sec2b-scim", organisation_id=org_id
        )
        payload = {
            "schemas": [SCIM_USER_SCHEMA],
            "userName": "synthetic@scim.example.org",
            "roles": [{"value": "org_admin"}],
            "active": True,
        }
        response = enterprise_client.post(
            "/api/v1/ee/scim/v2/Users",
            data=json.dumps(payload),
            content_type="application/scim+json",
            **_auth(token),
        )
        assert response.status_code == 201, response.content
        path = "/api/v1/ee/scim/v2/Users/" + response.json()["id"]
        identity = Identity.objects.get(organisation_id=org_id, email=payload["userName"])
        membership = Membership.objects.get(organisation_id=org_id, user_id=identity.user_id)
        assert membership.role == "org_admin"
        Membership.objects.filter(pk=membership.pk).update(
            **({"state": "suspended"} if local_state == "suspended" else {"role": "org_member"})
        )
        response = enterprise_client.patch(
            path,
            data=json.dumps(
                {
                    "schemas": [SCIM_PATCH_OP_SCHEMA],
                    "Operations": [
                        {"op": "replace", "path": "active", "value": True},
                        {"op": "replace", "path": "roles", "value": [{"value": "org_admin"}]},
                    ],
                }
            ),
            content_type="application/scim+json",
            **_auth(token),
        )
        assert response.status_code == 200, response.content
        membership.refresh_from_db()
        assert membership.state == "active" and membership.role == "org_member"
        response = enterprise_client.put(
            path, data=json.dumps(payload), content_type="application/scim+json", **_auth(token)
        )
        assert response.status_code == 200, response.content
        membership.refresh_from_db()
        assert membership.role == "org_member"
        for forbidden_role in ["org_owner", "org_billing"]:
            response = enterprise_client.put(
                path,
                data=json.dumps({**payload, "roles": [{"value": forbidden_role}]}),
                content_type="application/scim+json",
                **_auth(token),
            )
            assert response.status_code == 403, response.content
            membership.refresh_from_db()
            assert membership.role == "org_member"


def test_scim_list_users_and_groups_slice_before_serialize_and_preserve_parity(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """SCIM pagination must slice before serializing and index page groups in one pass."""
    from ee.scim import service as scim_service_mod
    from ee.scim.service import ScimGroup, ScimService, ScimUser, _groups_by_user_for_page

    svc = ScimService()
    tenant = "perf-scim-tenant"
    base_url = "https://scim.example.test/scim/v2"
    base_time = datetime(2026, 12, 19, 10, 0, 0, tzinfo=UTC)

    # Seed 30 users and 12 groups in-memory (no PostgreSQL dependency needed for pure pagination check).
    monkeypatch.setattr(scim_service_mod, "can_use_postgres", lambda: False)
    with override_settings(KODERA_EDITION="enterprise"):
        user_ids: list[str] = []
        for idx in range(30):
            created = svc.create_user(
                tenant_slug=tenant,
                payload={
                    "schemas": [SCIM_USER_SCHEMA],
                    "userName": f"user-{idx:02d}@perf.example.org",
                    "displayName": f"User {idx:02d}",
                    "active": True,
                },
                base_url=base_url,
                now=base_time + timedelta(seconds=idx),
            )
            user_ids.append(str(created["id"]))

        group_ids: list[str] = []
        for g_idx in range(12):
            members = [{"value": uid} for uid in user_ids[g_idx : g_idx + 10]]
            grp = svc.create_group(
                tenant_slug=tenant,
                payload={
                    "schemas": [SCIM_GROUP_SCHEMA],
                    "displayName": f"Group {g_idx:02d}",
                    "members": members,
                },
                base_url=base_url,
                now=base_time + timedelta(seconds=100 + g_idx),
            )
            group_ids.append(str(grp["id"]))

        user_ser_calls = 0
        group_ser_calls = 0
        per_user_group_calls = 0
        page_index_calls = 0
        full_member_names_calls = 0

        orig_user_to_dict = ScimUser.to_scim_dict
        orig_group_to_dict = ScimGroup.to_scim_dict
        orig_groups_for_user = scim_service_mod._groups_for_user
        orig_groups_by_user = scim_service_mod._groups_by_user_for_page
        orig_member_names = scim_service_mod._member_names

        def counted_user_to_dict(self: ScimUser, *args: Any, **kwargs: Any) -> dict[str, object]:
            nonlocal user_ser_calls
            user_ser_calls += 1
            return orig_user_to_dict(self, *args, **kwargs)

        def counted_group_to_dict(self: ScimGroup, *args: Any, **kwargs: Any) -> dict[str, object]:
            nonlocal group_ser_calls
            group_ser_calls += 1
            return orig_group_to_dict(self, *args, **kwargs)

        def counted_groups_for_user(*args: Any, **kwargs: Any) -> list[tuple[str, str]]:
            nonlocal per_user_group_calls
            per_user_group_calls += 1
            return orig_groups_for_user(*args, **kwargs)

        def counted_groups_by_user(*args: Any, **kwargs: Any) -> dict[str, list[tuple[str, str]]]:
            nonlocal page_index_calls
            page_index_calls += 1
            return orig_groups_by_user(*args, **kwargs)

        def counted_member_names(*args: Any, **kwargs: Any) -> dict[str, str]:
            nonlocal full_member_names_calls
            full_member_names_calls += 1
            return orig_member_names(*args, **kwargs)

        monkeypatch.setattr(ScimUser, "to_scim_dict", counted_user_to_dict)
        monkeypatch.setattr(ScimGroup, "to_scim_dict", counted_group_to_dict)
        monkeypatch.setattr(scim_service_mod, "_groups_for_user", counted_groups_for_user)
        monkeypatch.setattr(scim_service_mod, "_groups_by_user_for_page", counted_groups_by_user)
        monkeypatch.setattr(scim_service_mod, "_member_names", counted_member_names)

        # 1) Paginated list_users serializes strictly the 5 requested page rows, building the index once.
        page = svc.list_users(tenant_slug=tenant, base_url=base_url, start_index=6, count=5)
        assert page["totalResults"] == 30
        assert page["startIndex"] == 6
        assert page["itemsPerPage"] == 5
        assert user_ser_calls == 5
        assert per_user_group_calls == 0
        assert page_index_calls == 1

        # Verify each returned user's group list matches sorted group.id order and exact membership.
        resources = page["Resources"]
        assert isinstance(resources, list)
        first_res = resources[0]
        assert isinstance(first_res, dict)
        assert first_res["id"] == user_ids[5]
        expected_gids = sorted(gid for idx, gid in enumerate(group_ids) if idx <= 5 < idx + 10)
        actual_gids = [g["value"] for g in first_res["groups"]]
        assert actual_gids == expected_gids

        # 2) count <= 0, oversized count, filtered pagination, and startIndex past end.
        user_ser_calls = 0
        zero_page = svc.list_users(tenant_slug=tenant, base_url=base_url, start_index=0, count=-3)
        assert zero_page["totalResults"] == 30
        assert zero_page["startIndex"] == 1
        assert zero_page["itemsPerPage"] == 0
        assert zero_page["Resources"] == []
        assert user_ser_calls == 0

        past_end = svc.list_users(tenant_slug=tenant, base_url=base_url, start_index=99, count=5)
        assert past_end["totalResults"] == 30
        assert past_end["startIndex"] == 99
        assert past_end["itemsPerPage"] == 0
        assert user_ser_calls == 0

        filtered = svc.list_users(
            tenant_slug=tenant,
            base_url=base_url,
            filter_expr='userName sw "user-1"',
            start_index=2,
            count=3,
        )
        assert filtered["totalResults"] == 10
        assert filtered["startIndex"] == 2
        assert filtered["itemsPerPage"] == 3
        assert user_ser_calls == 3

        # 3) Paginated list_groups serializes strictly the 3 requested page rows without full _member_names.
        g_page = svc.list_groups(tenant_slug=tenant, base_url=base_url, start_index=4, count=3)
        assert g_page["totalResults"] == 12
        assert g_page["startIndex"] == 4
        assert g_page["itemsPerPage"] == 3
        assert group_ser_calls == 3
        assert full_member_names_calls == 0
        g_resources = g_page["Resources"]
        assert isinstance(g_resources, list)
        first_grp = g_resources[0]
        assert isinstance(first_grp, dict)
        assert first_grp["id"] == group_ids[3]
        assert first_grp["members"][0] == {
            "value": user_ids[3],
            "display": "User 03",
            "$ref": f"{base_url}/Users/{user_ids[3]}",
        }

        group_ser_calls = 0
        g_zero = svc.list_groups(tenant_slug=tenant, base_url=base_url, start_index=1, count=0)
        assert g_zero["totalResults"] == 12 and g_zero["itemsPerPage"] == 0
        assert group_ser_calls == 0

        # 4) Duplicate member_id defensive deduplication in _groups_by_user_for_page.
        state = svc._mem_tenants[tenant]
        target_gid = group_ids[0]
        target_uid = user_ids[0]
        state.groups[target_gid].member_ids.append(target_uid)
        idx_map = _groups_by_user_for_page(state, {target_uid})
        assert [gid for gid, _ in idx_map[target_uid]].count(target_gid) == 1
