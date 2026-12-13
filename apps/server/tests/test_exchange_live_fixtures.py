"""Offline verification of captured Keycloak exchange fixtures and compose image pins."""

from __future__ import annotations

import json
import re
from pathlib import Path
from typing import Any
from urllib.parse import urlsplit

import jwt
import pytest

from dev.exchange_live.identity import write_fixtures
from dev.exchange_live.stack import Stack
from matrix_session import jwks as jwks_module
from matrix_session.id_token import IdTokenRefusedError, verify_id_token
from matrix_session.jwks import JwksCache
from services.identity.access_tokens import parse_compact_token, parse_signing_key, signing_header

REPO_ROOT = Path(__file__).resolve().parents[3]
LIVE_DIR = REPO_ROOT / "apps" / "server" / "dev" / "exchange_live"
FIXTURES_DIR = LIVE_DIR / "fixtures"


def _load_fixtures() -> tuple[dict[str, Any], dict[str, str]]:
    jwks_data = json.loads((FIXTURES_DIR / "keycloak-jwks.json").read_text())
    tokens_data = json.loads((FIXTURES_DIR / "keycloak-tokens.json").read_text())
    return jwks_data, tokens_data


def test_keycloak_jwks_contains_only_public_key_material() -> None:
    jwks_data, _ = _load_fixtures()
    keys = jwks_data["keys"]
    assert isinstance(keys, list) and len(keys) >= 1
    private_fields = {"d", "p", "q", "dp", "dq", "qi", "oth", "k"}
    for entry in keys:
        assert isinstance(entry, dict)
        assert not (private_fields & entry.keys())


@pytest.mark.parametrize("secret_field", ["d", "p", "q", "dp", "dq", "qi", "oth", "k"])
def test_write_fixtures_refuses_private_jwk_parameters(tmp_path: Path, secret_field: str) -> None:
    bad_jwks = {"keys": [{"kty": "RSA", "kid": "bad", secret_field: "synthetic"}]}
    with pytest.raises(RuntimeError, match="non-public JWKS"):
        write_fixtures(tmp_path, {"online": "a.b.c"}, bad_jwks)
    assert not (tmp_path / "keycloak-jwks.json").exists()
    assert not (tmp_path / "keycloak-tokens.json").exists()


def test_captured_keycloak_tokens_verify_through_id_token_pipeline(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    jwks_data, tokens_data = _load_fixtures()
    assert {"online", "offline", "logout"} <= tokens_data.keys()

    _, online_payload = parse_compact_token(tokens_data["online"])
    issuer = online_payload["iss"]
    assert isinstance(issuer, str) and issuer.startswith("http://127.0.0.1:")
    iat = online_payload["iat"]
    assert type(iat) is int

    jwks_uri = f"{issuer}/protocol/openid-connect/certs"
    metadata_bytes = json.dumps({"issuer": issuer, "jwks_uri": jwks_uri}).encode()
    jwks_bytes = json.dumps(jwks_data).encode()

    def local_fetch(url: str, limit: int) -> bytes:
        del limit
        if url == f"{issuer}/.well-known/openid-configuration":
            return metadata_bytes
        if url == jwks_uri:
            return jwks_bytes
        raise AssertionError(f"unexpected URL requested: {url}")

    monkeypatch.setattr(jwks_module, "_https", lambda url: urlsplit(url))
    monkeypatch.setattr("matrix_session.id_token.time.time", lambda: float(iat + 5))

    cache = JwksCache(issuer, fetch=local_fetch, clock=lambda: 0.0)
    verified_online = verify_id_token(tokens_data["online"], cache=cache)
    verified_offline = verify_id_token(tokens_data["offline"], cache=cache)

    assert verified_online.audience == "kodera-ios"
    assert verified_offline.audience == "kodera-ios"
    assert verified_online.subject == verified_offline.subject
    assert verified_online.jti and verified_offline.jti
    assert verified_online.jti != verified_offline.jti

    with pytest.raises(IdTokenRefusedError):
        verify_id_token(tokens_data["logout"], cache=cache)

    logout_header, logout_payload = parse_compact_token(tokens_data["logout"])
    alg, kid = signing_header(logout_header)
    entry = next(item for item in jwks_data["keys"] if item.get("kid") == kid)
    signing_key = parse_signing_key(kid, entry)
    jwt.decode(
        tokens_data["logout"],
        key=signing_key.public,
        algorithms=[alg],
        audience="kodera-ios",
        issuer=issuer,
        options={"verify_exp": False},
    )
    assert logout_payload["typ"] == "Logout"
    assert logout_payload["jti"]
    assert "http://schemas.openid.net/event/backchannel-logout" in logout_payload["events"]


def test_exchange_live_compose_matches_pinned_service_digests() -> None:
    live_compose = (LIVE_DIR / "compose.yaml").read_text()
    community_compose = (REPO_ROOT / "deploy" / "community" / "docker-compose.yml").read_text()
    server_compose = (REPO_ROOT / "apps" / "server" / "compose.yaml").read_text()

    synapse_match = re.search(
        r"matrixdotorg/synapse:v[0-9.]+@sha256:[0-9a-f]{64}", community_compose
    )
    keycloak_match = re.search(
        r"quay\.io/keycloak/keycloak:[0-9.]+@sha256:[0-9a-f]{64}", server_compose
    )
    assert synapse_match is not None
    assert keycloak_match is not None
    assert synapse_match.group(0) in live_compose
    assert keycloak_match.group(0) in live_compose


def test_exchange_live_stack_env_excludes_unrelated_host_secrets(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setenv("SOPS_AGE_KEY_FILE", "/should/not/leak")
    monkeypatch.setenv("DATABASE_URL", "postgresql://should-not-leak")
    monkeypatch.setenv("DJANGO_SECRET_KEY", "should-not-leak")
    stack = Stack(tmp_path, "docker compose")
    assert "SOPS_AGE_KEY_FILE" not in stack.env
    assert "DATABASE_URL" not in stack.env
    assert "DJANGO_SECRET_KEY" not in stack.env
    assert stack.env["EXCHANGE_CONFIG_DIR"] == str(tmp_path / "config")
