"""Tests for Tamper-Evident Signed Compliance Audit Exports (`ee/audit_export/`).

Covers:
- SHA-256 hash-chained append-only audit stream (`prev_hash -> entry_hash`) + PostgreSQL persistence
- Detached Ed25519 (primary) and HMAC-SHA256 (fallback) signed NDJSON and CSV compliance bundles
  across `SOC2`, `ISO27001`, and `SECNUMCLOUD`
- Authenticated `org_owner` / `org_admin` admission, date-range & actor filters, PII redaction by
  default (`redact_pii=True`), and chunked streaming export
- HTTP `/api/v1/ee/compliance/audit-exports/verify` AND standalone subprocess CLI
  (`python3 -m ee.audit_export.verify --public-key ...`)
- Tamper-detection mutation tests: single-byte edit, deleted middle row, swapped/reordered rows,
  forged manifest hash recomputation, unpinned self-signed bundle, and wrong signing key all fail!
"""

from __future__ import annotations

import base64
import csv
import hashlib
import io
import json
import os
import subprocess
import sys
import time
from collections.abc import Callable
from pathlib import Path

import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ed25519
from django.http import StreamingHttpResponse
from django.test import Client, override_settings

from ee.audit_export.crypto import GENESIS_PREV_HASH
from ee.audit_export.ledger import default_audit_ledger
from ee.audit_export.verify import verify_compliance_bundle
from ee.tests.conftest import ProvisionedTestPrincipal

pytestmark = pytest.mark.django_db(transaction=True)

MONOREPO_ROOT = Path(__file__).resolve().parents[2]


@pytest.fixture
def enterprise_client(monkeypatch: pytest.MonkeyPatch) -> Client:
    monkeypatch.setenv("KODERA_EDITION", "enterprise")
    return Client(raise_request_exception=False, HTTP_HOST="127.0.0.1")


def _seed_sample_events(
    client: Client,
    owner: ProvisionedTestPrincipal,
    tenant_slug: str = "acme-corp",
) -> list[dict[str, object]]:
    created: list[dict[str, object]] = []

    # Event 1: authenticated customer_user via HTTP administrative endpoint
    r1 = client.post(
        "/api/v1/ee/compliance/audit-exports/events",
        data=json.dumps(
            {
                "tenant_slug": tenant_slug,
                "action": "sso.saml.authenticated",
                "target_urn": "urn:kodera:org:acme-corp",
                "occurred_at": "2026-05-01T08:00:00Z",
                "metadata": {"email": "alice.martin@acme.fr", "idp": "okta-primary"},
            }
        ),
        content_type="application/json",
        REMOTE_ADDR="203.0.113.42",
        headers=owner.headers,
    )
    assert r1.status_code == 201, r1.content
    created.append(r1.json())

    # Event 2: internal SCIM subsystem ledger append
    e2 = default_audit_ledger.append_event(
        tenant_slug=tenant_slug,
        actor_type="scim_token",
        actor_id="tok-okta",
        actor_label="Okta Provisioner",
        action="scim.user.provisioned",
        target_urn="urn:kodera:user:u-bob",
        source_ip="198.51.100.17",
        occurred_at="2026-05-01T09:00:00Z",
        metadata={"email": "bob.dupont@acme.fr", "role": "org_member"},
    )
    created.append(
        {
            "sequence": e2.sequence,
            "event_id": e2.event_id,
            "prev_hash": e2.prev_hash,
            "entry_hash": e2.entry_hash,
        }
    )

    # Event 3: authenticated customer_user policy update via HTTP administrative endpoint
    r3 = client.post(
        "/api/v1/ee/compliance/audit-exports/events",
        data=json.dumps(
            {
                "tenant_slug": tenant_slug,
                "action": "org.policy.updated",
                "target_urn": "urn:kodera:org:acme-corp:policy",
                "occurred_at": "2026-05-01T10:00:00Z",
                "metadata": {"mfa_required": True},
            }
        ),
        content_type="application/json",
        REMOTE_ADDR="203.0.113.42",
        headers=owner.headers,
    )
    assert r3.status_code == 201, r3.content
    created.append(r3.json())

    # Event 4: internal SCIM subsystem deprovision append
    e4 = default_audit_ledger.append_event(
        tenant_slug=tenant_slug,
        actor_type="scim_token",
        actor_id="tok-okta",
        actor_label="Okta Provisioner",
        action="scim.user.deprovisioned",
        target_urn="urn:kodera:user:u-bob",
        source_ip="198.51.100.17",
        occurred_at="2026-05-01T11:00:00Z",
        metadata={"revoked_sessions": 2},
    )
    created.append(
        {
            "sequence": e4.sequence,
            "event_id": e4.event_id,
            "prev_hash": e4.prev_hash,
            "entry_hash": e4.entry_hash,
        }
    )
    return created


