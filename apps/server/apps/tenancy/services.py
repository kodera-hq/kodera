"""Tenant writes other applications call: the order transaction creates the tenant it orders."""

import re
from dataclasses import dataclass
from datetime import datetime
from typing import Any
from uuid import UUID

from django.db import IntegrityError, connection, transaction
from django.utils import timezone

from .models import SLUG, Tenant, is_reserved_tenant_slug

SLUG_PATTERN = re.compile(SLUG.removesuffix("$") + r"\Z")


class TenantSlugTakenError(Exception):
    """The slug names a tenant already, now or in the past (ADR-0008): `409 conflict`."""


class TenantSlugInvalidError(Exception):
    """Not a DNS label of 3 to 32 characters: `422 validation-error`."""


@dataclass(frozen=True, slots=True)
class OrderedTenant:
    id: UUID
    organisation_id: UUID


def create_ordered_tenant(
    *,
    organisation_id: UUID,
    slug: str,
    name: str,
    locale: str,
    pack_code: str,
    capacity_tier_code: str,
    apps: list[str],
    profile_ref: str | None,
    realm: str | None,
) -> OrderedTenant:
    """The tenant an order creates, in status `ordered`, in the caller's transaction."""
    if not connection.in_atomic_block:
        raise RuntimeError("a tenant is ordered in its order's transaction")
    if not SLUG_PATTERN.match(slug) or is_reserved_tenant_slug(slug):
        raise TenantSlugInvalidError()
    try:
        with transaction.atomic():
            tenant = Tenant.objects.create(
                organisation_id=organisation_id,
                slug=slug,
                name=name,
                locale=locale,
                pack_code=pack_code,
                capacity_tier_code=capacity_tier_code,
                apps=apps,
                profile_ref=profile_ref,
                realm=realm,
                status_changed_at=timezone.now(),
            )
    except IntegrityError as refused:
        if getattr(refused.__cause__, "diag", None) and refused.__cause__.diag.constraint_name == (  # type: ignore[union-attr]
            "tenancy_tenant_slug_key"
        ):
            raise TenantSlugTakenError() from None
        raise
    return OrderedTenant(id=tenant.id, organisation_id=organisation_id)


def delete_ordered_tenant(*, tenant_id: UUID) -> bool:
    """`ordered → deleted` (TENANT_STATE_MACHINE.md T21): the order was cancelled before anything
    was built. In the caller's transaction. The row is kept, so its slug stays taken: stricter
    than ADR-0008, which lets a slug no external resource used be released. Returns
    whether the tenant moved: one already past `ordered` is left as it is."""
    if not connection.in_atomic_block:
        raise RuntimeError("a tenant is deleted in its order's transaction")
    moved = Tenant.objects.filter(id=tenant_id, status="ordered").update(
        status="deleted", status_changed_at=timezone.now(), updated_at=timezone.now()
    )
    return moved == 1


def tenant_representation(*, tenant_id: UUID) -> dict[str, Any]:
    """The contract's `Tenant` for the tenant an order created."""
    row = Tenant.objects.get(id=tenant_id)

    def instant(value: Any) -> str:
        return str(value.isoformat().replace("+00:00", "Z"))

    return {
        "id": str(row.id),
        "organisation_id": str(row.organisation_id),
        "slug": row.slug,
        "name": row.name,
        "status": row.status,
        "status_changed_at": instant(row.status_changed_at),
        "pack_code": row.pack_code,
        "capacity_tier_code": row.capacity_tier_code,
        "apps": list(row.apps),
        "region": row.region,
        "realm": row.realm,
        "profile_ref": row.profile_ref,
        "locale": row.locale,
        "created_at": instant(row.created_at),
        "updated_at": instant(row.updated_at),
    }


def tenant_status_of(*, organisation_id: UUID, tenant_id: UUID) -> str | None:
    """The status of the organisation's tenant `tenant_id`, or None when it has no such tenant."""
    found: str | None = (
        Tenant.objects.filter(id=tenant_id, organisation_id=organisation_id)
        .values_list("status", flat=True)
        .first()
    )
    return found


@dataclass(frozen=True, slots=True)
class LockedSettlementTenant:
    id: UUID
    status: str
    region: str
    profile_ref: str | None


@dataclass(frozen=True, slots=True)
class LockedSovereignTenant:
    id: UUID
    organisation_id: UUID
    status: str
    region: str
    profile_ref: str | None
    is_default_community: bool


def tenant_slug_is_reserved(slug: str) -> bool:
    return is_reserved_tenant_slug(slug)


def held_tenant_slugs(candidates: list[str]) -> set[str]:
    return set(Tenant.objects.filter(slug__in=candidates).values_list("slug", flat=True))


def tenant_slug_exists(slug: str) -> bool:
    return Tenant.objects.filter(slug=slug).exists()


