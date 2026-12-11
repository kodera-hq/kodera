"""Anonymous discovery, admitted customer reads, the staff intake, membership administration and
invitations, the workspace operations,
the billing operations, the legal documents and the DPA, the agents' engine commands, and the
existing diagnostics."""

from django.urls import include, path

from apps.billing.api import tenants as tenancy, views as billing
from apps.billing.api.downloads import credit_note_download, invoice_download
from apps.billing.api.help_context import help_context
from apps.billing.api.membership_count import membership_count
from apps.billing.api.monetization import (
    boost_checkout,
    connect_onboarding,
    dac7_report_export,
    vip_pass_checkout,
    vip_tiers,
    workspace_monetization,
)
from apps.billing.api.slug_availability import slug_availability
from apps.billing.api.vat_status import billing_vat
from apps.billing.api.webhooks import stripe_webhook
from apps.confidential.api import views as confidential
from apps.e2ee.api.gate import ROOT as CONFIDENTIAL
from apps.engine_intents.api.views import ack, channel_authority, commands, exchange_status, result
from apps.identity.api.discovery import discovery
from apps.identity.api.passport import (
    passport_magic_link_request,
    passport_magic_link_verify,
    passport_switch_workspace,
    passport_workspaces,
)
from apps.identity.api.views import me
from apps.legal.api import views as legal
from apps.orgs.api import privacy
from apps.orgs.api.bootstrap import organisation_bootstrap
from apps.orgs.api.detail import organisation_detail
from apps.orgs.api.intake import organisations
from apps.orgs.api.invitations import (
    accept_invitation,
    invitation,
    organisation_invitations,
    preview_invitation,
    resend_invitation,
)
from apps.orgs.api.membership_detail import membership
from apps.orgs.api.memberships import membership_directory
from apps.orgs.api.notice_contacts import notice_contacts
from apps.orgs.api.owner_claims import consume_owner_claim
from apps.support.api.community import community_support_tickets
from apps.support.api.views import bug_reports, support_tickets
from apps.workspaces.api import administration as structure, bridges, quotas
from apps.workspaces.api.instant_claim import instant_claim
from apps.workspaces.api.self_serve import self_serve_workspace
from apps.workspaces.api.views import initialise, workspace
from core.well_known import apple_app_site_association, assetlinks

from .urls import urlpatterns as diagnostics