@pytest.mark.parametrize("field", ["key_id", "filters"])
@pytest.mark.parametrize("surrogate", ["\ud800", "\udfff"])
def test_verify_http_refuses_manifest_surrogates_before_key_lookup(
    enterprise_client: Client,
    tenant_principal_factory: Callable[..., ProvisionedTestPrincipal],
    monkeypatch: pytest.MonkeyPatch,
    field: str,
    surrogate: str,
) -> None:
    owner = tenant_principal_factory("acme-corp", role="org_owner")
    with override_settings(KODERA_EDITION="enterprise"):
        exported = enterprise_client.post(
            "/api/v1/ee/compliance/audit-exports",
            data=json.dumps({"tenant_slug": "acme-corp"}),
            content_type="application/json",
            headers=owner.headers,
        )
        assert exported.status_code == 200, exported.content
        bundle = exported.json()
        bundle["manifest"][field] = (
            {"nested": [{surrogate: surrogate}]} if field == "filters" else surrogate
        )

        def unexpected_lookup(self: object, **kwargs: object) -> None:
            pytest.fail("invalid UTF-8 must be refused before the signing-key query")

        monkeypatch.setattr(
            type(default_audit_ledger), "resolve_trusted_ed25519_public_key", unexpected_lookup
        )
        response = enterprise_client.post(
            "/api/v1/ee/compliance/audit-exports/verify",
            data=json.dumps(bundle),
            content_type="application/json",
            headers=owner.headers,
        )
        assert response.status_code == 200, response.content
        result = response.json()
        assert result == verify_compliance_bundle(bundle["payload"], bundle["manifest"]).to_dict()
        assert result["verified"] is False
        assert "invalid_manifest_utf8" in result["errors"]


@pytest.mark.parametrize("export_format", ["ndjson", "csv"])
@pytest.mark.parametrize("framework", ["SOC2", "ISO27001", "SECNUMCLOUD"])
def test_signed_ed25519_and_hmac_compliance_exports_verify_cleanly(
    enterprise_client: Client,
    tenant_principal_factory: Callable[..., ProvisionedTestPrincipal],
    export_format: str,
    framework: str,
) -> None:
    owner = tenant_principal_factory("acme-corp", role="org_owner", email="alice.martin@acme.fr")
    with override_settings(KODERA_EDITION="enterprise"):
        appended = _seed_sample_events(enterprise_client, owner)
        assert appended[0]["prev_hash"] == GENESIS_PREV_HASH
        assert appended[1]["prev_hash"] == appended[0]["entry_hash"]
        assert appended[2]["prev_hash"] == appended[1]["entry_hash"]
        assert appended[3]["prev_hash"] == appended[2]["entry_hash"]

        ok, errs = default_audit_ledger.verify_vault_integrity("acme-corp")
        assert ok is True and errs == []

        # Ed25519 signed export (redact_pii defaults to True!)
        exp_resp = enterprise_client.post(
            "/api/v1/ee/compliance/audit-exports",
            data=json.dumps(
                {
                    "tenant_slug": "acme-corp",
                    "format": export_format,
                    "framework": framework,
                    "signing_algorithm": "ed25519",
                }
            ),
            content_type="application/json",
            headers=owner.headers,
        )
        assert exp_resp.status_code == 200, exp_resp.content
        bundle = exp_resp.json()
        assert bundle["manifest"]["record_count"] == 4
        assert bundle["manifest"]["signing_algorithm"] == "ed25519"
        assert bundle["manifest"]["framework"] == framework
        assert bundle["manifest"]["pii_redacted"] is True

        ver_resp = enterprise_client.post(
            "/api/v1/ee/compliance/audit-exports/verify",
            data=json.dumps(
                {
                    "payload": bundle["payload"],
                    "manifest": bundle["manifest"],
                }
            ),
            content_type="application/json",
            headers=owner.headers,
        )
        assert ver_resp.status_code == 200
        assert ver_resp.json()["verified"] is True
        assert ver_resp.json()["errors"] == []

        # HMAC-SHA256 fallback signed export
        hmac_resp = enterprise_client.post(
            "/api/v1/ee/compliance/audit-exports",
            data=json.dumps(
                {
                    "tenant_slug": "acme-corp",
                    "format": export_format,
                    "framework": framework,
                    "signing_algorithm": "hmac-sha256",
                }
            ),
            content_type="application/json",
            headers=owner.headers,
        )
        assert hmac_resp.status_code == 200
        hmac_bundle = hmac_resp.json()
        assert hmac_bundle["manifest"]["signing_algorithm"] == "hmac-sha256"
        assert hmac_bundle["manifest"]["public_key_pem"] is None

        hmac_ver = enterprise_client.post(
            "/api/v1/ee/compliance/audit-exports/verify",
            data=json.dumps(
                {
                    "payload": hmac_bundle["payload"],
                    "manifest": hmac_bundle["manifest"],
                }
            ),
            content_type="application/json",
            headers=owner.headers,
        )
        assert hmac_ver.status_code == 200
        assert hmac_ver.json()["verified"] is True


