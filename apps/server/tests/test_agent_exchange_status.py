"""ADR-0027 IC-2/IC-13 through the tenant-bound Agent API."""

from datetime import datetime
from io import StringIO
from pathlib import Path
from uuid import uuid4

import jsonschema_rs
import pytest
import time_machine
import yaml
from django.core.management import call_command
from django.test import Client
from test_matrix_exchange_eligibility import MINUTE, T, disable, enable, tenant
from test_reserved_tenant_platform_labels import organisation

from apps.engine_intents.models import EngineAgentCredential
from apps.engine_intents.services import issue_credential, revoke_credential
from apps.tenancy.models import Tenant

pytestmark = pytest.mark.urls("config.customer_urls")

PATH = "/agent/v1/exchange-status"
BODY = {"socket_serving": False, "sweep_failing": True, "last_sweep_at": "2099-12-01T10:01:02.123Z"}


def post(token, body=BODY, path=PATH):
    return Client().post(
        path, body, content_type="application/json", HTTP_AUTHORIZATION=f"Bearer {token}"
    )


@pytest.fixture(scope="module")
def contract():
    root = Path(__file__).resolve().parents[3]
    name = "agent-api.openapi.yaml"
    canonical = (root / "packages/api-contract" / name).read_bytes()
    for app in ("server", "web"):
        assert (root / "apps" / app / "contracts" / name).read_bytes() == canonical
    return yaml.safe_load(canonical)


def test_contract_and_example(contract):
    assert contract["info"]["version"] == "0.14.0"
    operation = contract["paths"][PATH]["post"]
    assert operation["requestBody"]["required"] is True
    assert operation["requestBody"]["content"]["application/json"]["schema"] == {
        "$ref": "#/components/schemas/ExchangeStatus"
    }
    assert operation["security"] == [{"agentBearer": []}]
    assert "content" not in operation["responses"]["204"]
    schema = contract["components"]["schemas"]["ExchangeStatus"]
    validator = jsonschema_rs.Draft202012Validator(schema, validate_formats=True)
    for example in [*schema["examples"], BODY]:
        validator.validate(example)


@pytest.fixture
def bound(db):
    row = tenant(organisation(), "alpine")
    credential_id, token = issue_credential(organisation_id=row.organisation_id, tenant_ref=row.pk)
    return row, credential_id, token


def test_reports_time_the_uninterrupted_stop_and_surface_sweep_failures(bound):
    row, credential_id, token = bound

    def send(minute, serving, failing, stop):
        receipt = T + minute * MINUTE
        with time_machine.travel(receipt, tick=False):
            response = post(token, BODY | {"socket_serving": serving, "sweep_failing": failing})
        assert response.status_code == 204 and not response.content
        assert response["X-Request-Id"]
        row.refresh_from_db()
        assert row.matrix_session_exchange_reported_at == receipt
        assert row.matrix_session_exchange_socket_serving is serving
        assert row.matrix_session_exchange_sweep_failing is failing
        assert row.matrix_session_exchange_last_sweep_at == datetime.fromisoformat(
            BODY["last_sweep_at"]
        )
        assert row.matrix_session_exchange_stopped_at == stop
        assert EngineAgentCredential.objects.get(pk=credential_id).last_seen_at == receipt
        out = StringIO()
        call_command("tenant_status", "list", "--sweep-failing", stdout=out)
        assert (str(row.pk) in out.getvalue()) is failing

    send(0, False, False, None)  # never enabled
    with time_machine.travel(T + MINUTE, tick=False):
        enable(row)
    send(2, False, False, None)  # still enabled
    with time_machine.travel(T + 3 * MINUTE, tick=False):
        disable(row)
    send(4, False, True, T + 4 * MINUTE)
    send(5, False, False, T + 4 * MINUTE)
    send(6, True, True, None)
    send(7, False, False, T + 7 * MINUTE)
    enable(row)
    row.refresh_from_db()
    assert row.matrix_session_exchange_disabled_at is row.matrix_session_exchange_stopped_at is None


def test_report_uses_receipt_time_even_when_authentication_takes_time(bound, monkeypatch):
    from apps.engine_intents.api import views

    row, cred_id, token = bound
    authenticate = views.authenticate
    with time_machine.travel(T, tick=False) as clock:

        def delayed_authentication(*args, **kwargs):
            clock.shift(MINUTE)
            return authenticate(*args, **kwargs)

        monkeypatch.setattr(views, "authenticate", delayed_authentication)
        assert post(token).status_code == 204
    row.refresh_from_db()
    assert row.matrix_session_exchange_reported_at == T
    assert EngineAgentCredential.objects.get(pk=cred_id).last_seen_at == T


def test_method_and_bearer_are_required():
    response = Client().get(PATH)
    assert response.status_code == 405
    assert response["Allow"] == "POST"
    response = Client().post(PATH, BODY, content_type="application/json")
    assert response.status_code == 401
    assert response["WWW-Authenticate"] == "Bearer"


