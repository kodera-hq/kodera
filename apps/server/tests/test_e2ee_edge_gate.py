"""While the confidential relay is off, its routes answer 503 at the edge, before anything else.

These tests go through the deployed middleware stack in its real order (`deployed_middleware()`,
read from `config.settings.deploy`) and the real customer route graph. The relay's own refusal
tests (`test_e2ee_production_mount.py`) prove the views refuse; these prove that no middleware in
front of them authenticates, charges or refuses first.
"""

import os
import subprocess
import sys
from pathlib import Path
from uuid import uuid4

import pytest
from customer_http_fixtures import http_signer as http_signer
from django.test import Client
from django.urls import URLPattern, URLResolver, get_resolver
from test_access_tokens import frozen_clock as frozen_clock
from test_deploy_operator_contracts import deployed_middleware
from test_e2ee_production_mount import snapshot
from test_e2ee_relay import relay as relay
from test_e2ee_relay_http import http as http, send
from workspace_safety.test_moderation import world as world

from apps.e2ee.api import gate, http as relay_http, responses as relay_responses
from apps.e2ee.services import RefusalError
from core.api import edge
from core.api.scopes import ATTRIBUTE
from services.identity.access_tokens import TokenVerificationError

pytestmark = pytest.mark.django_db(transaction=True)

SERVER = Path(__file__).resolve().parents[1]
CONFIDENTIAL_VIEWS = ("apps.e2ee.api.views", "apps.confidential.api.views")
GATE = "apps.e2ee.api.gate.ConfidentialGateMiddleware"


def _walk(patterns, prefix=""):
    for entry in patterns:
        if isinstance(entry, URLResolver):
            yield from _walk(entry.url_patterns, prefix + str(entry.pattern))
        elif isinstance(entry, URLPattern):
            yield prefix + str(entry.pattern), entry.callback


def confidential_routes():
    """Every route of the customer graph served by a confidential view, with its methods."""
    found = []
    for route, callback in _walk(get_resolver("config.customer_urls").url_patterns):
        if callback.__module__ in CONFIDENTIAL_VIEWS:
            methods = sorted({operation.method for operation in getattr(callback, ATTRIBUTE)})
            found.append((route, methods))
    return sorted(found)


def concrete(route, organisation_id=None):
    """A request path for `route`: a fresh UUID for each path converter."""
    parts = route.split("<")
    path = parts[0]
    for part in parts[1:]:
        name, rest = part.split(">", 1)
        value = organisation_id if name == "uuid:organisation_id" and organisation_id else uuid4()
        path += str(value) + rest
    return "/" + path


ROUTES = confidential_routes()


@pytest.fixture
def deployed(settings):
    middleware = deployed_middleware()
    assert settings.ROOT_URLCONF == "config.customer_urls"
    settings.MIDDLEWARE = middleware
    return middleware


@pytest.fixture
def verifications(monkeypatch):
    """Every bearer verification any loaded module would run, recorded; each one refuses."""
    calls = []

    def recorded(*args, **kwargs):
        calls.append(args[0] if args else None)
        raise TokenVerificationError()

    for module in list(sys.modules.values()):
        if getattr(module, "verify_configured_token", None) is not None and (
            getattr(module, "__name__", "").startswith(("apps.", "core.", "services."))
        ):
            monkeypatch.setattr(module, "verify_configured_token", recorded, raising=False)
    return calls


@pytest.fixture
def charges(monkeypatch):
    """Every charge of a mutation bucket, recorded, on top of the real one."""
    calls = []
    charge = edge.SlidingWindow.charge

    def recorded(self, key, *, limit):
        calls.append(key)
        return charge(self, key, limit=limit)

    monkeypatch.setattr(edge.SlidingWindow, "charge", recorded)
    return calls


def call(client, method, url, **headers):
    """`method` on `url`, with an empty JSON body for every method that carries one."""
    if method.lower() == "get":
        return client.get(url, **headers)
    return getattr(client, method.lower())(
        url, data="{}", content_type="application/json", **headers
    )


def assert_unavailable(response):
    assert response.status_code == 503, response.content
    assert response["Content-Type"] == "application/problem+json"
    assert response["Retry-After"] == "1"
    assert response["Cache-Control"] == "no-store"
    assert response.json()["type"] == "https://kodera.io/problems/service-unavailable"
    assert response.json()["request_id"] == response["X-Request-Id"]
    assert "RateLimit-Limit" not in response


def test_the_deployed_stack_answers_the_gate_before_the_bucket_and_the_guest_scope(deployed):
    assert deployed.index("core.api.edge.ConsoleCorsMiddleware") < deployed.index(GATE)
    assert deployed.index(GATE) < deployed.index("core.api.edge.MutationRateLimitMiddleware")
    assert deployed.index(GATE) < deployed.index("apps.workspaces.guest_http.GuestScopeMiddleware")
    assert deployed.count(GATE) == 1


def test_the_gate_answers_exactly_what_a_disabled_view_answers(rf):
    """The gate writes its own 503 so that it imports nothing from the relay. It must stay the
    views' `problem(RefusalError(503))`, byte for byte, headers included."""
    request = rf.get("/", HTTP_X_REQUEST_ID="gate-request-0001")
    gated = gate.unavailable(request)
    viewed = relay_responses.finish(
        relay_http.problem(RefusalError(503), "gate-request-0001"), "gate-request-0001"
    )
    assert gated.status_code == viewed.status_code == 503
    assert gated.content == viewed.content
    assert dict(gated.items()) == dict(viewed.items())


