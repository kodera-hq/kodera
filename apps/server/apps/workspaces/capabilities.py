"""Authoritative caller capability evaluators shared by `getWorkspace` and write endpoints.

Keeping both workspace-level capabilities (`can_manage_workspace`, `can_create_channel`,
`can_invite_to_workspace`) and per-channel `can_invite_to_channel` in one pure module ensures
`GET /api/v1/organisations/{organisation_id}/workspace` rendering advice and server-side
authorisation (`createWorkspaceInviteLink`, `createChannel`, structural administration) never
diverge, with zero extra per-channel database queries on workspace reads. Every evaluator fails
closed for staff tokens, inactive organisations, missing direct tenant access, paused invites,
and non-invitable channel lifecycles.
"""

from apps.orgs.actor_selectors import TenantCaller

CUSTOMER_LANE = "customer"
ADMINISTERING_ROLES = frozenset({"org_owner", "org_admin"})
INVITABLE_CHANNEL_LIFECYCLES = frozenset({"active", "provisioning"})


def can_manage_workspace(
    *,
    caller: TenantCaller,
    lane: str = CUSTOMER_LANE,
    direct_tenant_access: bool = True,
) -> bool:
    """Whether `caller` may administer the workspace right now (matches `administration.begin`)."""
    return (
        lane == CUSTOMER_LANE
        and direct_tenant_access is True
        and caller.organisation_state == "active"
        and caller.role in ADMINISTERING_ROLES
    )


def can_create_channel(
    *,
    caller: TenantCaller,
    allow_member_channel_creation: bool,
    lane: str = CUSTOMER_LANE,
    direct_tenant_access: bool = True,
) -> bool:
    """Whether `caller` may create a channel now (matches `createChannel`)."""
    if lane != CUSTOMER_LANE or direct_tenant_access is not True:
        return False
    if caller.organisation_state != "active":
        return False
    if caller.role in ADMINISTERING_ROLES:
        return True
    return caller.role == "org_member" and allow_member_channel_creation is True


def can_invite_to_workspace(
    *,
    caller: TenantCaller,
    invites_paused: bool,
    lane: str = CUSTOMER_LANE,
) -> bool:
    """Whether `caller` may create a workspace invite link now (`createWorkspaceInviteLink`)."""
    return (
        lane == CUSTOMER_LANE
        and caller.organisation_state == "active"
        and caller.role in ADMINISTERING_ROLES
        and invites_paused is False
    )


def can_invite_to_channel(
    *,
    caller: TenantCaller,
    invites_paused: bool,
    channel_lifecycle: str,
    caller_can_view_channel: bool,
    lane: str = CUSTOMER_LANE,
) -> bool:
    """Whether `caller` may create a channel-scoped invite link now (`createWorkspaceInviteLink`)."""
    return (
        can_invite_to_workspace(
            caller=caller,
            invites_paused=invites_paused,
            lane=lane,
        )
        and channel_lifecycle in INVITABLE_CHANNEL_LIFECYCLES
        and caller_can_view_channel is True
    )
