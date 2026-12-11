"""Verify the realm credential for one native Matrix session exchange (ADR-0027)."""

import time
from dataclasses import dataclass

import jwt

from services.identity.access_tokens import (
    TokenVerificationError,
    parse_compact_token,
    signing_header,
)

from .jwks import JwksCache

NATIVE_CLIENTS = ("kodera-ios", "kodera-android", "kodera-desktop")


class IdTokenRefusedError(Exception):
    status = 401

    def __init__(self) -> None:
        super().__init__("unauthenticated")


@dataclass(frozen=True, slots=True, repr=False)
class VerifiedIdToken:
    issuer: str
    subject: str
    audience: str
    jti: str
    issued_at: int
    expires_at: int


def verify_id_token(compact: str, *, cache: JwksCache) -> VerifiedIdToken:
    try:
        header, payload = parse_compact_token(compact)
        algorithm, kid = signing_header(header)
        if (
            header.get("typ", "JWT") != "JWT"
            or payload.get("iss") != cache.issuer
            or payload.get("typ") != "ID"
            or "events" in payload
        ):
            raise IdTokenRefusedError()
        audience = payload["aud"]
        if isinstance(audience, list) and len(audience) == 1:
            audience = audience[0]
        if audience not in NATIVE_CLIENTS or payload.get("azp") != audience:
            raise IdTokenRefusedError()
        sub, jti = payload["sub"], payload["jti"]
        if not isinstance(sub, str) or not sub or not isinstance(jti, str) or not jti:
            raise IdTokenRefusedError()
        iat, exp = payload["iat"], payload["exp"]
        if type(iat) is not int or type(exp) is not int or not 0 < exp - iat <= 600:
            raise IdTokenRefusedError()
        key = cache.signing_key(kid, algorithm)
        # Verify the exact compact signing input. Claim types and times follow the ID profile.
        jwt.api_jws.decode_complete(compact, key=key, algorithms=[algorithm])
        now = time.time()
        if exp <= now or iat < now - 300 or iat > now + 30:
            raise IdTokenRefusedError()
        if "nbf" in payload:
            nbf = payload["nbf"]
            if type(nbf) is not int or nbf >= exp or nbf > now + 30:
                raise IdTokenRefusedError()
        return VerifiedIdToken(cache.issuer, sub, audience, jti, iat, exp)
    except (
        TokenVerificationError,
        jwt.PyJWTError,
        ValueError,
        KeyError,
        TypeError,
        RecursionError,
    ):
        raise IdTokenRefusedError() from None
