"""Exact additive objects owned by the granular workspace administration migrations."""

TABLES = frozenset(
    {
        "workspaces_workspacerole",
        "workspaces_workspacememberrole",
        "workspaces_workspacechannelroleoverride",
    }
)
FUNCTIONS = frozenset(
    {
        ("workspace_iam_permissions", "value jsonb"),
        ("workspace_iam_scope", ""),
        ("workspace_iam_cutoff_guard", ""),
        ("workspace_iam_erasure_hook", ""),
        ("workspace_iam_profile_guard", ""),
        ("workspace_iam_invite_guard", ""),
    }
)
SHARED = frozenset(
    {
        *(
            ("column", "workspaces_workspace", field)
            for field in (
                "description",
                "banner_preset",
                "icon_mxc",
                "traits",
                "arrivals_channel_id",
                "rules_channel_id",
                "moderator_updates_channel_id",
                "security_alerts_channel_id",
                "invites_paused",
            )
        ),
        ("column", "workspaces_workspaceinvitelink", "auto_role_ids"),
        ("column", "workspaces_workspaceinvitelink", "created_by_id"),
        (
            "constraint",
            "workspaces_workspaceinvitelink",
            "workspaces_workspace_created_by_id_bf7e7378_fk_orgs_memb",
        ),
        (
            "index",
            "workspaces_workspaceinvitelink",
            "workspaces_workspaceinvitelink_created_by_id_bf7e7378",
        ),
        ("trigger", "workspaces_workspace", "workspace_iam_profile_guard"),
        ("trigger", "workspaces_workspaceinvitelink", "workspace_iam_invite_guard"),
        ("trigger", "orgs_privacyerasure", "aa_03_workspace_iam_erasure"),
        *(("trigger", table, "aa_privacy_cutoff") for table in TABLES),
    }
)


UX_OBJECTS = frozenset(
    {
        *(
            ("column", "workspaces_workspace", name)
            for name in (
                "display_name",
                "logo_url",
                "default_ui_mode",
                "default_channel_id",
                "allow_member_channel_creation",
                "allow_member_invites",
                "allow_link_previews",
            )
        ),
        ("function", "workspace_ux_guard", ""),
        ("trigger", "workspaces_workspace", "workspace_ux_guard"),
    }
)


def without_iam(objects):
    objects = without_category_overrides(objects)
    if ("column", "workspaces_workspace", "display_name") in objects:
        assert UX_OBJECTS <= objects.keys(), "workspace identity and UX inventory is incomplete"
        objects = {key: value for key, value in objects.items() if key not in UX_OBJECTS}
    # Historical lifecycle targets intentionally predate IAM. A partial current schema fails.
    present = any(key[1] in TABLES or key in SHARED for key in objects)
    if not present:
        return objects
    required = (
        SHARED
        | {("function", *item) for item in FUNCTIONS}
        | {("relation", table, table) for table in TABLES}
    )
    assert required <= objects.keys(), "granular workspace administration inventory is incomplete"
    return {
        key: value for key, value in objects.items() if key[1] not in TABLES and key not in required
    }


CONFIDENTIAL_OBJECTS = frozenset(
    {
        ("column", "workspaces_channel", "is_confidential"),
        ("constraint", "workspaces_channel", "channel_confidential_text_only"),
        ("trigger", "workspaces_channel", "channel_confidential_immutable"),
        ("function", "workspace_channel_confidential_immutable", ""),
    }
)


def without_confidential(objects):
    if ("column", "workspaces_channel", "is_confidential") not in objects:
        return objects
    assert CONFIDENTIAL_OBJECTS <= objects.keys(), (
        "confidential channel designation inventory is incomplete"
    )
    return {key: value for key, value in objects.items() if key not in CONFIDENTIAL_OBJECTS}


GOVERNANCE_TABLES = frozenset(
    {
        "workspaces_partnerchannelagreement",
        "workspaces_partnerchannelagreementrevision",
        "workspaces_singlechannelguestgrant",
        "workspaces_sessioneviction",
    }
)
GOVERNANCE_OBJECTS = frozenset(
    {
        *(("relation", table, table) for table in GOVERNANCE_TABLES),
        *(("trigger", table, "governance_scope") for table in GOVERNANCE_TABLES),
        ("function", "channel_governance_guard", ""),
    }
)


def without_governance(objects):
    if not any(key[1] in GOVERNANCE_TABLES for key in objects):
        return objects
    assert GOVERNANCE_OBJECTS <= objects.keys(), (
        "partner channel and guest governance inventory is incomplete"
    )
    return {
        key: value
        for key, value in objects.items()
        if key[1] not in GOVERNANCE_TABLES and key not in GOVERNANCE_OBJECTS
    }


CATEGORY_OVERRIDE_TABLE = "workspaces_workspacecategoryroleoverride"
CATEGORY_OVERRIDE_VIEW = "workspaces_effectivechannelroleoverride"
CATEGORY_OVERRIDE_SHARED = frozenset(
    {
        ("column", "workspaces_channel", "position_tombstone"),
        ("function", "workspace_category_override_scope", ""),
        ("function", "workspace_category_override_erasure", ""),
        ("trigger", "orgs_privacyerasure", "aa_02_workspace_category_erasure"),
    }
)
CATEGORY_OVERRIDE_REQUIRED = CATEGORY_OVERRIDE_SHARED | frozenset(
    {
        ("relation", CATEGORY_OVERRIDE_TABLE, CATEGORY_OVERRIDE_TABLE),
        ("relation", CATEGORY_OVERRIDE_VIEW, CATEGORY_OVERRIDE_VIEW),
        ("trigger", CATEGORY_OVERRIDE_TABLE, "workspace_category_override_scope"),
        ("trigger", CATEGORY_OVERRIDE_TABLE, "aa_privacy_cutoff"),
    }
)


def without_category_overrides(objects):
    # Historical lifecycle targets deliberately predate this optional, complete delta.
    if not any(
        key[1] in {CATEGORY_OVERRIDE_TABLE, CATEGORY_OVERRIDE_VIEW}
        or key in CATEGORY_OVERRIDE_SHARED
        for key in objects
    ):
        return objects
    assert CATEGORY_OVERRIDE_REQUIRED <= objects.keys(), "category override inventory is incomplete"
    result = {}
    for key, value in objects.items():
        if (
            key[1] in {CATEGORY_OVERRIDE_TABLE, CATEGORY_OVERRIDE_VIEW}
            or key in CATEGORY_OVERRIDE_SHARED
        ):
            continue
        if key[1:] == ("workspaces_channel", "channel_position_unique"):
            value = tuple(
                item.replace(", position_tombstone", "") if isinstance(item, str) else item
                for item in value
            )
        result[key] = value
    return result
