"""Regression coverage for role ceilings, guest scope and bounded import delivery."""

from datetime import timedelta
from unittest.mock import Mock
from uuid import uuid4

import pytest
from django.db import transaction
from django.utils import timezone
from workspace_safety.test_moderation import world as world

from apps.billing import monetization_services, vip_connect
from apps.billing.callers import BillingForbiddenError
from apps.billing.models import CreatorConnectAccount, VipMembershipEntitlement, VipTierOffer
from apps.docs.models import Document, DocumentGrant, DocumentRoleGrant
from apps.extensions import imports
from apps.extensions.models import ImportBatch, ImportedObject
from apps.extensions.wire import ExtensionRefusedError
from apps.identity.models import Identity, User
from apps.orgs.models import Membership, Organisation, SlugReservation
from apps.workspaces import bridges, iam
from apps.workspaces.models import (
    Channel,
    SingleChannelGuestGrant,
    Workspace,
    WorkspaceMemberRole,
    WorkspaceRole,
)
from apps.workspaces.moderation import RefusalError

pytestmark = pytest.mark.django_db(transaction=True)


def make_role(workspace, slug, position, **kwargs):
    return WorkspaceRole.objects.create(
        workspace=workspace,
        organisation_id=workspace.organisation_id,
        name=slug,
        slug=slug,
        position=position,
        **kwargs,
    )


@pytest.mark.parametrize("operation", ["assign", "delete"])
@pytest.mark.parametrize("grant_role", ["viewer", "editor"])
def test_document_grants_cap_subteam_delegation(world, operation, grant_role):
    org, workspace, members, tokens = world
    ceiling = make_role(workspace, "restricted-admin", 50, permissions=["manage_roles"])
    WorkspaceMemberRole.objects.create(workspace=workspace, membership=members[2], role=ceiling)
    subteam = make_role(workspace, "private-team", 10, kind="subteam")
    document = Document.objects.create(
        workspace=workspace, creator=members[0], title="Private", visibility="restricted"
    )
    DocumentRoleGrant.objects.create(document=document, workspace_role=subteam, role=grant_role)

    def delegate():
        arguments = dict(verified=tokens[2], organisation_id=org.id, request_id=str(uuid4()))
        if operation == "assign":
            return iam.assign_roles(
                **arguments, membership_id=members[3].id, role_ids=[str(subteam.id)]
            )
        return iam.delete_role(**arguments, role_id=subteam.id)

    with pytest.raises(RefusalError) as denied:
        delegate()
    assert denied.value.status == 403
    own_grant = DocumentGrant.objects.create(
        document=document, membership=members[2], role="viewer"
    )
    if grant_role == "editor":
        with pytest.raises(RefusalError):
            delegate()
        own_grant.role = "editor"
        own_grant.save(update_fields=["role"])
    delegate()


def test_ancestor_restrictions_cap_document_delegation(world):
    org, workspace, members, tokens = world
    ceiling = make_role(workspace, "manager", 50, permissions=["manage_roles"])
    WorkspaceMemberRole.objects.create(workspace=workspace, membership=members[2], role=ceiling)
    subteam = make_role(workspace, "subteam", 10, kind="subteam")
    parent = Document.objects.create(
        workspace=workspace, creator=members[0], title="Parent", visibility="restricted"
    )
    child = Document.objects.create(
        workspace=workspace, creator=members[0], title="Child", parent=parent
    )
    DocumentRoleGrant.objects.create(document=child, workspace_role=subteam, role="editor")
    DocumentGrant.objects.create(document=child, membership=members[2], role="editor")
    with pytest.raises(RefusalError):
        iam.assign_roles(
            verified=tokens[2],
            organisation_id=org.id,
            membership_id=members[3].id,
            role_ids=[str(subteam.id)],
            request_id=str(uuid4()),
        )


def second_workspace():
    with transaction.atomic():
        slug = "other-" + uuid4().hex[:12]
        org = Organisation.objects.create(
            slug=slug,
            realm=slug,
            name="Other",
            issuer=f"https://identity.example.org/realms/{slug}",
            state="active",
        )
        owner = User.objects.create(email=f"owner@{slug}.example.org")
        Membership.objects.create(
            user=owner,
            organisation=org,
            role="org_owner",
            state="active",
            accepted_at=timezone.now(),
        )
        SlugReservation.objects.create(
            organisation=org, slug=slug, state="permanent", protected_at=timezone.now()
        )
        return Workspace.objects.create(organisation=org)


