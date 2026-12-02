"""Stage U2 integration & soak tests: Sovereign `< 60 s` WarmPool fast-claim, self-healing, and handover.

Verifies against real PostgreSQL (`transaction=True`, zero mocked persistence):
1. Scheduled `converge_sovereign_warm_pool` self-heals quarantined `unhealthy` slots (`max_total=3`)
   and primes `target_ready=2` `PRO2-S` slots on cold boot via `run_operator_schedule`.
2. End-to-end `< 60 s` Sovereign signup-to-active-cell fast path:
   `Order -> Stripe paid webhook -> WarmPool ready->claimed + realm_create job -> agent enrolment
   -> manage.py activate_sovereign_cell -> Tenant.status == 'active'` with full audit trail.
3. Negative fail-closed guards on `activate_sovereign_cell` & `release_sovereign_cell_slot`:
   missing `staff_operator` grant, unbilled tenant, unpaid/reversed invoice, missing agent
   credential, unfinished/failed `realm_create` job, mismatched `warm_pool_slot_id`, and live-tenant
   slot release refusal until decommissioned/deleted.
4. Multi-worker concurrent PostgreSQL soak (`6` simultaneous paid Sovereign checkouts racing against
   `2` `ready` `PRO2-S` slots): serialized claim allocation assigns exactly `2` `fast_path` slots
   and `4` `cold_fallback` `provision` jobs (`0` double-claims, `0` errors, pool cap `<= 3`).
"""

from __future__ import annotations

import hashlib
import hmac
import importlib
import itertools
import json
import threading
import time
from collections.abc import Mapping
from io import StringIO
from typing import Any
from uuid import UUID

import pytest
from billing_fiscal_fixtures import register_test_fiscal_periods
from customer_http_fixtures import configure, http_signer as http_signer, token, trust_entry
from django.core.management import call_command, load_command_class
from django.core.management.base import CommandError
from django.db import connection, connections
from django.test import Client
from django.utils import timezone

import apps.billing.payments as payments_package
from apps.audit.models import AuditEvent
from apps.billing import catalogue, services as billing_services
from apps.billing.models import Invoice, Order, PaymentLink
from apps.billing.payments import services as payment_services
from apps.billing.payments.stripe import StripeProvider
from apps.billing.services import Accepted, Agreements, OrderRequest, TenantRequest
from apps.billing.sovereign_settlement import SOVEREIGN_PROFILE_REF, converge_sovereign_warm_pool
from apps.engine_intents import enrolment as agent_enrolment
from apps.identity.models import STAFF_REALM, Identity, StaffRole, User
from apps.jobs.models import Job
from apps.legal import services as legal_services
from apps.legal.models import LegalDocument
from apps.orgs.management.commands import run_operator_schedule as schedule_cmd
from apps.orgs.models import Organisation
from apps.orgs.realm_bootstrap import principal_for
from apps.tenancy.models import Tenant
from core.api.edition import _ensure_ee_importable
from services.identity.access_tokens import VerifiedAccessToken

pytestmark = pytest.mark.django_db(transaction=True)

SHARED_ISSUER = "https://auth.kodera.test/realms/community"
STAFF_ISSUER = "https://auth.kodera.test/realms/kodera-staff"
STRIPE_SECRET = "rk_" + "test_" + "SyntheticU2WarmPool01"
WEBHOOK_SECRET = "wh" + "sec_" + "synthetic-u2-warmpool-hmac01"
_stripe_seq = itertools.count(1)


class _StubStripeTransport:
    def __call__(
        self, method: str, url: str, headers: Mapping[str, str], body: bytes
    ) -> tuple[int, bytes]:
        idx = next(_stripe_seq)
        return (
            200,
            json.dumps(
                {
                    "id": f"cs_test_u2_{idx}",
                    "url": f"https://checkout.stripe.invalid/c/u2-{idx}",
                    "expires_at": int(time.time()) + 3600,
                }
            ).encode("utf-8"),
        )


def _sign_stripe(raw_body: bytes, secret: str = WEBHOOK_SECRET) -> str:
    ts = int(time.time())
    mac = hmac.new(
        secret.encode("utf-8"),
        f"{ts}.".encode("ascii") + raw_body,
        hashlib.sha256,
    ).hexdigest()
    return f"t={ts},v1={mac}"


