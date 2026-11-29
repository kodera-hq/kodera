"""Uniform workspace destinations on Passport, Me and Tenant HTTP reads."""

from collections.abc import Callable
from typing import Any, TypedDict, cast

import pytest
from customer_http_fixtures import (
    configure as _configure,
    http_signer as http_signer,
    http_world as http_world,
    token as _token,
    trust_entry as _trust_entry,
)
from django.core.exceptions import ImproperlyConfigured
from django.db import transaction
from django.test import Client
from django.utils import timezone
from test_access_tokens import frozen_clock as frozen_clock
from test_customer_persistence_models import anchor_models as _anchor_models, identity as _identity
from test_workspace_onboarding import call as _call

from apps.tenancy.models import Tenant
from config.environment import community_origin
from core.links import workspace_destination_url, workspace_hosting_mode
from core.passport import compute_pkce_s256

# The shared fixture factories expose dynamic worlds and HTTP projections.
configure = cast(Callable[..., Any], _configure)
token = cast(Callable[..., Any], _token)
trust_entry = cast(Callable[..., Any], _trust_entry)
anchor_models = cast(Callable[..., Any], _anchor_models)
identity = cast(Callable[..., Any], _identity)
call = cast(Callable[..., Any], _call)


class AuthorizationHeaders(TypedDict):
    HTTP_AUTHORIZATION: str