urlpatterns = [
    path(
        CONFIDENTIAL + "rooms/<uuid:room_id>/discovery",
        confidential.discovery,
    ),
    path(
        CONFIDENTIAL + "verification-bundles",
        confidential.bundles,
    ),
    path(
        CONFIDENTIAL + "key-backup",
        confidential.key_backup,
    ),
    path("agent/v1/channel-authority", channel_authority),
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/channel-governance", bridges.overview
    ),
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/partner-agreements", bridges.propose
    ),
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/partner-agreements/<uuid:agreement_id>/actions/transition",
        bridges.transition,
    ),
    path("api/v1/organisations/<uuid:organisation_id>/workspace/guest-grants", bridges.guests),
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/guest-grants/<uuid:grant_id>/actions/revoke",
        bridges.revoke,
    ),
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/guest-channel", bridges.guest_channel
    ),
    *diagnostics,
    path(".well-known/apple-app-site-association", apple_app_site_association),
    path(".well-known/assetlinks.json", assetlinks),
    path("staff/v1/", include("core.staff_api.urls")),
    path("api/v1/organisations/<uuid:organisation_id>/workspace/quotas/usage", quotas.usage),
    path("api/v1/organisations/<uuid:organisation_id>/workspace/quotas/limits", quotas.limits),
    path("", include("apps.workspaces.api.moderation_urls")),
    path("", include("apps.media.api.urls")),
    path("", include("apps.notifications.api.urls")),
    path("", include("apps.proximity.api.urls")),
    # Every confidential route lies under CONFIDENTIAL: while the relay is off the edge gate
    # (apps/e2ee/api/gate.py) answers it 503 first, and each operation also refuses on its own.
    path("", include("apps.e2ee.api.urls")),
    path("", include("apps.ai_gateway.api.urls")),
    path("", include("apps.calendar.api.urls")),
    path("", include("apps.docs.api.urls")),
    path("", include("apps.extensions.api.urls")),
    path("api/v1/me", me),
    path("api/v1/me/privacy/exports", privacy.account_exports),
    path("api/v1/me/privacy/exports/<uuid:request_id>", privacy.account_export),
    path("api/v1/me/privacy/exports/<uuid:request_id>/download", privacy.account_download),
    path("api/v1/me/privacy/deletions", privacy.account_deletions),
    path("api/v1/me/privacy/deletions/<uuid:request_id>", privacy.account_deletion),
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/privacy/exports",
        privacy.workspace_exports,
    ),
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/privacy/exports/<uuid:request_id>",
        privacy.workspace_export,
    ),
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/privacy/exports/<uuid:request_id>/download",
        privacy.workspace_download,
    ),
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/privacy/deletions",
        privacy.workspace_deletions,
    ),
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/privacy/deletions/<uuid:request_id>",
        privacy.workspace_deletion,
    ),
    path("api/v1/workspaces/instant-claim", instant_claim),
    path("api/v1/workspaces/self-serve", self_serve_workspace),
    path("api/v1/auth/discover", discovery),
    path("api/v1/auth/passport/magic-link/request", passport_magic_link_request),
    path("api/v1/auth/passport/magic-link/verify", passport_magic_link_verify),
    path("api/v1/auth/passport/workspaces", passport_workspaces),
    path("api/v1/auth/passport/switch-workspace", passport_switch_workspace),
    path("api/v1/billing/webhooks/stripe", stripe_webhook),
    path("api/v1/webhooks/stripe", stripe_webhook),
    path("api/v1/organisations", organisations),
    path("api/v1/organisations/<uuid:organisation_id>", organisation_detail),
    path("api/v1/organisations/<uuid:organisation_id>/bootstrap", organisation_bootstrap),
    path("api/v1/organisations/<uuid:organisation_id>/notice-contacts", notice_contacts),
    path("api/v1/organisations/<uuid:organisation_id>/billing/vat-status", billing_vat),
    path("api/v1/organisations/<str:organisation_id>/memberships", membership_directory),
    path(
        "api/v1/organisations/<uuid:organisation_id>/memberships/count",
        membership_count,
    ),
    path(
        "api/v1/organisations/<uuid:organisation_id>/memberships/<uuid:membership_id>",
        membership,
    ),
    path("api/v1/owner-claims/actions/consume", consume_owner_claim),
    # Support tickets (docs/specs/SUPPORT_TICKETS.md) and zero-PII bug reports.
    path("api/v1/support/tickets", support_tickets),
    path(
        "api/v1/organisations/<uuid:organisation_id>/support/bug-reports",
        bug_reports,
    ),
    path("api/v1/community/support/tickets", community_support_tickets),
    # Invitations (docs/specs/INVITATIONS.md).
    path(
        "api/v1/organisations/<uuid:organisation_id>/invitations",
        organisation_invitations,
    ),
    path("api/v1/invitations/accept", accept_invitation),
    path("api/v1/invitations/preview", preview_invitation),
    path("api/v1/invitations/<uuid:invitation_id>", invitation),
    path("api/v1/invitations/<uuid:invitation_id>/actions/resend", resend_invitation),
    path("api/v1/organisations/<uuid:organisation_id>/workspace", workspace),
    path("api/v1/organisations/<uuid:organisation_id>/workspace/actions/initialise", initialise),
    # The structure administration (docs/specs/ESPACE_STRUCTURE.md §3).
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/categories",
        structure.categories,
    ),
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/categories/<uuid:category_id>",
        structure.category,
    ),
    path("api/v1/organisations/<uuid:organisation_id>/workspace/channels", structure.channels),
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/channels/<uuid:channel_id>",
        structure.channel,
    ),
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/channels/<uuid:channel_id>"
        "/actions/archive",
        structure.archive,
    ),
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/channels/<uuid:channel_id>"
        "/actions/unarchive",
        structure.unarchive,
    ),
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/channels/<uuid:channel_id>/access",
        structure.access,
    ),
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/administration",
        structure.administration,
    ),
    path("api/v1/catalog/plans", billing.plans),
    path("api/v1/catalog/packs", billing.packs),
    path("api/v1/catalog/capacity-tiers", billing.capacity_tiers),
    path("api/v1/catalog/prices", billing.prices),
    path("api/v1/organisations/<uuid:organisation_id>/orders", billing.orders),
    path("api/v1/orders/<uuid:order_id>", billing.order),
    path("api/v1/orders/<uuid:order_id>/actions/cancel", billing.cancel_order),
    path("api/v1/organisations/<uuid:organisation_id>/subscriptions", billing.subscriptions),
    path("api/v1/slug-availability", slug_availability),
    path("api/v1/support/help-context", help_context),
    path("api/v1/organisations/<uuid:organisation_id>/tenants", tenancy.tenants),
    path("api/v1/tenants/<uuid:tenant_id>", tenancy.tenant),
    path("api/v1/tenants/<uuid:tenant_id>/status", tenancy.tenant_status),
    path("api/v1/organisations/<uuid:organisation_id>/status-summary", tenancy.status_summary),
    path("api/v1/subscriptions/<uuid:subscription_id>", billing.subscription),
    path("api/v1/organisations/<uuid:organisation_id>/invoices", billing.invoices),
    path("api/v1/invoices/<uuid:invoice_id>", billing.invoice),
    path("api/v1/organisations/<uuid:organisation_id>/credit-notes", billing.credit_notes),
    path("api/v1/credit-notes/<uuid:credit_note_id>", billing.credit_note),
    path("api/v1/invoices/<uuid:invoice_id>/payment-link", billing.payment_link),
    path("api/v1/invoices/<uuid:invoice_id>/download", invoice_download),
    path("api/v1/credit-notes/<uuid:credit_note_id>/download", credit_note_download),
    path("api/v1/organisations/<uuid:organisation_id>/dunning", billing.dunning),
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/monetization",
        workspace_monetization,
    ),
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/monetization/boosts/checkout",
        boost_checkout,
    ),
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/monetization/connect/onboarding",
        connect_onboarding,
    ),
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/monetization/vip-tiers",
        vip_tiers,
    ),
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/monetization/vip-passes/checkout",
        vip_pass_checkout,
    ),
    path(
        "api/v1/organisations/<uuid:organisation_id>/workspace/monetization/dac7-report",
        dac7_report_export,
    ),
    path("api/v1/legal-documents", legal.legal_documents),
    path(
        "api/v1/legal-documents/<str:code>/<str:version>/<str:locale>",
        legal.legal_document_text,
    ),
    path("api/v1/organisations/<uuid:organisation_id>/dpa", legal.dpa),
    path("api/v1/organisations/<uuid:organisation_id>/dpa/<uuid:dpa_id>", legal.dpa_detail),
    # Tenant agent reports and command delivery (ADR-0016, ADR-0027).
    path("agent/v1/exchange-status", exchange_status),
    path("agent/v1/commands", commands),
    path("agent/v1/commands/<uuid:command_id>/ack", ack),
    path("agent/v1/commands/<uuid:command_id>/result", result),
]

handler404 = "core.api.errors.not_found"
handler500 = "core.api.errors.server_error"