def test_filters_pii_redaction_and_streaming_export(
    enterprise_client: Client,
    tenant_principal_factory: Callable[..., ProvisionedTestPrincipal],
) -> None:
    owner = tenant_principal_factory("acme-corp", role="org_owner", email="alice.martin@acme.fr")
    with override_settings(KODERA_EDITION="enterprise"):
        _seed_sample_events(enterprise_client, owner)
        pinned_pub_pem = default_audit_ledger.ed25519_signer_for_tenant("acme-corp").public_key_pem

        # Date-range + actor filter + default PII redaction (`redact_pii=True`)
        filtered_resp = enterprise_client.post(
            "/api/v1/ee/compliance/audit-exports",
            data=json.dumps(
                {
                    "tenant_slug": "acme-corp",
                    "format": "ndjson",
                    "framework": "SECNUMCLOUD",
                    "from_timestamp": "2026-05-01T08:00:00Z",
                    "to_timestamp": "2026-05-01T10:30:00Z",
                    "actor_id": str(owner.user_id),
                }
            ),
            content_type="application/json",
            headers=owner.headers,
        )
        assert filtered_resp.status_code == 200
        filtered = filtered_resp.json()
        assert filtered["manifest"]["record_count"] == 2
        assert filtered["manifest"]["pii_redacted"] is True

        # Ensure zero raw PII (`alice.martin@acme.fr`, `203.0.113.42`) leaks into payload!
        payload_text = filtered["payload"]
        assert "alice.martin@acme.fr" not in payload_text
        assert "203.0.113.42" not in payload_text
        assert "203.0.113.0/24" in payload_text
        assert "@redacted.invalid" in payload_text

        # Redacted bundle still cryptographically verifies end-to-end when pinned to tenant key!
        ver = verify_compliance_bundle(
            payload_text,
            filtered["manifest"],
            trusted_public_key_pem=pinned_pub_pem,
        )
        assert ver.verified is True

        # Streaming export (`GET /api/v1/ee/compliance/audit-exports/stream`)
        stream_resp = enterprise_client.get(
            "/api/v1/ee/compliance/audit-exports/stream",
            {"tenant_slug": "acme-corp", "format": "csv", "framework": "ISO27001"},
            headers=owner.headers,
        )
        assert stream_resp.status_code == 200
        assert isinstance(stream_resp, StreamingHttpResponse)
        assert stream_resp.streaming is True
        assert "text/csv" in stream_resp["Content-Type"]
        streamed_bytes = b"".join(stream_resp.streaming_content)
        manifest_json = base64.urlsafe_b64decode(
            stream_resp["X-Kodera-Audit-Manifest"].encode("ascii")
        )
        manifest = json.loads(manifest_json.decode("utf-8"))
        stream_ver = verify_compliance_bundle(
            streamed_bytes,
            manifest,
            trusted_public_key_pem=pinned_pub_pem,
        )
        assert stream_ver.verified is True and stream_ver.record_count == 4


