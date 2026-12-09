"""Opt-in relay routing, certificate refusal and pre-maintenance upgrade contracts."""

import fnmatch
import re
import shutil
import ssl
import subprocess
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock
from urllib.parse import urlsplit

import kodera_ctl as ctl

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
GATE = ctl.deploy_gate()
TURN = {
    "LIVEKIT_TURN_ENABLED": "true",
    "LIVEKIT_TURN_DOMAIN": "relay.example.org",
    "LIVEKIT_TURN_BIND_IP": "192.0.2.11",
    "KODERA_HTTPS_BIND_IP": "192.0.2.10",
}


class CommunityTurnTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="community-turn-")
        self.addCleanup(self.tmp.cleanup)
        self.stack = Path(self.tmp.name).resolve() / "stack"
        self.stack.mkdir()
        self.override = (HERE / "docker-compose.turn.yml").read_text()
        (self.stack / "docker-compose.turn.yml").write_text(self.override)
        self.directory = self.stack / "turn-certs"

    def env_text(self, overrides):
        text = ctl._make_valid_test_env_text(db_canary_marker="synthetic", topology=overrides["KODERA_TOPOLOGY"])
        lines = []
        for line in text.splitlines():
            key, separator, value = line.partition("=")
            lines.append(key + "=" + overrides.get(key, value) if separator else line)
        return "\n".join(lines) + "\n"

    def fake_pair(self):
        self.directory.mkdir()
        for name in ("fullchain.pem", "privkey.pem"):
            path = self.directory / name
            path.write_text("synthetic-invalid-fixture")
            path.chmod(0o600)

    def decoded_leaf(self, **overrides):
        return {
            "notBefore": "Jan  1 00:00:00 2020 GMT",
            "notAfter": "Jan  1 00:00:00 2099 GMT",
            "subjectAltName": (("DNS", "relay.example.org"),),
            **overrides,
        }

    def test_advertised_tls_url_reaches_listener_in_both_topologies(self):
        # Source contract: v1.13.11 iceServersForParticipant emits
        # turns:<turn.domain>:443?transport=tcp when enabled and tls_port > 0.
        # See README source links. This test is intentionally offline; it models
        # that pinned branch, not an actual participant session or Docker boot.
        base = (HERE / "docker-compose.yml").read_text()
        self.assertIn("livekit/livekit-server:v1.13.11@sha256:", base)
        for topology in ("single", "split"):
            with self.subTest(topology=topology):
                if topology == "split":
                    self.assertNotIn("  livekit:", (HERE / "docker-compose.split.yml").read_text())
                services = GATE.parse_compose_services(self.override.replace("ports: !override", "ports:"))
                command = GATE.section_entries(services["livekit"], "command")
                flags = dict(entry[4:].split("=", 1) for entry in command if entry.startswith("- --turn."))
                self.assertEqual(flags["turn.enabled"], "true")
                self.assertEqual(flags["turn.external_tls"], "false")
                self.assertIn("${LIVEKIT_TURN_DOMAIN:", flags["turn.domain"])
                advertised = urlsplit("turns://" + TURN["LIVEKIT_TURN_DOMAIN"] + ":443?transport=tcp")
                routes = GATE.section_entries(services["livekit"], "ports")
                tls_route = next(entry for entry in routes if "LIVEKIT_TURN_BIND_IP" in entry)
                host_port, listener_port = re.search(r'}:(\d+):(\d+)/tcp', tls_route).groups()
                self.assertEqual(advertised.hostname, TURN["LIVEKIT_TURN_DOMAIN"])
                self.assertEqual(advertised.port, int(host_port))
                self.assertEqual(int(listener_port), int(flags["turn.tls_port"]))
                self.assertIn("ports: !override", self.override)
                web_routes = GATE.section_entries(services["caddy"], "ports")
                self.assertTrue(all("KODERA_HTTPS_BIND_IP" in route for route in web_routes))
                self.assertNotEqual(TURN["KODERA_HTTPS_BIND_IP"], TURN["LIVEKIT_TURN_BIND_IP"])
                start, end = flags["turn.relay_range_start"], flags["turn.relay_range_end"]
                self.assertIn(f'- "{start}-{end}:{start}-{end}/udp"', routes)
                self.assertIn(f'- "{flags["turn.udp_port"]}:{flags["turn.udp_port"]}/udp"', routes)

    def test_disabled_has_no_added_ports_or_mount_and_needs_no_certificate(self):
        base = GATE.parse_compose_services((HERE / "docker-compose.yml").read_text())["livekit"]
        self.assertEqual(GATE.section_entries(base, "ports"), list(GATE.LIVEKIT_PUBLISHED_PORTS))
        self.assertNotIn("turn-certs", "\n".join(base.raw_lines))
        self.directory.symlink_to(self.stack, target_is_directory=True)
        self.assertEqual(GATE.turn_preflight({}, compose_dir=self.stack), [])
        self.assertEqual(GATE.turn_preflight({"LIVEKIT_TURN_ENABLED": "false"}), [])
        # Older installations have none of the new names and no certificate directory.
        old_env = "\n".join(line for line in ctl._make_valid_test_env_text().splitlines()
                            if line.partition("=")[0] not in GATE.TURN_ENV_KEYS)
        self.assertEqual(GATE.preflight_env((HERE / ".env.example").read_text(), old_env,
                                           compose_dir=self.stack), [])

    def test_routing_mount_and_listener_mutations_fail_closed(self):
        self.assertEqual(GATE.check_turn_override(self.override), [])
        for before, after in (
            ("443:5349/tcp", "5349:5349/tcp"), ("ports: !override", "ports:"),
            ("--turn.external_tls=false", "--turn.external_tls=true"),
            ("--turn.tls_port=5349", "--turn.tls_port=5350"),
            ("51000-51200:51000-51200", "51000-51300:51000-51300"),
            ("read_only: true", "read_only: false"),
            ("create_host_path: false", "create_host_path: true"),
        ):
            with self.subTest(before=before):
                self.assertIn(before, self.override)
                self.assertTrue(GATE.check_turn_override(self.override.replace(before, after)))

    def test_missing_and_linked_paths_fail_before_certificate_loading(self):
        self.assertTrue(GATE.turn_preflight(TURN, compose_dir=self.stack))
        self.fake_pair()
        moved = self.stack / "material"
        self.directory.rename(moved)
        self.directory.symlink_to(moved, target_is_directory=True)
        with mock.patch.object(ssl._ssl, "_test_decode_cert") as decode:
            self.assertTrue(GATE.turn_certificate_errors(self.directory, TURN["LIVEKIT_TURN_DOMAIN"]))
            decode.assert_not_called()
        self.directory.unlink()
        moved.rename(self.directory)
        parent_link = self.stack / "linked-parent"
        parent_link.symlink_to(self.stack, target_is_directory=True)
        self.assertTrue(GATE.turn_certificate_errors(parent_link / "turn-certs", TURN["LIVEKIT_TURN_DOMAIN"]))
        for name in ("fullchain.pem", "privkey.pem"):
            with self.subTest(name=name):
                path = self.directory / name
                original = self.directory / (name + ".original")
                path.rename(original)
                path.symlink_to(original)
                self.assertTrue(GATE.turn_certificate_errors(self.directory, TURN["LIVEKIT_TURN_DOMAIN"]))
                path.unlink()
                original.rename(path)

    def test_certificate_validity_san_and_pair_are_checked(self):
        self.fake_pair()
        with mock.patch.object(ssl, "SSLContext") as context:
            for leaf, expected in (
                (self.decoded_leaf(), []),
                (self.decoded_leaf(notAfter="Jan  1 00:00:00 2021 GMT"), ["currently valid"]),
                (self.decoded_leaf(notBefore="Jan  1 00:00:00 2098 GMT"), ["currently valid"]),
                (self.decoded_leaf(subjectAltName=(("DNS", "other.example.org"),)), ["SAN"]),
                (self.decoded_leaf(subjectAltName=()), ["SAN"]),
                (self.decoded_leaf(subjectAltName=(("DNS", "*.example.org"),)), []),
                (self.decoded_leaf(subjectAltName=(("DNS", "*.org"),)), ["SAN"]),
            ):
                with self.subTest(leaf=leaf), mock.patch.object(ssl._ssl, "_test_decode_cert", return_value=leaf):
                    errors = GATE.turn_preflight(TURN, compose_dir=self.stack)
                    self.assertEqual(len(errors), len(expected), errors)
                    for message in expected:
                        self.assertTrue(any(message in error for error in errors))
            context.return_value.load_cert_chain.side_effect = ssl.SSLError("synthetic fixture failure")
            with mock.patch.object(ssl._ssl, "_test_decode_cert", return_value=self.decoded_leaf()):
                self.assertTrue(any("pair" in error for error in GATE.turn_preflight(TURN, compose_dir=self.stack)))
        (self.directory / "privkey.pem").chmod(0o644)
        self.assertTrue(any("owner-only" in error for error in GATE.turn_preflight(TURN, compose_dir=self.stack)))

    @unittest.skipUnless(shutil.which("openssl"), "existing openssl binary unavailable")
    def test_real_synthetic_certificate_decode_and_key_pair(self):
        self.directory.mkdir()
        # Generate disposable test material only; never use an operator certificate.
        subprocess.run([
            "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
            "-subj", "/CN=ignored.example.org", "-addext", "subjectAltName=DNS:relay.example.org",
            "-keyout", str(self.directory / "privkey.pem"),
            "-out", str(self.directory / "fullchain.pem"),
        ], check=True, capture_output=True)
        (self.directory / "privkey.pem").chmod(0o600)
        self.assertEqual(GATE.turn_preflight(TURN, compose_dir=self.stack), [])
        wrong = GATE.turn_preflight({**TURN, "LIVEKIT_TURN_DOMAIN": "wrong.example.org"}, compose_dir=self.stack)
        self.assertTrue(any("SAN" in error for error in wrong))
        with mock.patch.object(GATE.time, "time", return_value=time.time() + 2 * 86400):
            self.assertTrue(any("currently valid" in error for error in GATE.turn_preflight(TURN, compose_dir=self.stack)))

    def test_ip_domain_opt_in_and_exported_overrides_are_validated(self):
        with mock.patch.object(GATE, "turn_certificate_errors", return_value=[]):
            self.assertEqual(GATE.turn_preflight(TURN, compose_dir=self.stack), [])
            for values in (
                {"LIVEKIT_TURN_ENABLED": "yes"}, {"LIVEKIT_TURN_DOMAIN": "https://relay.example.org"},
                {"LIVEKIT_TURN_DOMAIN": "relay.local"}, {"LIVEKIT_TURN_DOMAIN": ""},
                {"LIVEKIT_TURN_BIND_IP": "0.0.0.0"}, {"LIVEKIT_TURN_BIND_IP": "::"},
                {"KODERA_HTTPS_BIND_IP": "0.0.0.0"}, {"KODERA_HTTPS_BIND_IP": TURN["LIVEKIT_TURN_BIND_IP"]},
            ):
                with self.subTest(values=values):
                    self.assertTrue(GATE.turn_preflight({**TURN, **values}, compose_dir=self.stack))
            self.assertTrue(GATE.turn_preflight(TURN))
            self.assertTrue(GATE.turn_preflight(TURN, compose_dir=self.stack, shell_environment={"LIVEKIT_TURN_ENABLED": "false"}))
            self.assertTrue(GATE.turn_preflight({}, compose_dir=self.stack, shell_environment={"LIVEKIT_TURN_ENABLED": "true"}))

    def test_tls_material_is_excluded_from_all_root_build_contexts(self):
        # The Dockerfile-specific ignore takes precedence over the root ignore.
        for name in (".dockerignore", "apps/web/Dockerfile.dockerignore"):
            with self.subTest(name=name):
                rules = (ROOT / name).read_text().splitlines()
                for path in ("deploy/community/turn-certs/privkey.pem", "deploy/community/turn-certs/renewal.data"):
                    ignored = False
                    for rule in rules:
                        if rule and not rule.startswith("#"):
                            negated = rule.startswith("!")
                            pattern = rule.lstrip("!").rstrip("/")
                            if any(fnmatch.fnmatchcase(parent, pattern) for parent in (path, *map(str, Path(path).parents))):
                                ignored = not negated
                    self.assertTrue(ignored, path)

    def test_upgrade_custom_stack_preflight_precedes_every_command(self):
        for name in ("docker-compose.yml", "docker-compose.split.yml", "Caddyfile", "Caddyfile.split", ".env.example", "livekit.yaml"):
            (self.stack / name).write_text((HERE / name).read_text())
        for topology in ("single", "split"):
            for companion in (False, True):
                with self.subTest(topology=topology, companion=companion):
                    overrides = {**TURN, "KODERA_TOPOLOGY": topology}
                    if topology == "split":
                        overrides["DJANGO_ALLOWED_HOSTS"] = "api.example.org,127.0.0.1,server"
                    text = self.env_text(overrides)
                    if companion:
                        text += "TURN_URL=turn:relay.example.org:3478\n"
                    env = self.stack / "operator.conf"
                    env.write_text(text)
                    env.chmod(0o600)
                    runner = mock.Mock()
                    with self.assertRaisesRegex(ctl.CtlPreflightError, "TURN certificate"):
                        ctl.execute_upgrade(env_file=env, stack_dir=self.stack, runner=runner,
                                            skip_preflight_http=True, invoke_deploy_cli=False)
                    runner.assert_not_called()

    def test_controller_applies_override_only_after_explicit_opt_in(self):
        for name in ("docker-compose.yml", "docker-compose.split.yml", "Caddyfile", "Caddyfile.split", ".env.example", "livekit.yaml"):
            (self.stack / name).write_text((HERE / name).read_text())
        for topology in ("single", "split"):
            for enabled in (False, True):
                with self.subTest(topology=topology, enabled=enabled):
                    overrides = {"KODERA_TOPOLOGY": topology, **(TURN if enabled else {})}
                    if topology == "split":
                        overrides["DJANGO_ALLOWED_HOSTS"] = "api.example.org,127.0.0.1,server"
                    env = self.stack / "operator.conf"
                    env.write_text(self.env_text(overrides))
                    env.chmod(0o600)
                    with mock.patch.object(ctl.deploy_gate(), "turn_certificate_errors", return_value=[]):
                        ctx = ctl.preflight_stack(env_file=env, stack_dir=self.stack, invoke_deploy_cli=False)
                    argv = ctl.build_compose_argv(ctx)
                    self.assertEqual(str(self.stack / "docker-compose.turn.yml") in argv, enabled)
                    if enabled and topology == "split":
                        self.assertLess(argv.index(str(self.stack / "docker-compose.split.yml")),
                                        argv.index(str(self.stack / "docker-compose.turn.yml")))


if __name__ == "__main__":
    unittest.main()