@pytest.mark.django_db(transaction=True)
@pytest.mark.parametrize("origins", ["relative", "app", "split"])
def test_destination_projections_match_across_realms(
    settings: Any, http_signer: Any, origins: str
) -> None:  # noqa: F811
    settings.KODERA_APP_ORIGIN = None if origins == "relative" else "https://app.customer.test"
    settings.KODERA_COMMUNITY_ORIGIN = (
        "https://community.customer.test" if origins == "split" else None
    )
    models = anchor_models()
    person = models.User.objects.create(email="person@customer.test", display_name="Test Person")
    entries = []
    for slug, tier, shared in [
        ("community", "community", False),
        ("small-team", "freemium_pme", True),
        ("cloud-team", "cloud_collaborative", True),
        ("sovereign-team", "sovereign", False),
        ("enterprise-team", "enterprise", False),
        ("pooled-team", "sovereign", False),
    ]:
        realm = "community" if shared else slug
        with transaction.atomic():
            organisation = models.Organisation.objects.create(
                slug=slug,
                name=slug,
                realm=realm,
                issuer=f"https://identity.customer.test/realms/{realm}",
                state="active",
                shared_realm=shared,
                is_default_community=slug == "community",
                plan_tier=tier,
            )
            models.SlugReservation.objects.create(
                namespace="organisation",
                slug=slug,
                organisation=organisation,
                state="permanent",
                protected_at=timezone.now(),
            )
            models.Membership.objects.create(
                user=person,
                organisation=organisation,
                role="org_owner",
                state="active",
                accepted_at=timezone.now(),
            )
        identity(models, organisation, person, subject="destination-person")
        tenant = Tenant.objects.create(
            organisation=organisation,
            slug=slug if shared or slug == "community" else f"{slug}-cell",
            name=slug,
            is_default_community=slug == "community",
            status="active",
            status_changed_at=timezone.now(),
            realm=realm,
            profile_ref=None
            if slug == "community"
            else "espace-shared-v1"
            if shared or slug == "pooled-team"
            else "sovereign-pro2-s-v1",
            apps=["messaging"],
            pack_code="workspace",
            capacity_tier_code="S",
        )
        entries.append((organisation, tenant))
    configure(
        settings,
        [
            trust_entry(http_signer, issuer)
            for issuer in dict.fromkeys(org.issuer for org, _ in entries)
        ],
    )
    client = Client()
    bearer = token(http_signer, entries[0][0].issuer, subject="destination-person")
    headers: AuthorizationHeaders = {"HTTP_AUTHORIZATION": f"Bearer {bearer}"}
    passport = call(
        client.get("/api/v1/auth/passport/workspaces", **headers),
        "/auth/passport/workspaces",
        "get",
    )
    me = call(client.get("/api/v1/me", **headers), "/me", "get")
    assert passport.status_code == me.status_code == 200
    deliveries: list[Any] = []
    settings.KODERA_PASSPORT_HMAC_KEY = "destination-test-hmac-key-0000000000000000"
    settings.KODERA_PASSPORT_DELIVERY_SINK = deliveries.append
    verifier = "destination-pkce-verifier-000000000000000000000000"
    requested = client.post(
        "/api/v1/auth/passport/magic-link/request",
        data={
            "email": person.email,
            "code_challenge": compute_pkce_s256(verifier),
            "code_challenge_method": "S256",
        },
        content_type="application/json",
    )
    assert requested.status_code == 202 and len(deliveries) == 1
    verified = call(
        client.post(
            "/api/v1/auth/passport/magic-link/verify",
            data={"token": deliveries[0].raw_token, "code_verifier": verifier},
            content_type="application/json",
        ),
        "/auth/passport/magic-link/verify",
        "post",
    )
    assert verified.status_code == 200

    def without_active(entries: Any) -> Any:
        return [
            {key: value for key, value in entry.items() if key != "active"} for entry in entries
        ]

    assert without_active(verified.json()["workspaces"]) == without_active(
        passport.json()["workspaces"]
    )

    by_slug = {e["organisation_slug"]: e for e in passport.json()["workspaces"]}
    me_by_slug = {e["organisation"]["slug"]: e for e in me.json()["organisations"]}
    assert set(by_slug) == {org.slug for org, _ in entries}
    for org, tenant in entries:
        origin = settings.KODERA_APP_ORIGIN or ""
        if org.is_default_community:
            origin = settings.KODERA_COMMUNITY_ORIGIN or origin
        expected = {
            "shared_realm": org.shared_realm,
            "is_default_community": org.is_default_community,
            "plan_tier": org.plan_tier,
            "realm": org.realm,
            "hosting_mode": "shared"
            if org.shared_realm or org.is_default_community or org.slug == "pooled-team"
            else "dedicated",
            "destination_url": f"{origin}/{org.slug}/workspace",
        }
        for projection in [by_slug[org.slug], me_by_slug[org.slug]]:
            assert {key: projection[key] for key in expected} == expected
        headers = {
            "HTTP_AUTHORIZATION": "Bearer "
            + token(http_signer, org.issuer, subject="destination-person")
        }
        listing = call(
            client.get(f"/api/v1/organisations/{org.id}/tenants", **headers),
            "/organisations/{organisation_id}/tenants",
            "get",
        )
        single = call(
            client.get(f"/api/v1/tenants/{tenant.id}", **headers), "/tenants/{tenant_id}", "get"
        )
        assert listing.status_code == single.status_code == 200
        for projection in [listing.json()["data"][0], single.json()]:
            assert projection["hosting_mode"] == expected["hosting_mode"]
            assert projection["destination_url"] == expected["destination_url"]


@pytest.mark.parametrize("profile", ["espace-shared-v1", "espace-shared-v2"])
def test_shared_profiles_determine_hosting_even_without_shared_realm(profile: str) -> None:
    assert workspace_hosting_mode(profile_ref=profile) == "shared"
    assert workspace_hosting_mode(profile_ref="sovereign-pro2-s-v1") == "dedicated"


def test_community_flag_uses_the_canonical_route(settings: Any) -> None:
    settings.KODERA_COMMUNITY_ORIGIN = "https://community.customer.test"
    assert workspace_destination_url(slug="legacy-team", is_default_community=True) == (
        "https://community.customer.test/community/workspace"
    )


