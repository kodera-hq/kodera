"""Bound diagnostic scans and adversarial PII detector work without database access."""

import json
from time import perf_counter
from unittest.mock import patch

import pytest

from apps.support import bug_reports, triage


@pytest.mark.parametrize(("field", "limit"), [("build_id", 64), ("error_code", 80)])
@pytest.mark.parametrize("case", ["empty", "over-limit", "adversarial"])
def test_diagnostic_bounds_precede_sensitive_field_scans(field, limit, case):
    size = {"empty": 0, "over-limit": limit + 1, "adversarial": 16_384}[case]
    value = "x" * size
    body = {
        "build_id": "web-0.52.0",
        "component": "calls",
        "error_code": "LIVEKIT_ICE_TIMEOUT",
        "device_class": "web-desktop",
        "consent": False,
        field: value,
    }
    with patch.object(
        bug_reports,
        "find_forbidden_diagnostic_field_reasons",
        wraps=bug_reports.find_forbidden_diagnostic_field_reasons,
    ) as scanner:
        with pytest.raises(bug_reports.BugReportValidationError) as failure:
            bug_reports.parse_bug_report_request(json.dumps(body).encode(), "application/json")
    assert failure.value.errors == [(f"/{field}", "invalid_pattern")]
    assert all(call.args[0] != value for call in scanner.call_args_list)


@pytest.mark.parametrize(
    "field,value",
    [
        ("build_id", "web-user@example.org"),
        ("error_code", "ERR_12025550142"),
        ("build_id", "x" * 64),
        ("error_code", "X" * 80),
    ],
)
def test_bounded_diagnostic_fields_preserve_exact_reasons(field, value):
    body = {
        "build_id": "web-0.52.0",
        "component": "calls",
        "error_code": "LIVEKIT_ICE_TIMEOUT",
        "device_class": "web-desktop",
        "consent": False,
        field: value,
    }
    build = field == "build_id"
    pattern = bug_reports.BUILD_ID_RE if build else bug_reports.ERROR_CODE_RE
    reasons = bug_reports.find_forbidden_diagnostic_field_reasons(
        value,
        **(
            {"allow_semver_digits": pattern.fullmatch(value) is not None}
            if build
            else {"forbid_long_digit_runs": True}
        ),
    )
    expected = [(f"/{field}", reason) for reason in reasons]
    if pattern.fullmatch(value) is None:
        expected.append((f"/{field}", "invalid_pattern"))
    if expected:
        with pytest.raises(bug_reports.BugReportValidationError) as failure:
            bug_reports.parse_bug_report_request(json.dumps(body).encode(), "application/json")
        assert failure.value.errors == expected
    else:
        bug_reports.parse_bug_report_request(json.dumps(body).encode(), "application/json")


@pytest.mark.parametrize(
    "pattern,text",
    [
        (triage._EMAIL_RE, "a." * 8192),
        (triage._EMAIL_RE, "a" * 16384),
        (triage._EMAIL_RE, "a@" + "a" * 16382),
        (triage._PHONE_RE, "1" + " " * 16382 + "x"),
        (triage._PHONE_RE, "1" * 16384),
        (triage._PHONE_RE, "1 x." * 4096),
    ],
)
def test_pii_detectors_have_linear_adversarial_cost(pattern, text):
    assert len(text) == 16_384
    assert pattern.search(text) is None
    # Use the fastest of repeated samples to exclude scheduling pauses, with a strict 5 ms ceiling.
    samples = []
    for _ in range(5):
        started = perf_counter()
        pattern.sub("[REDACTED]", text)
        samples.append(perf_counter() - started)
    assert min(samples) < 0.005


@pytest.mark.parametrize(
    "text",
    [
        "alice.smith+support@example.org",
        ".alice@example.org",
        "a@sub.example.org",
        "+33 (0)1 23 45 67 89",
        "202-555-0142",
    ],
)
def test_linear_detectors_still_redact_identifiers(text):
    assert "[REDACTED_" in triage.redact_pii(text)
