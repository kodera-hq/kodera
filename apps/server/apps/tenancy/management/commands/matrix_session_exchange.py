"""Enable or disable a tenant's native session exchange, or record an audited stop override
(SRV-ADR-0027).

    manage.py matrix_session_exchange enable --staff-identity <id> --tenant <id> \\
        --client-api-host <host>
    manage.py matrix_session_exchange disable --staff-identity <id> --tenant <id>
    manage.py matrix_session_exchange override-stop --staff-identity <id> --tenant <id> \\
        --reason <text>

Each needs a current `staff_operator` grant and validates the host against the profile's
`KODERA_MATRIX_DOMAIN_SUFFIX`. It prints one line naming the tenant, the staff identity and the
outcome, or refuses with the reason and writes nothing.
"""

from typing import Any, NoReturn
from uuid import UUID

from django.conf import settings
from django.core.management.base import BaseCommand, CommandError, CommandParser

from apps.orgs.management.operator import require_operator_profile

NAME = "matrix_session_exchange"


class Command(BaseCommand):
    help = "Enable or disable a tenant's native session exchange, or override its stop report."

    def add_arguments(self, parser: CommandParser) -> None:
        actions = parser.add_subparsers(dest="action", required=True)
        enable = actions.add_parser("enable", help="enable the exchange, or change its host")
        disable = actions.add_parser("disable", help="disable the exchange")
        override = actions.add_parser(
            "override-stop", help="confirm a disabled exchange stopped, with a reason"
        )
        for sub in (enable, disable, override):
            sub.add_argument("--staff-identity", type=UUID, required=True)
            sub.add_argument("--tenant", type=UUID, required=True)
        enable.add_argument("--client-api-host", required=True)
        override.add_argument("--reason", required=True)

    def handle(self, *args: Any, **options: Any) -> None:
        require_operator_profile()
        from apps.engine_intents.services import MemberSetError
        from apps.orgs.realm_bootstrap import Refused, principal_for
        from apps.tenancy.matrix_exchange import ExchangeEligibilityError
        from apps.tenancy.operator_exchange import (
            ExchangeRefusedError,
            disable_exchange,
            enable_exchange,
            override_stop,
        )

        staff: UUID = options["staff_identity"]
        tenant: UUID = options["tenant"]
        suffix = getattr(settings, "KODERA_MATRIX_DOMAIN_SUFFIX", None)
        if not isinstance(suffix, str) or not suffix:
            self._refused(tenant, staff, "KODERA_MATRIX_DOMAIN_SUFFIX is not configured")
        try:
            principal = principal_for(staff)
            if options["action"] == "enable":
                action = enable_exchange(
                    principal=principal,
                    tenant_id=tenant,
                    client_api_host=options["client_api_host"],
                    suffix=suffix,
                )
                outcome = action.removeprefix("tenant.matrix_exchange_")
            elif options["action"] == "disable":
                disable_exchange(principal=principal, tenant_id=tenant, suffix=suffix)
                outcome = "disabled"
            else:
                override_stop(principal=principal, tenant_id=tenant, reason=options["reason"])
                outcome = "stop_overridden"
        except (Refused, ExchangeRefusedError, ExchangeEligibilityError, MemberSetError) as refusal:
            self._refused(tenant, staff, str(refusal).removesuffix("; nothing written"))
        self.stdout.write(f"{NAME} tenant={tenant} staff_identity={staff} outcome={outcome}")

    def _refused(self, tenant: UUID, staff: UUID, reason: str) -> NoReturn:
        self.stdout.write(f"{NAME} tenant={tenant} staff_identity={staff} outcome=refused")
        raise CommandError(f"{reason}; nothing written")
