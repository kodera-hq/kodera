"""Regression tests for bounded dispatcher retries, Enterprise settlement visibility, and storage RPC logging."""

from __future__ import annotations

import http.client
import io
import logging
from types import SimpleNamespace
from unittest.mock import MagicMock, patch
from uuid import uuid4

import pytest


def test_reminder_dispatcher_caps_retries_and_transitions_to_obsolete():
    from apps.notifications import reminder_dispatcher as rd

    job = rd.ClaimedReminderJob(
        id=uuid4(),
        organisation_id=uuid4(),
        membership_id=uuid4(),
        channel_id=uuid4(),
        room_id="!room:example.org",
        lease_id=uuid4(),
        origin_state="scheduled",
        retry_attempts=rd.MAX_RETRY_ATTEMPTS - 1,
    )
    mock_qs = MagicMock()
    mock_qs.update.return_value = 1

    with (
        patch.object(rd.transaction, "atomic"),
        patch.object(rd.PersonalReminder.objects, "filter", return_value=mock_qs),
    ):
        outcome = rd._release_reminder_lease(job)

    assert outcome == "obsoleted"
    update_kwargs = mock_qs.update.call_args.kwargs
    assert update_kwargs["state"] == rd.PersonalReminder.State.OBSOLETE
    assert update_kwargs["retry_after"] is None
    assert update_kwargs["retry_attempts"] == rd.MAX_RETRY_ATTEMPTS


def test_reminder_dispatcher_reschedules_before_retry_cap():
    from apps.notifications import reminder_dispatcher as rd

    job = rd.ClaimedReminderJob(
        id=uuid4(),
        organisation_id=uuid4(),
        membership_id=uuid4(),
        channel_id=uuid4(),
        room_id="!room:example.org",
        lease_id=uuid4(),
        origin_state="scheduled",
        retry_attempts=0,
    )
    mock_qs = MagicMock()
    mock_qs.update.return_value = 1

    with (
        patch.object(rd.transaction, "atomic"),
        patch.object(rd.PersonalReminder.objects, "filter", return_value=mock_qs),
    ):
        outcome = rd._release_reminder_lease(job)

    assert outcome == "retryable"
    update_kwargs = mock_qs.update.call_args.kwargs
    assert update_kwargs["state"] == "scheduled"
    assert update_kwargs["retry_after"] is not None
    assert update_kwargs["retry_attempts"] == 1


def test_scheduled_dispatcher_caps_retries_and_transitions_to_refused_policy():
    from apps.workspaces import scheduled_dispatcher as sd

    job = sd.ClaimedScheduledJob(
        id=uuid4(),
        organisation_id=uuid4(),
        workspace_id=uuid4(),
        channel_id=uuid4(),
        room_id="!room:example.org",
        author_id=uuid4(),
        body="hello",
        mentions=(),
        thread_root_event_id="",
        matrix_txn_id="txn-1",
        lease_id=uuid4(),
        retry_attempts=sd.MAX_RETRY_ATTEMPTS - 1,
    )
    mock_qs = MagicMock()
    mock_qs.update.return_value = 1

    with (
        patch.object(sd.transaction, "atomic"),
        patch.object(sd.ScheduledMessage.objects, "filter", return_value=mock_qs),
    ):
        outcome = sd._release_scheduled_lease(job, reason="matrix_http_503")

    assert outcome == "refused_policy"
    update_kwargs = mock_qs.update.call_args.kwargs
    assert update_kwargs["state"] == sd.ScheduledMessage.State.REFUSED_POLICY
    assert update_kwargs["retry_after"] is None
    assert update_kwargs["retry_attempts"] == sd.MAX_RETRY_ATTEMPTS
    assert update_kwargs["failure_reason"] == "max_retries_exceeded:matrix_http_503"


