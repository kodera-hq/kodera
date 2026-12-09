"""Native redirect grants and authenticated call relay deployment boundaries."""

import copy
import re
import unittest
from pathlib import Path

from configure_synapse import configure
from kodera_deploy import check

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
NATIVE_CALLBACK = "io.kodera.app:/oauth2redirect"
OIDC = {
    "KODERA_SYNAPSE_OIDC_ISSUER": "https://id.example.org/realms/studio",
    "KODERA_SYNAPSE_OIDC_CLIENT_SECRET": "synthetic-issued-credential",
}


class NativeSsoTests(unittest.TestCase):
    def test_both_app_callbacks_are_covered_without_a_scheme_wide_grant(self):
        ios = (ROOT / "apps/ios/packages/KoderaClient/Sources/KoderaClient/MatrixRoomClient.swift").read_text()
        # Cross-lane contract from the Android callback migration: Matrix SSO sends
        # this exact URI with a 32-byte state, regardless of which lane merges first.
        # Do not infer this from AppAuth's redirect: it is a separate sign-in flow.
        callbacks = (re.search(r'defaultSsoCallbackURI = "([^"]+)"', ios).group(1), NATIVE_CALLBACK)
        grants = configure({"server_name": "chat.example.org"}, OIDC)["sso"]["client_whitelist"]
        self.assertEqual(grants, ["https://chat.example.org/espace/callback?", NATIVE_CALLBACK + "?"])
        for callback in callbacks:
            with self.subTest(callback=callback):
                self.assertEqual(callback, NATIVE_CALLBACK)
                self.assertTrue((callback + "?state=" + "a" * 64).startswith(tuple(grants)))

    def test_android_matrix_callback_source_matches_the_merge_contract(self):
        android = (ROOT / "apps/android/client/src/main/kotlin/io/kodera/android/client/MatrixRoomClient.kt").read_text()
        default = re.search(r'const val DEFAULT_SSO_CALLBACK_URI: String = ([^\n]+)', android).group(1).strip()
        self.assertIn("callbackBaseUri: String = DEFAULT_SSO_CALLBACK_URI", android)
        if default == '"https://app.kodera.io/oauth2redirect"':
            # Known pre-migration snapshot. The canonical grant above must remain
            # fixed; the Android lane changes both the default and URI builder.
            self.assertIn('val callbackUri = "${parsedCallback.scheme}://${parsedCallback.rawAuthority}${parsedCallback.rawPath}?$callbackQuery"', android)
        else:
            self.assertIn(default, ('SignInConfiguration.REDIRECT_URI', '"' + NATIVE_CALLBACK + '"'))
            if default == 'SignInConfiguration.REDIRECT_URI':
                sign_in = (ROOT / "apps/android/client/src/main/kotlin/io/kodera/android/client/SignIn.kt").read_text()
                self.assertEqual(re.search(r'REDIRECT_URI = "([^"]+)"', sign_in).group(1), NATIVE_CALLBACK)
            self.assertIn('val callbackUri = "${parsedCallback.scheme}:${parsedCallback.rawPath}?$callbackQuery"', android)

    def test_native_prefix_has_a_query_boundary(self):
        grants = tuple(configure({"server_name": "chat.example.org"}, OIDC)["sso"]["client_whitelist"])
        # Synapse applies str.startswith, including to custom schemes. The query
        # delimiter admits state but cannot admit a different path or authority.
        for uri in (
            NATIVE_CALLBACK + "-other?state=synthetic", NATIVE_CALLBACK + "/child?state=synthetic",
            "io.kodera.app:/other?state=synthetic", "io.kodera.app://other/oauth2redirect?state=synthetic",
            "https://other.example.org/espace/callback?state=synthetic",
            "https://chat.example.org/espace/callback-other?state=synthetic",
            "https://chat.example.org/espace/callback/child?state=synthetic",
        ):
            with self.subTest(uri=uri):
                self.assertFalse(uri.startswith(grants))

    def test_web_prefixes_accept_state_and_reject_look_alike_paths(self):
        grants = tuple(configure({"server_name": "chat.example.org"}, {
            **OIDC, "KODERA_TOPOLOGY": "split", "KODERA_COMPOSE_TOPOLOGY": "split",
            "KODERA_APP_ORIGIN": "https://app.example.org",
        })["sso"]["client_whitelist"])
        for origin in ("https://chat.example.org", "https://app.example.org"):
            with self.subTest(origin=origin):
                self.assertTrue((origin + "/espace/callback?state=" + "a" * 32).startswith(grants))
                self.assertFalse((origin + "/espace/callback-other?state=synthetic").startswith(grants))
                self.assertFalse((origin + "/espace/callback/child?state=synthetic").startswith(grants))

    def test_optional_web_grant_is_revoked_on_persisted_volume(self):
        split = {"KODERA_TOPOLOGY": "split", "KODERA_COMPOSE_TOPOLOGY": "split"}
        signed = configure({"server_name": "chat.example.org"}, {
            **OIDC, **split, "KODERA_APP_ORIGIN": "https://app.example.org",
        })
        self.assertEqual(signed["sso"]["client_whitelist"], [
            "https://chat.example.org/espace/callback?", "https://app.example.org/espace/callback?",
            NATIVE_CALLBACK + "?",
        ])
        for env in ({**OIDC, **split}, split):
            with self.subTest(env=env):
                updated = configure(copy.deepcopy(signed), env)
                self.assertEqual(updated["sso"]["client_whitelist"], [
                    "https://chat.example.org/espace/callback?", NATIVE_CALLBACK + "?",
                ])
                self.assertEqual(configure(copy.deepcopy(updated), env), updated)

    def test_existing_broad_native_grant_is_replaced(self):
        for env in ({}, OIDC):
            updated = configure({"server_name": "chat.example.org", "sso": {
                "client_whitelist": ["io.kodera.app:", "https://old.example.org/"],
            }}, env)
            self.assertEqual(updated["sso"]["client_whitelist"], [
                "https://chat.example.org/espace/callback?", NATIVE_CALLBACK + "?",
            ])

    def test_fresh_no_oidc_configuration_does_not_invent_sign_in(self):
        result = configure({"server_name": "chat.example.org"})
        self.assertNotIn("oidc_providers", result)
        self.assertNotIn("client_whitelist", result["sso"])


