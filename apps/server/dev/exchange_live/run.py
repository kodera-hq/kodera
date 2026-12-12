"""Run ADR-0027 I1 and I1b against the pinned local Compose stack."""

from __future__ import annotations

import argparse
import logging
import signal
import tempfile
from pathlib import Path
from typing import NoReturn

import httpx

from .agent_proofs import agent_proofs
from .identity import OIDC, grants, web_sign_in, write_fixtures
from .matrix import Matrix
from .stack import HERE, SUBJECT, Stack, evidence, expect, require
from .synapse_proofs import (
    assertion_boundaries,
    expired_logout,
    forwarded_address,
    late_logout_flag_off,
    stable_device,
)

DEPENDENCIES = """
from importlib.metadata import PackageNotFoundError, version
from synapse.util.check_dependencies import check_requirements
check_requirements("jwt")
for name in ("PyJWT", "Authlib", "cryptography"):
    try:
        installed = version(name)
    except PackageNotFoundError:
        installed = "absent"
    print(f"{name}={installed}", end=" ")
"""


def _handle_sigterm(signum: int, frame: object) -> NoReturn:
    del signum, frame
    raise SystemExit(1)


def main() -> None:
    signal.signal(signal.SIGTERM, _handle_sigterm)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--compose", default="docker compose")
    parser.add_argument("--capture-fixtures", action="store_true")
    args = parser.parse_args()
    logging.basicConfig(level=logging.WARNING, format="%(message)s")
    with tempfile.TemporaryDirectory(prefix="kodera-exchange-") as directory:
        stack = Stack(Path(directory), args.compose)
        try:
            with httpx.Client(trust_env=False, timeout=15) as client:
                stack.start_identity()
                stack.start_matrix("file")
                matrix = Matrix(stack, client)
                dependencies = stack.compose(
                    "exec", "-T", "synapse", "python", "-c", DEPENDENCIES, capture=True
                )
                evidence("PASS Synapse image JWT extra: " + dependencies.strip())
                matrix.account(SUBJECT)
                file_result = matrix.jwt_login(SUBJECT)
                require(
                    file_result.status_code in {200, 403, 500}, "unexpected key file probe status"
                )
                stack.start_matrix("inline")
                assertion_boundaries(matrix)
                evidence(
                    f"PASS Decision 6: jwt_config.secret file path HTTP {file_result.status_code}; "
                    "inline P-256 SubjectPublicKeyInfo PEM HTTP 200"
                )
                stable_device(matrix)
                browser = web_sign_in(matrix, SUBJECT, "WEB-AFTER-EXCHANGE")
                expect(matrix.whoami(browser), 200, "web session after exchange")
                evidence(
                    "PASS create_account -> auth_providers binding -> exchanged member web SSO"
                )
                expired_logout(matrix)
                forwarded_address(matrix)
                jwks = expect(client.get(stack.issuer + OIDC + "/certs"), 200, "realm JWKS")
                captured = grants(stack, client, jwks)
                agent_proofs(matrix)
                stack.start_matrix("off")
                late_logout_flag_off(matrix)
        finally:
            stack.close()
        if args.capture_fixtures:
            write_fixtures(HERE / "fixtures", captured, jwks)
    evidence("PASS disposable Compose project, state and private signing keys removed")


if __name__ == "__main__":
    main()
