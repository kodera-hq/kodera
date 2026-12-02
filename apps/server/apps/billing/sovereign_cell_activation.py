"""Operator-only Sovereign cell handover (`provisioning -> ready -> active`) and WarmPool slot release.

Completes the `< 60 s` Sovereign signup-to-cell loop (`Order -> Stripe settlement -> WarmPool claim
-> realm_create + agent enrolment -> activate_sovereign_cell`) while enforcing every T3/T6/order
invariant that `apps/tenancy/operator_status.py` excludes by design:
1. Acting `StaffPrincipal` holds a current `staff_operator` grant (`FOR UPDATE` locked).
2. Canonical lock order (`Order -> Invoice -> Subscription -> Tenant -> Organisation -> WarmPool`)
   across both `activate_sovereign_cell` and `release_sovereign_cell_slot` prevents deadlocks with
   webhook settlement and concurrent operator commands.
3. A persisted `Order` naming `tenant.id` is `paid`, its `Invoice` is `paid` in full, and its bound
   `Subscription` exists and is `active`.
4. An active `EngineAgentCredential` is enrolled for `(organisation_id, tenant_id)`, and the exact
   per-order orchestration job (`sovereign-realm-key:<order.id>` for WarmPool fast-path or
   `sovereign-provision-key:<order.id>` for cold fallback) has `status == "succeeded"` with no
   active/unfinished tenant jobs.
5. Claimed `WarmPool` slots cannot be released unless `profile_ref == "sovereign-pro2-s-v1"`,
   `region` matches, and the bound order's tenant has reached `deleted` or `failed`.

Not included in `.dockerignore` API allowlist; runs exclusively in the operator image.
"""

from __future__ import annotations

import hashlib
import importlib
from dataclasses import dataclass
from typing import Any
from uuid import UUID

from django.db import transaction
from django.utils import timezone

from apps.audit.services import record_tenant_status_event
from apps.billing.models import Invoice, Order, Subscription
from apps.billing.sovereign_settlement import SOVEREIGN_PROFILE_REF
from apps.engine_intents.models import EngineAgentCredential
from apps.identity.selectors import current_staff_grant
from apps.identity.staff import StaffPrincipal
from apps.jobs.models import Job
from apps.orgs.models import Organisation
from apps.tenancy.models import Tenant
from core.api.edition import ENTERPRISE_EDITION, _ensure_ee_importable, active_edition

OPERATOR = "staff_operator"
MAX_REASON = 500
_NON_TERMINAL_JOB_STATUSES = (
    "queued",
    "leased",
    "running",
    "orphaned",
    "needs_reconciliation",
)


class SovereignCellRefusedError(Exception):
    """A refusal that wrote nothing; message is safe operator diagnostic without secrets."""


@dataclass(frozen=True, slots=True)
class SovereignCellActivationResult:
    tenant_id: UUID
    organisation_id: UUID
    order_id: UUID
    passed_statuses: tuple[str, ...]
    warm_pool_slot_id: str | None


def _validate_reason(raw: str) -> str:
    reason = raw.strip() if isinstance(raw, str) else ""
    if not reason or len(reason) > MAX_REASON or not reason.isprintable():
        raise SovereignCellRefusedError(f"--reason must be 1 to {MAX_REASON} printable characters")
    return reason


def _load_ee_controller(region: str) -> tuple[Any, Any] | None:
    if active_edition() != ENTERPRISE_EDITION:
        return None
    _ensure_ee_importable()
    try:
        wp_mod = importlib.import_module("ee.billing.warm_pool")
        st_mod = importlib.import_module("ee.billing.storage")
    except ImportError:
        return None
    controller = wp_mod.WarmPoolController(
        wp_mod.SOVEREIGN_POOL_WATERMARKS,
        default_region=region,
        default_profile_ref=SOVEREIGN_PROFILE_REF,
        backend="postgres",
    )
    authority = st_mod.CallerAuthority(
        lane="internal",
        identity_id="system:sovereign-cell-activation",
        live_authority=True,
    )
    return controller, authority


