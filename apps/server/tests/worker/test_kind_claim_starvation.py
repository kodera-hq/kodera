"""Kind-scoped claims preserve FIFO among served kinds and all active lock conflicts."""

from __future__ import annotations

import threading
from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path
from unittest import mock
from uuid import UUID, uuid4

import pytest
from django.db import connection
from worker_harness import (
    audit_actions,
    digest,
    dispatches,
    enqueue,
    job,
    open_reservations,
    organisation,
    short_directory,
    steps,
)

from apps.jobs import _claim, locks, services as queue, sql
from apps.jobs.kinds import KINDS
from worker import mutants
from worker.providers.synthetic import SyntheticProvider
from worker.registry import Registry, StepPlan
from worker.runner import JobResult, Runner

pytestmark = pytest.mark.django_db(transaction=True)


def registry(*kinds: str) -> Registry:
    return Registry(
        StepPlan(kind, seq, spec.name, convergent=False)
        for kind in kinds
        for seq, spec in enumerate(KINDS[kind].steps, start=1)
    )


@contextmanager
def runner_for(control: Path, *kinds: str) -> Iterator[Runner]:
    with short_directory("kind-claim") as root:
        runner = Runner(
            runner_id="kind-claim-runner",
            registry=registry(*kinds),
            provider=SyntheticProvider.for_run(control),
            job_root=root,
            emit=lambda event, fields: None,
        )
        try:
            yield runner
        finally:
            if runner._jobs is not None:
                runner._jobs.close()


@pytest.fixture
def unserved_pair() -> tuple[UUID, UUID]:
    org = organisation()
    earlier = enqueue("realm_update", org)
    later = enqueue("provision", org)
    assert (job(earlier)["lock_requested_at"], earlier) < (job(later)["lock_requested_at"], later)
    return earlier, later


def untouched(job_id: UUID) -> dict[str, object]:
    return {
        "job": job(job_id),
        "steps": steps(job_id),
        "dispatches": dispatches(job_id),
        "reservations": open_reservations(job_id),
        "audits": audit_actions(job_id),
    }


def assert_finished(result: JobResult | None, job_id: UUID) -> None:
    assert result is not None, "served provision starved behind an unserved request"
    assert result.job_id == job_id and result.ending == "succeeded"
    assert job(job_id)["status"] == "succeeded"
    assert set(steps(job_id)) == {"succeeded"}
    assert open_reservations(job_id) == 0


def test_runner_finishes_provision_behind_unserved_realm_update(
    tmp_path: Path, unserved_pair: tuple[UUID, UUID]
) -> None:
    earlier, later = unserved_pair
    before = untouched(earlier)
    with runner_for(tmp_path, "provision") as runner:
        assert_finished(runner.run_once(), later)
        assert runner.run_once() is None
    assert job(earlier)["status"] == "queued"
    assert untouched(earlier) == before


def enqueue_tenant(kind: str, org: UUID, tenant: UUID) -> UUID:
    return queue.enqueue_job(
        request=queue.JobRequest(
            organisation_id=org,
            tenant_id=tenant,
            kind=kind,
            idempotency_key=digest(uuid4().hex),
            desired_spec_hash=digest("desired"),
            actor_type="system",
            actor_id=None,
        ),
        apply_desired_state=lambda: None,
    ).job_id


@pytest.fixture
def served_pair() -> tuple[UUID, UUID]:
    org, tenant = organisation(), uuid4()
    return enqueue_tenant("backup", org, tenant), enqueue_tenant("provision", org, tenant)


def test_fifo_compares_the_entire_multi_kind_registry(
    tmp_path: Path, served_pair: tuple[UUID, UUID]
) -> None:
    earlier, later = served_pair
    with runner_for(tmp_path, "backup", "provision") as runner:
        assert queue.claim_job(
            runner_id="fifo-probe", job_id=later, served_kinds=runner.registry.kinds
        ) == queue.ClaimRefused(later, "earlier_request")
        assert_finished(runner.run_once(), earlier)
        assert_finished(runner.run_once(), later)


@pytest.mark.parametrize("explicit_none", [False, True])
def test_unrestricted_claim_keeps_global_fifo(
    unserved_pair: tuple[UUID, UUID], explicit_none: bool
) -> None:
    earlier, later = unserved_pair
    before = untouched(later)

    def unrestricted(job_id: UUID | None = None) -> queue.Claim | queue.ClaimRefused | None:
        if explicit_none:
            return queue.claim_job(runner_id="global", job_id=job_id, served_kinds=None)
        return queue.claim_job(runner_id="global", job_id=job_id)

    assert unrestricted(later) == queue.ClaimRefused(later, "earlier_request")
    assert untouched(later) == before
    claimed = unrestricted()
    assert isinstance(claimed, queue.Claim) and claimed.job_id == earlier
    queue.release_live_locks(claim=claimed)


@pytest.mark.parametrize("served_kinds", [frozenset(), frozenset({"provision"})])
def test_by_id_refuses_an_unserved_kind_without_changing_it(
    unserved_pair: tuple[UUID, UUID], served_kinds: frozenset[str]
) -> None:
    earlier, _ = unserved_pair
    before = untouched(earlier)
    assert queue.claim_job(
        runner_id="scoped", job_id=earlier, served_kinds=served_kinds
    ) == queue.ClaimRefused(earlier, "not_claimable")
    assert untouched(earlier) == before


