"""Invitation acceptance checks the inviter's live grant authority before binding an identity."""

from datetime import UTC, datetime
from types import SimpleNamespace
from unittest.mock import Mock
from uuid import uuid4

import pytest

from apps.orgs import invitations


@pytest.mark.parametrize(
    "inviter_role", [None, "org_member", "org_billing", "org_admin", "org_owner"]
)
def test_accept_checks_inviter_before_identity_binding(monkeypatch, inviter_role):
    invitation = SimpleNamespace(
        organisation_id=uuid4(),
        invited_by_user_id=uuid4(),
        role="org_admin",
        display_name="Guest",
        email="guest@example.test",
    )
    held = SimpleNamespace(
        invitation=invitation,
        organisation=SimpleNamespace(
            id=invitation.organisation_id, issuer="https://id.example.test", realm="test"
        ),
        known=None,
        now=datetime.now(UTC),
    )
    monkeypatch.setattr(invitations, "connection", SimpleNamespace(in_atomic_block=True))
    monkeypatch.setattr(invitations, "_redeemable", Mock(return_value=held))
    members = Mock()
    members.filter.return_value.values_list.return_value.first.return_value = inviter_role
    monkeypatch.setattr(invitations.Membership, "objects", members)
    bind = Mock(return_value=None)
    monkeypatch.setattr(invitations, "ensure_invited_identity_for_organisation", bind)
    failure = (
        invitations.InvitationNotFoundError
        if inviter_role in {"org_owner", "org_admin"}
        else invitations.InvitationGoneError
    )
    with pytest.raises(failure):
        invitations.accept(
            verified=SimpleNamespace(subject="guest"),
            lane="customer",
            request=SimpleNamespace(token="test-token", has_display_name=False),
            request_id="test",
        )
    members.filter.assert_called_once_with(
        organisation_id=invitation.organisation_id,
        user_id=invitation.invited_by_user_id,
        state="active",
        deleted_at__isnull=True,
    )
    assert bind.call_count == (1 if inviter_role in {"org_owner", "org_admin"} else 0)
