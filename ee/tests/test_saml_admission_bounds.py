"""Bound anonymous login state and XML namespace work."""

from datetime import UTC, datetime, timedelta
from unittest.mock import patch

import pytest
from django.db import connection
from django.test import override_settings

from ee.saml import service
from ee.saml.service import SamlError, SamlIdpConfig, SamlService
from ee.saml.xml_security import (
    EXC_C14N_ALG,
    MAX_INCLUSIVE_PREFIXES,
    MAX_XML_NAMESPACE_DECLS,
    SamlSignatureError,
    SamlXmlSecurityError,
    _extract_inclusive_prefixes,
    parse_hardened_xml,
)
from ee.tests.conftest import ensure_test_organisation


def test_xml_namespace_declarations_are_bounded_across_the_whole_tree():
    children = "".join(
        f'<child xmlns:p{i}="urn:test:{i}"/>' for i in range(MAX_XML_NAMESPACE_DECLS)
    )
    parse_hardened_xml(f"<root>{children}</root>")
    with pytest.raises(SamlXmlSecurityError) as refused:
        parse_hardened_xml(f'<root xmlns="urn:test:root">{children}</root>')
    assert refused.value.code == "xml_namespace_limit"
    # Rebinding the same prefix also consumes the aggregate declaration budget.
    with pytest.raises(SamlXmlSecurityError):
        parse_hardened_xml("<root>" + '<child xmlns:p="urn:test"/>' * 65 + "</root>")


def test_inclusive_namespace_prefix_list_has_an_aggregate_limit():
    def element(lists):
        return parse_hardened_xml(
            "<Transform>"
            + "".join(
                f'<ec:InclusiveNamespaces xmlns:ec="{EXC_C14N_ALG}" PrefixList="{tokens}"/>'
                for tokens in lists
            )
            + "</Transform>"
        )

    tokens = " ".join(f"p{i}" for i in range(MAX_INCLUSIVE_PREFIXES))
    assert len(_extract_inclusive_prefixes(element([tokens]))) == MAX_INCLUSIVE_PREFIXES
    for lists in ([tokens + " extra"], [tokens, "extra"], ["same " * 33]):
        with pytest.raises(SamlSignatureError) as refused:
            _extract_inclusive_prefixes(element(lists))
        assert refused.value.code == "inclusive_prefix_limit"


@pytest.mark.django_db(transaction=True)
@override_settings(KODERA_EDITION="enterprise")
def test_pending_login_cap_is_per_tenant_across_workers_and_expires(rsa_idp_keypair):
    _, _, cert = rsa_idp_keypair
    now = datetime.now(UTC).replace(microsecond=0)
    first, second = SamlService(), SamlService()
    for tenant in ("login-alpha", "login-bravo"):
        org_id = ensure_test_organisation(tenant)
        first.register_idp(
            SamlIdpConfig(
                tenant_slug=tenant,
                idp_id="primary",
                idp_entity_id="https://idp.example.test/saml",
                idp_sso_url="https://idp.example.test/sso",
                public_key_pem=cert,
                verified_domains=frozenset({f"{tenant}.example.test"}),
                organisation_id=org_id,
            )
        )

    def create(worker, tenant="login-alpha", instant=now):
        return worker.create_authn_request(
            tenant_slug=tenant, idp_id="primary", sp_base_url="http://127.0.0.1", now=instant
        )

    # A small test limit exercises exactly the same admission path as the production 256 cap.
    with patch.object(service, "MAX_PENDING_PER_TENANT", 2):
        create(first)
        create(second)
        with pytest.raises(SamlError) as refused:
            create(first)
        assert refused.value.status == 429
        create(second, "login-bravo")
        with connection.cursor() as cur:
            cur.execute(
                "SELECT count(*) FROM public.ee_saml_pending_request WHERE tenant_slug = %s",
                ["login-alpha"],
            )
            assert cur.fetchone()[0] == 2
        create(second, instant=now + timedelta(seconds=service.DEFAULT_AUTHN_REQUEST_TTL_S + 1))
        with connection.cursor() as cur:
            cur.execute(
                "SELECT count(*) FROM public.ee_saml_pending_request WHERE tenant_slug = %s",
                ["login-alpha"],
            )
            assert cur.fetchone()[0] == 1