def test_scoped_scan_and_empty_scope(unserved_pair: tuple[UUID, UUID]) -> None:
    earlier, later = unserved_pair
    before = untouched(earlier)
    assert queue.claim_job(runner_id="empty", served_kinds=()) is None
    claimed = queue.claim_job(runner_id="scoped", served_kinds=["provision"])
    assert isinstance(claimed, queue.Claim) and claimed.job_id == later
    queue.release_live_locks(claim=claimed)
    assert untouched(earlier) == before


def test_excluded_claim_reservations_still_block(unserved_pair: tuple[UUID, UUID]) -> None:
    earlier, later = unserved_pair
    claimed = queue.claim_job(runner_id="realm", job_id=earlier)
    assert isinstance(claimed, queue.Claim)
    queue.release_live_locks(claim=claimed)
    assert open_reservations(earlier) == 1
    assert queue.claim_job(
        runner_id="scoped", job_id=later, served_kinds={"provision"}
    ) == queue.ClaimRefused(later, "reservation_conflict")
    assert job(later)["fence"] == 0


def claim_on_another_session(job_id: UUID) -> queue.Claim | queue.ClaimRefused | None:
    results: list[queue.Claim | queue.ClaimRefused | None | BaseException] = []

    def claim() -> None:
        try:
            result = queue.claim_job(
                runner_id="other-session", job_id=job_id, served_kinds={"provision"}
            )
            if isinstance(result, queue.Claim):
                queue.release_live_locks(claim=result)
            results.append(result)
        except BaseException as error:
            results.append(error)
        finally:
            connection.close()

    thread = threading.Thread(target=claim, daemon=True)
    thread.start()
    thread.join(10)
    assert not thread.is_alive(), "the scoped claim waited on a live lock"
    assert results
    result = results[0]
    if isinstance(result, BaseException):
        raise result
    return result


def test_excluded_claim_live_locks_still_block(unserved_pair: tuple[UUID, UUID]) -> None:
    earlier, later = unserved_pair
    claimed = queue.claim_job(runner_id="realm", job_id=earlier)
    assert isinstance(claimed, queue.Claim)
    try:
        # Pause the terminal path after its commit but before the session releases its lock.
        with mock.patch.object(locks, "unlock_all"):
            assert queue.finish_job(claim=claimed, status="failed", error_code="step_failed")
        assert open_reservations(earlier) == 0
        assert claim_on_another_session(later) == queue.ClaimRefused(later, "live_lock_busy")
        assert job(later)["fence"] == 0
    finally:
        queue.release_live_locks(claim=claimed)
    accepted = queue.claim_job(runner_id="scoped", job_id=later, served_kinds={"provision"})
    assert isinstance(accepted, queue.Claim)
    queue.release_live_locks(claim=accepted)


def test_worker_unscoped_mutant_reproduces_earlier_request_starvation(
    tmp_path: Path, unserved_pair: tuple[UUID, UUID]
) -> None:
    earlier, later = unserved_pair
    before = untouched(earlier), untouched(later)
    with runner_for(tmp_path, "provision") as runner:
        mutants.activate("claim_unscoped_to_served_kinds")
        try:
            with mock.patch.object(_claim, "claim_job", wraps=queue.claim_job) as claims:
                assert runner.run_once() is None
            claims.assert_called_once_with(
                runner_id=runner.runner_id, job_id=later, served_kinds=None
            )
            assert queue.claim_job(
                runner_id="negative", job_id=later, served_kinds=None
            ) == queue.ClaimRefused(later, "earlier_request")
            assert (untouched(earlier), untouched(later)) == before
            with pytest.raises(AssertionError, match="served provision starved"):
                assert_finished(runner.run_once(), later)
        finally:
            mutants.deactivate()
        assert_finished(runner.run_once(), later)
    assert untouched(earlier) == before[0]


def test_removing_sql_scope_reproduces_starvation(
    monkeypatch: pytest.MonkeyPatch, unserved_pair: tuple[UUID, UUID]
) -> None:
    _, later = unserved_pair
    predicate = "AND (%(served_kinds)s::text[] IS NULL OR e.kind = ANY(%(served_kinds)s::text[]))"
    assert sql.EARLIER_REQUESTS.count(predicate) == 1
    with monkeypatch.context() as patch:
        patch.setattr(sql, "EARLIER_REQUESTS", sql.EARLIER_REQUESTS.replace(predicate, ""))
        assert queue.claim_job(
            runner_id="sql-fault", job_id=later, served_kinds={"provision"}
        ) == queue.ClaimRefused(later, "earlier_request")
    accepted = queue.claim_job(runner_id="scoped", job_id=later, served_kinds={"provision"})
    assert isinstance(accepted, queue.Claim)
    queue.release_live_locks(claim=accepted)


def test_same_kind_only_sql_fault_breaks_multi_kind_fifo(
    monkeypatch: pytest.MonkeyPatch, served_pair: tuple[UUID, UUID]
) -> None:
    earlier, later = served_pair
    assert "e.kind = ANY(%(served_kinds)s::text[])" in sql.EARLIER_REQUESTS
    with monkeypatch.context() as patch:
        patch.setattr(
            sql,
            "EARLIER_REQUESTS",
            sql.EARLIER_REQUESTS.replace(
                "e.kind = ANY(%(served_kinds)s::text[])",
                "e.kind = (SELECT kind FROM jobs_job WHERE id = %(job)s)",
            ),
        )
        accepted = queue.claim_job(
            runner_id="same-kind-fault", job_id=later, served_kinds={"backup", "provision"}
        )
    assert isinstance(accepted, queue.Claim), accepted
    queue.release_live_locks(claim=accepted)
    assert job(earlier)["status"] == "queued"
