"""Activate a paid Sovereign cell (`provisioning -> ready -> active`) or release a retired WarmPool slot.

    manage.py activate_sovereign_cell activate --staff-identity <id> --tenant <id> \\
        [--warm-pool-slot <slot_id>] --reason <text>
    manage.py activate_sovereign_cell release-slot --staff-identity <id> --slot <slot_id> \\
        [--region fr-par] --reason <text>
"""

from typing import Any, NoReturn
from uuid import UUID

from django.core.management.base import BaseCommand, CommandError, CommandParser

from apps.orgs.management.operator import require_operator_profile

NAME = "activate_sovereign_cell"


class Command(BaseCommand):
    help = "Activate a pre-warmed or provisioned Sovereign cell once paid order, realm, and agent checks pass."

    def add_arguments(self, parser: CommandParser) -> None:
        actions = parser.add_subparsers(dest="action", required=True)

        act = actions.add_parser(
            "activate", help="move a paid Sovereign tenant from provisioning to active"
        )
        act.add_argument("--staff-identity", type=UUID, required=True)
        act.add_argument("--tenant", type=UUID, required=True)
        act.add_argument("--warm-pool-slot", default=None)
        act.add_argument("--reason", required=True)

        rel = actions.add_parser(
            "release-slot", help="release a retired claimed or unhealthy WarmPool slot"
        )
        rel.add_argument("--staff-identity", type=UUID, required=True)
        rel.add_argument("--slot", required=True)
        rel.add_argument("--region", default="fr-par")
        rel.add_argument("--reason", required=True)

    def handle(self, *args: Any, **options: Any) -> None:
        require_operator_profile()
        if options["action"] == "activate":
            self._activate(options)
        else:
            self._release(options)

    def _activate(self, options: dict[str, Any]) -> None:
        from apps.billing.sovereign_cell_activation import (
            SovereignCellRefusedError,
            activate_sovereign_cell,
        )
        from apps.orgs.realm_bootstrap import Refused, principal_for

        staff: UUID = options["staff_identity"]
        tenant: UUID = options["tenant"]
        try:
            principal = principal_for(staff)
            result = activate_sovereign_cell(
                principal=principal,
                tenant_id=tenant,
                reason=options["reason"],
                warm_pool_slot_id=options["warm_pool_slot"],
            )
        except (Refused, SovereignCellRefusedError) as refusal:
            self._refused(f"tenant={tenant}", staff, str(refusal).removesuffix("; nothing written"))
        slot_part = (
            f" warm_pool_slot={result.warm_pool_slot_id}" if result.warm_pool_slot_id else ""
        )
        self.stdout.write(
            f"{NAME} tenant={result.tenant_id} order={result.order_id} "
            f"to={'>'.join(result.passed_statuses)}{slot_part} staff_identity={staff} outcome=activated"
        )

    def _release(self, options: dict[str, Any]) -> None:
        from apps.billing.sovereign_cell_activation import (
            SovereignCellRefusedError,
            release_sovereign_cell_slot,
        )
        from apps.orgs.realm_bootstrap import Refused, principal_for

        staff: UUID = options["staff_identity"]
        slot_id: str = options["slot"]
        try:
            principal = principal_for(staff)
            released_id = release_sovereign_cell_slot(
                principal=principal,
                slot_id=slot_id,
                reason=options["reason"],
                region=options["region"],
            )
        except (Refused, SovereignCellRefusedError) as refusal:
            self._refused(f"slot={slot_id}", staff, str(refusal).removesuffix("; nothing written"))
        self.stdout.write(f"{NAME} slot={released_id} staff_identity={staff} outcome=released")

    def _refused(self, target: str, staff: UUID, reason: str) -> NoReturn:
        self.stdout.write(f"{NAME} {target} staff_identity={staff} outcome=refused")
        raise CommandError(f"{reason}; nothing written")