def activate_sovereign_cell(
    *,
    principal: StaffPrincipal,
    tenant_id: UUID,
    reason: str,
    warm_pool_slot_id: str | None = None,
) -> SovereignCellActivationResult:
    """Atomically verify paid Sovereign order + pre-warmed cell readiness and move `provisioning -> ready -> active`."""
    clean_reason = _validate_reason(reason)
    explicit_slot = warm_pool_slot_id.strip() if isinstance(warm_pool_slot_id, str) else None
    if explicit_slot == "":
        explicit_slot = None

    with transaction.atomic():
        grant = current_staff_grant(
            identity_id=principal.identity_id,
            role=OPERATOR,
            lock_principal=True,
        )
        if grant is None:
            raise SovereignCellRefusedError(
                "the staff identity holds no current staff_operator grant"
            )

        # Canonical lock order: Order -> Invoice -> Subscription -> Tenant -> Organisation -> WarmPool
        order = (
            Order.objects.select_for_update()
            .filter(tenant_id=tenant_id)
            .order_by("-created_at")
            .first()
        )
        if order is None:
            if not Tenant.objects.filter(id=tenant_id).exists():
                raise SovereignCellRefusedError("no tenant has that id")
            raise SovereignCellRefusedError(
                "no order names this tenant; unbilled pilot tenants use manage.py tenant_status"
            )
        if order.state != "paid":
            raise SovereignCellRefusedError(f"the tenant order is {order.state}, not paid")

        invoice = (
            Invoice.objects.select_for_update()
            .filter(order_id=order.id, organisation_id=order.organisation_id)
            .order_by("-created_at")
            .first()
        )
        if (
            invoice is None
            or invoice.state != "paid"
            or int(invoice.amount_paid_minor) < int(invoice.total_incl_vat_minor)
        ):
            raise SovereignCellRefusedError("the order invoice is not settled in full")

        if invoice.subscription_id is None:
            raise SovereignCellRefusedError("the order invoice has no bound subscription")
        sub = (
            Subscription.objects.select_for_update()
            .filter(id=invoice.subscription_id, organisation_id=order.organisation_id)
            .first()
        )
        if sub is None or sub.state != "active":
            raise SovereignCellRefusedError("the order subscription is not active")

        tenant = Tenant.objects.select_for_update().filter(id=tenant_id).first()
        if tenant is None or tenant.organisation_id != order.organisation_id:
            raise SovereignCellRefusedError("no tenant has that id")
        if tenant.is_default_community:
            raise SovereignCellRefusedError("the default community tenant cannot be activated here")
        if tenant.status != "provisioning":
            raise SovereignCellRefusedError(
                f"the tenant is {tenant.status}; sovereign cell activation requires provisioning"
            )

        org = (
            Organisation.objects.select_for_update()
            .filter(id=tenant.organisation_id, deleted_at__isnull=True)
            .first()
        )
        if org is None or org.state != Organisation.State.ACTIVE:
            raise SovereignCellRefusedError("the tenant organisation is not active")
        if org.is_default_community:
            raise SovereignCellRefusedError(
                "the default community organisation cannot be activated here"
            )
        if org.plan_tier not in (Organisation.PlanTier.SOVEREIGN, Organisation.PlanTier.ENTERPRISE):
            raise SovereignCellRefusedError("organisation plan_tier is not sovereign or enterprise")

        has_active_agent = EngineAgentCredential.objects.filter(
            organisation_id=org.id,
            tenant_ref=tenant.id,
            state="active",
            revoked_at__isnull=True,
        ).exists()
        if not has_active_agent:
            raise SovereignCellRefusedError("no active tenant agent credential is enrolled")

        bound_slot_id: str | None = None
        ee_pair = _load_ee_controller(tenant.region)
        if ee_pair is not None:
            controller, internal_auth = ee_pair
            claimed_slots = controller.list_slots(
                state="claimed",
                region=tenant.region,
                profile_ref=SOVEREIGN_PROFILE_REF,
                authority=internal_auth,
            )
            matching = [
                s
                for s in claimed_slots
                if s.claimed_by_organisation_id == str(org.id) and s.checkout_id == str(order.id)
            ]
            if explicit_slot is not None:
                if not matching or matching[0].slot_id != explicit_slot:
                    raise SovereignCellRefusedError(
                        "warm-pool slot is not claimed by this sovereign order"
                    )
                bound_slot_id = matching[0].slot_id
            elif matching:
                bound_slot_id = matching[0].slot_id
        elif explicit_slot is not None:
            raise SovereignCellRefusedError(
                "warm-pool slot verification requires enterprise edition"
            )

        realm_idem = hashlib.sha256(f"sovereign-realm-key:{order.id}".encode("ascii")).hexdigest()
        prov_idem = hashlib.sha256(
            f"sovereign-provision-key:{order.id}".encode("ascii")
        ).hexdigest()
        if bound_slot_id is not None:
            order_job = Job.objects.filter(
                organisation_id=org.id,
                kind="realm_create",
                idempotency_key=realm_idem,
            ).first()
        else:
            order_job = Job.objects.filter(
                organisation_id=org.id,
                tenant_id=tenant.id,
                kind="provision",
                idempotency_key=prov_idem,
            ).first()
        if order_job is None or order_job.status != "succeeded":
            raise SovereignCellRefusedError(
                "required per-order realm_create or provision job has not succeeded yet"
            )
        if Job.objects.filter(
            organisation_id=org.id,
            tenant_id=tenant.id,
            status__in=_NON_TERMINAL_JOB_STATUSES,
        ).exists():
            raise SovereignCellRefusedError(
                "an orchestration job for this sovereign cell is still unfinished"
            )

        passed: list[str] = []
        for before, after, action in (
            ("provisioning", "ready", "tenant.ready"),
            ("ready", "active", "tenant.activated"),
        ):
            now = timezone.now()
            moved = Tenant.objects.filter(id=tenant.id, status=before).update(
                status=after,
                status_changed_at=now,
                updated_at=now,
            )
            if moved != 1:
                raise RuntimeError(f"tenant {tenant.id} was not {before}; nothing written")
            meta: dict[str, object] = {
                "from": before,
                "to": after,
                "override": False,
                "order_id": str(order.id),
                "reason": clean_reason,
            }
            if bound_slot_id is not None:
                meta["warm_pool_slot_id"] = bound_slot_id
            record_tenant_status_event(
                action=action,
                tenant_id=tenant.id,
                organisation_id=org.id,
                actor_id=principal.identity_id,
                metadata=meta,
            )
            passed.append(after)

    return SovereignCellActivationResult(
        tenant_id=tenant.id,
        organisation_id=org.id,
        order_id=order.id,
        passed_statuses=tuple(passed),
        warm_pool_slot_id=bound_slot_id,
    )