@pytest.mark.parametrize("state", ["foreign", "revoked", "expired", "active"])
def test_guest_restriction_requires_active_target_organisation_grant(world, state, monkeypatch):
    org, workspace, members, _ = world
    user = User.objects.create(email="guest@synthetic.example.org")
    identity = Identity.objects.create(
        user=user,
        organisation=org,
        issuer=org.issuer,
        realm=org.realm,
        subject=str(uuid4()),
        email=user.email,
    )
    target = second_workspace() if state == "foreign" else workspace
    channel = Channel.objects.create(workspace=target, name="guest", kind="text", position=0)
    now = timezone.now()
    SingleChannelGuestGrant.objects.create(
        organisation_id=target.organisation_id,
        guest_identity=identity,
        single_channel=channel,
        matrix_user_id="@guest:example.org",
        matrix_room_id="!guest:example.org",
        expires_at=now + timedelta(days=1),
        revoked_at=now if state == "revoked" else None,
    )
    if state == "expired":
        monkeypatch.setattr(bridges.timezone, "now", lambda: now + timedelta(days=2))
    if state in {"revoked", "expired"}:
        # Pure guests without active membership stay fenced even after grant revocation/expiry.
        assert bridges.is_guest_identity(identity_id=identity.id) is True
        Membership.objects.create(
            user=user,
            organisation=org,
            role="org_member",
            state="active",
            accepted_at=now,
        )
        assert bridges.is_guest_identity(identity_id=identity.id) is False
    else:
        assert bridges.is_guest_identity(identity_id=identity.id) is (state == "active")


@pytest.mark.parametrize("operation", ["preview", "replay_matrix"])
def test_unauthorized_import_never_parses_archive(world, monkeypatch, operation):
    org, _, _, tokens = world
    parse = Mock(side_effect=AssertionError("archive must not be parsed"))
    monkeypatch.setattr(imports, "parse", parse)
    kwargs = {"channel_map": {"C1": uuid4()}} if operation == "replay_matrix" else {}
    with pytest.raises(ExtensionRefusedError) as denied:
        getattr(imports, operation)(
            verified=tokens[3], organisation_id=org.id, source="slack", raw=b"hostile", **kwargs
        )
    assert denied.value.status == 403
    parse.assert_not_called()


def queue_row(workspace, member, channel, key):
    batch = ImportBatch.objects.create(
        workspace=workspace, creator=member, source="slack", archive_sha256=uuid4().hex * 2
    )
    return ImportedObject.objects.create(
        workspace=workspace,
        batch=batch,
        channel=channel,
        source="slack",
        external_key=key,
        source_sha256="a" * 64,
        matrix_txn_id="kodera-imp-" + uuid4().hex,
        replay_state="queued_matrix",
        replay_payload={"body": key},
    )


def test_one_transport_failure_quarantines_only_its_row(world, monkeypatch):
    org, workspace, members, _ = world
    channel = Channel.objects.create(workspace=workspace, name="history", kind="text", position=0)
    failed = queue_row(workspace, members[1], channel, "bad")
    ready = queue_row(workspace, members[1], channel, "good")

    def lock_row(*, object_id):
        row = ImportedObject.objects.select_for_update().select_related("batch").get(id=object_id)
        batch = ImportBatch.objects.select_for_update().get(id=row.batch_id)
        return org.id, batch, row, channel

    monkeypatch.setattr(imports, "_lock_and_verify_batch_creator_authority", lock_row)
    transport = Mock()
    transport.send_message.side_effect = [RuntimeError("synthetic failure"), "$delivered"]
    result = imports.drain_queued_matrix_imports(
        matrix_transport=transport, room_map={channel.id: "!room:example.org"}
    )
    assert result == {"replayed": 1, "skipped_unready": 0, "obsoleted": 0, "failed": 1}
    failed.refresh_from_db()
    ready.refresh_from_db()
    failed.batch.refresh_from_db()
    assert failed.replay_state == "obsolete" and failed.replay_payload is None
    assert failed.batch.report["failed_messages"] == 1
    assert not failed.batch.report["complete"]
    assert ready.replay_state == "replayed"