def test_optional_community_origin_configuration() -> None:
    assert community_origin({}) is None
    assert community_origin({"KODERA_COMMUNITY_ORIGIN": ""}) is None
    assert community_origin({"KODERA_COMMUNITY_ORIGIN": "https://community.customer.test"}) == (
        "https://community.customer.test"
    )
    for value in [
        "javascript:alert(1)",
        "http://community.customer.test",
        "https://example.test/path",
    ]:
        with pytest.raises(ImproperlyConfigured):
            community_origin({"KODERA_COMMUNITY_ORIGIN": value})


@pytest.mark.django_db
def test_identity_only_reader_omits_unknown_hosting_mode(
    http_world: Any, monkeypatch: pytest.MonkeyPatch
) -> None:
    from customer_http_fixtures import request as _request

    request = cast(Callable[..., Any], _request)

    from apps.identity import passport
    from apps.tenancy import selectors as tenancy

    monkeypatch.setattr(tenancy, "can_read_tenant_profiles", lambda: False)
    monkeypatch.setattr(passport, "organisation_tenant_profiles", lambda **_: None)
    response = request(http_world.client, http_world.credential)
    assert response.status_code == 200
    assert "hosting_mode" not in response.json()["organisations"][0]
    directory = http_world.client.get(
        "/api/v1/auth/passport/workspaces",
        HTTP_AUTHORIZATION=f"Bearer {http_world.credential}",
    )
    assert directory.status_code == 200
    entries = directory.json()["workspaces"]
    assert entries
    assert all("hosting_mode" not in entry for entry in entries)
    assert all("destination_url" in entry for entry in entries)


@pytest.mark.django_db
def test_tenant_profile_projection_uses_newest_non_deleted_tenant(http_world: Any) -> None:
    from apps.tenancy.selectors import organisation_tenant_profiles

    org = http_world.first
    for slug, profile, status in [
        ("old-cell", "sovereign-pro2-s-v1", "active"),
        ("pooled-cell", "espace-shared-v2", "active"),
        ("deleted-cell", "sovereign-pro2-s-v1", "deleted"),
    ]:
        Tenant.objects.create(
            organisation=org,
            slug=slug,
            name=slug,
            status=status,
            status_changed_at=timezone.now(),
            realm=org.realm,
            profile_ref=profile,
            apps=["messaging"],
            pack_code="workspace",
            capacity_tier_code="S",
        )
    assert organisation_tenant_profiles(organisation_ids=(org.id,)) == {org.id: "espace-shared-v2"}


@pytest.mark.django_db
def test_profile_query_respects_identity_only_and_column_scoped_reader_grants(
    http_world: Any,
) -> None:
    from django.db import connection

    from apps.tenancy.selectors import organisation_tenant_profiles

    org = http_world.first
    Tenant.objects.create(
        organisation=org,
        slug="reader-cell",
        name="Reader Cell",
        status="active",
        status_changed_at=timezone.now(),
        realm=org.realm,
        profile_ref="espace-shared-v1",
        apps=["messaging"],
        pack_code="workspace",
        capacity_tier_code="S",
    )
    # Role creation and grants roll back with this test's transaction.
    with transaction.atomic(), connection.cursor() as cursor:
        cursor.execute("CREATE ROLE destination_profile_reader NOLOGIN")
        cursor.execute("SET LOCAL ROLE destination_profile_reader")
        try:
            assert organisation_tenant_profiles(organisation_ids=(org.id,)) is None
        finally:
            cursor.execute("RESET ROLE")
        cursor.execute(
            "GRANT SELECT (organisation_id, profile_ref, status, created_at, id) "
            "ON tenancy_tenant TO destination_profile_reader"
        )
        cursor.execute("SET LOCAL ROLE destination_profile_reader")
        try:
            assert organisation_tenant_profiles(organisation_ids=(org.id,)) == {
                org.id: "espace-shared-v1"
            }
        finally:
            cursor.execute("RESET ROLE")
        transaction.set_rollback(True)