@pytest.mark.parametrize("export_format", ["ndjson", "csv"])
def test_tamper_detection_mutations_and_standalone_cli_verifier(
    enterprise_client: Client,
    tenant_principal_factory: Callable[..., ProvisionedTestPrincipal],
    tmp_path: Path,
    export_format: str,
) -> None:
    owner = tenant_principal_factory("acme-corp", role="org_owner", email="alice.martin@acme.fr")
    with override_settings(KODERA_EDITION="enterprise"):
        _seed_sample_events(enterprise_client, owner)
        bundle = enterprise_client.post(
            "/api/v1/ee/compliance/audit-exports",
            data=json.dumps(
                {
                    "tenant_slug": "acme-corp",
                    "format": export_format,
                    "framework": "SOC2",
                }
            ),
            content_type="application/json",
            headers=owner.headers,
        ).json()

        valid_payload: str = bundle["payload"]
        valid_manifest: dict[str, object] = bundle["manifest"]
        pinned_pem = str(valid_manifest["public_key_pem"])

        # Write valid detached bundle + manifest + pinned public key to disk and run standalone CLI
        bundle_file = tmp_path / f"export.{export_format}"
        manifest_file = tmp_path / "manifest.json"
        pubkey_file = tmp_path / "pubkey.pem"
        bundle_file.write_text(valid_payload, encoding="utf-8")
        manifest_file.write_text(json.dumps(valid_manifest), encoding="utf-8")
        pubkey_file.write_text(pinned_pem, encoding="utf-8")

        env = {
            "PATH": os.environ.get("PATH", ""),
            "PYTHONPATH": str(MONOREPO_ROOT),
            "PYTHONDONTWRITEBYTECODE": "1",
        }
        cli_ok = subprocess.run(  # noqa: S603
            [
                sys.executable,
                "-m",
                "ee.audit_export.verify",
                "--bundle",
                str(bundle_file),
                "--manifest",
                str(manifest_file),
                "--public-key",
                str(pubkey_file),
            ],
            capture_output=True,
            text=True,
            env=env,
            timeout=15,
            check=False,
        )
        assert cli_ok.returncode == 0, cli_ok.stderr
        assert json.loads(cli_ok.stdout)["verified"] is True

        # --- MUTATION 1: Single-byte modification in event payload ---
        mutated_single_byte = valid_payload.replace("org.policy.updated", "org.policy.ubdated", 1)
        assert mutated_single_byte != valid_payload
        res_m1 = enterprise_client.post(
            "/api/v1/ee/compliance/audit-exports/verify",
            data=json.dumps({"payload": mutated_single_byte, "manifest": valid_manifest}),
            content_type="application/json",
            headers=owner.headers,
        )
        assert res_m1.status_code == 422
        m1_errors = res_m1.json()["errors"]
        assert "payload_sha256_mismatch" in m1_errors
        assert any(e.startswith("entry_hash_mismatch:row_3") for e in m1_errors)

        # CLI must also exit 1 on single-byte tamper!
        tampered_file = tmp_path / f"tampered_byte.{export_format}"
        tampered_file.write_text(mutated_single_byte, encoding="utf-8")
        cli_m1 = subprocess.run(  # noqa: S603
            [
                sys.executable,
                "-m",
                "ee.audit_export.verify",
                "--bundle",
                str(tampered_file),
                "--manifest",
                str(manifest_file),
                "--public-key",
                str(pubkey_file),
            ],
            capture_output=True,
            text=True,
            env=env,
            timeout=15,
            check=False,
        )
        assert cli_m1.returncode == 1
        assert json.loads(cli_m1.stdout)["verified"] is False

        # --- MUTATION 1b: Attacker ALSO recomputes payload_sha256 in manifest -> Ed25519 signature fails! ---
        forged_manifest = {
            **valid_manifest,
            "payload_sha256": hashlib.sha256(mutated_single_byte.encode("utf-8")).hexdigest(),
        }
        res_forged = verify_compliance_bundle(
            mutated_single_byte,
            forged_manifest,
            trusted_public_key_pem=pinned_pem,
        )
        assert res_forged.verified is False
        assert "invalid_manifest_signature" in res_forged.errors

        # --- MUTATION 2: Deleted middle row (remove event row 2 of 4) ---
        lines = valid_payload.splitlines(keepends=True)
        if export_format == "ndjson":
            deleted_middle = "".join([lines[0], lines[2], lines[3]])
            swapped_rows = "".join([lines[0], lines[2], lines[1], lines[3]])
        else:
            deleted_middle = "".join([lines[0], lines[1], lines[3], lines[4]])
            swapped_rows = "".join([lines[0], lines[1], lines[3], lines[2], lines[4]])

        res_deleted = verify_compliance_bundle(
            deleted_middle,
            valid_manifest,
            trusted_public_key_pem=pinned_pem,
        )
        assert res_deleted.verified is False
        assert any(e.startswith("record_count_mismatch") for e in res_deleted.errors)
        assert any(e.startswith("sequence_gap_or_reorder") for e in res_deleted.errors)
        assert any(e.startswith("broken_hash_chain") for e in res_deleted.errors)

        # --- MUTATION 3: Swapped / reordered rows (swap row 2 and row 3) ---
        res_swapped = verify_compliance_bundle(
            swapped_rows,
            valid_manifest,
            trusted_public_key_pem=pinned_pem,
        )
        assert res_swapped.verified is False
        assert any(e.startswith("sequence_gap_or_reorder") for e in res_swapped.errors)
        assert any(e.startswith("non_monotonic_ledger_sequence") for e in res_swapped.errors)
        assert any(e.startswith("broken_hash_chain") for e in res_swapped.errors)

        # --- MUTATION 4: Pinned against a different Ed25519 public key -> signature rejected ---
        wrong_key = ed25519.Ed25519PrivateKey.generate().public_key()
        wrong_pem = wrong_key.public_bytes(
            serialization.Encoding.PEM,
            serialization.PublicFormat.SubjectPublicKeyInfo,
        ).decode("ascii")
        res_wrong_key = verify_compliance_bundle(
            valid_payload,
            valid_manifest,
            trusted_public_key_pem=wrong_pem,
        )
        assert res_wrong_key.verified is False
        assert "invalid_manifest_signature" in res_wrong_key.errors