def test_the_gate_loads_no_part_of_the_relay():
    """Every settings profile loads the gate with its middleware, including the profiles that
    mount no confidential route, so importing it must not pull the relay in."""
    probe = (
        "import sys, apps.e2ee.api.gate; "
        "print(sorted(m for m in sys.modules if m.startswith(('apps.', 'core.api'))))"
    )
    result = subprocess.run(  # noqa: S603 - a fixed interpreter and script
        [sys.executable, "-c", probe],
        cwd=SERVER,
        env={"PATH": os.environ.get("PATH", ""), "PYTHONPATH": str(SERVER)},
        capture_output=True,
        text=True,
        timeout=60,
        check=True,
    )
    loaded = result.stdout.strip()
    assert loaded == "['apps.e2ee', 'apps.e2ee.api', 'apps.e2ee.api.gate', " + (
        "'apps.e2ee.api.responses']"
    ), loaded


def test_every_confidential_route_lies_under_the_gated_root():
    """The route inventory and the gate share one prefix, `gate.ROOT`: a confidential route
    mounted anywhere else, or one the gate does not match, fails here by name."""
    assert len(ROUTES) == 12, ROUTES
    for route, methods in ROUTES:
        assert route.startswith(gate.ROOT), route
        assert gate.gated(concrete(route)), route
        assert methods, route
    # Its neighbours are not gated.
    for path in (
        f"/api/v1/organisations/{uuid4()}/workspace",
        f"/api/v1/organisations/{uuid4()}/memberships",
        "/api/v1/confidential/devices",
        f"/staff/v1/organisations/{uuid4()}/confidential/devices",
    ):
        assert not gate.gated(path), path


def test_a_full_bucket_never_answers_a_confidential_route_while_the_relay_is_off(
    relay, http, settings, deployed, charges
):
    """(a) A valid bearer whose bucket is full gets the 503, and the bucket is not charged."""
    settings.KODERA_MUTATION_RATE_PER_MINUTE = 1
    settings.KODERA_E2EE_RELAY_ENABLED = True
    # One write fills this principal's bucket.
    assert send(relay, http).status_code == 201
    assert len(charges) == 1
    settings.KODERA_E2EE_RELAY_ENABLED = False
    before = snapshot()
    assert_unavailable(send(relay, http))
    assert len(charges) == 1, "the disabled relay charged the principal's bucket"
    assert snapshot() == before
    # With the relay on, the same write meets the full bucket first, as before.
    settings.KODERA_E2EE_RELAY_ENABLED = True
    refused = send(relay, http)
    assert refused.status_code == 429, refused.content
    assert refused.json()["scope"] == "mutation"
    assert len(charges) == 2


def test_discovery_answers_503_without_verifying_its_bearer_while_the_relay_is_off(
    relay, http, settings, deployed, verifications
):
    """(c) Discovery's bearer is not verified, by the view or by any middleware."""
    settings.KODERA_E2EE_RELAY_ENABLED = False
    client, tokens = http
    url = path_of("rooms/<uuid:room_id>/discovery", relay[0].id, room=relay[6])
    response = client.get(
        url, {"deviceId": str(relay[5][0])}, HTTP_AUTHORIZATION="Bearer " + tokens[0]
    )
    assert_unavailable(response)
    assert verifications == []
    # With the relay on, the same request is authenticated (here refused by the recorder).
    settings.KODERA_E2EE_RELAY_ENABLED = True
    response = client.get(
        url, {"deviceId": str(relay[5][0])}, HTTP_AUTHORIZATION="Bearer " + tokens[0]
    )
    assert response.status_code == 401, response.content
    assert verifications, "discovery no longer verifies its bearer with the relay on"


def path_of(suffix, organisation_id, *, room=None):
    route = gate.ROOT + suffix
    if room is not None:
        route = route.replace("<uuid:room_id>", str(room))
    return concrete(route, organisation_id)


@pytest.mark.parametrize(("route", "methods"), ROUTES, ids=[route for route, _ in ROUTES])
def test_every_confidential_route_answers_503_first_while_the_relay_is_off(
    world, http, settings, deployed, verifications, charges, route, methods
):
    """(d) Every route in the inventory, under every method: no verification, no charge, no row."""
    settings.KODERA_E2EE_RELAY_ENABLED = False
    client, tokens = http
    url = concrete(route, world[0].id)
    before = snapshot()
    for method in ("get", "post", "put", "patch", "delete"):
        response = call(
            client,
            method,
            url,
            HTTP_AUTHORIZATION="Bearer " + tokens[0],
            HTTP_IDEMPOTENCY_KEY=str(uuid4()),
        )
        assert_unavailable(response)
    assert verifications == []
    assert charges == []
    assert snapshot() == before


@pytest.mark.parametrize(("route", "methods"), ROUTES, ids=[route for route, _ in ROUTES])
def test_with_the_relay_on_every_confidential_route_answers_as_without_the_gate(
    world, http, settings, deployed, route, methods
):
    """The gate changes nothing while the relay is on: each declared method gets the same answer
    from the deployed stack as from that stack without the gate."""
    settings.KODERA_E2EE_RELAY_ENABLED = True
    _, tokens = http
    url = concrete(route, world[0].id)

    def answers(middleware):
        settings.MIDDLEWARE = middleware
        client = Client(HTTP_HOST="127.0.0.1")
        return [
            (
                response.status_code,
                response.json().get("type")
                if response.content and "json" in response.get("Content-Type", "")
                else None,
            )
            for response in (
                call(client, method, url, HTTP_AUTHORIZATION="Bearer " + tokens[0])
                for method in methods
            )
        ]

    with_gate = answers(deployed)
    without = answers([name for name in deployed if name != GATE])
    assert with_gate == without
    assert all(status != 503 for status, _ in with_gate), with_gate