def _verified_shared(subject: str, email: str) -> VerifiedAccessToken:
    now = int(time.time())
    return VerifiedAccessToken(
        issuer=SHARED_ISSUER,
        subject=subject,
        audience=("kodera-server",),
        issued_at=now,
        expires_at=now + 3600,
        not_before=None,
        amr=("pwd",),
        acr=None,
        auth_time=now,
        email=email,
        email_verified=True,
    )


def _mint_customer_jwt(http_signer, *, subject: str, email: str) -> str:
    now = int(time.time())
    return str(
        token(
            http_signer,
            SHARED_ISSUER,
            subject=subject,
            email=email,
            email_verified=True,
            iat=now,
            exp=now + 600,
        )
    )


def _create_staff_identity(
    subject: str, *, roles: tuple[str, ...] = ("staff_operator",)
) -> Identity:
    user = User.objects.create(email=f"{subject}@staff.kodera.test", enabled=True)
    ident = Identity.objects.create(
        user=user,
        organisation=None,
        issuer=STAFF_ISSUER,
        realm=STAFF_REALM,
        subject=subject,
        email=f"{subject}@staff.kodera.test",
        enabled=True,
    )
    for role in roles:
        StaffRole.objects.create(identity=ident, realm=STAFF_REALM, role=role)
    return ident


def _setup_enterprise_sovereign_env(settings, monkeypatch, http_signer) -> tuple[Any, Any]:
    _ensure_ee_importable()
    storage_mod = importlib.import_module("ee.billing.storage")
    wp_mod = importlib.import_module("ee.billing.warm_pool")

    now = int(time.time())
    settings.KODERA_CONSOLE_CLIENT_ID = "synthetic-console"
    settings.KODERA_DEFAULT_COMMUNITY_ISSUER = SHARED_ISSUER
    settings.KODERA_STAFF_ISSUER = STAFF_ISSUER
    settings.KODERA_INTAKE_ADMITTED = True
    settings.KODERA_EDITION = "enterprise"
    settings.KODERA_BILLING_ENABLED = True
    settings.KODERA_PAYMENT_PROVIDER = "stripe"
    settings.KODERA_STRIPE_SECRET_KEY = STRIPE_SECRET
    settings.KODERA_STRIPE_WEBHOOK_SECRET = WEBHOOK_SECRET
    settings.KODERA_PAYMENT_RETURN_ORIGINS = frozenset({"https://app.kodera.test"})
    configure(
        settings,
        [
            trust_entry(http_signer, SHARED_ISSUER, lane="customer", expires_at=now + 3600),
            trust_entry(http_signer, STAFF_ISSUER, lane="staff", expires_at=now + 3600),
        ],
    )
    register_test_fiscal_periods()
    catalogue.load(catalogue.read(catalogue.OFFER), allow_placeholder=False)
    if not LegalDocument.objects.exists():
        legal_services.load_documents(
            legal_services.read_documents(legal_services.PLACEHOLDER),
            allow_placeholder=True,
        )
    provider = StripeProvider(
        secret_key=STRIPE_SECRET,
        webhook_secret=WEBHOOK_SECRET,
        transport=_StubStripeTransport(),
    )
    monkeypatch.setattr(payments_package, "_stripe", lambda secret_key, webhook_secret: provider)

    with connection.cursor() as cursor:
        cursor.execute(
            "DELETE FROM ee_billing_warm_pool_slots WHERE profile_ref = %s",
            [SOVEREIGN_PROFILE_REF],
        )

    authority = storage_mod.CallerAuthority(
        lane="internal",
        identity_id="system:u2-test",
        live_authority=True,
    )
    wp = wp_mod.WarmPoolController(
        wp_mod.SOVEREIGN_POOL_WATERMARKS,
        default_region="fr-par",
        default_profile_ref=SOVEREIGN_PROFILE_REF,
        backend="postgres",
    )
    return wp, authority