@pytest.fixture
def login_service(rsa_idp_keypair, monkeypatch):
    from uuid import uuid4

    _, _, cert = rsa_idp_keypair
    config = SamlIdpConfig(
        tenant_slug="login-alpha",
        idp_id="primary",
        idp_entity_id="https://idp.example.test/saml",
        idp_sso_url="https://idp.example.test/sso",
        public_key_pem=cert,
        verified_domains=frozenset({"example.test"}),
        organisation_id=uuid4(),
    )
    worker = SamlService(relay_hmac_secret=bytes(range(32)))
    monkeypatch.setattr(worker, "get_idp", lambda *_: config)
    return worker, config


@override_settings(KODERA_EDITION="enterprise")
def test_memory_pending_cap_and_expiry_match_persistent_admission(login_service, monkeypatch):
    worker, _ = login_service
    monkeypatch.setattr(service, "can_use_postgres", lambda: False)
    monkeypatch.setattr(service, "MAX_PENDING_PER_TENANT", 2)
    now = datetime.now(UTC).replace(microsecond=0)

    def create(tenant="login-alpha", instant=now):
        return worker.create_authn_request(
            tenant_slug=tenant, idp_id="primary", sp_base_url="http://127.0.0.1", now=instant
        )

    create()
    create()
    with pytest.raises(SamlError) as refused:
        create()
    assert refused.value.status == 429
    create("login-bravo")
    assert len(worker._pending_by_relay) == 3
    create(instant=now + timedelta(seconds=service.DEFAULT_AUTHN_REQUEST_TTL_S + 1))
    assert len(worker._pending_by_relay) == 1


@pytest.mark.parametrize("lock_acquired,pending_count", [(False, 0), (True, 256), (True, 255)])
@override_settings(KODERA_EDITION="enterprise")
def test_persistent_admission_is_serialized_and_pruning_precedes_tenant_fence(
    login_service, monkeypatch, lock_acquired, pending_count
):
    from contextlib import nullcontext
    from types import SimpleNamespace
    from unittest.mock import MagicMock

    worker, config = login_service
    cur = MagicMock()
    cur.fetchone.side_effect = [(lock_acquired,), (pending_count,)]
    actions = []
    cur.execute.side_effect = lambda sql, params=None: actions.append((sql, params))
    monkeypatch.setattr(service, "can_use_postgres", lambda: True)
    monkeypatch.setattr(service, "transaction", SimpleNamespace(atomic=nullcontext))
    monkeypatch.setattr(service, "connection", SimpleNamespace(cursor=lambda: nullcontext(cur)))

    def fence(*args, **kwargs):
        actions.append(("tenant-fence", None))
        return config.organisation_id, config.tenant_slug

    monkeypatch.setattr(service, "acquire_active_tenant_fence", fence)
    kwargs = dict(tenant_slug="login-alpha", idp_id="primary", sp_base_url="http://127.0.0.1")
    if not lock_acquired or pending_count >= 256:
        with pytest.raises(SamlError) as refused:
            worker.create_authn_request(**kwargs)
        assert refused.value.status == 429
        assert not any("INSERT" in sql or sql == "tenant-fence" for sql, _ in actions)
    else:
        worker.create_authn_request(**kwargs)
        delete = next(i for i, (sql, _) in enumerate(actions) if "DELETE" in sql)
        fence_at = next(i for i, (sql, _) in enumerate(actions) if sql == "tenant-fence")
        insert = next(i for i, (sql, _) in enumerate(actions) if "INSERT" in sql)
        assert delete < fence_at < insert
        # `kodera_api` holds SELECT/INSERT/DELETE (not UPDATE) on `ee_saml_pending_request`;
        # per-tenant pruning is serialized by `pg_try_advisory_xact_lock` above.
        assert "FOR UPDATE" not in actions[delete][0] and "LIMIT" in actions[delete][0]
        assert actions[delete][1][0] == config.organisation_id
    assert any("pg_try_advisory_xact_lock(" in sql for sql, _ in actions)