def test_infra_retries_do_not_exhaust_poison_pill_retry_cap():
    from apps.notifications import reminder_dispatcher as rd
    from apps.workspaces import scheduled_dispatcher as sd

    rem_job = rd.ClaimedReminderJob(
        id=uuid4(),
        organisation_id=uuid4(),
        membership_id=uuid4(),
        channel_id=uuid4(),
        room_id="!room:example.org",
        lease_id=uuid4(),
        origin_state="pending",
        retry_attempts=0,
    )
    mock_rem_qs = MagicMock()
    mock_rem_qs.update.return_value = 1
    with (
        patch.object(rd.transaction, "atomic"),
        patch.object(rd.PersonalReminder.objects, "filter", return_value=mock_rem_qs),
    ):
        outcome_first = rd._release_reminder_lease(
            rem_job, count_toward_cap=False, reason="matrix_http_500"
        )
    assert outcome_first == "retryable"
    assert mock_rem_qs.update.call_args.kwargs["retry_attempts"] == 1

    # Even after repeated infra retries, attempts plateau at INFRA_BACKOFF_CAP_ATTEMPTS (900s) and never dead-letter.
    rem_job_high = rd.ClaimedReminderJob(
        id=rem_job.id,
        organisation_id=rem_job.organisation_id,
        membership_id=rem_job.membership_id,
        channel_id=rem_job.channel_id,
        room_id=rem_job.room_id,
        lease_id=rem_job.lease_id,
        origin_state="pending",
        retry_attempts=rd.INFRA_BACKOFF_CAP_ATTEMPTS,
    )
    with (
        patch.object(rd.transaction, "atomic"),
        patch.object(rd.PersonalReminder.objects, "filter", return_value=mock_rem_qs),
    ):
        outcome = rd._release_reminder_lease(
            rem_job_high, count_toward_cap=False, reason="matrix_http_500"
        )
    assert outcome == "retryable"
    assert mock_rem_qs.update.call_args.kwargs["state"] == "pending"
    assert mock_rem_qs.update.call_args.kwargs["retry_attempts"] == rd.INFRA_BACKOFF_CAP_ATTEMPTS

    sched_job = sd.ClaimedScheduledJob(
        id=uuid4(),
        organisation_id=uuid4(),
        workspace_id=uuid4(),
        channel_id=uuid4(),
        room_id="!room:example.org",
        author_id=uuid4(),
        body="hello",
        mentions=(),
        thread_root_event_id="",
        matrix_txn_id="txn-outage",
        lease_id=uuid4(),
        retry_attempts=0,
    )
    mock_sched_qs = MagicMock()
    mock_sched_qs.update.return_value = 1
    with (
        patch.object(sd.transaction, "atomic"),
        patch.object(sd.ScheduledMessage.objects, "filter", return_value=mock_sched_qs),
    ):
        outcome_s1 = sd._release_scheduled_lease(
            sched_job, reason="matrix_http_503", count_toward_cap=False
        )
    assert outcome_s1 == "retryable"
    assert mock_sched_qs.update.call_args.kwargs["retry_attempts"] == 1

    sched_job_high = sd.ClaimedScheduledJob(
        id=sched_job.id,
        organisation_id=sched_job.organisation_id,
        workspace_id=sched_job.workspace_id,
        channel_id=sched_job.channel_id,
        room_id=sched_job.room_id,
        author_id=sched_job.author_id,
        body=sched_job.body,
        mentions=sched_job.mentions,
        thread_root_event_id=sched_job.thread_root_event_id,
        matrix_txn_id=sched_job.matrix_txn_id,
        lease_id=sched_job.lease_id,
        retry_attempts=sd.INFRA_BACKOFF_CAP_ATTEMPTS,
    )
    with (
        patch.object(sd.transaction, "atomic"),
        patch.object(sd.ScheduledMessage.objects, "filter", return_value=mock_sched_qs),
    ):
        outcome_s = sd._release_scheduled_lease(
            sched_job_high, reason="matrix_http_503", count_toward_cap=False
        )
    assert outcome_s == "retryable"
    assert mock_sched_qs.update.call_args.kwargs["state"] == sd.ScheduledMessage.State.PENDING
    assert mock_sched_qs.update.call_args.kwargs["retry_attempts"] == sd.INFRA_BACKOFF_CAP_ATTEMPTS