def test_ledger_syncs_from_django_audit_events(enterprise_client: Client) -> None:
    from apps.audit.models import AuditEvent
    from apps.orgs.models import Organisation, SlugReservation
    from django.db import transaction

    with transaction.atomic():
        org = Organisation.objects.create(
            slug="acme-audit-org",
            name="Acme Audit SAS",
            realm="acme-audit-org",
            issuer="https://sso.kodera.test/realms/acme-audit-org",
        )
        SlugReservation.objects.create(organisation=org, slug=org.slug, state="provisional")
    AuditEvent.objects.create(
        actor_type="system",
        actor_id=None,
        actor_label="system",
        organisation_id=org.id,
        action="org.created",
        target_urn=f"urn:kodera:org:{org.id}",
        retention_class="standard",
        metadata={"source": "test"},
    )

    with override_settings(KODERA_EDITION="enterprise"):
        imported = default_audit_ledger.sync_from_django_audit(
            organisation_id=org.id,
            tenant_slug="acme-audit-org",
        )
        assert imported == 1
        ok, errs = default_audit_ledger.verify_vault_integrity("acme-audit-org")
        assert ok is True and errs == []


def test_audit_export_linear_redaction_and_sanitized_http_errors(
    enterprise_client: Client,
    tenant_principal_factory: Callable[..., ProvisionedTestPrincipal],
) -> None:
    """Pathological @-strings redact in O(n) time and malformed inputs return static error details."""
    owner = tenant_principal_factory("acme-corp", role="org_owner", email="alice.martin@acme.fr")
    with override_settings(KODERA_EDITION="enterprise"):
        # Invalid occurred_at timestamp must NOT expose raw Python ValueError (`fromisoformat` text)
        bad_evt = enterprise_client.post(
            "/api/v1/ee/compliance/audit-exports/events",
            data=json.dumps(
                {
                    "tenant_slug": "acme-corp",
                    "action": "org.updated",
                    "target_urn": "urn:kodera:org:acme-corp",
                    "occurred_at": "not-an-iso-timestamp-secret-marker",
                }
            ),
            content_type="application/json",
            headers=owner.headers,
        )
        assert bad_evt.status_code == 400
        assert bad_evt.json()["code"] == "invalid_event"
        assert "not-an-iso-timestamp-secret-marker" not in bad_evt.json()["detail"]
        assert "isoformat" not in bad_evt.json()["detail"].lower()

        # Linear-time redaction on pathological long non-email `@` text
        adversarial_note = ("a" * 20_000) + "@" + ("b." * 5_000) + "!"
        ok_evt = enterprise_client.post(
            "/api/v1/ee/compliance/audit-exports/events",
            data=json.dumps(
                {
                    "tenant_slug": "acme-corp",
                    "action": "org.note",
                    "target_urn": "urn:kodera:org:acme-corp",
                    "metadata": {"note": adversarial_note, "contact": "secops@acme.fr."},
                }
            ),
            content_type="application/json",
            headers=owner.headers,
        )
        assert ok_evt.status_code == 201

        started = time.perf_counter()
        exp = enterprise_client.post(
            "/api/v1/ee/compliance/audit-exports",
            data=json.dumps({"tenant_slug": "acme-corp", "redact_pii": True}),
            content_type="application/json",
            headers=owner.headers,
        )
        assert (time.perf_counter() - started) < 0.25
        assert exp.status_code == 200
        assert "secops@acme.fr" not in exp.json()["payload"]
        assert "@redacted.invalid." in exp.json()["payload"]


