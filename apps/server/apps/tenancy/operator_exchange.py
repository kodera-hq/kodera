"""The operator's switch for a tenant's native session exchange (SRV-ADR-0027).

`manage.py matrix_session_exchange` enables, disables, or records an audited stop override, each
under a current `staff_operator` grant and in one transaction: the grant is locked first, then the
tenant row, then the exchange change, the member set (enable only, IC-4) and the audit row. Any
refusal rolls every one of them back.

The override confirms that a disabled exchange has stopped when its agent cannot report it. It does
not shorten the handoff: another tenant of the realm may take the exchange only 15 minutes after
the later of the disable and the override (`matrix_exchange._stop_overridden`).

Not in the API image: `.dockerignore` admits no line that names it. The command runs from the
operator image.
"""

from __future__ import annotations

from uuid import UUID

from django.db import transaction
from django.utils import timezone

from apps.audit.services import record_matrix_exchange_event
from apps.engine_intents.services import emit_member_set
from apps.identity.selectors import current_staff_grant
from apps.identity.staff import StaffPrincipal

from .matrix_exchange import set_matrix_session_exchange
from .models import STOP_OVERRIDE_REASON_MAX, Tenant

OPERATOR = "staff_operator"
MEMBER_SET_REASON = "matrix_session_exchange_enabled"


class ExchangeRefusedError(Exception):
    """A refusal that wrote nothing; the message says why."""


def _locked_tenant(principal: StaffPrincipal, tenant_id: UUID) -> Tenant:
    """The grant, locked so that a revocation cannot commit before this change does, then the
    tenant row FOR UPDATE: the order every command of this module takes its locks in."""
    grant = current_staff_grant(
        identity_id=principal.identity_id, role=OPERATOR, lock_principal=True
    )
    if grant is None:
        raise ExchangeRefusedError("the staff identity holds no current staff_operator grant")
    tenant = Tenant.objects.select_for_update(of=("self",)).filter(id=tenant_id).first()
    if tenant is None:
        raise ExchangeRefusedError("no tenant has that id")
    return tenant


def enable_exchange(
    *, principal: StaffPrincipal, tenant_id: UUID, client_api_host: str, suffix: str
) -> str:
    """Enable the exchange, or move an enabled one to another host; returns the audit action.

    Raises `ExchangeEligibilityError` and `MemberSetError` as they come, after the rollback."""
    with transaction.atomic():
        tenant = _locked_tenant(principal, tenant_id)
        was_enabled = tenant.matrix_session_exchange
        previous_host = tenant.matrix_client_api_host
        set_matrix_session_exchange(
            tenant_id=tenant.id, enabled=True, suffix=suffix, client_api_host=client_api_host
        )
        tenant.refresh_from_db()
        host = tenant.matrix_client_api_host
        if was_enabled and host == previous_host:
            # Compared after normalization, so a case or scheme variant is the same host too.
            raise ExchangeRefusedError("the tenant's exchange is already enabled on that host")
        if was_enabled:
            action = "tenant.matrix_exchange_host_updated"
            metadata: dict[str, object] = {"from": previous_host, "to": host}
        else:
            # IC-4: the agent learns the realm's members in the transaction that turns it on.
            member_set = emit_member_set(
                organisation_id=tenant.organisation_id, reason=MEMBER_SET_REASON
            )
            action = "tenant.matrix_exchange_enabled"
            metadata = {"client_api_host": host, "member_set_revision": member_set.revision}
        record_matrix_exchange_event(
            action=action,
            tenant_id=tenant.id,
            organisation_id=tenant.organisation_id,
            actor_id=principal.identity_id,
            metadata=metadata,
        )
    return action


def disable_exchange(*, principal: StaffPrincipal, tenant_id: UUID, suffix: str) -> None:
    with transaction.atomic():
        tenant = _locked_tenant(principal, tenant_id)
        if not tenant.matrix_session_exchange:
            raise ExchangeRefusedError("the tenant's exchange is not enabled")
        set_matrix_session_exchange(tenant_id=tenant.id, enabled=False, suffix=suffix)
        tenant.refresh_from_db()
        disabled_at = tenant.matrix_session_exchange_disabled_at
        assert disabled_at is not None  # noqa: S101 - set by the disable above
        record_matrix_exchange_event(
            action="tenant.matrix_exchange_disabled",
            tenant_id=tenant.id,
            organisation_id=tenant.organisation_id,
            actor_id=principal.identity_id,
            metadata={"disabled_at": disabled_at.isoformat()},
        )


def override_stop(*, principal: StaffPrincipal, tenant_id: UUID, reason: str) -> None:
    reason = reason.strip()
    if not reason or len(reason) > STOP_OVERRIDE_REASON_MAX or not reason.isprintable():
        raise ExchangeRefusedError(
            f"--reason must be 1 to {STOP_OVERRIDE_REASON_MAX} printable characters"
        )
    with transaction.atomic():
        tenant = _locked_tenant(principal, tenant_id)
        disabled_at = tenant.matrix_session_exchange_disabled_at
        if tenant.matrix_session_exchange:
            raise ExchangeRefusedError("the tenant's exchange is enabled; disable it first")
        if disabled_at is None:
            raise ExchangeRefusedError("the tenant's exchange was never disabled")
        if tenant.matrix_session_exchange_stop_override_at is not None:
            raise ExchangeRefusedError("a stop override is already recorded for this disable")
        tenant.matrix_session_exchange_stop_override_at = timezone.now()
        tenant.matrix_session_exchange_stop_override_by = principal.identity_id
        tenant.matrix_session_exchange_stop_override_reason = reason
        tenant.save(
            update_fields=[
                "matrix_session_exchange_stop_override_at",
                "matrix_session_exchange_stop_override_by",
                "matrix_session_exchange_stop_override_reason",
                "updated_at",
            ]
        )
        record_matrix_exchange_event(
            action="tenant.matrix_exchange_stop_overridden",
            tenant_id=tenant.id,
            organisation_id=tenant.organisation_id,
            actor_id=principal.identity_id,
            metadata={"disabled_at": disabled_at.isoformat(), "reason": reason},
        )
