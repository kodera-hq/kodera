"""Bounded declarative community rules and a zero-mutation simulator."""

from __future__ import annotations

import hashlib
import json
import re
from typing import Any
from urllib.parse import urlsplit
from uuid import UUID

from django.db import transaction
from django.utils import timezone

from apps.billing.selectors import has_active_subscription
from apps.billing.switch import billing_enabled
from apps.workspaces.selectors import lock_workspace, workspace_role_policies

from . import services
from .agent_principals import canonical_ids, public_channels, text
from .models import CommunityAutomationRule, MarketplaceEntitlement
from .wire import ExtensionRefusedError

KINDS = frozenset({"onboarding", "moderation", "scheduled_digest", "slash_command"})
COMMAND = re.compile(r"/[a-z][a-z0-9-]{1,31}\Z")
HOST = re.compile(
    r"(?=.{1,253}\Z)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*\Z"
)
# A positive allowlist also rejects future privileged capabilities by default.
ASSIGNABLE_PERMISSIONS = frozenset(
    {
        "channel.history",
        "channel.view",
        "file.delete_own",
        "file.read",
        "file.upload",
        "media.connect",
        "media.share",
        "media.speak",
        "media.video",
        "message.delete_own",
        "message.edit_own",
        "message.post",
        "message.react",
        "message.reply",
        "message.search",
    }
)
INVALID = "community_automation_config_invalid"


def _integer(value: Any, maximum: int) -> int:
    if type(value) is not int or not 0 <= value <= maximum:
        raise ExtensionRefusedError(INVALID, 422)
    return value


def _strings(value: Any, maximum: int, length: int, *, minimum: int = 1) -> list[str]:
    if not isinstance(value, list) or len(value) > maximum:
        raise ExtensionRefusedError(INVALID, 422)
    out = [text(item, length, INVALID) for item in value]
    if any(len(item) < minimum for item in out):
        raise ExtensionRefusedError(INVALID, 422)
    return out


def _channels(workspace_id: UUID, ids: Any, maximum: int = 20) -> list[str]:
    return public_channels(
        workspace_id,
        ids,
        maximum=maximum,
        reason="community_automation_channels_invalid",
        confidential_reason="community_automation_confidential_channel_forbidden",
    )


