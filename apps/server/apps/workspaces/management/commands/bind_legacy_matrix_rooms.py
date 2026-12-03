"""Bind verified pre-v12 Matrix rooms to workspace channels and queue reconciliation."""

import json
import os
from pathlib import Path
from typing import Any
from uuid import UUID

from django.core.management.base import BaseCommand, CommandError, CommandParser
from django.db import connection, transaction
from django.db.models import Q
from django.utils import timezone

from apps.engine_intents.channel_sets import ChannelSetError, _valid_matrix_room_id, normalise
from apps.engine_intents.models import EngineChannelSetHead
from apps.orgs.models import Organisation
from apps.workspaces.channel_sets import channel_set_input, emit_for, lock_workspace
from apps.workspaces.models import (
    Channel,
    PartnerChannelAgreement,
    SingleChannelGuestGrant,
    Workspace,
)


def _parse_uuid(raw: str) -> UUID:
    value = raw.strip()
    try:
        parsed = UUID(value)
    except (TypeError, ValueError, AttributeError):
        raise ValueError(f"invalid channel UUID: {raw!r}") from None
    if str(parsed) != value.lower():
        raise ValueError(f"invalid channel UUID: {raw!r}")
    return parsed


def _parse_bindings(
    bindings_file: str | None,
    channel_specs: list[str],
    *,
    scope_keys: tuple[str, ...] = (),
) -> dict[UUID, str]:
    merged: dict[UUID, str] = {}

    def record(raw_cid: Any, raw_room: Any) -> None:
        if not isinstance(raw_cid, str) or not isinstance(raw_room, str):
            raise ValueError("each binding must map a channel UUID string to a Matrix room ID")
        cid = _parse_uuid(raw_cid)
        room_id = raw_room.strip()
        if not _valid_matrix_room_id(room_id):
            raise ValueError(f"invalid Matrix room ID for channel {cid}: {raw_room!r}")
        existing = merged.get(cid)
        if existing is not None and existing != room_id:
            raise ValueError(f"conflicting room IDs supplied for channel {cid}")
        merged[cid] = room_id

    if bindings_file:
        path = Path(bindings_file)
        if not path.is_file():
            raise ValueError(f"bindings file does not exist: {bindings_file}")
        try:
            loaded = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            raise ValueError(f"unreadable bindings JSON: {exc}") from None
        if isinstance(loaded, dict) and isinstance(loaded.get("scopes"), dict):
            scopes_map = loaded["scopes"]
            selected = None
            for key in scope_keys:
                if key and key in scopes_map:
                    selected = scopes_map[key]
                    break
            if selected is None:
                raise ValueError("bindings file scopes map does not contain target organisation")
            loaded = selected
        elif isinstance(loaded, dict) and isinstance(loaded.get("bindings"), (dict, list)):
            loaded = loaded["bindings"]
        if isinstance(loaded, dict):
            for raw_cid, raw_room in loaded.items():
                record(raw_cid, raw_room)
        elif isinstance(loaded, list):
            for entry in loaded:
                if not isinstance(entry, dict):
                    raise ValueError("bindings list entries must be JSON objects")
                record(
                    entry.get("channel_id"),
                    entry.get("matrix_room_id", entry.get("room_id")),
                )
        else:
            raise ValueError("bindings file must contain a JSON object or list")

    for spec in channel_specs:
        raw_cid, sep, raw_room = spec.partition("=")
        if not sep or not raw_cid or not raw_room:
            raise ValueError(f"expected <channel_uuid>=<room_id>, got {spec!r}")
        record(raw_cid, raw_room)

    seen_rooms: dict[str, UUID] = {}
    for cid, room_id in merged.items():
        prior = seen_rooms.get(room_id)
        if prior is not None and prior != cid:
            raise ValueError(
                f"duplicate Matrix room ID {room_id} assigned to multiple channels ({prior}, {cid})"
            )
        seen_rooms[room_id] = cid
    return merged


def _build_synapse_client(
    *,
    synapse_url: str,
    server_name: str,
    token_file: str = "",
    token_env: str = "",
) -> Any:
    from tenant_agent.synapse import Synapse

    url = synapse_url.strip()
    domain = server_name.strip()
    token = ""
    if token_file.strip():
        token_path = Path(token_file.strip())
        if not token_path.is_file():
            raise ValueError(f"Synapse token file does not exist: {token_file!r}")
        token = token_path.read_text(encoding="utf-8").strip()
    elif token_env.strip():
        if not token_env.isidentifier():
            raise ValueError("Synapse token environment variable name must be an identifier")
        token = os.environ.get(token_env, "").strip()
    if not url or not domain or not token:
        raise ValueError(
            "Synapse verification requires --synapse-url, --matrix-server-name, and "
            "--synapse-token-file (or --synapse-token-env)"
        )
    return Synapse(url, token, domain)


