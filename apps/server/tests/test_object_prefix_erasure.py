"""Organisation object erasure includes rowless keys and fails closed on a late object."""

from types import SimpleNamespace
from unittest.mock import Mock
from uuid import uuid4

import pytest

from apps.media import storage_gateway
from apps.media.storage import StorageRefusedError
from apps.orgs import object_erasure


def test_prefix_sweep_paginates_orphans_and_requires_fresh_empty_listing(monkeypatch):
    org = uuid4()
    prefix = f"organisations/{org}/attachments/"
    orphans = [prefix + str(uuid4()), prefix + "rowless-key"]
    calls = []
    pages = iter(
        [
            {"keys": orphans[:1], "continuation": "page-two"},
            {"keys": orphans[1:], "continuation": None},
            {"keys": [], "continuation": None},
        ]
    )

    def gateway(organisation_id, *, continuation=None, key=None, socket_path=None):
        assert organisation_id == org
        calls.append((continuation, key))
        return {"deleted": True} if key else next(pages)

    monkeypatch.setattr(storage_gateway, "attachment_prefix", gateway)
    object_erasure.sweep_attachment_prefix(org)
    assert calls == [
        (None, None),
        (None, orphans[0]),
        ("page-two", None),
        (None, orphans[1]),
        (None, None),
    ]


@pytest.mark.parametrize(
    "last_page",
    [
        {"keys": ["late-object"], "continuation": None},
        {"keys": [], "continuation": "unexpected-page"},
    ],
)
def test_prefix_sweep_refuses_nonempty_post_delete_listing(monkeypatch, last_page):
    gateway = Mock(side_effect=[{"keys": [], "continuation": None}, last_page])
    monkeypatch.setattr(storage_gateway, "attachment_prefix", gateway)
    with pytest.raises(StorageRefusedError):
        object_erasure.sweep_attachment_prefix(uuid4())


def test_upload_drain_constant_matches_migration_and_reaper(settings):
    import importlib

    from apps.media.services import _upload_purge_before
    from config.upload_limits import UPLOAD_STREAM_DRAIN_SECONDS

    migration = importlib.import_module("apps.workspaces.migrations.0016_upload_tombstone_quota")
    assert UPLOAD_STREAM_DRAIN_SECONDS == 300
    assert f"make_interval(secs => {UPLOAD_STREAM_DRAIN_SECONDS})" in migration.FORWARD
    assert migration.REVERSE != migration.FORWARD
    settings.KODERA_MEDIA_MAX_UPLOAD_STREAM_S = 301
    with pytest.raises(RuntimeError, match="must be 300"):
        _upload_purge_before()


def test_prefix_sweep_caps_even_unique_continuation_tokens(monkeypatch):
    monkeypatch.setattr(object_erasure, "MAX_PREFIX_PAGES", 3)
    calls = []

    def gateway(*args, **kwargs):
        calls.append(kwargs)
        return {"keys": [], "continuation": str(len(calls))}

    monkeypatch.setattr(storage_gateway, "attachment_prefix", gateway)
    with pytest.raises(StorageRefusedError):
        object_erasure.sweep_attachment_prefix(uuid4())
    assert len(calls) == 3


def test_receipt_verification_requires_this_instances_fresh_observation(monkeypatch):
    from datetime import UTC, datetime

    from apps.orgs.erasure_services import AbsenceProof

    now = datetime.now(UTC)
    scope = SimpleNamespace(
        request_id=uuid4(), organisation_id=uuid4(), cutoff_at=now, inventory_sha256="0" * 64
    )
    adapter = object_erasure.ObjectWorkspaceErasureAdapter(deadline=123.0)
    proof = AbsenceProof(
        scope.request_id,
        scope.organisation_id,
        now,
        adapter.domain,
        scope.inventory_sha256,
        "1" * 64,
        adapter.revision,
        now,
    )
    monkeypatch.setattr(object_erasure.time, "monotonic", lambda: 100.0)
    assert not adapter.verify_proof(scope, proof)
    adapter._verified[scope.request_id] = proof
    assert adapter.verify_proof(scope, proof)
    monkeypatch.setattr(object_erasure.time, "monotonic", lambda: 124.0)
    assert not adapter.verify_proof(scope, proof)


@pytest.mark.parametrize("method", ["verify_drained", "verify_absent"])
def test_slow_verifiers_receive_remaining_budget_and_expiry_holds(monkeypatch, method):
    clock = [5.0]
    seen = []
    monkeypatch.setattr(object_erasure.time, "monotonic", lambda: clock[0])

    def slow(*args, timeout):
        seen.append(timeout)
        clock[0] += timeout
        return "a" * 64

    verifier = SimpleNamespace(**{method: slow})
    with pytest.raises(object_erasure.ObjectErasureBudgetError, match="deadline"):
        object_erasure._bounded_verifier(getattr(verifier, method), object(), deadline=8.0)
    assert seen == [3.0]
    with pytest.raises(object_erasure.ObjectErasureBudgetError):
        object_erasure._bounded_verifier(getattr(verifier, method), object(), deadline=8.0)
    assert seen == [3.0]


def test_unbounded_legacy_verifier_is_never_started_with_a_deadline(monkeypatch):
    called = []
    monkeypatch.setattr(object_erasure.time, "monotonic", lambda: 1.0)

    def legacy(scope):
        called.append(scope)
        return "a" * 64

    with pytest.raises(object_erasure.ObjectErasureBudgetError, match="support deadline"):
        object_erasure._bounded_verifier(legacy, object(), deadline=10.0)
    assert not called


def test_expired_proof_verification_never_invokes_gateway(monkeypatch):
    delete = Mock()
    monkeypatch.setattr(storage_gateway, "delete_object", delete)
    monkeypatch.setattr(object_erasure.time, "monotonic", lambda: 10.0)
    with pytest.raises(ValueError, match="deadline"):
        object_erasure.invoke_gateway_delete("synthetic", deadline=9.0)
    delete.assert_not_called()


def test_operator_deadline_also_bounds_explicitly_configured_object_adapters(settings):
    from apps.orgs.lifecycle_erasure import configured_adapters

    original = object_erasure.ObjectWorkspaceErasureAdapter()
    settings.KODERA_WORKSPACE_ERASURE_ADAPTERS = {"objects": original}
    selected = configured_adapters(deadline=42.0)["objects"]
    assert selected.deadline == 42.0
    assert original.deadline is None
