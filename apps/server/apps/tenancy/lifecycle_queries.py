"""Tenant preferences needed by workspace lifecycle notices."""

from uuid import UUID

from .models import Tenant


def inactivity_warning_locale(organisation_id: UUID) -> str:
    tenant = Tenant.objects.filter(organisation_id=organisation_id).first()
    return tenant.locale if tenant and tenant.locale in {"fr", "en"} else "fr"
