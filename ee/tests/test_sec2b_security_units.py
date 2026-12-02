"""Offline CSV signature/safety and local SCIM privilege ceiling regressions."""

import csv
import io
from dataclasses import replace
from types import SimpleNamespace
from unittest.mock import Mock

import pytest

from ee.audit_export.crypto import GENESIS_PREV_HASH, Ed25519AuditSigner
from ee.audit_export.exporter import (
    AuditExportError,
    AuditExportFilters,
    export_compliance_bundle,
    spreadsheet_safe_cell,
)
from ee.audit_export.ledger import ComplianceAuditEvent
from ee.audit_export.verify import verify_compliance_bundle
from ee.audit_export.views import _build_filters_from_mapping
from ee.scim.service import ScimError, _scim_local_role_ceiling


@pytest.mark.parametrize(
    "prefix", ["=", "+", "-", "@", "\t", "\r", "\n", "  =", " \t=", " \r", "\n @", "\u2003+"]
)
def test_csv_neutralization_preserves_signed_bundle_verification(monkeypatch, prefix):
    monkeypatch.setenv("KODERA_EDITION", "enterprise")
    value = prefix + "synthetic"
    event = ComplianceAuditEvent(
        sequence=1,
        event_id="synthetic",
        occurred_at="2026-01-01T00:00:00Z",
        tenant_slug="synthetic",
        actor_type="customer_user",
        actor_id=value,
        actor_label=value,
        action=value,
        target_urn=value,
        source_ip=value,
        metadata={},
        prev_hash=GENESIS_PREV_HASH,
        entry_hash="a" * 64,
    )
    ledger = Mock()
    ledger.stream_events.return_value = SimpleNamespace(events=[event], has_more=False)
    ledger.head_hash.return_value = event.entry_hash
    signer = Ed25519AuditSigner()
    bundle = export_compliance_bundle(
        ledger=ledger, tenant_slug="synthetic", signer=signer, export_format="csv"
    )
    rows = list(csv.DictReader(io.StringIO(bundle.payload_bytes.decode())))
    for key in ["actor_id", "actor_label", "action", "target_urn", "source_ip"]:
        assert rows[0][key] == "'" + value
    result = verify_compliance_bundle(
        bundle.payload_bytes.decode(), bundle.manifest, trusted_public_key_pem=signer.public_key_pem
    )
    assert result.verified, result.errors
    # JSON exports preserve the original event values.
    ledger.stream_events.return_value = SimpleNamespace(events=[replace(event)], has_more=False)
    plain = export_compliance_bundle(ledger=ledger, tenant_slug="synthetic", signer=signer)
    import json

    assert json.loads(plain.payload_bytes)["actor_label"] == value


@pytest.mark.parametrize(
    "value", ["plain", "  plain", "'already quoted", "", "urn:kodera:event:synthetic"]
)
def test_csv_safe_cells_are_unchanged(value):
    assert spreadsheet_safe_cell(value) == value


@pytest.mark.parametrize(
    "value",
    [
        "=formula",
        " action.created",
        "action.created\n",
        "action..created",
        "action*",
        "action/created",
        123,
        [],
        {},
        "a" * 201,
    ],
)
def test_invalid_action_filters_are_rejected_at_http_and_service_boundaries(monkeypatch, value):
    monkeypatch.setenv("KODERA_EDITION", "enterprise")
    with pytest.raises(AuditExportError, match="action filter"):
        _build_filters_from_mapping({"action": value})
    ledger = Mock()
    with pytest.raises(AuditExportError, match="action filter"):
        export_compliance_bundle(
            ledger=ledger,
            tenant_slug="synthetic",
            signer=Ed25519AuditSigner(),
            filters=AuditExportFilters(action=value),
        )
    ledger.stream_events.assert_not_called()


@pytest.mark.parametrize("value", [None, "", "scim.user.provisioned", "org.policy_updated"])
def test_valid_action_filters(value):
    assert _build_filters_from_mapping({"action": value}).action == (value or None)


@pytest.mark.parametrize("state", ["active", "suspended", "removed"])
@pytest.mark.parametrize("requested", [None, "org_member", "org_admin", "org_owner", "org_billing"])
def test_scim_cannot_restore_a_locally_demoted_member(state, requested):
    assert (
        _scim_local_role_ceiling("org_member", state, requested, prior_scim_role="org_admin")
        == "org_member"
    )
    assert (
        _scim_local_role_ceiling("org_member", state, requested, role_capped=True) == "org_member"
    )


def test_scim_can_promote_uncapped_active_scim_member_to_admin():
    assert (
        _scim_local_role_ceiling("org_member", "active", "org_admin", prior_scim_role="org_member")
        == "org_admin"
    )


@pytest.mark.parametrize("state", ["suspended", "removed"])
@pytest.mark.parametrize("requested", [None, "org_admin"])
def test_scim_reactivation_of_privileged_member_uses_member_floor(state, requested):
    assert _scim_local_role_ceiling("org_admin", state, requested) == "org_member"


@pytest.mark.parametrize("role", ["org_owner", "org_billing"])
def test_scim_cannot_reactivate_a_suspended_protected_role(role):
    with pytest.raises(ScimError) as denied:
        _scim_local_role_ceiling(role, "suspended", role)
    assert denied.value.status == 403


def test_append_view_rejects_invalid_action_with_a_clean_client_error(monkeypatch):
    import json
    from uuid import uuid4

    from django.test import RequestFactory

    from ee.audit_export import views

    monkeypatch.setattr(
        views,
        "authenticate_tenant_request",
        lambda *a, **k: SimpleNamespace(tenant_slug="synthetic", user_id=uuid4()),
    )
    request = RequestFactory().post(
        "/events",
        data=json.dumps({"action": "=formula", "target_urn": "urn:kodera:event:synthetic"}),
        content_type="application/json",
    )
    response = views.append_audit_event_view(request)
    assert response.status_code == 400
    assert json.loads(response.content)["code"] == "invalid_action"
