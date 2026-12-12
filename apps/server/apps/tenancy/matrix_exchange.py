"""Operator-side eligibility and realm handoff for native session exchange (SRV-ADR-0027)."""

import re
from datetime import datetime, timedelta
from socket import inet_aton
from uuid import UUID

from django.db import IntegrityError, transaction
from django.db.models import Q
from django.utils import timezone
from psycopg.errors import UniqueViolation

from config.environment import MATRIX_DOMAIN_SUFFIX

from .models import STOP_OVERRIDE_FIELDS, Tenant, is_reserved_tenant_slug
from .services import SLUG_PATTERN

try:
    import idna
except ModuleNotFoundError:
    # The minimal runtime omits idna. LDH, length and hyphen checks below cover
    # the entire admitted ASCII subset of IDNA2008, including exclusion of A-labels.
    idna = None  # type: ignore[assignment]

STOP_FLOOR = timedelta(minutes=15)
REPORT_FRESHNESS = timedelta(minutes=5)


class ExchangeEligibilityError(ValueError):
    """The tenant cannot take this realm's exchange."""


def validate_client_api_host(client_api_host: str, *, slug: str, suffix: str) -> str:
    """Return a bare ASCII host. A host without a scheme also denotes HTTPS."""
    if not all(value.isascii() for value in (client_api_host, slug, suffix)):
        raise ExchangeEligibilityError("Expected an ASCII hostname")
    host = client_api_host.lower().removeprefix("https://")
    slug, suffix = slug.lower(), suffix.lower()
    server_name = f"{slug}.{suffix}"
    if not (
        SLUG_PATTERN.fullmatch(slug)
        and not is_reserved_tenant_slug(slug)
        and MATRIX_DOMAIN_SUFFIX.fullmatch(suffix)
        and MATRIX_DOMAIN_SUFFIX.fullmatch(host)
        and (host == server_name or host.endswith("." + server_name))
    ):
        raise ExchangeEligibilityError("Expected an HTTPS host under the tenant's server name")
    labels = host.split(".")  # Includes every label of the validated server name.
    if any(label[2:4] == "--" for label in labels):
        raise ExchangeEligibilityError("Expected a plain ASCII DNS label")
    if idna is not None:
        try:
            idna.encode(host, uts46=False)
        except idna.IDNAError as error:
            raise ExchangeEligibilityError("Expected an IDNA2008 hostname") from error

    # A subdomain can hide an IP-valued server name. WHATWG also attempts IPv4
    # parsing for numeric final labels even when inet_aton rejects the whole name.
    for name in (server_name, host):
        try:
            inet_aton(name)
        except OSError:
            continue
        raise ExchangeEligibilityError("Expected a DNS name, not an IP address")
    last = labels[-1]
    if not re.search(r"[a-z]", last) or re.fullmatch(r"0x[0-9a-f]*", last):
        raise ExchangeEligibilityError("Expected a DNS name, not an IP address")
    return host


def _clear_stop_override(tenant: Tenant) -> None:
    """An override confirms one disable only; it never carries over to a later one."""
    for field in STOP_OVERRIDE_FIELDS:
        setattr(tenant, field, None)


def _stop_overridden(tenant: Tenant, now: datetime) -> bool:
    """An operator's audited override, still held to the full floor from the later of the disable
    and the override itself, whichever order the clock put them in.

    A serving report received at or after the earlier of the two voids the override: the agent
    proved it was still up. Only a report from strictly before both leaves it standing, the case of
    an agent host lost before its exchange was disabled."""
    disabled = tenant.matrix_session_exchange_disabled_at
    overridden = tenant.matrix_session_exchange_stop_override_at
    if disabled is None or overridden is None:
        return False
    reported = tenant.matrix_session_exchange_reported_at
    if (
        tenant.matrix_session_exchange_socket_serving is True
        and reported is not None
        and reported >= min(disabled, overridden)
    ):
        return False
    return (
        tenant.matrix_session_exchange_stop_override_by is not None
        and bool(tenant.matrix_session_exchange_stop_override_reason)
        and now - max(disabled, overridden) >= STOP_FLOOR
    )