def test_unready_tenant_cannot_fill_global_drain(world, monkeypatch):
    _, workspace, members, _ = world
    channel = Channel.objects.create(workspace=workspace, name="unready", kind="text", position=0)
    for number in range(25):
        queue_row(workspace, members[1], channel, str(number))
    other = second_workspace()
    ready_channel = Channel.objects.create(workspace=other, name="ready", kind="text", position=0)
    # The tenant-specific admission seam is independent of candidate selection here.
    other_member = Membership.objects.create(
        organisation_id=other.organisation_id,
        user_id=members[1].user_id,
        role="org_admin",
        state="active",
        accepted_at=timezone.now(),
    )
    ready = queue_row(other, other_member, ready_channel, "ready")
    monkeypatch.setattr(
        imports,
        "_lock_and_verify_batch_creator_authority",
        lambda **kw: (
            other.organisation_id,
            ready.batch,
            ImportedObject.objects.get(id=kw["object_id"]),
            ready_channel,
        ),
    )
    transport = Mock()
    transport.resolve_channel_room.side_effect = lambda channel_id: (
        "!ready:example.org" if channel_id == ready_channel.id else None
    )
    transport.send_message.return_value = "$ready"
    result = imports.drain_queued_matrix_imports(matrix_transport=transport)
    assert result["replayed"] == 1 and result["skipped_unready"] == 24
    ready.refresh_from_db()
    assert ready.replay_state == "replayed"


@pytest.mark.parametrize("position", [50, 60])
def test_vip_tier_cannot_bind_role_at_or_above_admin_ceiling(world, monkeypatch, position):
    org, workspace, members, tokens = world
    ceiling = make_role(workspace, "admin", 50)
    WorkspaceMemberRole.objects.create(workspace=workspace, membership=members[1], role=ceiling)
    writer = Mock()
    monkeypatch.setattr(vip_connect, "create_vip_tier_offer", writer)
    target = ceiling if position == 50 else make_role(workspace, "higher", position)
    payload = {"granted_channel_ids": [str(uuid4())], "granted_workspace_role_id": str(target.id)}
    with pytest.raises(BillingForbiddenError):
        monetization_services.create_vip_tier_for_caller(
            verified=tokens[1], organisation_id=org.id, payload=payload
        )
    writer.assert_not_called()
    lower = make_role(workspace, "vip", 10)
    writer.return_value = Mock(
        id=uuid4(),
        code="vip",
        name="VIP",
        billing_period="monthly",
        currency="EUR",
        price_excl_vat_minor=100,
        granted_workspace_role_id=lower.id,
        granted_channel_ids=[],
        active=True,
    )
    monetization_services.create_vip_tier_for_caller(
        verified=tokens[1],
        organisation_id=org.id,
        payload={**payload, "granted_workspace_role_id": str(lower.id)},
    )
    writer.assert_called_once()


@pytest.mark.parametrize("overlap", ["none", "future", "permanent"])
def test_expiration_reconciliation_is_bounded_and_preserves_overlapping_pass(
    world, monkeypatch, overlap
):
    org, workspace, members, _ = world
    role = make_role(workspace, "vip", 10)
    account = CreatorConnectAccount.objects.create(
        organisation=org,
        workspace=workspace,
        stripe_platform_account_id="acct_synthetic",
        operation_idempotency_key="synthetic",
        seller_legal_name="Synthetic",
        tax_residence_country="FR",
    )
    tier = VipTierOffer.objects.create(
        organisation=org,
        workspace=workspace,
        connect_account=account,
        code="vip",
        name="VIP",
        price_excl_vat_minor=100,
        granted_workspace_role_id=role.id,
    )
    now = timezone.now()
    for index in range(2 if overlap == "none" else 3):
        VipMembershipEntitlement.objects.create(
            organisation=org,
            workspace=workspace,
            tier=tier,
            membership_id=members[3].id,
            customer_kind="b2b",
            buyer_country="FR",
            vat_regime="fr_standard",
            vat_rate_bp=0,
            gross_excl_vat_minor=100,
            vat_amount_minor=0,
            total_incl_vat_minor=100,
            application_fee_amount_minor=10,
            state="active",
            activated_at=now - timedelta(days=3),
            expires_at=(None if overlap == "permanent" else now + timedelta(days=1))
            if index == 2
            else now - timedelta(days=1),
            idempotency_key=str(index),
            request_sha256="a" * 64,
        )
    holds = []
    monkeypatch.setattr(
        vip_connect,
        "sync_vip_member_entitlement",
        lambda **kwargs: holds.append(kwargs["should_hold_role"]),
    )
    assert vip_connect.reconcile_vip_entitlement_expirations(limit=1) == 1
    assert VipMembershipEntitlement.objects.filter(state="expired").count() == 1
    assert vip_connect.reconcile_vip_entitlement_expirations(limit=1) == 1
    assert vip_connect.reconcile_vip_entitlement_expirations(limit=1) == 0
    assert holds == [overlap != "none", overlap != "none"]