def release_sovereign_cell_slot(
    *,
    principal: StaffPrincipal,
    slot_id: str,
    reason: str,
    region: str = "fr-par",
) -> str:
    """Release an `unhealthy` or retired `claimed` Sovereign WarmPool slot once its tenant is deleted or failed."""
    clean_reason = _validate_reason(reason)
    clean_slot_id = slot_id.strip() if isinstance(slot_id, str) else ""
    if not clean_slot_id:
        raise SovereignCellRefusedError("--slot must name a warm-pool slot identifier")

    ee_pair = _load_ee_controller(region)
    if ee_pair is None:
        raise SovereignCellRefusedError("warm-pool slot release requires enterprise edition")
    controller, internal_auth = ee_pair
    wp_mod = importlib.import_module("ee.billing.warm_pool")
    wp_error_cls = wp_mod.WarmPoolError

    with transaction.atomic():
        grant = current_staff_grant(
            identity_id=principal.identity_id,
            role=OPERATOR,
            lock_principal=True,
        )
        if grant is None:
            raise SovereignCellRefusedError(
                "the staff identity holds no current staff_operator grant"
            )

        try:
            slot = controller.get_slot(clean_slot_id, authority=internal_auth)
        except wp_error_cls as exc:
            raise SovereignCellRefusedError("unknown or invalid warm-pool slot identifier") from exc

        if slot.profile_ref != SOVEREIGN_PROFILE_REF or slot.region != region:
            raise SovereignCellRefusedError(
                "slot does not belong to the sovereign warm-pool profile and region"
            )

        if slot.state == "claimed":
            if not slot.checkout_id:
                raise SovereignCellRefusedError("claimed slot has no bound order checkout_id")
            try:
                order_uuid = UUID(slot.checkout_id)
            except ValueError as exc:
                raise SovereignCellRefusedError(
                    "claimed slot checkout_id is not a canonical order UUID"
                ) from exc
            # Canonical lock order: Order -> Tenant -> Organisation -> WarmPool
            order = Order.objects.select_for_update().filter(id=order_uuid).first()
            if order is None or order.tenant_id is None:
                raise SovereignCellRefusedError(
                    "claimed slot order or bound sovereign tenant cannot be verified"
                )
            tenant = Tenant.objects.select_for_update().filter(id=order.tenant_id).first()
            if tenant is None:
                raise SovereignCellRefusedError(
                    "claimed slot order or bound sovereign tenant cannot be verified"
                )
            Organisation.objects.select_for_update().filter(id=tenant.organisation_id).first()
            if tenant.status not in ("deleted", "failed"):
                raise SovereignCellRefusedError(
                    f"bound sovereign tenant is still {tenant.status}; cannot release slot"
                )
        elif slot.state != "unhealthy":
            raise SovereignCellRefusedError(
                f"slot is {slot.state}; only claimed or unhealthy slots can be released"
            )

        try:
            released = controller.release_slot(
                clean_slot_id,
                reason=clean_reason[:200],
                authority=internal_auth,
            )
        except wp_error_cls as exc:
            raise SovereignCellRefusedError(
                "slot cannot be released from its current state"
            ) from exc

        controller.replenish(
            region=slot.region,
            profile_ref=slot.profile_ref,
            authority=internal_auth,
        )
        return str(released.slot_id)