@pytest.mark.parametrize("separator", ["\u2028", "\u0085", "\U0001f600"])
@pytest.mark.parametrize("export_format", ["ndjson", "csv"])
def test_exporter_verifier_preserve_unicode_separators(
    tenant_principal_factory: Callable[..., ProvisionedTestPrincipal],
    separator: str,
    export_format: str,
) -> None:
    from ee.audit_export.crypto import Ed25519AuditSigner
    from ee.audit_export.exporter import export_compliance_bundle

    tenant_principal_factory("acme-corp", role="org_owner")
    value = f"before{separator}after"
    with override_settings(KODERA_EDITION="enterprise"):
        default_audit_ledger.append_event(
            tenant_slug="acme-corp",
            actor_type="system",
            actor_id="test",
            action="org.policy.updated",
            target_urn="urn:kodera:org:acme-corp",
            metadata={"description": value},
        )
        signer = Ed25519AuditSigner()
        bundle = export_compliance_bundle(
            ledger=default_audit_ledger,
            tenant_slug="acme-corp",
            signer=signer,
            export_format=export_format,
        )
    assert separator.encode("utf-8") in bundle.payload_bytes
    result = verify_compliance_bundle(
        bundle.payload_bytes,
        bundle.manifest,
        trusted_public_key_pem=signer.public_key_pem,
    )
    assert result.verified, result.errors
    assert result.record_count == 1
    if export_format == "ndjson":
        assert json.loads(bundle.payload_bytes)["metadata"]["description"] == value