def _verify_or_discover_synapse_bindings(
    *,
    organisation: Organisation,
    bindings: dict[UUID, str],
    discover: bool,
    synapse: Any,
    expected_creator: str = "",
) -> dict[UUID, str]:
    """Preflight Synapse alias, creator, and v1 room policy outside the DB lock transaction;
    runtime tenant_agent re-verifies creator and policy under per-room lock before mutation."""
    from tenant_agent.engines import EngineError
    from tenant_agent.synapse import POLICY

    if discover and bindings:
        raise ValueError("--discover-from-synapse cannot be combined with explicit bindings")

    workspace = Workspace.objects.filter(organisation_id=organisation.id).first()
    if workspace is None:
        raise ValueError(f"organisation {organisation.slug!r} has no workspace")

    channel_kinds: dict[UUID, str] = dict(
        Channel.objects.filter(workspace_id=workspace.id)
        .exclude(lifecycle=Channel.Lifecycle.DELETED)
        .values_list("id", "kind")
    )
    expected_org = (
        str(organisation.id)
        if (organisation.shared_realm and not organisation.is_default_community)
        else None
    )
    resolved_bindings = dict(bindings)
    try:
        agent_mxid = synapse.me()
        if expected_creator.strip() and agent_mxid != expected_creator.strip():
            raise ValueError(
                f"Synapse token belongs to {agent_mxid!r}, expected {expected_creator.strip()!r}"
            )
        if discover:
            candidates = list(
                Channel.objects.filter(workspace_id=workspace.id)
                .exclude(lifecycle=Channel.Lifecycle.DELETED)
                .order_by("id")
                .values_list("id", "matrix_room_id")
            )
            for cid, existing_room in candidates:
                room_id = synapse.resolve(str(cid))
                if room_id is None:
                    if existing_room:
                        raise ValueError(
                            f"bound channel {cid} ({existing_room}) has no canonical alias on Synapse"
                        )
                    continue
                if not _valid_matrix_room_id(room_id):
                    raise ValueError(f"resolved invalid Matrix room ID for channel {cid}")
                if existing_room and existing_room != room_id:
                    raise ValueError(
                        f"channel {cid} already has conflicting matrix_room_id {existing_room!r}"
                    )
                resolved_bindings[cid] = room_id

        seen_rooms: dict[str, UUID] = {}
        for cid, room_id in sorted(resolved_bindings.items(), key=lambda item: str(item[0])):
            prior = seen_rooms.get(room_id)
            if prior is not None and prior != cid:
                raise ValueError(
                    f"Synapse alias discovery mapped room {room_id} to multiple channels"
                )
            seen_rooms[room_id] = cid
            resolved = synapse.resolve(str(cid))
            if resolved != room_id:
                raise ValueError(
                    f"channel {cid} alias resolves to {resolved!r}, expected {room_id!r}"
                )
            if synapse.creator(room_id) != agent_mxid:
                raise ValueError(f"room {room_id} creator does not match provisioning agent")
            policy = synapse.state(room_id, POLICY)
            if (
                not policy
                or type(policy.get("version")) is not int
                or policy.get("version") != 1
                or policy.get("kind") not in ("text", "audio")
            ):
                raise ValueError(f"room {room_id} lacks a valid v1 io.kodera.room.policy state")
            expected_kind = channel_kinds.get(cid)
            if expected_kind is not None and policy.get("kind") != expected_kind:
                raise ValueError(
                    f"room {room_id} policy kind {policy.get('kind')!r} does not match "
                    f"channel {cid} kind {expected_kind!r}"
                )
            policy_cid = policy.get("channel_id")
            if policy_cid not in (None, "", str(cid)):
                raise ValueError(f"room {room_id} policy belongs to another channel ({policy_cid})")
            policy_org = policy.get("organisation_id")
            if expected_org is not None:
                if policy_org not in (None, "", expected_org):
                    raise ValueError(
                        f"room {room_id} policy belongs to another organisation ({policy_org})"
                    )
            elif policy_org not in (None, ""):
                raise ValueError(
                    f"room {room_id} policy carries scoped organisation_id ({policy_org})"
                )
    except EngineError as exc:
        raise ValueError(f"Synapse verification failed: {exc}") from None
    return resolved_bindings


def _lock_room_bindings(room_ids: list[str]) -> None:
    """Serialize concurrent legacy room backfill runs in deterministic room ID order."""
    with connection.cursor() as cursor:
        for room_id in sorted(set(room_ids)):
            cursor.execute(
                "SELECT pg_advisory_xact_lock(hashtextextended(%s, 0))",
                [f"matrix_room_binding:{room_id}"],
            )


