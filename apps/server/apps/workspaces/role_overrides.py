"""Batch resolution of live category defaults with per-channel role precedence."""

from collections.abc import Iterable
from uuid import UUID

from .models import Channel, WorkspaceCategoryRoleOverride, WorkspaceChannelRoleOverride

ENFORCED_CHANNEL_OVERRIDE_CAPABILITIES: dict[str, frozenset[str]] = {
    Channel.Kind.TEXT: frozenset({"channel.view", "message.post"}),
    Channel.Kind.AUDIO: frozenset({"channel.view", "message.post", "media.connect", "media.speak"}),
}
CATEGORY_OVERRIDE_CAPABILITIES = ENFORCED_CHANNEL_OVERRIDE_CAPABILITIES[Channel.Kind.AUDIO]
OverrideTuple = tuple[str, tuple[str, ...], tuple[str, ...]]


def effective_channel_overrides(
    workspace_id: UUID,
    channels: Iterable[tuple[UUID, UUID | None, str, str]] | None = None,
) -> dict[UUID, list[OverrideTuple]]:
    """Resolve `(id, category_id, kind, policy_mode)` in two override queries for a batch.

    Category capabilities apply only to inheriting children and are filtered by kind.
    A channel's allow/deny always wins over the category for the same role/capability.
    """
    if channels is None:
        channels = (
            Channel.objects.filter(workspace_id=workspace_id)
            .exclude(lifecycle=Channel.Lifecycle.DELETED)
            .values_list("id", "category_id", "kind", "policy_mode")
        )
    metadata = {pk: (category, kind, mode) for pk, category, kind, mode in channels}
    if not metadata:
        return {}
    category_ids = {
        category
        for category, _, mode in metadata.values()
        if category is not None and mode == Channel.PolicyMode.INHERIT
    }
    categories: dict[UUID, dict[str, tuple[set[str], set[str]]]] = {}
    if category_ids:
        for category_id, role_id, allow, deny in WorkspaceCategoryRoleOverride.objects.filter(
            workspace_id=workspace_id, category_id__in=category_ids
        ).values_list("category_id", "role_id", "allow", "deny"):
            categories.setdefault(category_id, {})[str(role_id)] = (set(allow), set(deny))
    merged: dict[UUID, dict[str, tuple[set[str], set[str]]]] = {}
    for pk, (category, kind, mode) in metadata.items():
        allowed = ENFORCED_CHANNEL_OVERRIDE_CAPABILITIES.get(kind, frozenset())
        merged[pk] = (
            {
                role: (allow & allowed, deny & allowed)
                for role, (allow, deny) in categories.get(category, {}).items()
            }
            if category is not None and mode == Channel.PolicyMode.INHERIT
            else {}
        )
    for channel_id, role_id, allow, deny in WorkspaceChannelRoleOverride.objects.filter(
        workspace_id=workspace_id, channel_id__in=metadata
    ).values_list("channel_id", "role_id", "allow", "deny"):
        inherited_allow, inherited_deny = merged[channel_id].get(str(role_id), (set(), set()))
        merged[channel_id][str(role_id)] = (
            (inherited_allow - set(deny)) | set(allow),
            (inherited_deny - set(allow)) | set(deny),
        )
    return {
        pk: [
            (role, tuple(sorted(allow)), tuple(sorted(deny)))
            for role, (allow, deny) in sorted(roles.items())
            if allow or deny
        ]
        for pk, roles in merged.items()
    }
