"""SSO callback grants stay exact and revoke removed web origins on every start."""

import copy
import unittest
from pathlib import Path

from configure_synapse import configure

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
NATIVE_CALLBACK = "io.kodera.app:/oauth2redirect"
OIDC = {
    "KODERA_SYNAPSE_OIDC_ISSUER": "https://id.example.org/realms/studio",
    "KODERA_SYNAPSE_OIDC_CLIENT_SECRET": "synthetic-issued-credential",
}


class NativeSsoTests(unittest.TestCase):
    def test_exact_callbacks_accept_state_without_a_scheme_wide_grant(self):
        grants = configure({"server_name": "chat.example.org"}, OIDC)["sso"]["client_whitelist"]
        self.assertEqual(grants, ["https://chat.example.org/espace/callback?", NATIVE_CALLBACK + "?"])
        for grant in grants:
            with self.subTest(grant=grant):
                self.assertTrue(grant.endswith("?"))
                self.assertTrue((grant + "state=" + "a" * 64).startswith(tuple(grants)))

    def test_configurator_twins_are_byte_identical(self):
        self.assertEqual(
            (HERE / "configure_synapse.py").read_bytes(),
            (ROOT / "packages/create-kodera/assets/configure_synapse.py").read_bytes(),
        )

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


if __name__ == "__main__":
    unittest.main()