@pytest.mark.parametrize(
    "field,error",
    [
        ("payload_sha256", "payload_sha256_mismatch"),
        ("prev_hash", "broken_hash_chain:row_1"),
        ("entry_hash", "entry_hash_mismatch:row_1"),
        ("head_entry_hash", "head_entry_hash_mismatch"),
    ],
)
@pytest.mark.parametrize(
    "digest",
    ["é" * 64, "A" * 64, "0" * 63, "0" * 65, "g" * 64, "0" * 64 + "\n", None, 0, ["0" * 64]],
)
def test_verifier_returns_field_specific_errors_for_malformed_digests(
    field: str,
    error: str,
    digest: object,
) -> None:
    from ee.audit_export.crypto import EXPORT_ROW_HASH_DOMAIN, compute_domain_sha256
    from ee.audit_export.exporter import (
        EXPORT_SCHEMA_VERSION,
        _render_ndjson_chunks,
        canonical_export_row_input,
    )
    from ee.audit_export.verify import structural_self_check_only

    row: dict[str, object] = {
        "export_seq": 1,
        "ledger_seq": 1,
        "event_id": "test-event",
        "occurred_at": "2026-05-01T08:00:00Z",
        "tenant_slug": "acme-corp",
        "framework": "SOC2",
        "actor_type": "system",
        "actor_id": "test",
        "actor_label": "",
        "action": "org.policy.updated",
        "target_urn": "urn:kodera:org:acme-corp",
        "source_ip": "",
        "metadata": {},
        "prev_hash": GENESIS_PREV_HASH,
    }
    row["entry_hash"] = compute_domain_sha256(
        EXPORT_ROW_HASH_DOMAIN, canonical_export_row_input(row)
    )
    payload = b"".join(_render_ndjson_chunks([row]))
    manifest = {
        "schema_version": EXPORT_SCHEMA_VERSION,
        "format": "ndjson",
        "record_count": 1,
        "tenant_slug": "acme-corp",
        "framework": "SOC2",
        "genesis_prev_hash": GENESIS_PREV_HASH,
        "head_entry_hash": row["entry_hash"],
        "first_ledger_sequence": 1,
        "last_ledger_sequence": 1,
        "payload_sha256": hashlib.sha256(payload).hexdigest(),
    }
    assert structural_self_check_only(payload, manifest)["structurally_consistent"] is True
    if field in {"prev_hash", "entry_hash"}:
        row[field] = digest
        payload = b"".join(_render_ndjson_chunks([row]))
        manifest["payload_sha256"] = hashlib.sha256(payload).hexdigest()
    else:
        manifest[field] = digest
    result = structural_self_check_only(payload, manifest)
    assert result["structurally_consistent"] is False
    errors = result["errors"]
    assert isinstance(errors, list)
    assert error in errors
    verified = verify_compliance_bundle(payload, manifest)
    assert verified.verified is False
    assert error in verified.errors


@pytest.mark.parametrize(
    "payload,error",
    [
        ('{"value":1}', "malformed_ndjson:missing_trailing_newline"),
        ('{"value":1}\n\n', "malformed_ndjson:empty_line_at_2"),
        ("\n", "malformed_ndjson:empty_line_at_1"),
        ("broken\n", "malformed_ndjson:invalid_json_at_line_1"),
        ("[]\n", "malformed_ndjson:non_object_at_line_1"),
    ],
)
def test_ndjson_still_refuses_malformed_records(payload: str, error: str) -> None:
    from ee.audit_export.verify import _parse_ndjson_rows

    errors: list[str] = []
    _parse_ndjson_rows(payload, errors)
    assert error in errors