def validate_config(*, workspace_id: UUID, kind: str, config: Any) -> dict[str, Any]:
    if not isinstance(config, dict):
        raise ExtensionRefusedError(INVALID, 422)
    # Validate the closed shape before JSON encoding: nested executable structures never enter evaluation.
    fields = {
        "onboarding": {"welcomeTemplate", "checklistItems", "assignableRoleIds"},
        "moderation": {
            "blockedDomains",
            "blockedTerms",
            "maxLinksPerMessage",
            "maxMentionsPerMessage",
            "action",
        },
        "scheduled_digest": {"cadence", "hourUtc", "headline", "includeChannelIds"},
        "slash_command": {"command", "description", "responseTemplate", "ephemeral"},
    }
    if not isinstance(kind, str) or kind not in KINDS or set(config) != fields[kind]:
        raise ExtensionRefusedError(INVALID, 422)
    out: dict[str, Any]
    if kind == "onboarding":
        roles = canonical_ids(config["assignableRoleIds"], 10, INVALID, minimum=0)
        rows = workspace_role_policies(workspace_id=workspace_id, role_ids=roles)
        if len(rows) != len(roles) or any(
            r_kind != "role"
            or r_slug in {"admin", "owner", "moderator", "org_admin", "org_owner"}
            or not isinstance(r_perms, list)
            or any(not isinstance(p, str) or p not in ASSIGNABLE_PERMISSIONS for p in r_perms)
            for _, r_kind, r_slug, r_perms in rows
        ):
            raise ExtensionRefusedError("community_automation_role_forbidden", 422)
        out = {
            "welcomeTemplate": text(config["welcomeTemplate"], 1000, INVALID, multiline=True),
            "checklistItems": _strings(config["checklistItems"], 8, 140),
            "assignableRoleIds": roles,
        }
    elif kind == "moderation":
        domains = [item.lower().rstrip(".") for item in _strings(config["blockedDomains"], 50, 253)]
        if any(not HOST.fullmatch(item) for item in domains):
            raise ExtensionRefusedError(INVALID, 422)
        action = config["action"]
        if not isinstance(action, str) or action not in {"flag", "quarantine", "reject"}:
            raise ExtensionRefusedError(INVALID, 422)
        out = {
            "blockedDomains": sorted(set(domains)),
            "blockedTerms": sorted(
                {
                    text(item.lower(), 64, INVALID)
                    for item in _strings(config["blockedTerms"], 50, 64, minimum=2)
                }
            ),
            "maxLinksPerMessage": _integer(config["maxLinksPerMessage"], 20),
            "maxMentionsPerMessage": _integer(config["maxMentionsPerMessage"], 20),
            "action": action,
        }
    elif kind == "scheduled_digest":
        if config["cadence"] not in ("daily", "weekly"):
            raise ExtensionRefusedError(INVALID, 422)
        out = {
            "cadence": config["cadence"],
            "hourUtc": _integer(config["hourUtc"], 23),
            "headline": text(config["headline"], 140, INVALID),
            "includeChannelIds": _channels(workspace_id, config["includeChannelIds"]),
        }
    else:
        command = config["command"]
        if (
            not isinstance(command, str)
            or not COMMAND.fullmatch(command)
            or type(config["ephemeral"]) is not bool
        ):
            raise ExtensionRefusedError(INVALID, 422)
        out = {
            "command": command,
            "description": text(config["description"], 140, INVALID),
            "responseTemplate": text(config["responseTemplate"], 1000, INVALID, multiline=True),
            "ephemeral": config["ephemeral"],
        }
    if (
        len(
            json.dumps(out, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode(
                "utf-8"
            )
        )
        > 8192
    ):
        raise ExtensionRefusedError(INVALID, 422)
    return out


def rule_etag(row: CommunityAutomationRule) -> str:
    material = f"{row.id}:{row.updated_at.isoformat()}".encode()
    return f'"{hashlib.sha256(material).hexdigest()[:32]}"'


def serialize(row: CommunityAutomationRule) -> dict[str, Any]:
    return {
        "id": str(row.id),
        "workspaceId": str(row.workspace_id),
        "creatorMembershipId": str(row.creator_id),
        "channelId": str(row.channel_id) if row.channel_id else None,
        "name": row.name,
        "kind": row.kind,
        "enabled": row.enabled,
        "config": row.config,
        "revokedAt": row.revoked_at.isoformat() if row.revoked_at else None,
        "createdAt": row.created_at.isoformat(),
        "etag": rule_etag(row),
    }


def entitlement(*, organisation_id: UUID, workspace_id: UUID) -> dict[str, Any]:
    hosted = billing_enabled()
    unlocked = (
        not hosted
        or MarketplaceEntitlement.objects.filter(
            organisation_id=organisation_id, state="active", revoked_at__isnull=True
        ).exists()
        or has_active_subscription(organisation_id=organisation_id)
    )
    return {
        "hostedBillingEnabled": hosted,
        "starterLimit": 3,
        "maxRules": 25,
        "activeCount": CommunityAutomationRule.objects.filter(
            workspace_id=workspace_id, revoked_at__isnull=True
        ).count(),
        "unlimitedUnlocked": unlocked,
    }


@transaction.atomic
def list_rules(*, verified: Any, organisation_id: UUID) -> dict[str, Any]:
    workspace_id, _ = services.read_admin(verified, organisation_id)
    return {
        "rules": [
            serialize(row)
            for row in CommunityAutomationRule.objects.filter(workspace_id=workspace_id).order_by(
                "created_at", "id"
            )
        ],
        "entitlement": entitlement(organisation_id=organisation_id, workspace_id=workspace_id),
    }


def _audit(
    action: str, principal: Any, organisation_id: UUID, row: CommunityAutomationRule
) -> None:
    services.audit(
        action, principal, organisation_id, row.id, {"rule_id": str(row.id), "kind": row.kind}
    )


def _unique(
    workspace_id: UUID, kind: str, config: dict[str, Any], rule_id: UUID | None = None
) -> None:
    if kind != "slash_command":
        return
    rows = CommunityAutomationRule.objects.filter(
        workspace_id=workspace_id,
        kind=kind,
        config__command=config["command"],
        revoked_at__isnull=True,
    )
    if rule_id is not None:
        rows = rows.exclude(id=rule_id)
    if rows.exists():
        raise ExtensionRefusedError("community_automation_command_conflict", 409)


@transaction.atomic
def create_rule(
    *,
    verified: Any,
    organisation_id: UUID,
    name: str,
    kind: str,
    config: Any,
    channel_id: UUID | None = None,
    enabled: bool = True,
) -> dict[str, Any]:
    workspace_id, principal = services.admin(verified, organisation_id)
    lock_workspace(workspace_id=workspace_id)
    summary = entitlement(organisation_id=organisation_id, workspace_id=workspace_id)
    if summary["activeCount"] >= 25:
        raise ExtensionRefusedError("community_automation_rule_limit", 422)
    if summary["activeCount"] >= 3 and not summary["unlimitedUnlocked"]:
        raise ExtensionRefusedError("community_automation_entitlement_required", 402)
    name = text(name, 80, "community_automation_name_invalid")
    if type(enabled) is not bool:
        raise ExtensionRefusedError(INVALID, 422)
    config = validate_config(workspace_id=workspace_id, kind=kind, config=config)
    if channel_id is not None:
        _channels(workspace_id, [str(channel_id)])
    _unique(workspace_id, kind, config)
    row = CommunityAutomationRule.objects.create(
        organisation_id=organisation_id,
        workspace_id=workspace_id,
        creator_id=principal.membership_id,
        channel_id=channel_id,
        name=name,
        kind=kind,
        config=config,
        enabled=enabled,
    )
    _audit("community_automation_rule_created", principal, organisation_id, row)
    return serialize(row)


def _active(workspace_id: UUID, rule_id: UUID) -> CommunityAutomationRule:
    row = (
        CommunityAutomationRule.objects.select_for_update()
        .filter(workspace_id=workspace_id, id=rule_id, revoked_at__isnull=True)
        .first()
    )
    if row is None:
        raise ExtensionRefusedError("community_automation_rule_absent", 404)
    return row


@transaction.atomic
def update_rule(
    *,
    verified: Any,
    organisation_id: UUID,
    rule_id: UUID,
    if_match: tuple[str, ...] = ("*",),
    **changes: Any,
) -> dict[str, Any]:
    workspace_id, principal = services.admin(verified, organisation_id)
    if not changes or changes.keys() - {"name", "config", "enabled", "channel_id"}:
        raise ExtensionRefusedError(INVALID, 422)
    row = _active(workspace_id, rule_id)
    if "*" not in if_match and rule_etag(row) not in if_match:
        raise ExtensionRefusedError("precondition_failed", 412)
    if "name" in changes:
        row.name = text(changes["name"], 80, "community_automation_name_invalid")
    if "enabled" in changes:
        if type(changes["enabled"]) is not bool:
            raise ExtensionRefusedError(INVALID, 422)
        row.enabled = changes["enabled"]
    row.config = validate_config(
        workspace_id=workspace_id, kind=row.kind, config=changes.get("config", row.config)
    )
    if "channel_id" in changes:
        candidate_channel = changes["channel_id"]
        if candidate_channel is not None and not isinstance(candidate_channel, UUID):
            raise ExtensionRefusedError(INVALID, 422)
        row.channel_id = candidate_channel
    if row.channel_id is not None:
        _channels(workspace_id, [str(row.channel_id)])
    _unique(workspace_id, row.kind, row.config, row.id)
    row.save(update_fields=["name", "config", "enabled", "channel_id", "updated_at"])
    _audit("community_automation_rule_updated", principal, organisation_id, row)
    return serialize(row)


@transaction.atomic
def revoke_rule(*, verified: Any, organisation_id: UUID, rule_id: UUID) -> None:
    workspace_id, principal = services.admin(verified, organisation_id)
    row = _active(workspace_id, rule_id)
    row.revoked_at = timezone.now()
    row.save(update_fields=["revoked_at", "updated_at"])
    _audit("community_automation_rule_revoked", principal, organisation_id, row)


def _message_facts(body: str) -> tuple[str, list[str], int, int]:
    lowered = body.lower()
    hosts: list[str] = []
    links = 0
    # Fixed prefix scans, bounded rule/term counts and bounded literal lengths make evaluation O(n).
    for match in re.finditer(r"https?://[^\s<>]+", lowered):
        links += 1
        try:
            host = urlsplit(match.group().rstrip('.,;!?)"]}')).hostname
        except ValueError:
            host = None
        if host:
            hosts.append(host.rstrip("."))
    return lowered, hosts, links, lowered.count("@")


@transaction.atomic
def evaluate_rules(
    *,
    verified: Any,
    organisation_id: UUID,
    event_type: str,
    channel_id: UUID | None = None,
    message_body: str = "",
    slash_command: str = "",
) -> dict[str, Any]:
    workspace_id, _ = services.read_admin(verified, organisation_id)
    if (
        event_type not in ("member_joined", "message_posted", "slash_command")
        or not isinstance(message_body, str)
        or len(message_body) > 4000
        or not isinstance(slash_command, str)
        or len(slash_command) > 33
    ):
        raise ExtensionRefusedError("community_automation_event_invalid", 422)
    if channel_id is not None:
        _channels(workspace_id, [str(channel_id)])
    lowered, hosts, links, mentions = _message_facts(message_body)
    result: dict[str, Any] = {
        "decision": "allow",
        "matchedRules": [],
        "onboardingPreview": [],
        "commandResponse": None,
    }
    priority = {"allow": 0, "flag": 1, "quarantine": 2, "reject": 3}
    rows = CommunityAutomationRule.objects.filter(
        workspace_id=workspace_id, revoked_at__isnull=True, enabled=True
    ).order_by("created_at", "id")
    for row in rows:
        if row.channel_id is not None and row.channel_id != channel_id:
            continue
        # Revalidate referenced roles and every channel, including digest sources, at simulation time.
        try:
            config = validate_config(workspace_id=workspace_id, kind=row.kind, config=row.config)
        except ExtensionRefusedError:
            continue
        action: str | None = None
        if row.kind == "onboarding" and event_type == "member_joined":
            result["onboardingPreview"].append({"ruleId": str(row.id), **config})
            action = "preview"
        elif (
            row.kind == "slash_command"
            and event_type == "slash_command"
            and slash_command == config["command"]
        ):
            result["commandResponse"] = {
                "ruleId": str(row.id),
                "body": config["responseTemplate"],
                "ephemeral": config["ephemeral"],
            }
            action = "respond"
        elif row.kind == "moderation" and event_type == "message_posted":
            if (
                links > config["maxLinksPerMessage"]
                or mentions > config["maxMentionsPerMessage"]
                or any(term in lowered for term in config["blockedTerms"])
                or any(
                    host == domain or host.endswith("." + domain)
                    for host in hosts
                    for domain in config["blockedDomains"]
                )
            ):
                action = config["action"]
                if priority[action] > priority[result["decision"]]:
                    result["decision"] = action
        if action:
            result["matchedRules"].append(
                {"id": str(row.id), "name": row.name, "kind": row.kind, "action": action}
            )
    return result
