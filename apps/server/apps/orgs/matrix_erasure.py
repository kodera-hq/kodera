"""Bounded shared-homeserver room purge with durable recovery after alias removal."""

import hashlib
import json
import time
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Any
from urllib.parse import quote
from uuid import UUID

from django.db import connection
from django.db.models import Q

from apps.orgs.erasure_services import AbsenceProof, ErasureScope, database_now
from apps.orgs.lifecycle_models import MatrixErasureRoom
from apps.orgs.models import Organisation
from apps.orgs.privacy_models import PrivacyErasure

if TYPE_CHECKING:
    from tenant_agent.synapse import Synapse


class MatrixErasureHoldError(ValueError):
    """Local or remote evidence cannot establish complete room absence."""


@dataclass
class MatrixWorkspaceErasureAdapter:
    synapse: "Synapse"
    issuer: str
    budget_s: float = 10
    deadline: float | None = None
    domain: str = "matrix"
    revision: str = "shared-matrix-erasure-v2"
    _verified: dict[UUID, AbsenceProof] = field(default_factory=dict, repr=False)

    def _remaining(self, deadline: float) -> float:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise ValueError("Matrix erasure time bound reached")
        return min(2.0, remaining)

    def _resolve(self, channel: str, deadline: float) -> str | None:
        return self.synapse.resolve_for_erasure(channel, timeout=self._remaining(deadline))

    def _call(self, deadline: float, *args, **kwargs):
        return self.synapse.erasure_request(*args, timeout=self._remaining(deadline), **kwargs)

    def _qualify_room(
        self, scope: ErasureScope, row: MatrixErasureRoom, agent: str, deadline: float
    ) -> bool:
        """Persist initial qualification; repeat immediately before every destructive retry."""
        if row.server_name != self.synapse.server_name:
            raise MatrixErasureHoldError("Matrix erasure server binding changed")
        channel = str(row.channel_id)
        resolved = self._resolve(channel, deadline)
        if resolved is not None:
            if row.room_id and row.room_id != resolved:
                raise MatrixErasureHoldError("Matrix erasure alias rebound")
            if not resolved.startswith("!") or len(resolved) > 255:
                raise MatrixErasureHoldError("Matrix erasure room identifier invalid")
            # Do not adopt an alias until creator and channel policy both qualify it.
        from apps.workspaces.lifecycle_queries import (
            channel_room_binding,
            has_conflicting_partner_room,
        )

        local = channel_room_binding(row.channel_id)
        candidate = row.room_id or resolved or (local[1] if local else "")
        if not candidate:
            row.unverifiable_reason = "alias_missing_without_room_id"
            row.save(update_fields=["unverifiable_reason", "updated_at"])
            raise MatrixErasureHoldError("Matrix room identity unverifiable")
        if local is not None and (
            local[0] != scope.organisation_id or (local[1] and local[1] != candidate)
        ):
            raise MatrixErasureHoldError("Matrix channel ownership mismatch")
        if has_conflicting_partner_room(channel_id=row.channel_id, room_id=candidate):
            raise MatrixErasureHoldError("Matrix durable room binding mismatch")
        path = quote(candidate, safe="")
        status, state = self._call(
            deadline, "GET", f"/_synapse/admin/v1/rooms/{path}/state", ok=(200, 404)
        )
        if status == 404 and row.deletion_id and row.room_id == candidate:
            # Synapse may have completed an acknowledged purge between passes.
            # The checks below verify room absence, block and alias removal.
            row.local_only_verified = True
            row.unverifiable_reason = ""
        else:
            events = state.get("state", [])
            creation: dict[str, Any] = next(
                (e.get("content", {}) for e in events if e.get("type") == "m.room.create"), {}
            )
            if (
                status == 404
                or creation.get("m.federate") is not False
                or creation.get("io.kodera.room.federation") == "partner"
            ):
                row.unverifiable_reason = "federated_or_unqualified_room"
                row.save(update_fields=["unverifiable_reason", "updated_at"])
                raise MatrixErasureHoldError("Matrix federation prevents global absence proof")
            created: dict[str, Any] = next(
                (e for e in events if e.get("type") == "m.room.create"), {}
            )
            policy: dict[str, Any] = next(
                (e for e in events if e.get("type") == "io.kodera.room.policy"), {}
            )
            policy_org = policy.get("content", {}).get("organisation_id")
            legacy_mapped = local is not None and local[1] == candidate and policy_org in (None, "")
            # Room v12 identifies its creator by the create event sender. A missing
            # legacy organisation is accepted only with Core's exact durable binding.
            # EngineAgentCredential binds a Core token to an organisation, not a Matrix
            # MXID. The operator adapter's whoami may be the shared Community bot;
            # owning a Core credential cannot prove an exclusive provisioning user.
            if (
                created.get("sender") != agent
                or creation.get("creator", agent) != agent
                or policy.get("sender") != agent
                or policy.get("content", {}).get("channel_id") != channel
                or (policy_org != str(scope.organisation_id) and not legacy_mapped)
            ):
                row.unverifiable_reason = "unowned_or_cross_workspace_room"
                row.save(update_fields=["unverifiable_reason", "updated_at"])
                raise MatrixErasureHoldError("Matrix room ownership unverifiable")
            row.room_id = candidate
            row.local_only_verified = True
            row.unverifiable_reason = ""
        row.save(
            update_fields=["room_id", "local_only_verified", "unverifiable_reason", "updated_at"]
        )
        return status == 404

    def erase_and_verify(self, scope: ErasureScope) -> AbsenceProof:
        if connection.in_atomic_block:
            raise ValueError("Matrix erasure requires autocommit network execution")
        journal = PrivacyErasure.objects.get(pk=scope.request_id)
        if (
            journal.organisation_reference != scope.organisation_id
            or journal.cutoff_at != scope.cutoff_at
            or journal.inventory != scope.inventory
            or journal.inventory_sha256 != scope.inventory_sha256
        ):
            raise ValueError("Matrix erasure journal binding mismatch")
        org = Organisation.objects.get(pk=scope.organisation_id)
        channels = scope.inventory.get("matrix_channels")
        if (
            not org.shared_realm
            or org.is_default_community
            or not self.issuer
            or org.issuer != self.issuer
            or org.state != "closed"
            or not isinstance(channels, list)
            or len(channels) > 50
            or scope.inventory.get("matrix_partner_rooms", 0) != 0
        ):
            MatrixErasureRoom.objects.bulk_create(
                [
                    MatrixErasureRoom(
                        erasure_id=scope.request_id,
                        channel_id=channel,
                        server_name=self.synapse.server_name,
                        unverifiable_reason="federated_or_unqualified_scope",
                    )
                    for channel in channels or []
                ],
                ignore_conflicts=True,
            )
            raise MatrixErasureHoldError("Matrix erasure needs a qualified homeserver scope")
        deadline = min(self.deadline or float("inf"), time.monotonic() + self.budget_s)
        for channel in channels:
            if str(UUID(channel)) != channel:
                raise ValueError("Matrix channel identifier malformed")
            MatrixErasureRoom.objects.get_or_create(
                erasure_id=scope.request_id,
                channel_id=channel,
                defaults={"server_name": self.synapse.server_name},
            )
        # Phase 1 qualifies the entire inventory before any destructive request. Each
        # checkpoint commits immediately so budget exhaustion resumes at the next room.
        pending = list(
            MatrixErasureRoom.objects.filter(
                Q(absent_at__isnull=True)
                | Q(state_absent_verified=False)
                | ~Q(server_name=self.synapse.server_name),
                erasure_id=scope.request_id,
                channel_id__in=channels,
            ).order_by("channel_id")
        )
        who = {}
        if pending:
            _, who = self._call(deadline, "GET", "/_matrix/client/v3/account/whoami")
        user_id = who.get("user_id")
        agent = user_id if isinstance(user_id, str) else ""
        if pending and not agent.endswith(":" + self.synapse.server_name):
            raise MatrixErasureHoldError("Matrix provisioning authority unverifiable")
        for row in pending:
            if (
                not row.local_only_verified
                or not row.room_id
                or row.server_name != self.synapse.server_name
            ):
                self._qualify_room(scope, row, agent, deadline)
        # Phase 2 starts only after all pending rooms qualified. Remote ownership can
        # change between passes, so every initial or replacement purge rechecks it.
        for row in pending:
            qualified = False
            channel = str(row.channel_id)
            path = quote(row.room_id, safe="")
            status, _ = self._call(
                deadline, "GET", f"/_synapse/admin/v1/rooms/{path}", ok=(200, 404)
            )
            if status != 404:
                retry_delete = not row.deletion_id
                if row.deletion_id:
                    _, progress = self._call(
                        deadline,
                        "GET",
                        f"/_synapse/admin/v2/rooms/{path}/delete_status",
                        ok=(200, 404),
                    )
                    tasks = progress.get("results", [])
                    if not tasks or all(
                        task.get("status") in {"failed", "complete"} for task in tasks
                    ):
                        retry_delete = True
                if retry_delete:
                    # _qualify_room re-verifies BOTH remote ownership AND channel alias binding.
                    absent = self._qualify_room(scope, row, agent, deadline)
                    qualified = True
                    if absent:
                        raise MatrixErasureHoldError("Matrix recovered room is still present")
                    path = quote(row.room_id, safe="")
                    _, answer = self._call(
                        deadline,
                        "DELETE",
                        f"/_synapse/admin/v2/rooms/{path}",
                        {"block": True, "purge": True},
                    )
                    deletion_id = answer.get("delete_id")
                    if not isinstance(deletion_id, str) or not deletion_id:
                        raise MatrixErasureHoldError("Matrix purge admission not acknowledged")
                    row.deletion_id = deletion_id
                    row.local_only_verified = True
                    row.save(update_fields=["deletion_id", "local_only_verified", "updated_at"])
                status, _ = self._call(
                    deadline, "GET", f"/_synapse/admin/v1/rooms/{path}", ok=(200, 404)
                )
                if status != 404:
                    raise MatrixErasureHoldError("Matrix purge remains in progress")
            if qualified:
                state_status, _ = self._call(
                    deadline, "GET", f"/_synapse/admin/v1/rooms/{path}/state", ok=(200, 404)
                )
                if state_status != 404:
                    row.absent_at = None
                    row.state_absent_verified = False
                    row.save(update_fields=["absent_at", "state_absent_verified", "updated_at"])
                    raise MatrixErasureHoldError("Matrix room state remains readable")
            else:
                try:
                    absent = self._qualify_room(scope, row, agent, deadline)
                except MatrixErasureHoldError:
                    if row.absent_at is not None or row.state_absent_verified:
                        row.absent_at = None
                        row.state_absent_verified = False
                        row.save(update_fields=["absent_at", "state_absent_verified", "updated_at"])
                    raise
                if not absent:
                    row.absent_at = None
                    row.state_absent_verified = False
                    row.save(update_fields=["absent_at", "state_absent_verified", "updated_at"])
                    raise MatrixErasureHoldError("Matrix room state remains readable")
                path = quote(row.room_id, safe="")
            _, blocked = self._call(deadline, "GET", f"/_synapse/admin/v1/rooms/{path}/block")
            if blocked.get("block") is not True or self._resolve(channel, deadline) is not None:
                row.absent_at = None
                row.state_absent_verified = False
                row.save(update_fields=["absent_at", "state_absent_verified", "updated_at"])
                raise MatrixErasureHoldError("Matrix erased room or alias remains available")
            row.server_name = self.synapse.server_name
            row.local_only_verified = True
            row.state_absent_verified = True
            row.absent_at = database_now()
            row.save(
                update_fields=[
                    "server_name",
                    "absent_at",
                    "local_only_verified",
                    "state_absent_verified",
                    "unverifiable_reason",
                    "updated_at",
                ]
            )
        verified_rows = MatrixErasureRoom.objects.filter(
            erasure_id=scope.request_id, channel_id__in=channels
        )
        evidence = [
            {"channel_id": str(row.channel_id), "room_id": row.room_id, "absent": True}
            for row in verified_rows.order_by("channel_id")
            if row.absent_at is not None
            and row.room_id
            and row.server_name == self.synapse.server_name
            and row.local_only_verified
            and row.state_absent_verified
        ]
        if len(evidence) != len(channels):
            raise MatrixErasureHoldError("Matrix evidence incomplete")
        digest = hashlib.sha256(
            json.dumps(
                {
                    "inventory": scope.inventory_sha256,
                    "server": self.synapse.server_name,
                    "rooms": evidence,
                },
                sort_keys=True,
            ).encode()
        ).hexdigest()
        proof = AbsenceProof(
            scope.request_id,
            scope.organisation_id,
            scope.cutoff_at,
            self.domain,
            scope.inventory_sha256,
            digest,
            self.revision,
            database_now(),
        )
        self._verified[scope.request_id] = proof
        return proof

    def verify_proof(self, scope: ErasureScope, proof: AbsenceProof) -> bool:
        # Only this instance's fresh remote observation can be persisted. No network
        # runs inside the receipt journal's row-locking transaction.
        return (
            self._verified.get(scope.request_id) == proof
            and proof.inventory_sha256 == scope.inventory_sha256
        )