@pytest.mark.parametrize("surrogate", ["\ud800", "\udfff"])
@pytest.mark.parametrize("algorithm", ["ed25519", "hmac-sha256"])
def test_verifier_refuses_surrogates_in_manifest_and_rows(
    surrogate: str,
    algorithm: str,
) -> None:
    from ee.audit_export.crypto import (
        EXPORT_ROW_HASH_DOMAIN,
        Ed25519AuditSigner,
        HmacAuditSigner,
        compute_domain_sha256,
        verify_manifest_signature,
    )
    from ee.audit_export.exporter import (
        CSV_COLUMNS,
        EXPORT_SCHEMA_VERSION,
        canonical_export_row_input,
    )
    from ee.audit_export.verify import structural_self_check_only

    signer = Ed25519AuditSigner() if algorithm == "ed25519" else HmacAuditSigner()
    row: dict[str, object] = {
        "export_seq": 1,
        "ledger_seq": 1,
        "event_id": "test-event",
        "occurred_at": "2026-05-01T08:00:00Z",
        "tenant_slug": "acme-corp",
        "framework": "SOC2",
        "actor_type": "system",
        "actor_id": "test",
        "actor_label": "",
        "action": "org.policy.updated",
        "target_urn": "urn:kodera:org:acme-corp",
        "source_ip": "",
        "metadata": {},
        "prev_hash": GENESIS_PREV_HASH,
    }
    row["entry_hash"] = compute_domain_sha256(
        EXPORT_ROW_HASH_DOMAIN, canonical_export_row_input(row)
    )
    payload = (json.dumps(row) + "\n").encode("utf-8")
    manifest: dict[str, object] = {
        "schema_version": EXPORT_SCHEMA_VERSION,
        "format": "ndjson",
        "record_count": 1,
        "tenant_slug": "acme-corp",
        "framework": "SOC2",
        "genesis_prev_hash": GENESIS_PREV_HASH,
        "head_entry_hash": row["entry_hash"],
        "first_ledger_sequence": 1,
        "last_ledger_sequence": 1,
        "payload_sha256": hashlib.sha256(payload).hexdigest(),
        "signing_algorithm": signer.algorithm,
    }
    manifest["signature"] = signer.sign_manifest(manifest)
    trusted_pem = signer.public_key_pem
    hmac_secret = signer.secret_key if isinstance(signer, HmacAuditSigner) else None
    assert verify_compliance_bundle(
        payload, manifest, trusted_public_key_pem=trusted_pem, hmac_secret=hmac_secret
    ).verified

    for field in (
        "bundle_id",
        "tenant_slug",
        "payload_sha256",
        "head_entry_hash",
        "genesis_prev_hash",
        "public_key_pem",
        "filters",
    ):
        # Round-trip escaped JSON as an external caller would. Include nested values and keys.
        value = {"nested": [{surrogate: surrogate}]} if field == "filters" else surrogate
        damaged_manifest = json.loads(json.dumps({**manifest, field: value}))
        assert verify_manifest_signature(
            damaged_manifest, trusted_public_key_pem=trusted_pem, hmac_secret=hmac_secret
        ) == (False, "invalid_manifest_utf8")
        result = verify_compliance_bundle(
            payload, damaged_manifest, trusted_public_key_pem=trusted_pem, hmac_secret=hmac_secret
        )
        assert not result.verified
        assert "invalid_manifest_utf8" in result.errors
        structural = structural_self_check_only(payload, damaged_manifest)
        assert not structural["structurally_consistent"]
        assert (
            isinstance(structural["errors"], list)
            and "invalid_manifest_utf8" in structural["errors"]
        )

    for field in ("prev_hash", "action", "metadata", "framework_controls"):
        row_value: object = surrogate
        if field == "metadata":
            row_value = {"nested": [{surrogate: surrogate}]}
        elif field == "framework_controls":
            row_value = [surrogate]
        damaged_payload = (json.dumps({**row, field: row_value}) + "\n").encode("utf-8")
        result = verify_compliance_bundle(
            damaged_payload, manifest, trusted_public_key_pem=trusted_pem, hmac_secret=hmac_secret
        )
        assert not result.verified
        assert "invalid_row_utf8:row_1" in result.errors
        if field == "prev_hash":
            assert "broken_hash_chain:row_1" in result.errors
        structural = structural_self_check_only(damaged_payload, manifest)
        assert not structural["structurally_consistent"]
        assert (
            isinstance(structural["errors"], list)
            and "invalid_row_utf8:row_1" in structural["errors"]
        )

    # CSV metadata_json also decodes escaped surrogate values into Python strings.
    csv_buffer = io.StringIO()
    writer = csv.writer(csv_buffer)
    writer.writerow(CSV_COLUMNS)
    csv_row = {**row, "framework_controls": "", "metadata_json": json.dumps({"x": surrogate})}
    writer.writerow([csv_row.get(column, "") for column in CSV_COLUMNS])
    csv_manifest = {**manifest, "format": "csv"}
    result = verify_compliance_bundle(
        csv_buffer.getvalue(),
        csv_manifest,
        trusted_public_key_pem=trusted_pem,
        hmac_secret=hmac_secret,
    )
    assert not result.verified
    assert "invalid_row_utf8:row_1" in result.errors

    # A combined JSON export can contain a literal surrogate in its decoded payload string.
    result = verify_compliance_bundle(
        surrogate, manifest, trusted_public_key_pem=trusted_pem, hmac_secret=hmac_secret
    )
    assert not result.verified
    assert "invalid_payload_utf8" in result.errors


def test_cli_refuses_surrogates_as_structured_json(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    from ee.audit_export.verify import main

    bundle_path = tmp_path / "bundle.json"
    bundle_path.write_text(json.dumps({"payload": "\ud800", "manifest": {"bundle_id": "\ud800"}}))
    assert main(["--bundle", str(bundle_path)]) == 1
    output = json.loads(capsys.readouterr().out)
    assert output["verified"] is False
    assert "invalid_manifest_utf8" in output["errors"]
    assert "invalid_payload_utf8" in output["errors"]
