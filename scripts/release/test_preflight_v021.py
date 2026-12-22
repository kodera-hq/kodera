#!/usr/bin/env python3
"""Unit tests for scripts/release/preflight_v021.py."""

from __future__ import annotations

import importlib.util
from pathlib import Path
import tempfile
import unittest

_SPEC = importlib.util.spec_from_file_location(
    "preflight_v021",
    Path(__file__).resolve().with_name("preflight_v021.py"),
)
preflight = importlib.util.module_from_spec(_SPEC)
assert _SPEC and _SPEC.loader
_SPEC.loader.exec_module(preflight)


class PreflightV021Tests(unittest.TestCase):
    def test_refuses_reusing_existing_tag_empty_tags_or_non_monotonic_tag(self):
        ok_empty, _ = preflight.validate_tag_monotonicity("v0.2.1", [])
        self.assertFalse(ok_empty)

        ok, msg = preflight.validate_tag_monotonicity("v0.2.0", ["v0.1.1", "v0.2.0"])
        self.assertFalse(ok)
        self.assertIn("already exists", msg)

        ok2, msg2 = preflight.validate_tag_monotonicity("v0.1.9", ["v0.1.1", "v0.2.0"])
        self.assertFalse(ok2)
        self.assertIn("strictly greater", msg2)

        ok3, _ = preflight.validate_tag_monotonicity("v0.2.1", ["v0.1.1", "v0.2.0"])
        self.assertTrue(ok3)

    def test_rejects_malformed_semver_tag(self):
        with self.assertRaises(ValueError):
            preflight.parse_semver_tag("0.2.1")
        with self.assertRaises(ValueError):
            preflight.parse_semver_tag("v0.2.1-rc1")

    def test_android_version_code_monotonicity(self):
        self.assertFalse(preflight.validate_android_version_code(1000, 1000)[0])
        self.assertFalse(preflight.validate_android_version_code(1001, 0)[0])
        self.assertTrue(preflight.validate_android_version_code(1001, 1000)[0])

    def test_repo_release_workflows_pass_parsed_yaml_contract(self):
        self.assertEqual(preflight.check_release_workflow_contracts(), [])

    def test_refuses_branch_trigger_in_release_workflow(self):
        with tempfile.TemporaryDirectory() as tmp:
            wf = Path(tmp) / ".github" / "workflows"
            wf.mkdir(parents=True)
            (wf / "release-binaries.yml").write_text(
                "on:\n  push:\n    branches: [main]\njobs:\n  build:\n    environment: release\n",
                encoding="utf-8",
            )
            (wf / "publish-mobile-stores.yml").write_text(
                "on:\n  push:\n    branches: [main]\njobs:\n  pub:\n    environment: release-staging\n",
                encoding="utf-8",
            )
            issues = preflight.check_release_workflow_contracts(Path(tmp))
            self.assertEqual(len(issues), 3)


if __name__ == "__main__":
    unittest.main()
