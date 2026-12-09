"""Refusal proofs for the hosted Community runtime qualification controller."""

import base64
import copy
import io
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch

import accept_coldstart as acceptance


class QualificationBoundaryTests(unittest.TestCase):
    def test_process_rss_requires_pid_filter_column_and_refuses_bad_inventory(self):
        self.assertEqual(acceptance.process_rss_kib("PID RSS\n 42 512\n 43 1024\n"), 1536)
        self.assertEqual(acceptance.process_rss_kib("PID RSS\n 42 0\n"), 0)
        for output in ("", "RSS\n512\n", "PID RSS\n", "PID RSS\n0 12\n",
                       "PID RSS\n42 12\n42 12\n", "PID RSS\n42 -1\n",
                       "PID RSS\n42 12 secret\n", "PID RSS\n42 NaN\n"):
            with self.subTest(output=output), self.assertRaises(acceptance.Refused):
                acceptance.process_rss_kib(output)

    def test_build_diagnostics_publish_only_bounded_locations_and_codes(self):
        output = (
            "#15 4.1 src/example.test.ts(19,2): error TS2307: private diagnostic value\n"
            "npm error code ELIFECYCLE\nprivate configuration must remain private\n"
        )
        self.assertEqual(acceptance.build_diagnostics(output),
                         ["npm ELIFECYCLE", "src/example.test.ts:19:2 TS2307"])
        self.assertEqual(acceptance.build_diagnostics("secret-only"), [])
        many = "\n".join(f"src/file{i}.ts(1,1): error TS2307: hidden" for i in range(100))
        self.assertEqual(len(acceptance.build_diagnostics(many)), 32)

    def test_only_exact_hosted_linux_context_is_admitted(self):
        environment = {"GITHUB_ACTIONS": "true", "GITHUB_REPOSITORY": "kodera-hq/kodera",
                       "RUNNER_OS": "Linux", "GITHUB_RUN_ID": "123",
                       "RUNNER_ENVIRONMENT": "github-hosted"}
        self.assertTrue(acceptance.hosted(environment))
        for key in environment:
            with self.subTest(key=key):
                changed = dict(environment)
                changed[key] = "invalid"
                self.assertFalse(acceptance.hosted(changed))

    def test_every_probe_and_closed_boundary_must_match(self):
        observed = {path: next(iter(codes)) for path, codes in acceptance.PROBES.items()}
        acceptance.validate_probes(observed)
        for path in observed:
            for status in (False, 302, 500):
                with self.subTest(path=path, status=status), self.assertRaises(acceptance.Refused):
                    acceptance.validate_probes({**observed, path: status})
        with self.assertRaises(acceptance.Refused):
            acceptance.validate_probes({})
        with self.assertRaises(acceptance.Refused):
            acceptance.validate_probes({**observed, "/unreviewed": 200})

    def config(self):
        return {"name": "owned-test", "services": {
            "caddy": {"ports": ["443:443"], "volumes": [{"type": "bind",
                "source": str(acceptance.ROOT / "deploy/community/Caddyfile"),
                "target": "/etc/caddy/Caddyfile", "read_only": True}]},
            "livekit": {"ports": ["7881:7881"], "volumes": [{"type": "bind",
                "source": str(acceptance.ROOT / "deploy/community/turn-certs"),
                "target": "/etc/livekit-turn", "read_only": True}]},
            "server": {"volumes": []}},
            "volumes": {"database": {"name": "owned-test_database"}},
            "networks": {"default": {"name": "owned-test_default"}}}

    def test_html_fallback_cannot_impersonate_health_or_matrix(self):
        acceptance.validate_payload("/health/live", b'{"status":"alive"}')
        acceptance.validate_payload("/health/ready", b'{"status":"ready","database":"reachable"}')
        acceptance.validate_payload("/_matrix/client/versions", b'{"versions":["v1.16"]}')
        self.assertEqual(acceptance.validate_payload("/", b'<title>Kodera</title><script src="/assets/index-abc.js"></script>'), "/assets/index-abc.js")
        for path, body in (("/health/live", b'<html>fallback</html>'),
                           ("/health/ready", b'{"status":"ready"}'),
                           ("/_matrix/client/versions", b'{"versions":[]}'),
                           ("/", b'<title>Kodera</title>'),
                           ("/", b'<title>Kodera</title><script src="https://outside.invalid/a.js"></script>')):
            with self.subTest(path=path), self.assertRaises(acceptance.Refused):
                acceptance.validate_payload(path, body)

    def test_test_ingress_is_loopback_and_cannot_add_external_mounts(self):
        with tempfile.TemporaryDirectory() as directory:
            config = acceptance.isolate(self.config(), Path(directory), "owned-test")
            self.assertEqual(config["services"]["caddy"]["ports"][0]["host_ip"], "127.0.0.1")
            self.assertIn("tls internal", (Path(directory) / "Caddyfile").read_text())
            self.assertEqual(config["volumes"], {"database": {"name": "owned-test_database"}})
            cases = []
            for key, value in (("privileged", True), ("network_mode", "host"),
                               ("pid", "host"), ("ipc", "host")):
                changed = self.config()
                changed["services"]["server"][key] = value
                cases.append(changed)
            changed = self.config()
            changed["volumes"]["database"]["external"] = True
            cases.append(changed)
            changed = self.config()
            changed["volumes"]["database"]["name"] = "unowned-database"
            cases.append(changed)
            changed = self.config()
            changed["networks"]["default"] = {"external": True, "name": "unowned-network"}
            cases.append(changed)
            changed = self.config()
            changed["networks"]["default"]["name"] = "unowned-network"
            cases.append(changed)
            changed = self.config()
            changed["services"]["server"]["ports"] = ["8000:8000"]
            cases.append(changed)
            changed = self.config()
            changed["name"] = "another-project"
            cases.append(changed)
            changed = self.config()
            changed["services"]["caddy"]["volumes"][0]["source"] = "/var/run/docker.sock"
            cases.append(changed)
            for case in cases:
                with self.subTest(case=case), self.assertRaises(acceptance.Refused):
                    acceptance.isolate(copy.deepcopy(case), Path(directory), "owned-test")

    def test_http_qualification_never_mounts_operator_turn_certificates(self):
        with tempfile.TemporaryDirectory() as directory:
            config = acceptance.isolate(self.config(), Path(directory), "owned-test")
            self.assertEqual(config["services"]["livekit"]["environment"]["LIVEKIT_TURN_ENABLED"], "false")
            self.assertEqual(config["services"]["livekit"]["volumes"], [])
            for field, value in (("read_only", False), ("source", "/unowned/certs"), ("type", "volume")):
                changed = self.config()
                changed["services"]["livekit"]["volumes"][0][field] = value
                with self.subTest(field=field), self.assertRaises(acceptance.Refused):
                    acceptance.isolate(changed, Path(directory), "owned-test")

    def test_overall_deadline_refuses_new_work_and_keeps_cleanup_available(self):
        controller = acceptance.Qualification()
        controller.deadline = 0
        with patch.object(acceptance.subprocess, "Popen") as launch:
            with self.assertRaisesRegex(acceptance.Refused, "overall execution"):
                controller.run("expired-build", [sys.executable, "-c", "pass"])
            launch.assert_not_called()
        with redirect_stdout(io.StringIO()):
            controller.run("bounded-cleanup", [sys.executable, "-c", "pass"], guard=False)

    def test_host_docker_and_proxy_selection_is_never_forwarded(self):
        with patch.dict(acceptance.os.environ, {"DOCKER_HOST": "tcp://outside.invalid:2375",
                                               "DOCKER_CONTEXT": "remote", "HTTPS_PROXY": "private-value"}):
            controller = acceptance.Qualification()
        self.assertEqual(controller.environment["DOCKER_HOST"], "unix:///var/run/docker.sock")
        self.assertEqual(controller.environment["DOCKER_CONTEXT"], "default")
        self.assertNotIn("HTTPS_PROXY", controller.environment)

    def test_disk_guard_refuses_before_the_mandatory_floor(self):
        controller = acceptance.Qualification()
        fake = type("Disk", (), {"free": acceptance.STOP_FREE - 1})()
        with patch.object(acceptance.shutil, "disk_usage", return_value=fake):
            with self.assertRaisesRegex(acceptance.Refused, "disk stop"):
                controller.reserve()
        self.assertGreater(acceptance.STOP_FREE, acceptance.MINIMUM_FREE)

    def test_failed_and_timed_out_subprocesses_cannot_report_success(self):
        controller = acceptance.Qualification()
        with redirect_stdout(io.StringIO()), self.assertRaisesRegex(acceptance.Refused, "phase failed"):
            controller.run("test-failure", [sys.executable, "-c", "raise SystemExit(7)"], guard=False)
        with redirect_stdout(io.StringIO()), self.assertRaisesRegex(acceptance.Refused, "timeout"):
            controller.run("test-timeout", [sys.executable, "-c", "import time; time.sleep(10)"],
                           timeout=.05, guard=False)

    def test_private_configuration_is_deleted_even_when_project_cleanup_fails(self):
        controller = acceptance.Qualification()
        controller.scratch = Path(tempfile.mkdtemp())
        scratch = controller.scratch
        (scratch / "runtime.conf").write_text("synthetic-only")
        controller.owned = True
        controller.compose = ["docker", "compose"]
        with patch.object(controller, "run", side_effect=acceptance.Refused("cleanup failed")):
            with self.assertRaises(acceptance.Refused):
                controller.cleanup()
        self.assertFalse(scratch.exists())

    def test_placeholder_secret_generation_matches_consumer_key_encodings(self):
        env_lines = (acceptance.ROOT / "deploy/community/.env.example").read_text(encoding="utf-8").splitlines()
        placeholders = {
            line.split("=", 1)[0]: line.split("=", 1)[1]
            for line in env_lines
            if "=" in line and not line.startswith("#")
        }
        self.assertIn("BASE64_32", placeholders["KODERA_DISCOVERY_HMAC_KEY"])
        self.assertNotIn("BASE64URL", placeholders["KODERA_DISCOVERY_HMAC_KEY"])
        discovery_key = acceptance.generate_placeholder_secret(placeholders["KODERA_DISCOVERY_HMAC_KEY"])
        decoded = base64.b64decode(discovery_key, validate=True)
        self.assertEqual(len(discovery_key), 44)
        self.assertEqual(len(decoded), 32)
        self.assertEqual(base64.b64encode(decoded).decode("ascii"), discovery_key)

        seal_key = acceptance.generate_placeholder_secret(placeholders["KODERA_CONTACT_SEAL_KEY"])
        self.assertEqual(len(seal_key), 44)
        self.assertEqual(len(base64.urlsafe_b64decode(seal_key)), 32)

        cursor_key = acceptance.generate_placeholder_secret(placeholders["KODERA_MEMBERSHIP_CURSOR_KEY"])
        self.assertEqual(len(cursor_key), 64)
        self.assertEqual(len(bytes.fromhex(cursor_key)), 32)


if __name__ == "__main__":
    unittest.main()
