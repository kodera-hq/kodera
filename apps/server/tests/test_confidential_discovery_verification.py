# ruff: noqa: S101
"""Confidential room discovery (G-13) admission & strict query-parameter ordering verification."""

from uuid import uuid4

import pytest
from customer_http_fixtures import configure, http_signer as http_signer, token, trust_entry
from django.test import Client
from test_access_tokens import frozen_clock as frozen_clock
from test_e2ee_relay import relay as relay
from workspace_safety.test_moderation import world as world

from apps.confidential import services as confidential_services

pytestmark = [
    pytest.mark.django_db(transaction=True),
    pytest.mark.usefixtures("adapter"),
]


@pytest.fixture
def adapter(settings):
    settings.ROOT_URLCONF = "config.customer_urls"
    settings.KODERA_E2EE_RELAY_ENABLED = True


@pytest.fixture
def http(world, http_signer, frozen_clock, settings):
    org, _, _, tokens = world
    staff_issuer = settings.KODERA_STAFF_ISSUER
    configure(
        settings,
        [
            trust_entry(http_signer, org.issuer),
            trust_entry(http_signer, staff_issuer, lane="staff"),
        ],
    )
    settings.KODERA_CONSOLE_CLIENT_ID = "synthetic-console"
    return (
        Client(HTTP_HOST="127.0.0.1"),
        [
            token(http_signer, org.issuer, subject=item.subject, email_verified=True)
            for item in tokens
        ],
        token(
            http_signer,
            staff_issuer,
            subject="staff-operator-g13",
            azp="staff-console",
            amr=["mfa"],
            email_verified=True,
        ),
        token(
            http_signer,
            org.issuer,
            subject=f"unbound-{uuid4().hex[:8]}",
            email_verified=True,
        ),
    )


def _discovery_url(org_id, room_id, query_string: str = "") -> str:
    base = f"/api/v1/organisations/{org_id}/confidential/rooms/{room_id}/discovery"
    return f"{base}?{query_string}" if query_string else base


def test_discovery_enforces_exact_order_405_401_staff_403_flag_503_membership_before_query_422(
    relay, http, settings, monkeypatch
):
    """Proves G-13 strict ordering: 405 -> 401 -> staff 403 -> flag 503 -> membership 403/404 ->
    strict deviceId query 422, without ever invoking `services.discover`."""
    called = []

    def unexpected_discover(*args, **kwargs):
        called.append((args, kwargs))
        raise AssertionError("services.discover must not be called for refused requests")

    monkeypatch.setattr(confidential_services, "discover", unexpected_discover)

    client, member_tokens, staff_token, unbound_token = http
    org_id, room_id = relay[0].id, relay[6]
    invalid_query = "extra=1"

    # 1. Method not allowed (405) before authentication.
    r405 = client.post(_discovery_url(org_id, room_id, invalid_query))
    assert r405.status_code == 405
    assert r405["Allow"] == "GET"
    assert r405["Cache-Control"] == "no-store"

    # 2. Unauthenticated (401) before staff/flag/membership/query checks.
    r401 = client.get(_discovery_url(org_id, room_id, invalid_query))
    assert r401.status_code == 401
    assert r401["WWW-Authenticate"] == "Bearer"
    assert r401["Cache-Control"] == "no-store"

    # 3. Staff token refused (403) before flag/membership/query checks.
    r_staff = client.get(
        _discovery_url(org_id, room_id, invalid_query),
        HTTP_AUTHORIZATION="Bearer " + staff_token,
    )
    assert r_staff.status_code == 403
    assert r_staff["Cache-Control"] == "no-store"

    # 4. Feature gate off -> 503 before membership/query checks.
    settings.KODERA_E2EE_RELAY_ENABLED = False
    r503 = client.get(
        _discovery_url(org_id, room_id, invalid_query),
        HTTP_AUTHORIZATION="Bearer " + member_tokens[0],
    )
    assert r503.status_code == 503
    assert r503["Retry-After"] == "1"
    assert r503["Cache-Control"] == "no-store"
    settings.KODERA_E2EE_RELAY_ENABLED = True

    # 5. Membership / identity admission (403 identity-unknown and 404 wrong org) before query 422.
    r_unknown = client.get(
        _discovery_url(org_id, room_id, invalid_query),
        HTTP_AUTHORIZATION="Bearer " + unbound_token,
    )
    assert r_unknown.status_code == 403
    assert r_unknown.json()["type"].endswith("/identity-unknown")
    assert r_unknown["Cache-Control"] == "no-store"

    r_wrong_org = client.get(
        _discovery_url(uuid4(), room_id, invalid_query),
        HTTP_AUTHORIZATION="Bearer " + member_tokens[0],
    )
    assert r_wrong_org.status_code == 404
    assert r_wrong_org["Cache-Control"] == "no-store"

    assert called == []


@pytest.mark.parametrize(
    "query_string",
    [
        "",
        "extra=1",
        "deviceId=",
        "deviceId=not-a-uuid",
        "deviceId=01950000-0000-7000-8000-0000000000A1",
        "deviceId=019500000000700080000000000000a1",
        "deviceId=00000000-0000-0000-0000-000000000000",
        "deviceId=01950000-0000-7000-8000-0000000000a1&extra=1",
        "deviceId=01950000-0000-7000-8000-0000000000a1&deviceId=01950000-0000-7000-8000-0000000000a2",
    ],
)
def test_discovery_rejects_invalid_query_params_with_422_before_invoking_services_discover(
    relay, http, monkeypatch, query_string
):
    called = []

    def unexpected_discover(*args, **kwargs):
        called.append((args, kwargs))
        raise AssertionError("services.discover must not be invoked on invalid query parameters")

    monkeypatch.setattr(confidential_services, "discover", unexpected_discover)

    client, member_tokens, _, _ = http
    response = client.get(
        _discovery_url(relay[0].id, relay[6], query_string),
        HTTP_AUTHORIZATION="Bearer " + member_tokens[0],
    )
    assert response.status_code == 422, response.content
    assert response["Cache-Control"] == "no-store"
    assert response.json()["type"].endswith("/validation-error")
    assert called == []


def test_discovery_invokes_services_discover_when_single_device_id_query_param_is_present(
    relay, http, monkeypatch
):
    captured = []

    def stub_discover(*, verified, organisation_id, room_id, device_id):
        captured.append((organisation_id, room_id, device_id))
        return {
            "roomId": str(room_id),
            "channelId": str(uuid4()),
            "epoch": 0,
            "algorithm": "io.kodera.mls.v1",
            "rekeyRequired": False,
            "deviceIds": [device_id],
            "commitSequence": 1,
            "commitDigest": "0" * 64,
            "acceptedAt": "2026-12-17T00:00:00+00:00",
            "verificationBundles": [],
        }

    monkeypatch.setattr(confidential_services, "discover", stub_discover)

    client, member_tokens, _, _ = http
    device_id = str(relay[5][0])
    response = client.get(
        _discovery_url(relay[0].id, relay[6], f"deviceId={device_id}"),
        HTTP_AUTHORIZATION="Bearer " + member_tokens[0],
    )
    assert response.status_code == 200, response.content
    assert response["Cache-Control"] == "no-store"
    assert captured == [(relay[0].id, relay[6], device_id)]