class TurnDeploymentTests(unittest.TestCase):
    def test_generated_and_community_stack_preserve_the_same_turn_configuration(self):
        source = (HERE / "livekit.yaml").read_text()
        self.assertEqual(check.check_livekit_config(source), [])
        self.assertEqual(source, (ROOT / "packages/create-kodera/assets/livekit.yaml").read_text())
        compose = (HERE / "docker-compose.yml").read_text()
        example = (HERE / ".env.example").read_text()
        caddy = (HERE / "Caddyfile").read_text()
        self.assertEqual(check.check_community_deploy(compose, example, caddy), [])
        self.assertEqual(check.check_split_topology(
            (HERE / "docker-compose.split.yml").read_text(),
            (HERE / "Caddyfile.split").read_text(), example,
        ), [])

    def test_unencrypted_or_unconditionally_enabled_turn_is_refused(self):
        source = (HERE / "livekit.yaml").read_text()
        for old, new in (
            ("enabled: false", "enabled: true"), ("tls_port: 5349", "tls_port: 0"),
            ("external_tls: false", "external_tls: true"),
            ("cert_file: /etc/livekit-turn/fullchain.pem", "cert_file: ''"),
            ("relay_range_end: 51200", "relay_range_end: 65535"),
        ):
            with self.subTest(setting=old):
                self.assertIn(old, source)
                self.assertTrue(check.check_livekit_config(source.replace(old, new)))

    def test_turn_preflight_default_opt_in_and_refusal_mutations(self):
        self.assertEqual(check.run_turn_preflight_selftest(), 0)

    def test_turn_range_can_be_widened_and_legacy_settings_can_be_omitted(self):
        self.assertEqual(check.turn_preflight({}), [])
        self.assertEqual(check.turn_preflight({
            "LIVEKIT_TURN_RELAY_RANGE_START": "52000",
            "LIVEKIT_TURN_RELAY_RANGE_END": "54000",
        }), [])