def test_claim_dead_letters_expired_leases_at_retry_cap():
    from apps.notifications import reminder_dispatcher as rd
    from apps.workspaces import scheduled_dispatcher as sd

    rem_row = SimpleNamespace(
        pk=uuid4(),
        id=uuid4(),
        organisation_id=uuid4(),
        membership_id=uuid4(),
        channel_id=uuid4(),
        room_id="!r:example.org",
        state=rd.PersonalReminder.State.IN_FLIGHT,
        retry_attempts=rd.MAX_RETRY_ATTEMPTS - 1,
    )
    rem_qs = MagicMock()
    rem_qs.filter.return_value = rem_qs
    rem_qs.exclude.return_value = rem_qs
    rem_qs.order_by.return_value = rem_qs
    rem_qs.first.return_value = rem_row
    update_qs = MagicMock()
    with (
        patch.object(rd.transaction, "atomic"),
        patch.object(rd.PersonalReminder.objects, "select_for_update", return_value=rem_qs),
        patch.object(rd.PersonalReminder.objects, "filter", return_value=update_qs),
        patch.object(rd, "_evaluate_reminder_authority", return_value=("ok", "", uuid4())),
    ):
        status, claimed = rd._claim_next_reminder(
            organisation_id=None, exclude_ids=set(), directory_available=True
        )
    assert status == "obsoleted"
    assert claimed is None
    assert update_qs.update.call_args.kwargs["state"] == rd.PersonalReminder.State.OBSOLETE
    assert update_qs.update.call_args.kwargs["retry_attempts"] == rd.MAX_RETRY_ATTEMPTS

    sched_row = SimpleNamespace(
        pk=uuid4(),
        id=uuid4(),
        organisation_id=uuid4(),
        workspace_id=uuid4(),
        channel_id=uuid4(),
        room_id="!r:example.org",
        author_id=uuid4(),
        body="crash",
        mentions_json=[],
        thread_root_event_id="",
        matrix_txn_id="txn-crash",
        matrix_event_id="",
        state=sd.ScheduledMessage.State.IN_FLIGHT,
        retry_attempts=sd.MAX_RETRY_ATTEMPTS - 1,
    )
    sched_qs = MagicMock()
    sched_qs.filter.return_value = sched_qs
    sched_qs.exclude.return_value = sched_qs
    sched_qs.order_by.return_value = sched_qs
    sched_qs.first.return_value = sched_row
    sched_update_qs = MagicMock()
    with (
        patch.object(sd.transaction, "atomic"),
        patch.object(sd.ScheduledMessage.objects, "select_for_update", return_value=sched_qs),
        patch.object(sd.ScheduledMessage.objects, "filter", return_value=sched_update_qs),
        patch.object(sd, "_evaluate_delivery_authority", return_value=("ok", "", uuid4())),
    ):
        status_s, claimed_s = sd._claim_next(organisation_id=None, exclude_ids=set())
    assert status_s == "refused_policy"
    assert claimed_s is None
    assert (
        sched_update_qs.update.call_args.kwargs["state"] == sd.ScheduledMessage.State.REFUSED_POLICY
    )
    assert (
        sched_update_qs.update.call_args.kwargs["failure_reason"]
        == "max_retries_exceeded:lease_expired"
    )


def test_json_log_formatter_emits_exception_class_without_percent_placeholder(caplog):
    from apps.billing import sovereign_settlement as ss
    from core.logs import JsonLine

    formatter = JsonLine()
    with (
        patch.object(ss, "active_edition", return_value=ss.ENTERPRISE_EDITION),
        patch.object(ss, "_ensure_ee_importable"),
        patch.object(ss.importlib, "import_module", side_effect=ImportError("missing ee.billing")),
        caplog.at_level(logging.ERROR, logger=ss.__name__),
    ):
        with pytest.raises(ImportError):
            ss._load_ee_warm_pool()

    rendered = [formatter.format(r) for r in caplog.records if r.name == ss.__name__]
    assert any("ee_warm_pool_import_failed error=ImportError" in line for line in rendered)
    assert all("%s" not in line for line in rendered)


def test_sovereign_settlement_surfaces_enterprise_warm_pool_import_error(caplog):
    from apps.billing import sovereign_settlement as ss

    with (
        patch.object(ss, "active_edition", return_value=ss.ENTERPRISE_EDITION),
        patch.object(ss, "_ensure_ee_importable"),
        patch.object(ss.importlib, "import_module", side_effect=ImportError("missing ee.billing")),
        caplog.at_level(logging.ERROR, logger=ss.__name__),
    ):
        with pytest.raises(ImportError):
            ss._load_ee_warm_pool()

    assert any("ee_warm_pool_import_failed error=ImportError" in r.message for r in caplog.records)


def test_storage_worker_logs_exception_class_without_secret_values(caplog):
    from apps.media import storage_worker as sw

    handler = sw._Handler.__new__(sw._Handler)
    handler.path = "/rpc"
    headers = http.client.HTTPMessage()
    headers["Content-Type"] = "application/json"
    headers["Content-Length"] = "2"
    handler.headers = headers
    handler.rfile = io.BytesIO(b"{}")
    handler.wfile = io.BytesIO()
    handler.request_version = "HTTP/1.1"
    handler.requestline = "POST /rpc HTTP/1.1"
    handler.client_address = ("local", 0)
    handler.server = SimpleNamespace(
        worker=SimpleNamespace(execute=MagicMock(side_effect=ValueError("secret-token-xyz")))
    )
    handler.send_response = MagicMock()
    handler.send_header = MagicMock()
    handler.end_headers = MagicMock()

    with caplog.at_level(logging.WARNING, logger=sw.__name__):
        handler.do_POST()

    assert handler.send_response.call_args.args == (503,)
    assert any("storage_worker_rpc_failed error=ValueError" in r.message for r in caplog.records)
    assert all("secret-token-xyz" not in r.message for r in caplog.records)
