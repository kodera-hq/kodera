"""Authoritative tenant Matrix sender resolution bound to current channel visibility."""

from __future__ import annotations

import re
from collections.abc import Callable, Collection, Sequence
from typing import Any
from urllib.parse import urlsplit
from uuid import UUID

from django.conf import settings
from django.db.models import Q

from apps.identity.selectors import realm_subjects, subjects_of_users, users_by_lowered_subject
from apps.orgs.selectors import (
    active_membership_ids_by_user,
    current_members,
    organisation_is_default_community,
    organisation_plan_tier_state,
)
from apps.tenancy.selectors import (
    has_provisioned_shared_messaging_tenant,
    messaging_tenant_slugs,
    newest_tenant_not_deleted,
)

from .channel_access import Access, may_view
from .models import WorkspaceMemberRestriction

MAX_RESOLVE_SENDERS = 50
MAX_MATRIX_USER_ID_LEN = 255
# The localpart grammar the tenant agent provisions accounts with (tenant_agent/synapse.py).
_LOCALPART = re.compile(r"[a-z0-9._=\-/+]{1,255}")
_TENANT_APP_SUBDOMAIN_LABELS = frozenset({"visio", "docs", "drive", "messaging", "grist"})


def parse_matrix_mxid(raw_user_id: str) -> tuple[str, str] | None:
    """Parse a strict Matrix user ID (`@localpart:server`) or return `None` when malformed."""
    if (
        not isinstance(raw_user_id, str)
        or not 4 <= len(raw_user_id) <= MAX_MATRIX_USER_ID_LEN
        or not raw_user_id.startswith("@")
        or ":" not in raw_user_id
        or any(ord(ch) <= 32 or ord(ch) >= 127 for ch in raw_user_id)
    ):
        return None
    localpart, _, server = raw_user_id[1:].partition(":")
    server_clean = server.lower()
    if not localpart or not server_clean:
        return None
    return localpart, server_clean


def authoritative_matrix_domains(
    organisation_id: UUID,
    *,
    tenant_lookup: Callable[[UUID], Any] | None = None,
) -> frozenset[str]:
    """Return the exact authoritative Matrix homeserver domains owned by `organisation_id`'s tenant.

    Per ADR-0023, ONLY the tenant slug names a tenant's Matrix homeserver (`{tenant.slug}.*`),
    never `organisation.slug`. Supports production (`kodera.io`), configured
    `KODERA_MATRIX_DOMAIN_SUFFIX`, staging `KODERA_TENANT_APP_URLS` templates, and community
    self-hosted `KODERA_CONSOLE_ORIGINS`.
    """
    domains: set[str] = set()
    configured_server = getattr(settings, "KODERA_SYNAPSE_SERVER_NAME", "")
    if isinstance(configured_server, str) and configured_server.strip():
        plan_state = organisation_plan_tier_state(organisation_id=organisation_id)
        if organisation_is_default_community(organisation_id=organisation_id) or (
            plan_state is not None and plan_state[0]
        ):
            domains.add(configured_server.strip().lower())

    domain_suffix = getattr(settings, "KODERA_MATRIX_DOMAIN_SUFFIX", "kodera.io")
    clean_suffix = (
        domain_suffix.strip().lower().lstrip(".")
        if isinstance(domain_suffix, str) and domain_suffix.strip()
        else "kodera.io"
    )

    lookup = newest_tenant_not_deleted if tenant_lookup is None else tenant_lookup
    tenant = lookup(organisation_id)
    tenant_slug = getattr(tenant, "slug", "") if tenant is not None else ""
    if not isinstance(tenant_slug, str) or not tenant_slug.strip():
        return frozenset(domains)

    clean_slug = tenant_slug.strip().lower()
    candidate_suffixes: set[str] = {clean_suffix}

    app_urls = getattr(settings, "KODERA_TENANT_APP_URLS", None)
    if isinstance(app_urls, dict):
        for template in app_urls.values():
            if not isinstance(template, str) or "{slug}" not in template:
                continue
            rendered_host = (
                (urlsplit(template.replace("{slug}", clean_slug)).hostname or "").strip().lower()
            )
            rest = ""
            if rendered_host.startswith(f"{clean_slug}."):
                rest = rendered_host.removeprefix(f"{clean_slug}.")
            elif rendered_host.startswith(f"{clean_slug}-"):
                _prefix, _, after_first_dot = rendered_host.partition(".")
                rest = after_first_dot
            if not rest:
                continue
            first_label, _, parent_zone = rest.partition(".")
            if first_label in _TENANT_APP_SUBDOMAIN_LABELS and "." in parent_zone:
                candidate_suffixes.add(parent_zone)
            else:
                candidate_suffixes.add(rest)

    console_origins = getattr(settings, "KODERA_CONSOLE_ORIGINS", None)
    if isinstance(console_origins, str) and console_origins.strip():
        for raw_origin in console_origins.split(","):
            origin = raw_origin.strip()
            if not origin:
                continue
            origin_host = (urlsplit(origin).hostname or "").strip().lower()
            if origin_host.startswith(f"{clean_slug}."):
                rest = origin_host.removeprefix(f"{clean_slug}.")
                if rest:
                    candidate_suffixes.add(rest)

    for suffix in candidate_suffixes:
        domains.add(f"{clean_slug}.{suffix}")
        domains.add(f"matrix.{clean_slug}.{suffix}")

    return frozenset(domains)


