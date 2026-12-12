"""SSO callback grants stay exact and revoke removed web origins on every start."""

import copy
import unittest
from pathlib import Path
from urllib.parse import urlsplit

from configure_synapse import configure

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
NATIVE_CALLBACK = "io.kodera.app:/oauth2redirect"
OIDC = {
    "KODERA_SYNAPSE_OIDC_ISSUER": "https://id.example.org/realms/studio",
    "KODERA_SYNAPSE_OIDC_CLIENT_SECRET": "synthetic-issued-credential",
}


class BoundedSsoTests(unittest.TestCase):
    def test_exact_web_callback_accepts_state(self):
        grants = configure({"server_name": "chat.example.org"}, OIDC)["sso"]["client_whitelist"]
        self.assertEqual(grants, ["https://chat.example.org/espace/callback?"])
        for grant in grants:
            with self.subTest(grant=grant):
                self.assertTrue(grant.endswith("?"))
                self.assertTrue((grant + "state=" + "a" * 64).startswith(tuple(grants)))

    def test_configurator_twins_are_byte_identical(self):
        self.assertEqual(
            (HERE / "configure_synapse.py").read_bytes(),
            (ROOT / "packages/create-kodera/assets/configure_synapse.py").read_bytes(),
        )

    def test_native_callbacks_never_skip_confirmation(self):
        grants = tuple(
            configure({"server_name": "chat.example.org"}, OIDC)["sso"]["client_whitelist"]
        )
        # Synapse skips confirmation only when the redirect starts with a grant.
        for uri in (
            NATIVE_CALLBACK + "?state=synthetic",
            NATIVE_CALLBACK + "-other?state=synthetic",
            NATIVE_CALLBACK + "/child?state=synthetic",
            "io.kodera.app:/other?state=synthetic",
            "io.kodera.app://other/oauth2redirect?state=synthetic",
            "https://other.example.org/espace/callback?state=synthetic",
            "https://chat.example.org/espace/callback-other?state=synthetic",
            "https://chat.example.org/espace/callback/child?state=synthetic",
        ):
            with self.subTest(uri=uri):
                self.assertFalse(uri.startswith(grants))

    def test_no_non_https_redirect_is_ever_whitelisted(self):
        for topology in ("single", "split"):
            for identity in ({}, OIDC):
                origins = (None, "https://app.example.org") if topology == "split" else (None,)
                for origin in origins:
                    with self.subTest(topology=topology, identity=bool(identity), origin=origin):
                        env = {
                            **identity,
                            "KODERA_TOPOLOGY": topology,
                            "KODERA_COMPOSE_TOPOLOGY": topology,
                        }
                        if origin:
                            env["KODERA_APP_ORIGIN"] = origin
                        persisted = {
                            "server_name": "chat.example.org",
                            "sso": {
                                "client_whitelist": [
                                    "io.kodera.app:",
                                    NATIVE_CALLBACK + "?",
                                    "other-app:/callback?",
                                    "http://chat.example.org/espace/callback?",
                                ]
                            },
                        }
                        grants = configure(persisted, env)["sso"]["client_whitelist"]
                        expected = ["https://chat.example.org/espace/callback?"]
                        if origin:
                            expected.append(origin + "/espace/callback?")
                        self.assertEqual(grants, expected)
                        self.assertTrue(all(urlsplit(grant).scheme == "https" for grant in grants))

    def test_non_https_app_origins_are_refused(self):
        for origin in (
            NATIVE_CALLBACK,
            "other-app:/callback",
            "http://app.example.org",
        ):
            with self.subTest(origin=origin), self.assertRaises(ValueError):
                configure(
                    {"server_name": "chat.example.org"},
                    {
                        **OIDC,
                        "KODERA_TOPOLOGY": "split",
                        "KODERA_COMPOSE_TOPOLOGY": "split",
                        "KODERA_APP_ORIGIN": origin,
                    },
                )

    def test_web_prefixes_accept_state_and_reject_look_alike_paths(self):
        grants = tuple(
            configure(
                {"server_name": "chat.example.org"},
                {
                    **OIDC,
                    "KODERA_TOPOLOGY": "split",
                    "KODERA_COMPOSE_TOPOLOGY": "split",
                    "KODERA_APP_ORIGIN": "https://app.example.org",
                },
            )["sso"]["client_whitelist"]
        )
        for origin in ("https://chat.example.org", "https://app.example.org"):
            with self.subTest(origin=origin):
                self.assertTrue((origin + "/espace/callback?state=" + "a" * 32).startswith(grants))
                self.assertFalse(
                    (origin + "/espace/callback-other?state=synthetic").startswith(grants)
                )
                self.assertFalse(
                    (origin + "/espace/callback/child?state=synthetic").startswith(grants)
                )

    def test_optional_web_grant_is_revoked_on_persisted_volume(self):
        split = {"KODERA_TOPOLOGY": "split", "KODERA_COMPOSE_TOPOLOGY": "split"}
        signed = configure(
            {"server_name": "chat.example.org"},
            {
                **OIDC,
                **split,
                "KODERA_APP_ORIGIN": "https://app.example.org",
            },
        )
        self.assertEqual(
            signed["sso"]["client_whitelist"],
            [
                "https://chat.example.org/espace/callback?",
                "https://app.example.org/espace/callback?",
            ],
        )
        for env in ({**OIDC, **split}, split):
            with self.subTest(env=env):
                updated = configure(copy.deepcopy(signed), env)
                self.assertEqual(
                    updated["sso"]["client_whitelist"],
                    [
                        "https://chat.example.org/espace/callback?",
                    ],
                )
                self.assertEqual(configure(copy.deepcopy(updated), env), updated)

    def test_existing_native_grants_are_revoked(self):
        for env in ({}, OIDC):
            updated = configure(
                {
                    "server_name": "chat.example.org",
                    "sso": {
                        "client_whitelist": [
                            "io.kodera.app:",
                            NATIVE_CALLBACK + "?",
                            "https://old.example.org/",
                        ],
                    },
                },
                env,
            )
            self.assertEqual(
                updated["sso"]["client_whitelist"],
                [
                    "https://chat.example.org/espace/callback?",
                ],
            )

    def test_fresh_no_oidc_configuration_does_not_invent_sign_in(self):
        result = configure({"server_name": "chat.example.org"})
        self.assertNotIn("oidc_providers", result)
        self.assertNotIn("client_whitelist", result["sso"])

    def test_community_renders_no_jwt_login(self):
        """SRV-ADR-0027: the Community stack is unchanged. Only an operated VM's generator writes
        `jwt_config`, and only while that tenant's flag is on (E1, FL1)."""
        split = {"KODERA_TOPOLOGY": "split", "KODERA_COMPOSE_TOPOLOGY": "split"}
        community = {
            "KODERA_DEFAULT_COMMUNITY_ORG_SLUG": "community",
            "KODERA_DEFAULT_COMMUNITY_ISSUER": "https://id.example.org/realms/community",
            "KODERA_SYNAPSE_OIDC_CLIENT_SECRET": "synthetic-issued-credential",
        }
        governed = {
            "KODERA_CHANNEL_GOVERNANCE_ENABLED": "true",
            "KODERA_CORE_AUTHORITY_ORIGIN": "https://api.example.org",
            "KODERA_AGENT_TOKEN": "synthetic-agent-credential",
        }
        # Settings an operated VM's exchange would carry change nothing here.
        exchange = {
            "KODERA_MATRIX_SESSION_EXCHANGE": "true",
            "MATRIX_SESSION_ISSUER": "https://id.example.org/realms/studio",
        }
        environments = {
            "none": {},
            "oidc": OIDC,
            "split": {**OIDC, **split, "KODERA_APP_ORIGIN": "https://app.example.org"},
            "community": community,
            "governed": {**OIDC, **governed},
            "exchange settings": {**OIDC, **exchange},
        }
        listener = {"port": 8008, "type": "http", "resources": [{"names": ["client"]}]}
        for name, environment in environments.items():
            for document in (
                {"server_name": "chat.example.org"},
                {
                    "server_name": "chat.example.org",
                    "listeners": [copy.deepcopy(listener)],
                },
            ):
                with self.subTest(environment=name, listeners="listeners" in document):
                    rendered = configure(copy.deepcopy(document), dict(environment))
                    self.assertNotIn("jwt_config", rendered)
                    self.assertEqual(jwt_mentions(rendered), [])

    def test_the_jwt_check_finds_a_nested_jwt_login(self):
        rendered = configure({"server_name": "chat.example.org"}, OIDC)
        for path, mutation in (
            ("jwt_config", {"jwt_config": {"enabled": True, "algorithm": "ES256"}}),
            ("modules[0].config.jwt_config", None),
            ("login_types[0]", {"login_types": ["org.matrix.login.jwt"]}),
        ):
            with self.subTest(path=path):
                mutated = copy.deepcopy(rendered)
                if mutation is None:
                    mutated["modules"][0]["config"]["jwt_config"] = {}
                else:
                    mutated.update(mutation)
                self.assertEqual(jwt_mentions(mutated), [path])


def jwt_mentions(node, path=""):
    """Every key or string value of a rendered document that names a JWT login."""
    found = []
    if isinstance(node, dict):
        for key, value in node.items():
            child = f"{path}.{key}" if path else str(key)
            if "jwt" in str(key).lower():
                found.append(child)
            else:
                found.extend(jwt_mentions(value, child))
    elif isinstance(node, list):
        for index, value in enumerate(node):
            found.extend(jwt_mentions(value, f"{path}[{index}]"))
    elif isinstance(node, str) and "login.jwt" in node.lower():
        found.append(path)
    return found


if __name__ == "__main__":
    unittest.main()
