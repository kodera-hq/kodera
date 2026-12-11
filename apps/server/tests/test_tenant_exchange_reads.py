"""Core advertises only a ready exchange; desired state can bootstrap Fleet delivery."""

from datetime import timedelta

import pytest
from customer_http_fixtures import http_signer as http_signer
from django.utils import timezone
from test_access_tokens import frozen_clock as frozen_clock
from test_reserved_tenant_platform_labels import organisation
from test_tenant_reads_http import TENANT, TENANTS, body, get, tenant
from test_workspace_onboarding import w as w

from apps.billing.pagination import ListQuery
from apps.billing.tenant_reads import get_tenant, list_tenants
from apps.engine_intents.models import EngineMemberSet, EngineMemberSetHead
from apps.orgs.models import Organisation, SlugReservation
from apps.tenancy.matrix_exchange import set_matrix_session_exchange
from apps.tenancy.models import Tenant

pytestmark = pytest.mark.django_db
HOST = "alpine.kodera.io"
URL = f"https://{HOST}/_kodera/matrix/session"


def member_set(owner, *, revision=1):
    return EngineMemberSet.objects.create(
        organisation=owner,
        revision=revision,
        active_subjects=["synthetic-owner"],
        inactive_subjects=[],
        released_subjects=[],
        reason="owner_claimed",
    )


def exchange_tenant(owner, *, community=False):
    row = Tenant.objects.create(
        organisation=owner,
        slug="community" if community else "alpine",
        is_default_community=community,
        name="Synthetic tenant",
        status="active",
        status_changed_at=timezone.now(),
        pack_code="visio",
        capacity_tier_code="S",
        apps=["messaging"],
    )
    Tenant.objects.filter(pk=row.pk).update(
        realm=owner.realm,
        matrix_session_exchange=True,
        matrix_client_api_host=HOST,
        matrix_session_exchange_socket_serving=True,
        matrix_session_exchange_reported_at=timezone.now(),
    )
    return row


def read(row):
    result = get_tenant(row.organisation_id, row.pk)
    assert result is not None
    page = list_tenants(
        organisation_id=row.organisation_id, query=ListQuery(limit=50, filters={}, after=None)
    )
    assert next(item for item in page["data"] if item["id"] == str(row.pk)) == result
    return result


def test_default_fields_are_present_in_both_http_reads(w):
    row = tenant(w.alpha, "alpine")
    single = body(get(w, TENANT, w.member, tenant_id=row.pk))
    listed = body(get(w, TENANTS, w.member, organisation_id=w.alpha.pk))["data"][0]
    for result in (single, listed):
        assert result["matrix_session_exchange"] is False
        assert result["matrix_session_exchange_url"] is None


def test_ready_exchange_exact_url_in_both_http_reads(w):
    row = exchange_tenant(w.alpha)
    member_set(w.alpha)
    single = body(get(w, TENANT, w.member, tenant_id=row.pk))
    listed = body(get(w, TENANTS, w.member, organisation_id=w.alpha.pk))["data"][0]
    for result in (single, listed):
        assert result["matrix_session_exchange"] is True
        assert result["matrix_session_exchange_url"] == URL


@pytest.mark.parametrize("age", [0, 299, 300])
def test_serving_report_is_fresh_through_exactly_300_seconds(age):
    owner = organisation()
    row = exchange_tenant(owner)
    member_set(owner)
    Tenant.objects.filter(pk=row.pk).update(
        matrix_session_exchange_reported_at=timezone.now() - timedelta(seconds=age)
    )
    assert read(row)["matrix_session_exchange_url"] == URL


@pytest.mark.parametrize(
    "changes",
    [
        {"matrix_session_exchange": False},
        {"matrix_session_exchange_socket_serving": False},
        {"matrix_session_exchange_socket_serving": None},
        {"matrix_session_exchange_reported_at": None},
        {"matrix_client_api_host": ""},
        {"matrix_client_api_host": "alpine.kodera.io:443"},
        {"matrix_client_api_host": "https://alpine.kodera.io"},
        {"matrix_client_api_host": "outside.invalid"},
        {"matrix_client_api_host": "user@alpine.kodera.io"},
        {"matrix_client_api_host": "alpine.kodera.io/path"},
        {"matrix_client_api_host": "alpine.kodera.io?query"},
        {"matrix_client_api_host": "alpine.kodera.io#fragment"},
        {"status": "deleted"},
        {"realm": None},
        {"realm": "another-realm"},
        {"is_default_community": True},
    ],
)
def test_no_url_without_every_readiness_and_eligibility_condition(changes):
    owner = organisation()
    row = exchange_tenant(owner, community=changes.get("is_default_community", False))
    member_set(owner)
    Tenant.objects.filter(pk=row.pk).update(**changes)
    result = read(row)
    assert result["matrix_session_exchange"] is changes.get("matrix_session_exchange", True)
    assert result["matrix_session_exchange_url"] is None


