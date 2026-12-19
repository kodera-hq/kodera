"""Regression tests for EE key derivation entropy fail-closed behavior and explicit multi-org tenant selection."""

from __future__ import annotations

from types import SimpleNamespace
from unittest.mock import patch
from uuid import uuid4

import pytest
from django.test import override_settings

from ee import auth as ee_auth, store as ee_store


def test_ee_store_enforces_seed_entropy_and_fails_closed_outside_debug():
    with override_settings(
        DEBUG=False,
        KODERA_EE_AUDIT_SIGNING_SEED="short-seed",
        SECRET_KEY="x" * 32,
    ):
        with pytest.raises(ValueError, match="at least 16 bytes"):
            ee_store._resolve_master_seed_bytes()

    with override_settings(
        DEBUG=False,
        KODERA_EE_AUDIT_SIGNING_SEED=None,
        SECRET_KEY="short",
    ):
        with pytest.raises(RuntimeError, match="requires KODERA_EE_AUDIT_SIGNING_SEED"):
            ee_store._resolve_master_seed_bytes()

    with override_settings(
        DEBUG=True,
        KODERA_EE_AUDIT_SIGNING_SEED=None,
        SECRET_KEY="short",
    ):
        assert ee_store._resolve_master_seed_bytes() == ee_store._PROCESS_FALLBACK_SEED

    # Unconfigured Django settings must fail closed rather than returning the ephemeral seed.
    with patch.object(ee_store, "settings", SimpleNamespace(configured=False)):
        with pytest.raises(RuntimeError, match="requires KODERA_EE_AUDIT_SIGNING_SEED"):
            ee_store._resolve_master_seed_bytes()


def test_ee_public_error_tables_map_tenant_required_to_http_400():
    from ee.audit_export import views as audit_views
    from ee.saml import views as saml_views
    from ee.scim import views as scim_views

    scim_resp = scim_views._scim_error_from_code("tenant_required", default_status=401)
    assert scim_resp.status_code == 400
    assert b"tenant_slug" in scim_resp.content

    audit_resp = audit_views._audit_error_response("tenant_required")
    assert audit_resp.status_code == 400
    assert b"tenant_required" in audit_resp.content

    saml_resp = saml_views._saml_error_response("tenant_required")
    assert saml_resp.status_code == 400
    assert b"tenant_required" in saml_resp.content


def test_ee_auth_requires_explicit_tenant_slug_for_multi_org_admins():
    verified = SimpleNamespace(issuer="https://id.example.org/realms/main", subject="sub-admin")
    org_a = SimpleNamespace(
        organisation_id=uuid4(),
        realm="main",
        user_id=uuid4(),
        identity_id=uuid4(),
        membership_id=uuid4(),
        stored_role="org_owner",
        authority_revision=1,
        issuer=verified.issuer,
        subject=verified.subject,
    )
    org_b = SimpleNamespace(
        organisation_id=uuid4(),
        realm="main",
        user_id=org_a.user_id,
        identity_id=org_a.identity_id,
        membership_id=uuid4(),
        stored_role="org_admin",
        authority_revision=2,
        issuer=verified.issuer,
        subject=verified.subject,
    )
    request = SimpleNamespace(
        method="GET",
        headers={"Authorization": "Bearer dummy-token"},
        META={"HTTP_AUTHORIZATION": "Bearer dummy-token"},
        GET={},
        body=b"",
    )

    with (
        override_settings(KODERA_AUTH_TRUST=(SimpleNamespace(issuer=verified.issuer),)),
        patch.object(ee_auth, "verify_configured_token", return_value=(verified, "customer")),
        patch.object(ee_auth.lanes, "admit", return_value=(verified, "customer")),
        patch.object(ee_auth, "is_storable_subject", return_value=True),
        patch.object(
            ee_auth,
            "resolve_all_member_authorities",
            return_value=[(org_a, "alpha-org", False), (org_b, "beta-org", False)],
        ),
    ):
        with pytest.raises(ee_auth.EeAuthError) as exc_info:
            ee_auth.authenticate_tenant_request(request)
        assert exc_info.value.status == 400
        assert exc_info.value.code == "tenant_required"

        principal = ee_auth.authenticate_tenant_request(request, target_tenant_slug="beta-org")
        assert principal.tenant_slug == "beta-org"
        assert principal.organisation_id == org_b.organisation_id

    # Single admin org with an extra non-admin org still resolves unambiguously.
    org_b_member = SimpleNamespace(**{**org_b.__dict__, "stored_role": "org_member"})
    with (
        override_settings(KODERA_AUTH_TRUST=(SimpleNamespace(issuer=verified.issuer),)),
        patch.object(ee_auth, "verify_configured_token", return_value=(verified, "customer")),
        patch.object(ee_auth.lanes, "admit", return_value=(verified, "customer")),
        patch.object(ee_auth, "is_storable_subject", return_value=True),
        patch.object(
            ee_auth,
            "resolve_all_member_authorities",
            return_value=[(org_a, "alpha-org", False), (org_b_member, "beta-org", False)],
        ),
    ):
        principal = ee_auth.authenticate_tenant_request(request)
        assert principal.tenant_slug == "alpha-org"
        assert principal.organisation_id == org_a.organisation_id
