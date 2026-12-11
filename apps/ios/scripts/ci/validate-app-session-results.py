#!/usr/bin/env python3
"""Refuse incomplete or unsuccessful xcresulttool AppSessionModelTests evidence."""

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path

EXPECTED_METHODS = frozenset(
    {
        "testActualCompositionSmoke",
        "testRetainedRowCannotOpenAChannelMissingFromTheCurrentReply",
        "testShellRetainsOnlyDisplayDataAcrossForegroundReadAndRefusesActions",
        "testShellClearsImmediatelyOnTerminalAnswersAndOrganisationSelection",
        "testNewInstallWipesBeforeRestore",
        "testNewInstallWipeFailureStopsRestore",
        "testMarkedInstallResumesAndLoadsWorkspace",
        "testPublicActionsAndForegroundReuse",
        "testCancelledOldMemberAllowsG2",
        "testCancelledOldWorkspaceAllowsG2",
        "testOldSignOutCompletionCannotEndG2",
        "testCurrentLateFailedWipeRearmsNextLaunch",
        "testCancelDuringTheBrowserStepEndsSignedOutAndWritesNothing",
        "testCancelRightAfterTheTapWritesNothing",
        "testCancelWhileARevocationIsAwaitedEndsSignedOut",
        "testCancelAnsweredFalseKeepsTheTicketAndSignsIn",
        "testCancelAnsweredTrueWinsOverAFailureThatReturnsFirst",
        "testCancelledAttemptStillAppliesSessionNotWiped",
        "testNoticeIsClearedWhenANewAttemptStarts",
        "testSignOutReleasesFailedSendsAndTheNextSignInStartsEmpty",
        "testEndedSessionReleasesFailedSends",
        "testOrganisationChangeReleasesFailedSends",
        "testASessionTheSignInServiceEndsReleasesFailedSends",
        "testASendHeldAcrossTheSessionEndNeverWritesIntoTheNextSession",
        "testSigningInReleasesTheStoreItReplacesForGood",
    }
)
SENSITIVITY_METHOD = "testCurrentLateFailedWipeRearmsNextLaunch"
SENSITIVITY_MARKER = "InstallMarkerNotClearedAfterRealFailedWipe"


def method_name(identifier: object) -> str:
    if not isinstance(identifier, str):
        raise ValueError("missing test identifier")
    parts = identifier.removesuffix("()").split("/")
    if len(parts) not in (2, 3) or parts[-2] != "AppSessionModelTests":
        raise ValueError("test evidence is outside AppSessionModelTests")
    if len(parts) == 3 and parts[0] != "KoderaAppTests":
        raise ValueError("test evidence is outside KoderaAppTests")
    return parts[-1]


def validate(
    summary: object,
    tests: object,
    expected: frozenset[str] = EXPECTED_METHODS,
    expect_failure: bool = False,
) -> None:
    if not expected or not expected <= EXPECTED_METHODS:
        raise ValueError("expected methods must be a nonempty subset of the harness")
    if expect_failure and expected != {SENSITIVITY_METHOD}:
        raise ValueError("sensitivity evidence must contain only the failed-wipe test")
    if not isinstance(summary, dict) or not isinstance(tests, dict):
        raise ValueError("result evidence must be JSON objects")
    nodes = tests.get("testNodes")
    if not isinstance(nodes, list) or not nodes:
        raise ValueError("missing or empty testNodes")
    seen: set[str] = set()
    wanted_result = "Failed" if expect_failure else "Passed"

    def visit(node: object) -> None:
        if not isinstance(node, dict) or not isinstance(node.get("nodeType"), str):
            raise ValueError("malformed test node")
        children = node.get("children", [])
        if not isinstance(children, list):
            raise ValueError("malformed test children")
        if node["nodeType"] == "Test Case":
            method = method_name(node.get("nodeIdentifier"))
            if method not in expected or method in seen:
                raise ValueError("unknown or duplicate method: " + method)
            seen.add(method)
            if node.get("result") != wanted_result:
                raise ValueError("unexpected method result: " + method)
        # Failure details may be children of test cases; never mistake them for methods.
        if node["nodeType"] == "Test Case Run" and node.get("result") != wanted_result:
            raise ValueError("unsuccessful test case run")
        for child in children:
            visit(child)

    for node in nodes:
        visit(node)
    if seen != expected:
        raise ValueError("missing methods: " + ", ".join(sorted(expected - seen)))
    count = len(expected)
    totals = {
        "totalTestCount": count,
        "passedTests": 0 if expect_failure else count,
        "failedTests": count if expect_failure else 0,
        "skippedTests": 0,
        "expectedFailures": 0,
    }
    for key, value in totals.items():
        if type(summary.get(key)) is not int or summary[key] != value:
            raise ValueError("mismatched summary total: " + key)
    if summary.get("result") != wanted_result:
        raise ValueError("unexpected summary result")
    failures = summary.get("testFailures")
    if not isinstance(failures, list):
        raise ValueError("missing testFailures")
    if expect_failure:
        if len(failures) != 1 or not isinstance(failures[0], dict):
            raise ValueError("sensitivity requires exactly one marker failure")
        failure = failures[0]
        if (
            failure.get("targetName") != "KoderaAppTests"
            or method_name(failure.get("testIdentifierString")) != SENSITIVITY_METHOD
            or failure.get("failureText")
            not in {SENSITIVITY_MARKER, "failed - " + SENSITIVITY_MARKER}
        ):
            raise ValueError("sensitivity failure is not the failed-wipe marker")
    elif failures:
        raise ValueError("unexpected test failures")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("summary", type=Path)
    parser.add_argument("tests", type=Path)
    args = parser.parse_args()
    try:
        override = os.environ.get("A2_EXPECTED_METHODS")
        expected = (
            EXPECTED_METHODS if override is None else frozenset(override.split(","))
        )
        failure = os.environ.get("A2_EXPECT_FAILURE", "0")
        if failure not in {"0", "1"}:
            raise ValueError("A2_EXPECT_FAILURE must be 0 or 1")
        validate(
            json.loads(args.summary.read_text()),
            json.loads(args.tests.read_text()),
            expected,
            failure == "1",
        )
    except (OSError, ValueError, TypeError, RecursionError) as error:
        parser.exit(1, f"App session result evidence refused: {error}\n")
    print(f"App session result evidence accepted: {len(expected)} methods")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