@pytest.mark.parametrize("age", [timedelta(seconds=300, microseconds=1), timedelta(seconds=-1)])
def test_stale_or_future_report_does_not_advertise(age):
    owner = organisation()
    row = exchange_tenant(owner)
    member_set(owner)
    Tenant.objects.filter(pk=row.pk).update(
        matrix_session_exchange_reported_at=timezone.now() - age
    )
    assert read(row)["matrix_session_exchange_url"] is None


@pytest.mark.parametrize("evidence", ["none", "head-only", "another-organisation"])
def test_only_a_recorded_member_set_for_this_organisation_counts(evidence):
    owner = organisation()
    row = exchange_tenant(owner)
    if evidence == "head-only":
        EngineMemberSetHead.objects.create(organisation=owner, revision=1)
    elif evidence == "another-organisation":
        member_set(organisation("another"))
    result = read(row)
    assert result["matrix_session_exchange"] is True
    assert result["matrix_session_exchange_url"] is None


def test_shared_realm_cannot_advertise_after_an_eligibility_change():
    owner = organisation()
    row = exchange_tenant(owner)
    member_set(owner)
    Organisation.objects.filter(pk=owner.pk).update(shared_realm=True)
    assert read(row)["matrix_session_exchange_url"] is None


def test_advertised_origin_uses_the_recorded_client_api_subdomain():
    owner = organisation()
    row = exchange_tenant(owner)
    member_set(owner)
    Tenant.objects.filter(pk=row.pk).update(matrix_client_api_host="api.alpine.kodera.io")
    assert read(row)["matrix_session_exchange_url"] == (
        "https://api.alpine.kodera.io/_kodera/matrix/session"
    )


def test_default_community_organisation_cannot_advertise_an_ordinary_tenant():
    owner = Organisation.objects.create(
        slug="community",
        realm="community",
        issuer="https://identity.customer.test/realms/community",
        name="Community",
        is_default_community=True,
    )
    SlugReservation.objects.create(
        namespace="organisation", slug=owner.slug, organisation=owner, state="provisional"
    )
    row = exchange_tenant(owner)
    member_set(owner)
    assert read(row)["matrix_session_exchange_url"] is None


def test_desired_state_bootstraps_without_report_and_disable_is_immediate():
    owner = organisation()
    row = exchange_tenant(owner)
    member_set(owner)
    Tenant.objects.filter(pk=row.pk).update(
        matrix_session_exchange_socket_serving=None, matrix_session_exchange_reported_at=None
    )
    result = read(row)
    assert result["matrix_session_exchange"] is True
    assert result["matrix_session_exchange_url"] is None
    Tenant.objects.filter(pk=row.pk).update(
        matrix_session_exchange_socket_serving=True,
        matrix_session_exchange_reported_at=timezone.now(),
    )
    assert read(row)["matrix_session_exchange_url"] == URL
    set_matrix_session_exchange(tenant_id=row.pk, enabled=False, suffix="kodera.io")
    result = read(row)
    assert result["matrix_session_exchange"] is False
    assert result["matrix_session_exchange_url"] is None


def test_list_and_single_read_member_set_and_organisation_without_extra_queries(
    django_assert_num_queries,
):
    owner = organisation()
    row = exchange_tenant(owner)
    member_set(owner)
    member_set(owner, revision=2)
    expected_ids = {str(row.pk)}
    for index in range(8):
        expected_ids.add(str(tenant(owner, f"alpine-{index}").pk))
    with django_assert_num_queries(1):
        page = list_tenants(
            organisation_id=owner.pk, query=ListQuery(limit=50, filters={}, after=None)
        )
    assert len(page["data"]) == 9
    assert {item["id"] for item in page["data"]} == expected_ids
    assert sum(item["matrix_session_exchange_url"] == URL for item in page["data"]) == 1
    with django_assert_num_queries(1):
        result = get_tenant(owner.pk, row.pk)
    assert result is not None and result["matrix_session_exchange_url"] == URL