def bind_legacy_matrix_rooms(
    *,
    organisation_slug: str,
    bindings: dict[UUID, str],
    dry_run: bool = False,
    force_emit: bool = False,
    verify_synapse: bool = False,
    discover_from_synapse: bool = False,
    synapse_client: Any = None,
    expected_creator: str = "",
) -> dict[str, Any]:
    slug = organisation_slug.strip()
    if not slug:
        raise ValueError("organisation slug is required")
    organisation = Organisation.objects.filter(
        slug=slug, deleted_at__isnull=True, state="active"
    ).first()
    if organisation is None:
        raise ValueError(f"active organisation {slug!r} not found")

    if verify_synapse or discover_from_synapse:
        if synapse_client is None:
            raise ValueError("Synapse client is required when verification or discovery is enabled")
        bindings = _verify_or_discover_synapse_bindings(
            organisation=organisation,
            bindings=bindings,
            discover=discover_from_synapse,
            synapse=synapse_client,
            expected_creator=expected_creator,
        )

    if not bindings:
        raise ValueError("at least one channel room binding is required")

    with transaction.atomic():
        _lock_room_bindings(list(bindings.values()))
        active_org = Organisation.objects.filter(
            pk=organisation.pk, deleted_at__isnull=True, state="active"
        ).first()
        if active_org is None:
            raise ValueError(f"active organisation {slug!r} not found")
        workspace_id = lock_workspace(active_org.id)
        if workspace_id is None:
            raise ValueError(f"organisation {slug!r} has no workspace")

        ordered_ids = sorted(bindings, key=str)
        rows = {
            row.id: row
            for row in Channel.objects.select_for_update()
            .filter(workspace_id=workspace_id, id__in=ordered_ids)
            .order_by("id")
        }
        missing = [str(cid) for cid in ordered_ids if cid not in rows]
        if missing:
            raise ValueError(
                f"channels do not belong to organisation {slug!r} workspace: {', '.join(missing)}"
            )

        newly_bound: list[str] = []
        already_bound: list[str] = []
        needs_reconcile = force_emit
        for cid in ordered_ids:
            room_id = bindings[cid]
            if not _valid_matrix_room_id(room_id):
                raise ValueError(f"invalid Matrix room ID for channel {cid}: {room_id!r}")
            row = rows[cid]
            if row.lifecycle == Channel.Lifecycle.DELETED:
                raise ValueError(
                    f"channel {cid} is deleted; deleted room closure runs through engine recovery"
                )
            if row.matrix_room_id and row.matrix_room_id != room_id:
                raise ValueError(
                    f"channel {cid} already has conflicting matrix_room_id {row.matrix_room_id!r}"
                )
            if (
                PartnerChannelAgreement.objects.filter(
                    Q(channel_id=cid) | Q(partner_channel_id=cid)
                )
                .exclude(matrix_room_id=room_id)
                .exists()
            ):
                raise ValueError(f"channel {cid} has a conflicting partner channel agreement")
            if Channel.objects.filter(matrix_room_id=room_id).exclude(pk=cid).exists():
                raise ValueError(f"Matrix room {room_id} is already bound to another channel")
            if (
                SingleChannelGuestGrant.objects.filter(matrix_room_id=room_id)
                .exclude(single_channel_id=cid)
                .exists()
            ):
                raise ValueError(
                    f"Matrix room {room_id} is already referenced by another channel's guest grant"
                )
            if (
                PartnerChannelAgreement.objects.filter(matrix_room_id=room_id)
                .exclude(Q(channel_id=cid) | Q(partner_channel_id=cid))
                .exists()
            ):
                raise ValueError(
                    f"Matrix room {room_id} is already bound to another partner agreement"
                )
            if row.matrix_room_id == room_id:
                already_bound.append(str(cid))
                if row.room_state != Channel.RoomState.READY:
                    needs_reconcile = True
            else:
                newly_bound.append(str(cid))
                needs_reconcile = True

        if not needs_reconcile:
            head_rev = (
                EngineChannelSetHead.objects.filter(organisation_id=active_org.id)
                .values_list("revision", flat=True)
                .first()
            )
            if not head_rev:
                needs_reconcile = True

        now = timezone.now()
        for raw_cid in newly_bound:
            cid = UUID(raw_cid)
            updated = Channel.objects.filter(
                pk=cid, workspace_id=workspace_id, matrix_room_id=""
            ).update(matrix_room_id=bindings[cid], updated_at=now)
            if updated != 1:
                raise ValueError(f"concurrent modification while binding channel {cid}")

        emitted_revision: int | None = None
        if needs_reconcile:
            if dry_run:
                everyone, channels_in = channel_set_input(workspace_id)
                normalise(everyone, channels_in)
            else:
                emit_for(
                    organisation_id=active_org.id,
                    workspace_id=workspace_id,
                    reason="channel.legacy_room_bound",
                )
                emitted_revision = (
                    EngineChannelSetHead.objects.filter(organisation_id=active_org.id)
                    .values_list("revision", flat=True)
                    .first()
                )

        if dry_run:
            transaction.set_rollback(True)

    return {
        "organisation": slug,
        "organisation_id": str(organisation.id),
        "workspace_id": str(workspace_id),
        "dry_run": dry_run,
        "bound_count": len(newly_bound),
        "already_bound_count": len(already_bound),
        "bound_channel_ids": newly_bound,
        "already_bound_channel_ids": already_bound,
        "reconcile_queued": needs_reconcile and not dry_run,
        "reconcile_would_queue": needs_reconcile if dry_run else False,
        "channel_set_revision": emitted_revision,
    }