def create_active_self_serve_tenant(
    *,
    organisation_id: UUID,
    slug: str,
    name: str,
    locale: str,
    realm: str,
    now: Any,
) -> UUID:
    """Create a shared-infrastructure tenant for PME self-serve bound to the shared realm."""
    if not connection.in_atomic_block:
        raise RuntimeError("self-serve tenant must be created inside an atomic transaction")
    shared_host_status = (
        Tenant.objects.filter(slug=realm, is_default_community=True)
        .exclude(status="deleted")
        .values_list("status", flat=True)
        .first()
    )
    initial_status = (
        "provisioning" if shared_host_status in {"ordered", "provisioning", "failed"} else "active"
    )
    tenant = Tenant.objects.create(
        organisation_id=organisation_id,
        slug=slug,
        name=name,
        locale=locale,
        status=initial_status,
        status_changed_at=now,
        pack_code="workspace",
        capacity_tier_code="S",
        apps=["messaging", "visio", "docs"],
        profile_ref="espace-shared-v1",
        realm=realm,
    )
    return tenant.id


def lock_tenant_for_settlement(*, tenant_id: UUID) -> LockedSettlementTenant | None:
    """Lock `Tenant` row for paid order settlement inside the caller's transaction."""
    row = Tenant.objects.select_for_update().filter(id=tenant_id).first()
    if row is None:
        return None
    return LockedSettlementTenant(
        id=row.id,
        status=row.status,
        region=row.region,
        profile_ref=row.profile_ref,
    )


def lock_tenant_for_sovereign_cell(*, tenant_id: UUID) -> LockedSovereignTenant | None:
    """Lock `Tenant` row for operator Sovereign cell handover or slot release."""
    row = Tenant.objects.select_for_update().filter(id=tenant_id).first()
    if row is None:
        return None
    return LockedSovereignTenant(
        id=row.id,
        organisation_id=row.organisation_id,
        status=row.status,
        region=row.region,
        profile_ref=row.profile_ref,
        is_default_community=row.is_default_community,
    )


def transition_tenant_status(*, tenant_id: UUID, expected_status: str, next_status: str) -> bool:
    """Conditionally transition `Tenant.status` from `expected_status` to `next_status`."""
    now = timezone.now()
    moved = Tenant.objects.filter(id=tenant_id, status=expected_status).update(
        status=next_status,
        status_changed_at=now,
        updated_at=now,
    )
    return moved == 1


@transaction.atomic
def record_exchange_status(
    *,
    tenant_id: UUID,
    organisation_id: UUID,
    received_at: datetime,
    socket_serving: bool,
    sweep_failing: bool,
    last_sweep_at: datetime,
) -> bool:
    """Serialize reports with each other and the flag setter on the same tenant row."""
    rows = Tenant.objects.filter(pk=tenant_id, organisation_id=organisation_id)
    row = (
        rows.select_for_update()
        .values_list(
            "matrix_session_exchange",
            "matrix_session_exchange_disabled_at",
            "matrix_session_exchange_stopped_at",
            "matrix_session_exchange_reported_at",
            "matrix_session_exchange_stop_override_at",
        )
        .first()
    )
    if row is None:
        return False

    enabled, disabled_at, stopped_at, latest, override_at = row
    # A serving receipt at or after the disable or the override proves the agent was still up, so
    # an operator's stop override no longer stands. One from before both leaves it in place. The
    # API role holds no UPDATE on the override, so a definer function with the same predicate
    # clears it, and resets the stop interval in the same statement so no stop recorded before
    # the override can confirm without its floor.
    if (
        socket_serving
        and override_at is not None
        and (override_at <= received_at or (disabled_at is not None and disabled_at <= received_at))
    ):
        with connection.cursor() as cursor:
            cursor.execute(
                "SELECT public.tenancy_clear_exchange_stop_override(%s, %s)",
                [tenant_id, received_at],
            )
    if latest is not None and received_at < latest:
        # A concurrent request committed first. Keep its newer observations. If this
        # serving receipt interrupted its stop interval, require a fresh non-serving
        # receipt to start confirmation again.
        if socket_serving and stopped_at is not None and stopped_at <= received_at:
            rows.update(matrix_session_exchange_stopped_at=None)
        return True

    if socket_serving:
        stopped_at = None
    elif (
        stopped_at is None
        and not enabled
        and disabled_at is not None
        and disabled_at <= received_at
    ):
        stopped_at = received_at
    rows.update(
        matrix_session_exchange_reported_at=received_at,
        matrix_session_exchange_socket_serving=socket_serving,
        matrix_session_exchange_sweep_failing=sweep_failing,
        matrix_session_exchange_last_sweep_at=last_sweep_at,
        matrix_session_exchange_stopped_at=stopped_at,
    )
    return True