def _place_sovereign_order(
    client: Client,
    http_signer,
    *,
    tag: str,
    idx: int,
) -> tuple[Organisation, Order, Invoice, PaymentLink]:
    sub = f"u2-{tag}-founder-{idx}"
    email = f"founder-{tag}-{idx}@sovereign-u2.fr"
    cred = _mint_customer_jwt(http_signer, subject=sub, email=email)
    res = client.post(
        "/api/v1/workspaces/self-serve",
        data=json.dumps({"name": f"U2 Org {tag} {idx}", "slug": f"u2-{tag}-{idx}", "locale": "fr"}),
        content_type="application/json",
        HTTP_AUTHORIZATION=f"Bearer {cred}",
        HTTP_IDEMPOTENCY_KEY=f"idem-u2-{tag}-{idx:04d}",
        REMOTE_ADDR=f"198.51.100.{idx}",
    )
    assert res.status_code == 201, res.content
    org = Organisation.objects.get(id=UUID(res.json()["organisation_id"]))
    billing_services.set_billing_profile(
        organisation_id=org.id,
        legal_name=f"U2 Sovereign {tag} {idx} SAS",
        address_line1="12 avenue de l'Opéra",
        postal_code="75001",
        city="Paris",
        country="FR",
        siren=f"20000{idx:04d}"[:9],
    )
    verified = _verified_shared(sub, email)
    dpa, _ = legal_services.generate_dpa(
        verified=verified,
        organisation_id=org.id,
        pack_code="sovereign",
        locale="fr",
        tenant_id=None,
    )
    placed = billing_services.place_order(
        verified=verified,
        organisation_id=org.id,
        idempotency_key=f"order-u2-{tag}-{idx:04d}",
        request=OrderRequest(
            pack_code="sovereign",
            capacity_tier_code="S",
            billing_period="monthly",
            tenant=TenantRequest(slug=f"u2-cell-{tag}-{idx}", name=f"U2 Cell {tag} {idx}"),
            agreements=Agreements(
                dpa_id=dpa.id,
                documents=(Accepted(code="cgv", version="0.0", locale="fr"),),
            ),
        ),
        request_id=f"req-u2-{tag}-{idx:04d}",
    )
    link = payment_services.create_payment_link(
        invoice_id=placed.invoice.id,
        organisation_id=org.id,
        return_url="https://app.kodera.test/billing",
    ).link
    return org, placed.order, placed.invoice, link


def test_warm_pool_scheduled_convergence_heals_unhealthy_starvation_and_stays_noop_in_community(
    settings, monkeypatch, http_signer
):
    wp, authority = _setup_enterprise_sovereign_env(settings, monkeypatch, http_signer)

    # Community edition is a strict no-op.
    settings.KODERA_EDITION = "community"
    comm_report = converge_sovereign_warm_pool()
    assert (comm_report.evicted, comm_report.replenished, comm_report.provisioning) == (0, 0, 0)

    # Enterprise edition cold boot primes target_ready=2 provisioning slots via scheduled step.
    settings.KODERA_EDITION = "enterprise"
    out = StringIO()
    schedule_cmd._run_scheduled_step("converge_sovereign_warm_pool", stdout=out, stderr=out)
    assert "evicted=0 replenished=2 ready=0 provisioning=2" in out.getvalue()

    # Simulate pool starvation: 3 slots quarantined `unhealthy` hitting `max_total=3`.
    slots = wp.list_slots(profile_ref=SOVEREIGN_PROFILE_REF, authority=authority)
    for slot in slots:
        wp.mark_unhealthy(slot.slot_id, reason="boot_timeout", authority=authority)
    extra = wp.replenish(region="fr-par", profile_ref=SOVEREIGN_PROFILE_REF, authority=authority)
    for slot in extra:
        wp.mark_unhealthy(slot.slot_id, reason="boot_timeout", authority=authority)
    snap_starved = wp.sizing_snapshot(
        region="fr-par", profile_ref=SOVEREIGN_PROFILE_REF, authority=authority
    )
    assert snap_starved.unhealthy_count == 3
    assert snap_starved.replenish_needed == 0  # Starved without eviction!

    # Scheduled convergence evicts all 3 unhealthy slots and replenishes 2 fresh slots!
    healed = converge_sovereign_warm_pool()
    assert healed.evicted == 3
    assert healed.replenished == 2
    assert healed.provisioning == 2