class Command(BaseCommand):
    help = "Bind verified pre-v12 Matrix room IDs onto workspace channels and queue reconciliation"

    def add_arguments(self, parser: CommandParser) -> None:
        parser.add_argument("--organisation", required=True, help="Target organisation slug")
        parser.add_argument(
            "--bindings-file",
            help="Path to JSON file mapping channel UUIDs to Matrix room IDs",
        )
        parser.add_argument(
            "--channel",
            action="append",
            default=[],
            dest="channels",
            help="Explicit <channel_uuid>=<room_id> pair (repeatable)",
        )
        parser.add_argument(
            "--verify-synapse",
            action="store_true",
            help="Verify alias resolution, creator, and policy ownership on Synapse before binding",
        )
        parser.add_argument(
            "--discover-from-synapse",
            action="store_true",
            help="Discover unbound channel aliases on Synapse and verify ownership before binding",
        )
        parser.add_argument(
            "--synapse-url",
            default="",
            help="Synapse base URL for optional live verification",
        )
        parser.add_argument(
            "--matrix-server-name",
            default="",
            help="Matrix server_name domain for optional live verification",
        )
        parser.add_argument(
            "--synapse-token-file",
            default="",
            help="Path to file containing the Synapse provisioning agent token",
        )
        parser.add_argument(
            "--synapse-token-env",
            default="",
            help="Environment variable holding the Synapse provisioning agent token",
        )
        parser.add_argument(
            "--expected-creator",
            default="",
            help="Optional expected provisioning MXID (verified against Synapse whoami and room creator)",
        )
        parser.add_argument(
            "--force-emit",
            action="store_true",
            help="Emit a fresh channel-set command even when all channels are already bound and ready",
        )
        parser.add_argument(
            "--dry-run",
            action="store_true",
            help="Validate under workspace lock and roll back without persisting changes",
        )

    def handle(self, *args: Any, **options: Any) -> None:
        try:
            org_slug = str(options["organisation"]).strip()
            org_row = Organisation.objects.filter(
                slug=org_slug, deleted_at__isnull=True, state="active"
            ).first()
            if org_row is not None:
                uses_default_scope = org_row.is_default_community or not org_row.shared_realm
                scope_keys: tuple[str, ...] = (
                    (str(org_row.id), "default") if uses_default_scope else (str(org_row.id),)
                )
            else:
                scope_keys = ()
            bindings = _parse_bindings(
                options.get("bindings_file"),
                list(options["channels"]),
                scope_keys=scope_keys,
            )
            verify_synapse = bool(options["verify_synapse"])
            discover = bool(options["discover_from_synapse"])
            if discover and bindings:
                raise ValueError(
                    "--discover-from-synapse cannot be combined with explicit bindings"
                )
            synapse_client = None
            if verify_synapse or discover:
                synapse_client = _build_synapse_client(
                    synapse_url=str(options["synapse_url"]),
                    server_name=str(options["matrix_server_name"]),
                    token_file=str(options["synapse_token_file"]),
                    token_env=str(options["synapse_token_env"]),
                )
            summary = bind_legacy_matrix_rooms(
                organisation_slug=str(options["organisation"]),
                bindings=bindings,
                dry_run=bool(options["dry_run"]),
                force_emit=bool(options["force_emit"]),
                verify_synapse=verify_synapse,
                discover_from_synapse=discover,
                synapse_client=synapse_client,
                expected_creator=str(options["expected_creator"]),
            )
        except (ValueError, ChannelSetError) as exc:
            raise CommandError(str(exc)) from None
        self.stdout.write(json.dumps(summary, sort_keys=True))