def subject_to_membership_maps(
    organisation_id: UUID,
    *,
    memberships_by_user_lookup: Callable[..., dict[UUID, UUID]] | None = None,
    realm_subjects_lookup: Callable[..., Any] | None = None,
) -> tuple[dict[str, UUID], dict[str, UUID]]:
    """Build exact and unambiguous lowercased OIDC subject -> active membership UUID maps."""
    memberships_lookup = (
        active_membership_ids_by_user
        if memberships_by_user_lookup is None
        else memberships_by_user_lookup
    )
    subjects_lookup = realm_subjects if realm_subjects_lookup is None else realm_subjects_lookup
    user_to_membership = memberships_lookup(organisation_id=organisation_id)
    exact_map: dict[str, UUID] = {}
    lower_map: dict[str, UUID] = {}
    ambiguous_lower: set[str] = set()

    for user_id, subject, usable in subjects_lookup(organisation_id=organisation_id):
        if not usable or not subject or subject.startswith("erased:"):
            continue
        mem_id = user_to_membership.get(user_id)
        if mem_id is None:
            continue
        exact_map[subject] = mem_id
        lowered = subject.lower()
        existing = lower_map.get(lowered)
        if existing is None and lowered not in ambiguous_lower:
            lower_map[lowered] = mem_id
        elif existing != mem_id:
            lower_map.pop(lowered, None)
            ambiguous_lower.add(lowered)

    if ambiguous_lower:
        exact_map = {
            subj: mem_id
            for subj, mem_id in exact_map.items()
            if subj.lower() not in ambiguous_lower
        }

    return exact_map, lower_map


def matrix_server_name(organisation_id: UUID) -> str | None:
    """The one homeserver name new Matrix user IDs of `organisation_id` carry, or `None`.

    `authoritative_matrix_domains` accepts every domain a sender may arrive with; this names the
    single domain Core may write. ADR-0023: `{tenant slug}.{matrix domain}`, except for shared-realm
    and default-community organisations, which live on the operator's own homeserver. Without that
    operator setting the shared homeserver is unknown here, so no name is guessed. Nor is one before
    a tenant with messaging is provisioned, or while the organisation has several homeservers.
    """
    plan_state = organisation_plan_tier_state(organisation_id=organisation_id)
    if plan_state is None:
        return None
    slugs = messaging_tenant_slugs(organisation_id)
    has_shared = has_provisioned_shared_messaging_tenant(organisation_id)
    if plan_state[0] or organisation_is_default_community(organisation_id=organisation_id):
        if slugs or not has_shared:
            return None
        configured_server = getattr(settings, "KODERA_SYNAPSE_SERVER_NAME", "")
        return (configured_server or "").strip().lower() or None
    suffix = (getattr(settings, "KODERA_MATRIX_DOMAIN_SUFFIX", "") or "").strip().lower()
    if has_shared or len(slugs) != 1 or not suffix.lstrip("."):
        return None
    (slug,) = slugs
    return f"{slug}.{suffix.lstrip('.')}"