def _confirmed_stopped(tenant: Tenant, now: datetime) -> bool:
    if tenant.matrix_session_exchange_stop_override_at is not None:
        # A recorded override owns the decision: reports that predate it never shorten its floor.
        return _stop_overridden(tenant, now)
    disabled = tenant.matrix_session_exchange_disabled_at
    stopped = tenant.matrix_session_exchange_stopped_at
    reported = tenant.matrix_session_exchange_reported_at
    return (
        disabled is not None
        and stopped is not None
        and disabled <= stopped <= now - STOP_FLOOR
        and tenant.matrix_session_exchange_socket_serving is False
        and reported is not None
        and stopped <= reported <= now
        and now - reported <= REPORT_FRESHNESS
    )


def _require_eligible_tenant(tenant: Tenant) -> None:
    if tenant.status == "deleted":
        raise ExchangeEligibilityError("The tenant is deleted")
    if (
        tenant.is_default_community
        or tenant.slug == "community"
        or tenant.organisation.is_default_community
    ):
        raise ExchangeEligibilityError("The default community is ineligible")
    if tenant.organisation.shared_realm:
        raise ExchangeEligibilityError("A shared realm is ineligible")
    if not tenant.realm or tenant.realm != tenant.organisation.realm:
        raise ExchangeEligibilityError("The tenant must have its organisation's dedicated realm")


@transaction.atomic
def set_matrix_session_exchange(
    *, tenant_id: UUID, enabled: bool, suffix: str, client_api_host: str | None = None
) -> None:
    tenant = (
        Tenant.objects.select_related("organisation")
        .select_for_update(of=("self",))
        .get(pk=tenant_id)
    )
    if not enabled:
        if tenant.matrix_session_exchange:
            tenant.matrix_session_exchange = False
            tenant.matrix_client_api_host = None
            if tenant.matrix_session_exchange_disabled_at is None:
                tenant.matrix_session_exchange_disabled_at = timezone.now()
            _clear_stop_override(tenant)
            tenant.save(
                update_fields=[
                    "matrix_session_exchange",
                    "matrix_client_api_host",
                    "matrix_session_exchange_disabled_at",
                    *STOP_OVERRIDE_FIELDS,
                    "updated_at",
                ]
            )
        return

    _require_eligible_tenant(tenant)
    if client_api_host is None:
        raise ExchangeEligibilityError("A client API host is required")
    tenant.matrix_client_api_host = validate_client_api_host(
        client_api_host, slug=tenant.slug, suffix=suffix
    )
    if tenant.matrix_session_exchange:
        tenant.save(update_fields=["matrix_client_api_host", "updated_at"])
        return

    tenant.matrix_session_exchange = True
    tenant.matrix_session_exchange_disabled_at = None
    tenant.matrix_session_exchange_stopped_at = None
    _clear_stop_override(tenant)
    # Acquire the partial unique index entry before reading handoff history. If a
    # competing owner disabled or was deleted while we waited, the next statement
    # sees its committed state. A refusal rolls the claim and host change back.
    try:
        tenant.save(
            update_fields=[
                "matrix_session_exchange",
                "matrix_session_exchange_disabled_at",
                "matrix_session_exchange_stopped_at",
                *STOP_OVERRIDE_FIELDS,
                "matrix_client_api_host",
                "updated_at",
            ]
        )
    except IntegrityError as error:
        cause = error.__cause__
        if (
            isinstance(cause, UniqueViolation)
            and cause.diag.constraint_name == "tenancy_exchange_realm_unique"
        ):
            raise ExchangeEligibilityError("Another tenant has the exchange enabled") from error
        raise

    previous = list(
        Tenant.objects.filter(realm=tenant.realm)
        .exclude(pk=tenant.pk)
        .filter(
            Q(matrix_session_exchange=True) | Q(matrix_session_exchange_disabled_at__isnull=False)
        )
    )
    now = timezone.now()
    for other in previous:
        if other.matrix_session_exchange:
            raise ExchangeEligibilityError("Another tenant has the exchange enabled")
        if not _confirmed_stopped(other, now):
            raise ExchangeEligibilityError("Another tenant has not confirmed its stop")