@pytest.mark.parametrize("binding", ["absent", "missing-row", "other-organisation", "revoked"])
def test_unbound_or_invalid_credentials_write_nothing(db, binding):
    owner = organisation()
    row = tenant(owner, "alpine")
    other = tenant(organisation("other-org"), "valley")
    target = {
        "absent": None,
        "missing-row": uuid4(),
        "other-organisation": other.pk,
        "revoked": row.pk,
    }
    cred_id, token = issue_credential(organisation_id=owner.pk, tenant_ref=target[binding])
    if binding == "revoked":
        revoke_credential(credential_id=cred_id)
    before = list(Tenant.objects.order_by("pk").values())
    response = post(token)
    assert response.status_code == (401 if binding == "revoked" else 403)
    assert list(Tenant.objects.order_by("pk").values()) == before
    assert EngineAgentCredential.objects.get(pk=cred_id).last_seen_at is None


def test_a_second_credential_cannot_name_another_tenant_even_in_its_organisation(bound):
    row, _, _ = bound
    other = tenant(row.organisation, "valley")
    cred_id, token = issue_credential(organisation_id=row.organisation_id, tenant_ref=other.pk)
    before = list(Tenant.objects.order_by("pk").values())
    for response in [
        post(token, BODY | {"tenant_ref": str(row.pk)}),
        post(token, path=f"{PATH}?tenant_id={row.pk}"),
    ]:
        assert response.status_code == 400
    assert list(Tenant.objects.order_by("pk").values()) == before
    assert EngineAgentCredential.objects.get(pk=cred_id).last_seen_at is None
    assert post(token).status_code == 204
    assert Tenant.objects.get(pk=row.pk).matrix_session_exchange_reported_at is None


@pytest.mark.parametrize(
    "body",
    [
        [],
        {},
        {key: value for key, value in BODY.items() if key != "last_sweep_at"},
        BODY | {"reported_at": BODY["last_sweep_at"]},
        BODY | {"socket_serving": 1},
        BODY | {"sweep_failing": "true"},
        BODY | {"last_sweep_at": None},
        BODY | {"last_sweep_at": "2026-02-31T12:00:00Z"},
        BODY | {"last_sweep_at": "2026-01-02"},
        BODY | {"last_sweep_at": "2026-01-02T03:04:05"},
    ],
)
def test_contract_and_view_reject_invalid_bodies(bound, body, contract):
    schema = contract["components"]["schemas"]["ExchangeStatus"]
    assert not jsonschema_rs.Draft202012Validator(schema, validate_formats=True).is_valid(body)
    row, cred_id, token = bound
    response = post(token, body)
    assert response.status_code == 400
    assert response.json()["type"] in contract["components"]["schemas"]["AgentProblemType"]["enum"]
    row.refresh_from_db()
    assert row.matrix_session_exchange_reported_at is None
    assert EngineAgentCredential.objects.get(pk=cred_id).last_seen_at is None


def test_delayed_reports_cannot_claim_a_pre_disable_stop_or_regress_newer_observations(bound):
    row, _, token = bound
    enable(row)
    with time_machine.travel(T, tick=False):
        disable(row)
    with time_machine.travel(T - MINUTE, tick=False):
        assert post(token).status_code == 204
    row.refresh_from_db()
    assert row.matrix_session_exchange_stopped_at is None

    for minute, serving in [(1, False), (10, False), (5, True)]:
        with time_machine.travel(T + minute * MINUTE, tick=False):
            assert post(token, BODY | {"socket_serving": serving}).status_code == 204
    row.refresh_from_db()
    assert row.matrix_session_exchange_reported_at == T + 10 * MINUTE
    assert row.matrix_session_exchange_socket_serving is False
    assert row.matrix_session_exchange_stopped_at is None


def test_sweep_time_accepts_agent_precision_and_an_explicit_offset(bound, contract):
    row, _, token = bound
    stamp = "2001-02-03T08:07:06.543210+02:00"
    body = BODY | {"last_sweep_at": stamp}
    jsonschema_rs.validate(contract["components"]["schemas"]["ExchangeStatus"], body)
    assert post(token, body).status_code == 204
    row.refresh_from_db()
    assert row.matrix_session_exchange_last_sweep_at == datetime.fromisoformat(
        "2001-02-03T06:07:06.543210Z"
    )


def test_revocation_after_authentication_rolls_back_the_tenant_write(bound, monkeypatch):
    from apps.engine_intents.api import views

    row, cred_id, token = bound
    record = views.report_exchange_status

    def revoke_then_record(credential, **report):
        revoke_credential(credential_id=cred_id)
        record(credential, **report)

    monkeypatch.setattr(views, "report_exchange_status", revoke_then_record)
    before = Tenant.objects.values().get(pk=row.pk)
    assert post(token).status_code == 403
    assert Tenant.objects.values().get(pk=row.pk) == before
    assert EngineAgentCredential.objects.get(pk=cred_id).last_seen_at is None


def test_a_deleted_tenants_reports_confirm_the_handoff_on_cores_clock(bound):
    from apps.tenancy.matrix_exchange import ExchangeEligibilityError
    from apps.tenancy.services import delete_ordered_tenant

    old, _, token = bound
    successor = tenant(old.organisation, "valley")
    enable(old)
    with time_machine.travel(T, tick=False):
        disable(old)
        assert delete_ordered_tenant(tenant_id=old.pk)
        assert post(token).status_code == 204
    with time_machine.travel(T + 14 * MINUTE, tick=False):
        assert post(token).status_code == 204
        with pytest.raises(ExchangeEligibilityError, match="has not confirmed its stop"):
            enable(successor)
    with time_machine.travel(T + 15 * MINUTE, tick=False):
        enable(successor)
    successor.refresh_from_db()
    assert successor.matrix_session_exchange