def test_u2_sovereign_sub_60s_fast_claim_cell_activation_and_fail_closed_guards(
    settings, monkeypatch, http_signer
):
    wp, authority = _setup_enterprise_sovereign_env(settings, monkeypatch, http_signer)
    monkeypatch.setattr(
        "apps.orgs.management.operator.require_operator_profile",
        lambda: None,
    )
    monkeypatch.setattr(
        "apps.billing.management.commands.activate_sovereign_cell.require_operator_profile",
        lambda: None,
    )

    # Prime WarmPool and mark 1 PRO2-S cell `ready`.
    converge_sovereign_warm_pool()
    prov = wp.list_slots(
        state="provisioning", profile_ref=SOVEREIGN_PROFILE_REF, authority=authority
    )
    ready_slot = wp.mark_ready(prov[0].slot_id, authority=authority)

    operator_ident = _create_staff_identity("u2-sre-operator", roles=("staff_operator",))
    support_ident = _create_staff_identity("u2-support-reader", roles=("staff_support",))
    operator_principal = principal_for(operator_ident.id)

    client = Client(raise_request_exception=False, HTTP_HOST="127.0.0.1")
    t_start = time.perf_counter()

    org, order, inv, link = _place_sovereign_order(client, http_signer, tag="fast", idx=1)
    evt = {
        "id": "evt_u2_sov_fast_001",
        "type": "checkout.session.completed",
        "api_version": "2025-02-24.acacia",
        "created": int(time.time()),
        "livemode": False,
        "data": {
            "object": {
                "id": link.provider_ref,
                "payment_status": "paid",
                "payment_intent": "pi_u2_sov_fast_001",
                "amount_total": inv.total_incl_vat_minor,
                "currency": inv.currency.lower(),
            }
        },
    }
    raw = json.dumps(evt, separators=(",", ":")).encode("utf-8")
    wh_resp = client.post(
        "/api/v1/webhooks/stripe",
        data=raw,
        content_type="application/json",
        HTTP_STRIPE_SIGNATURE=_sign_stripe(raw),
    )
    assert wh_resp.status_code == 200, wh_resp.content

    tenant = Tenant.objects.get(id=order.tenant_id)
    assert tenant.status == "provisioning"
    realm_job = Job.objects.get(organisation_id=org.id, kind="realm_create")

    # Guard 1: Support reader without `staff_operator` is refused.
    cmd = load_command_class("apps.billing", "activate_sovereign_cell")
    with pytest.raises(CommandError, match="no current staff_operator grant"):
        call_command(
            cmd,
            "activate",
            "--staff-identity",
            str(support_ident.id),
            "--tenant",
            str(tenant.id),
            "--reason",
            "pre-warmed cell verified",
            stdout=StringIO(),
        )

    # Guard 2: Missing enrolled tenant agent credential is refused.
    with pytest.raises(CommandError, match="no active tenant agent credential"):
        call_command(
            cmd,
            "activate",
            "--staff-identity",
            str(operator_ident.id),
            "--tenant",
            str(tenant.id),
            "--reason",
            "pre-warmed cell verified",
            stdout=StringIO(),
        )

    # Enrol pre-warmed cell's tenant agent credential.
    _cred_id, _token = agent_enrolment.enrol_agent(
        principal=operator_principal,
        organisation_id=org.id,
        tenant_id=tenant.id,
    )

    # Guard 3: Unfinished `realm_create` job is refused, and an unrelated succeeded org job never bypasses it.
    Job.objects.create(
        organisation_id=org.id,
        kind="realm_create",
        idempotency_key=hashlib.sha256(b"unrelated-historical-realm-job").hexdigest(),
        desired_spec_hash=hashlib.sha256(b"unrelated-historical-spec").hexdigest(),
        max_attempts=3,
        actor_type="system",
        status="succeeded",
    )
    with pytest.raises(CommandError, match="has not succeeded yet"):
        call_command(
            cmd,
            "activate",
            "--staff-identity",
            str(operator_ident.id),
            "--tenant",
            str(tenant.id),
            "--reason",
            "pre-warmed cell verified",
            stdout=StringIO(),
        )

    # Complete this order's `realm_create` job.
    Job.objects.filter(id=realm_job.id).update(status="succeeded", updated_at=timezone.now())

    # Guard 4: Wrong `--warm-pool-slot` identifier is refused.
    with pytest.raises(CommandError, match="warm-pool slot is not claimed by this sovereign order"):
        call_command(
            cmd,
            "activate",
            "--staff-identity",
            str(operator_ident.id),
            "--tenant",
            str(tenant.id),
            "--warm-pool-slot",
            "wps-fr-par-999999",
            "--reason",
            "pre-warmed cell verified",
            stdout=StringIO(),
        )

    # Guard 5: Reversed/underpaid invoice is refused.
    inv.refresh_from_db()
    orig_paid = inv.amount_paid_minor
    orig_paid_at = inv.paid_at
    assert orig_paid == inv.total_incl_vat_minor
    assert orig_paid_at is not None
    Invoice.objects.filter(id=inv.id).update(
        state="issued",
        amount_paid_minor=0,
        paid_at=None,
    )
    with pytest.raises(CommandError, match="invoice is not settled in full"):
        call_command(
            cmd,
            "activate",
            "--staff-identity",
            str(operator_ident.id),
            "--tenant",
            str(tenant.id),
            "--reason",
            "pre-warmed cell verified",
            stdout=StringIO(),
        )
    Invoice.objects.filter(id=inv.id).update(
        state="paid",
        amount_paid_minor=orig_paid,
        paid_at=orig_paid_at,
    )

    # Happy Path: `< 60 s` Sovereign cell handover (`provisioning -> ready -> active`)!
    act_out = StringIO()
    call_command(
        cmd,
        "activate",
        "--staff-identity",
        str(operator_ident.id),
        "--tenant",
        str(tenant.id),
        "--warm-pool-slot",
        ready_slot.slot_id,
        "--reason",
        "pre-warmed PRO2-S cell qualified",
        stdout=act_out,
    )
    elapsed_s = time.perf_counter() - t_start
    assert elapsed_s < 60.0, f"expected < 60s signup-to-cell activation, took {elapsed_s:.2f}s"
    assert f"warm_pool_slot={ready_slot.slot_id}" in act_out.getvalue()
    assert "to=ready>active" in act_out.getvalue()
    assert "outcome=activated" in act_out.getvalue()

    tenant.refresh_from_db()
    order.refresh_from_db()
    assert tenant.status == "active"
    assert order.state == "paid"  # Preserves `rehearse_sovereign_order_to_cell.py` contract!

    events = list(
        AuditEvent.objects.filter(
            target_urn=f"urn:kodera:tenant:{tenant.id}",
            actor_type="staff",
        )
        .order_by("occurred_at", "id")
        .values_list("action", "metadata")
    )
    assert [a for a, _ in events] == ["tenant.ready", "tenant.activated"]
    assert events[-1][1]["warm_pool_slot_id"] == ready_slot.slot_id
    assert events[-1][1]["order_id"] == str(order.id)
    assert events[-1][1]["override"] is False

    # Guard 6: Cannot release WarmPool slot while bound Sovereign tenant is `active` or `decommissioning`!
    for live_status in ("active", "decommissioning"):
        Tenant.objects.filter(id=tenant.id).update(status=live_status, updated_at=timezone.now())
        with pytest.raises(CommandError, match=f"bound sovereign tenant is still {live_status}"):
            call_command(
                cmd,
                "release-slot",
                "--staff-identity",
                str(operator_ident.id),
                "--slot",
                ready_slot.slot_id,
                "--reason",
                "premature release attempt",
                stdout=StringIO(),
            )

    # Once tenant is deleted, `release-slot` evicts the slot and replenishes pool.
    Tenant.objects.filter(id=tenant.id).update(status="deleted", updated_at=timezone.now())
    rel_out = StringIO()
    call_command(
        cmd,
        "release-slot",
        "--staff-identity",
        str(operator_ident.id),
        "--slot",
        ready_slot.slot_id,
        "--reason",
        "tenant deleted after retention",
        stdout=rel_out,
    )
    assert f"slot={ready_slot.slot_id}" in rel_out.getvalue()
    assert "outcome=released" in rel_out.getvalue()
    assert wp.get_slot(ready_slot.slot_id, authority=authority).state == "evicted"