def matrix_user_ids_by_user(organisation_id: UUID, user_ids: Collection[UUID]) -> dict[UUID, str]:
    """Each person's Matrix user ID in `organisation_id`, omitting anyone it cannot name exactly.

    The localpart is the lowercased OIDC subject, as the tenant agent provisions it. Disabled
    identities still resolve, because their past messages stay in timelines. A person with several
    candidate subjects, a subject two people share once lowercased, an erased subject and a subject
    that is not a localpart are all omitted: a wrong ID would hide someone else's messages.
    """
    wanted = set(user_ids)
    if not wanted:
        return {}
    server_name = matrix_server_name(organisation_id)
    if server_name is None:
        return {}
    usable: dict[UUID, set[str]] = {}
    recorded: dict[UUID, set[str]] = {}
    for user_id, subject, is_usable in subjects_of_users(
        organisation_id=organisation_id, user_ids=wanted
    ):
        localpart = subject.lower()
        recorded.setdefault(user_id, set()).add(localpart)
        if is_usable:
            usable.setdefault(user_id, set()).add(localpart)

    candidates: dict[UUID, str] = {}
    for user_id, localparts in recorded.items():
        choices = usable.get(user_id, localparts)
        if len(choices) != 1:
            continue
        (localpart,) = choices
        if (
            _LOCALPART.fullmatch(localpart)
            and len(f"@{localpart}:{server_name}") <= MAX_MATRIX_USER_ID_LEN
        ):
            candidates[user_id] = localpart
    if not candidates:
        return {}

    # Someone outside `user_ids` may share a localpart, so ask the whole realm about these alone.
    owners = users_by_lowered_subject(
        organisation_id=organisation_id, lowered_subjects=set(candidates.values())
    )
    return {
        user_id: f"@{localpart}:{server_name}"
        for user_id, localpart in candidates.items()
        if owners.get(localpart) == {user_id}
    }


def resolve_visible_matrix_senders(
    *,
    workspace_id: UUID,
    organisation_id: UUID,
    channel_access: Access,
    authority_revision: int,
    matrix_user_ids: Sequence[str],
    tenant_lookup: Callable[[UUID], Any] | None = None,
) -> dict[str, str]:
    """Resolve authoritative Matrix user IDs to active membership UUIDs visible in `channel_access`.

    Unknown, malformed, foreign-domain, inactive, banned/kicked, or non-visible senders are omitted
    silently. Matched entries are keyed by the exact requested Matrix user ID string.
    """
    unique_ids = tuple(dict.fromkeys(matrix_user_ids))
    if not unique_ids:
        return {}

    authoritative_domains = authoritative_matrix_domains(
        organisation_id, tenant_lookup=tenant_lookup
    )
    if not authoritative_domains:
        return {}

    active_org_members = current_members(organisation_id=organisation_id)
    excluded_members = set(
        WorkspaceMemberRestriction.objects.filter(workspace_id=workspace_id)
        .filter(Q(banned=True) | Q(kicked=True))
        .values_list("membership_id", flat=True)
    )
    exact_map, lower_map = subject_to_membership_maps(organisation_id)

    resolved: dict[str, str] = {}
    visibility_cache: dict[UUID, bool] = {}

    for raw_uid in unique_ids:
        parsed = parse_matrix_mxid(raw_uid)
        if parsed is None:
            continue
        localpart, server_domain = parsed
        if server_domain not in authoritative_domains:
            continue
        matched_id = exact_map.get(localpart)
        if matched_id is None:
            matched_id = lower_map.get(localpart.lower())
        if (
            matched_id is None
            or matched_id not in active_org_members
            or matched_id in excluded_members
        ):
            continue
        visible = visibility_cache.get(matched_id)
        if visible is None:
            visible = may_view(
                channel_access,
                organisation_id=organisation_id,
                membership_id=matched_id,
                authority_revision=authority_revision,
            )
            visibility_cache[matched_id] = visible
        if not visible:
            continue
        resolved[raw_uid] = str(matched_id)

    return resolved
