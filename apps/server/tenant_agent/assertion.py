"""The login assertion the agent signs for `matrix-session` (ADR-0027, "How it signs in").

The agent holds the private half of one ES256 (P-256) key, generated on the VM and readable only
by the agent's process (FL2). It signs an assertion only for a localpart that passes the signing
rule (IC-12). Nothing here logs: neither the key, nor an assertion, nor its `jti`.
"""

import hashlib
import os
import re
import secrets
import stat
import time
from pathlib import Path

import jwt
from cryptography.exceptions import UnsupportedAlgorithm
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec

ISSUER = "kodera-matrix-session"
LIFETIME_S = 30
# The agent's own account and room-access's: never signed for, whatever the input.
RESERVED_LOCALPARTS = frozenset({"kodera-agent", "kodera-rooms"})
_CANONICAL_UUID = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
_MAX_KEY_BYTES = 16 * 1024


class SigningKeyError(Exception):
    """The configured key is unusable. The message never carries key material."""


class SigningRefusedError(Exception):
    """The localpart fails the signing rule. The message names the rule, never the values."""


def require_signable(localpart: str, sub: str) -> None:
    """IC-12: a canonical lowercase UUID equal to the lowercased `sub`, and no reserved account."""
    if not isinstance(localpart, str) or not isinstance(sub, str):
        raise SigningRefusedError("localpart and sub must be strings")
    if localpart in RESERVED_LOCALPARTS:
        raise SigningRefusedError("the localpart is a reserved service account")
    if _CANONICAL_UUID.fullmatch(localpart) is None:
        raise SigningRefusedError("the localpart is not a canonical lowercase UUID")
    if localpart != sub.lower():
        raise SigningRefusedError("the localpart does not equal the lowercased sub")


def _read_owner_only(path: Path) -> bytearray:
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_CLOEXEC", 0)
    try:
        fd = os.open(path, flags | getattr(os, "O_NONBLOCK", 0))
    except OSError as error:
        # O_NOFOLLOW makes a symlink fail here (ELOOP): the key is never reached through a link.
        raise SigningKeyError(f"the signing key cannot be opened: {error.strerror}") from None
    try:
        info = os.fstat(fd)
        if not stat.S_ISREG(info.st_mode):
            raise SigningKeyError("the signing key is not a regular file")
        if info.st_uid != os.geteuid():
            raise SigningKeyError("the signing key is not owned by the agent's user")
        if stat.S_IMODE(info.st_mode) & 0o077:
            raise SigningKeyError("the signing key is accessible to its group or to others")
        if info.st_size > _MAX_KEY_BYTES:
            raise SigningKeyError("the signing key file is too large")
        data = bytearray()
        while chunk := os.read(fd, _MAX_KEY_BYTES + 1 - len(data)):
            data += chunk
            if len(data) > _MAX_KEY_BYTES:
                data[:] = b"\0" * len(data)
                raise SigningKeyError("the signing key file is too large")
        return data
    finally:
        os.close(fd)


def public_key_fingerprint(key: ec.EllipticCurvePublicKey) -> str:
    """SHA-256 of the SubjectPublicKeyInfo DER, lowercase hex: what the device ledger records."""
    der = key.public_bytes(
        serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo
    )
    return hashlib.sha256(der).hexdigest()


class Signer:
    """Signs login assertions with the VM's ES256 key for one homeserver."""

    __slots__ = ("_key", "audience", "fingerprint")

    def __init__(self, key: ec.EllipticCurvePrivateKey, server_name: str) -> None:
        if not isinstance(key, ec.EllipticCurvePrivateKey):
            raise SigningKeyError("the signing key is not a P-256 private key")
        curve = key.curve
        if not isinstance(curve, ec.SECP256R1):
            raise SigningKeyError("the signing key is not a P-256 private key")
        if not server_name or any(c.isspace() for c in server_name):
            raise SigningKeyError("the homeserver name is required")
        self._key = key
        self.audience = f"synapse:{server_name}"
        self.fingerprint = public_key_fingerprint(key.public_key())

    @classmethod
    def load(cls, path: Path, server_name: str) -> "Signer":
        data = _read_owner_only(path)
        try:
            key = serialization.load_pem_private_key(data, password=None)
        except (ValueError, TypeError, OverflowError):
            raise SigningKeyError("the signing key is not an unencrypted PEM private key") from None
        except UnsupportedAlgorithm:
            raise SigningKeyError("the signing key is not a P-256 private key") from None
        finally:
            data[:] = b"\0" * len(data)
        if not isinstance(key, ec.EllipticCurvePrivateKey):
            raise SigningKeyError("the signing key is not a P-256 private key")
        return cls(key, server_name)

    def __repr__(self) -> str:
        return f"Signer(audience={self.audience!r}, fingerprint={self.fingerprint!r})"

    def sign(self, *, localpart: str, sub: str, now: int | None = None) -> str:
        """The assertion for `localpart`, refused unless the signing rule holds."""
        require_signable(localpart, sub)
        iat = int(time.time()) if now is None else int(now)
        claims = {
            "iss": ISSUER,
            "aud": self.audience,
            "sub": localpart,
            "iat": iat,
            "nbf": iat,
            "exp": iat + LIFETIME_S,
            "jti": secrets.token_urlsafe(32),
        }
        return jwt.encode(claims, self._key, algorithm="ES256", headers={"typ": "JWT"})