def test_u2_concurrent_six_way_soak_claims_each_ready_slot_at_most_once(
    settings, monkeypatch, http_signer
):
    wp, authority = _setup_enterprise_sovereign_env(settings, monkeypatch, http_signer)

    # Prime 2 `ready` PRO2-S slots (`target_ready=2`, `max_total=3`).
    converge_sovereign_warm_pool()
    for slot in wp.list_slots(
        state="provisioning", profile_ref=SOVEREIGN_PROFILE_REF, authority=authority
    ):
        wp.mark_ready(slot.slot_id, authority=authority)
    ready_before = wp.list_slots(
        state="ready", profile_ref=SOVEREIGN_PROFILE_REF, authority=authority
    )
    assert len(ready_before) == 2

    setup_client = Client(raise_request_exception=False, HTTP_HOST="127.0.0.1")
    orders: list[tuple[Organisation, Order, Invoice, PaymentLink]] = [
        _place_sovereign_order(setup_client, http_signer, tag="soak", idx=i) for i in range(1, 7)
    ]

    barrier = threading.Barrier(len(orders))
    statuses: list[int] = [0] * len(orders)
    errors: list[BaseException] = []

    def _fire_webhook(pos: int) -> None:
        try:
            _org, _ord, inv_i, link_i = orders[pos]
            worker_client = Client(raise_request_exception=False, HTTP_HOST="127.0.0.1")
            evt_i = {
                "id": f"evt_u2_soak_{pos:02d}",
                "type": "checkout.session.completed",
                "api_version": "2025-02-24.acacia",
                "created": int(time.time()),
                "livemode": False,
                "data": {
                    "object": {
                        "id": link_i.provider_ref,
                        "payment_status": "paid",
                        "payment_intent": f"pi_u2_soak_{pos:02d}",
                        "amount_total": inv_i.total_incl_vat_minor,
                        "currency": inv_i.currency.lower(),
                    }
                },
            }
            raw_i = json.dumps(evt_i, separators=(",", ":")).encode("utf-8")
            sig_i = _sign_stripe(raw_i)
            barrier.wait(timeout=10.0)
            resp_i = worker_client.post(
                "/api/v1/webhooks/stripe",
                data=raw_i,
                content_type="application/json",
                HTTP_STRIPE_SIGNATURE=sig_i,
            )
            statuses[pos] = resp_i.status_code
        except BaseException as exc:  # noqa: BLE001
            errors.append(exc)
        finally:
            connections.close_all()

    threads = [threading.Thread(target=_fire_webhook, args=(i,)) for i in range(len(orders))]
    soak_start = time.perf_counter()
    for t in threads:
        t.start()
    for t in threads:
        t.join(timeout=30.0)
    soak_elapsed = time.perf_counter() - soak_start

    assert not errors, errors
    assert statuses == [200] * 6
    assert soak_elapsed < 15.0

    all_slots = wp.list_slots(profile_ref=SOVEREIGN_PROFILE_REF, authority=authority)
    claimed_slots = [s for s in all_slots if s.state == "claimed"]
    # Exactly 2 ready slots existed, so at most (and exactly) 2 orgs claimed fast-path slots!
    assert len(claimed_slots) == 2
    assert len({s.slot_id for s in claimed_slots}) == 2
    assert len({s.claimed_by_organisation_id for s in claimed_slots}) == 2

    fast_orgs = {
        UUID(s.claimed_by_organisation_id) for s in claimed_slots if s.claimed_by_organisation_id
    }
    all_orgs = {o[0].id for o in orders}
    cold_orgs = all_orgs - fast_orgs
    assert len(fast_orgs) == 2
    assert len(cold_orgs) == 4

    # Fast-path orgs queued `realm_create`; cold-fallback orgs queued `provision`; all 6 tenants `provisioning`.
    for org_i, ord_i, inv_i, _link_i in orders:
        inv_i.refresh_from_db()
        assert inv_i.state == "paid"
        t_i = Tenant.objects.get(id=ord_i.tenant_id)
        assert t_i.status == "provisioning"
        if org_i.id in fast_orgs:
            assert Job.objects.filter(organisation_id=org_i.id, kind="realm_create").exists()
        else:
            assert Job.objects.filter(
                organisation_id=org_i.id, tenant_id=t_i.id, kind="provision"
            ).exists()

    # Unclaimed pool ceiling (`provisioning + ready + unhealthy`) never exceeds `max_total=3`.
    snap_after = wp.sizing_snapshot(
        region="fr-par", profile_ref=SOVEREIGN_PROFILE_REF, authority=authority
    )
    assert snap_after.provisioning_count + snap_after.ready_count + snap_after.unhealthy_count <= 3
