"""Behavioral acceptance and refusal fixtures for the shared xcresult validator."""

import copy
import importlib.util
import json
import os
import re
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location(
    "result_validator", HERE / "validate-app-session-results.py"
)
validator = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(validator)


def evidence(methods=validator.EXPECTED_METHODS, failed=False):
    summary = {
        "result": "Failed" if failed else "Passed",
        "totalTestCount": len(methods),
        "passedTests": 0 if failed else len(methods),
        "failedTests": len(methods) if failed else 0,
        "skippedTests": 0,
        "expectedFailures": 0,
        "testFailures": [],
    }
    nodes = [
        {
            "nodeType": "Test Case",
            "name": method + "()",
            "nodeIdentifier": "AppSessionModelTests/" + method + "()",
            "result": summary["result"],
        }
        for method in sorted(methods)
    ]
    tests = {
        "testNodes": [
            {
                "nodeType": "Test Plan",
                "name": "KoderaAppTests",
                "children": [
                    {
                        "nodeType": "Test Suite",
                        "name": "AppSessionModelTests",
                        "children": nodes,
                    }
                ],
            }
        ]
    }
    return summary, tests, nodes


class AppSessionResultsTests(unittest.TestCase):
    def test_complete_harness_and_scoped_smoke_pass(self):
        summary, tests, _ = evidence()
        validator.validate(summary, tests)
        methods = frozenset({"testActualCompositionSmoke"})
        summary, tests, _ = evidence(methods)
        validator.validate(summary, tests, methods)

    def test_expected_methods_match_actual_swift_class(self):
        source = (HERE.parents[1] / "AppTests/AppSessionModelTests.swift").read_text()
        body = source.split("final class AppSessionModelTests:", 1)[1].split(
            "final class ProximityCompositionTests:", 1
        )[0]
        self.assertEqual(
            set(re.findall(r"func (test\w+)\(", body)), validator.EXPECTED_METHODS
        )

    def test_refuses_missing_duplicate_unknown_skipped_and_failed_methods(self):
        for mutation in (
            "zero",
            "missing",
            "duplicate",
            "unknown",
            "skipped",
            "failed",
            "no-result",
            "other-class",
        ):
            with self.subTest(mutation=mutation):
                summary, tests, nodes = evidence()
                if mutation == "zero":
                    nodes.clear()
                elif mutation == "missing":
                    nodes.pop()
                elif mutation == "duplicate":
                    nodes.append(copy.deepcopy(nodes[0]))
                elif mutation == "unknown":
                    nodes[0]["nodeIdentifier"] = "AppSessionModelTests/testUnknown()"
                elif mutation == "other-class":
                    nodes[0]["nodeIdentifier"] = "OtherTests/" + nodes[0]["name"]
                elif mutation == "no-result":
                    nodes[0].pop("result")
                else:
                    nodes[0]["result"] = mutation.title()
                with self.assertRaises(ValueError):
                    validator.validate(summary, tests)

    def test_refuses_malformed_tree_and_summary(self):
        for tests in (
            None,
            [],
            {},
            {"testNodes": []},
            {"testNodes": [None]},
            {"testNodes": [{"nodeType": "Test Suite", "children": {}}]},
        ):
            with self.subTest(tests=tests), self.assertRaises(ValueError):
                validator.validate(evidence()[0], tests)
        for key in (
            "totalTestCount",
            "passedTests",
            "failedTests",
            "skippedTests",
            "expectedFailures",
            "result",
            "testFailures",
        ):
            for value in (None, True, 99, "Passed" if key != "result" else "Failed"):
                with self.subTest(key=key, value=value):
                    summary, tests, _ = evidence()
                    summary[key] = value
                    with self.assertRaises(ValueError):
                        validator.validate(summary, tests)
        summary, tests, _ = evidence()
        summary["testFailures"] = [{"failureText": "compiler failure"}]
        with self.assertRaises(ValueError):
            validator.validate(summary, tests)

    def test_only_named_failed_wipe_marker_qualifies_sensitivity(self):
        methods = frozenset({validator.SENSITIVITY_METHOD})
        summary, tests, _ = evidence(methods, failed=True)
        marker = {
            "targetName": "KoderaAppTests",
            "testIdentifierString": "AppSessionModelTests/"
            + validator.SENSITIVITY_METHOD
            + "()",
            "failureText": validator.SENSITIVITY_MARKER,
        }
        summary["testFailures"] = [marker]
        validator.validate(summary, tests, methods, True)
        prefixed = copy.deepcopy(summary)
        prefixed["testFailures"][0]["failureText"] = (
            "failed - " + validator.SENSITIVITY_MARKER
        )
        validator.validate(prefixed, tests, methods, True)
        for key, value in (
            ("failureText", "timeout"),
            ("targetName", "OtherTests"),
            (
                "testIdentifierString",
                "AppSessionModelTests/testActualCompositionSmoke()",
            ),
        ):
            refused = copy.deepcopy(summary)
            refused["testFailures"][0][key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                validator.validate(refused, tests, methods, True)
        with self.assertRaises(ValueError):
            validator.validate(summary, tests, validator.EXPECTED_METHODS, True)

    def test_cli_refuses_malformed_json_and_missing_files(self):
        with tempfile.TemporaryDirectory() as folder:
            summary = Path(folder) / "summary.json"
            tests = Path(folder) / "tests.json"
            good_summary, good_tests, _ = evidence()
            tests.write_text(json.dumps(good_tests))
            env = {
                key: value
                for key, value in os.environ.items()
                if not key.startswith("A2_")
            }

            def run():
                return subprocess.run(
                    [
                        sys.executable,
                        str(HERE / "validate-app-session-results.py"),
                        str(summary),
                        str(tests),
                    ],
                    env=env,
                    capture_output=True,
                ).returncode

            self.assertNotEqual(run(), 0)
            summary.write_text("{")
            self.assertNotEqual(run(), 0)
            summary.write_text(json.dumps(good_summary))
            self.assertEqual(run(), 0)
            env["A2_EXPECTED_METHODS"] = ""
            self.assertNotEqual(run(), 0)


if __name__ == "__main__":
    unittest.main()
