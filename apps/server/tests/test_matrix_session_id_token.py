"""ADR-0027 ID profile and IC-8, using ephemeral signers and a pinned synthetic issuer."""

import json
import socket
import ssl
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier, Event
from unittest.mock import MagicMock

import jwt
import pytest
from cryptography.hazmat.primitives.asymmetric import ec, rsa
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat
from test_access_tokens import ISSUER, NOW, frozen_clock as frozen_clock, snapshot

from matrix_session import jwks
from matrix_session.id_token import IdTokenRefusedError, verify_id_token
from matrix_session.jwks import IssuerUnavailableError, JwksCache
from services.identity.access_tokens import (
    TokenVerificationError,
    verify_access_token,
)

METADATA = ISSUER + "/.well-known/openid-configuration"
KEYS = ISSUER + "/protocol/openid-connect/certs"
ABSENT = object()


@pytest.fixture(scope="module")
def signers():
    return {
        "RS256": rsa.generate_private_key(public_exponent=65537, key_size=2048),
        "ES256": ec.generate_private_key(ec.SECP256R1()),
    }


def jwk(algorithm, key):
    method = jwt.get_algorithm_by_name(algorithm)
    return {**json.loads(method.to_jwk(key.public_key())), "kid": algorithm, "alg": algorithm}


@pytest.fixture
def provider(signers):
    return Provider([jwk(alg, key) for alg, key in signers.items()])


class Provider:
    def __init__(self, keys):
        self.keys = keys
        self.metadata = {"issuer": ISSUER, "jwks_uri": KEYS}
        self.calls = []
        self.elapsed = 0
        self.down = False
        self.cache = JwksCache(ISSUER, fetch=self.fetch, clock=lambda: self.elapsed)

    def fetch(self, url, limit):
        self.calls.append(url)
        if self.down:
            raise TimeoutError
        if url == METADATA:
            assert limit == jwks.MAX_METADATA
            return json.dumps(self.metadata).encode()
        assert url == KEYS and limit == jwks.MAX_JWKS
        return json.dumps({"keys": self.keys}).encode()


def token(signers, *, algorithm="RS256", headers=None, **changes):
    payload = {
        "iss": ISSUER,
        "sub": "synthetic-member",
        "typ": "ID",
        "jti": "one-exchange",
        "aud": "kodera-ios",
        "azp": "kodera-ios",
        "iat": NOW,
        "exp": NOW + 300,
        **changes,
    }
    header = {"kid": algorithm, **(headers or {})}
    return jwt.encode(
        {k: v for k, v in payload.items() if v is not ABSENT},
        signers[algorithm],
        algorithm=algorithm,
        headers=header,
    )


def refused(compact, cache):
    with pytest.raises(IdTokenRefusedError, match="^unauthenticated$") as exc:
        verify_id_token(compact, cache=cache)
    assert exc.value.status == 401


@pytest.mark.parametrize("algorithm", ["RS256", "ES256"])
@pytest.mark.parametrize("client", ["kodera-ios", "kodera-android", "kodera-desktop"])
@pytest.mark.parametrize("array", [True, False])
def test_native_id_token(signers, provider, algorithm, client, array):
    changes = {"nonce": "login-nonce"} if array else {}
    compact = token(
        signers,
        algorithm=algorithm,
        headers={"typ": None if array else "JWT"},
        aud=[client] if array else client,
        azp=client,
        **changes,
    )
    evidence = verify_id_token(compact, cache=provider.cache)
    assert (evidence.audience, evidence.subject, evidence.jti) == (
        client,
        "synthetic-member",
        "one-exchange",
    )
    assert (evidence.issuer, evidence.issued_at, evidence.expires_at) == (ISSUER, NOW, NOW + 300)
    assert provider.calls == [METADATA, KEYS]
    with pytest.raises(TokenVerificationError):
        verify_access_token(compact, admitted=snapshot(provider.keys))


INVALID_CLAIMS: dict[str, list[object]] = {
    "iss": [ABSENT, ISSUER + "/"],
    "typ": [ABSENT, "Bearer", "Refresh", "Logout"],
    "events": [{}, None],
    "aud": [
        ABSENT,
        "kodera-server",
        [],
        ["kodera-ios", "kodera-ios"],
        ["kodera-ios", "kodera-android"],
        [False],
    ],
    "azp": [ABSENT, "kodera-android", ["kodera-ios"]],
    "sub": [ABSENT, "", 1],
    "jti": [ABSENT, "", []],
    "iat": [ABSENT, NOW + 31, str(NOW), True],
    "exp": [ABSENT, NOW + 601, str(NOW), float(NOW + 300)],
    "nbf": [NOW + 31, True, None, str(NOW)],
}


@pytest.mark.parametrize(
    ("name", "value"),
    [(name, value) for name, values in INVALID_CLAIMS.items() for value in values],
)
def test_payload_refusals(provider, signers, name, value):
    refused(token(signers, **{name: value}), provider.cache)
    if name == "iss":
        assert provider.calls == []


@pytest.mark.parametrize(
    "changes",
    [
        {"iat": NOW - 301, "exp": NOW + 299},
        {"iat": NOW - 1, "exp": NOW},
        {"iat": NOW + 10, "exp": NOW + 10},
        {"nbf": NOW + 10, "exp": NOW + 10},
        {"iat": NOW - 300, "exp": NOW + 301},
    ],
)
def test_time_order_and_expiry(provider, signers, changes):
    refused(token(signers, **changes), provider.cache)


@pytest.mark.parametrize(
    "changes",
    [
        {"iat": NOW - 300, "exp": NOW + 300},
        {"iat": NOW + 30},
        {"nbf": NOW + 30},
    ],
)
def test_inclusive_time_limits(provider, signers, changes):
    verify_id_token(token(signers, **changes), cache=provider.cache)


@pytest.mark.parametrize(
    "headers",
    [
        {"typ": "at+jwt"},
        {"kid": " "},
        {"kid": ABSENT},
        {"alg": ABSENT},
        {"typ": None},
        {"jwk": {}},
        {"jku": KEYS},
        {"x5c": []},
        {"x5u": KEYS},
        {"crit": []},
        {"b64": True},
    ],
)
def test_header_refusals_before_lookup(provider, signers, headers):
    # The encoder normalises some JOSE fields. Supply the header bytes to the parser directly.
    parts = token(signers).split(".")
    header = {"alg": "RS256", "kid": "RS256", **headers}
    raw = json.dumps({k: v for k, v in header.items() if v is not ABSENT}).encode()
    parts[0] = jwt.utils.base64url_encode(raw).decode()
    refused(".".join(parts), provider.cache)
    assert provider.calls == []


@pytest.mark.parametrize(("segment", "member"), [(0, b'"kid":"RS256"'), (1, b'"typ":"ID"')])
def test_duplicate_json_members_refused_before_lookup(provider, signers, segment, member):
    parts = token(signers).split(".")
    raw = jwt.utils.base64url_decode(parts[segment])
    parts[segment] = jwt.utils.base64url_encode(b"{" + member + b"," + raw[1:]).decode()
    refused(".".join(parts), provider.cache)
    assert provider.calls == []


@pytest.mark.parametrize(
    "changes",
    [
        {
            "typ": "Logout",
            "events": {"http://schemas.openid.net/event/backchannel-logout": {}},
            "sid": "synthetic-session",
            "exp": ABSENT,
        },
        {
            "typ": "Refresh",
            "aud": ISSUER,
            "scope": "openid offline_access",
            "sid": "synthetic-session",
        },
    ],
)
def test_synthetic_keycloak_logout_and_refresh(provider, signers, changes):
    refused(token(signers, **changes), provider.cache)
    assert provider.calls == []


def test_unknown_kid_wrong_signature_and_unapproved_algorithms(provider, signers):
    refused(token(signers, headers={"kid": "unknown"}), provider.cache)
    refused(token(signers, algorithm="ES256", headers={"kid": "RS256"}), provider.cache)
    other = {"ES256": ec.generate_private_key(ec.SECP256R1())}
    refused(token(other, algorithm="ES256"), provider.cache)
    payload = jwt.decode(token(signers), options={"verify_signature": False})
    public = (
        signers["ES256"].public_key().public_bytes(Encoding.X962, PublicFormat.UncompressedPoint)
    )
    for alg, key in [("none", None), ("HS256", public)]:
        refused(jwt.encode(payload, key, algorithm=alg, headers={"kid": "ES256"}), provider.cache)


@pytest.mark.parametrize(
    "change",
    [
        {"use": "enc"},
        {"use": "other"},
        {"use": None},
        {"kty": "EC"},
        {"alg": "ES256"},
        {"alg": "RS512"},
        {"key_ops": ["encrypt"]},
        {"d": "private-field"},
    ],
)
def test_ineligible_key_is_never_used(provider, signers, change):
    provider.keys[0].update(change)
    refused(token(signers), provider.cache)
    verify_id_token(token(signers, algorithm="ES256"), cache=provider.cache)


def test_wrong_ec_curve_small_rsa_and_duplicate_kid(signers):
    small = rsa.generate_private_key(public_exponent=65537, key_size=1024)  # noqa: S505 - rejection fixture
    wrong_curve = ec.generate_private_key(ec.SECP384R1())
    for key in [jwk("RS256", small), jwk("ES256", wrong_curve)]:
        with pytest.raises(IssuerUnavailableError):
            Provider([key]).cache.signing_key(key["kid"], key["alg"])
    key = jwk("RS256", signers["RS256"])
    other = jwk("ES256", signers["ES256"])
    refused(token(signers), Provider([key, key, other]).cache)
    verify_id_token(token(signers), cache=Provider([{**key, "use": "sig"}]).cache)


def test_concurrent_unknown_kids_share_one_refetch_per_minute(provider, signers):
    compact = token(signers)
    start = Barrier(12)
    fetching, release = Event(), Event()

    def fetch(url, limit):
        fetching.set()
        assert release.wait(5)
        return provider.fetch(url, limit)

    # Prime a cache with the gated transport, then hold its first unknown-key fetch in flight.
    cache = JwksCache(ISSUER, fetch=fetch, clock=lambda: provider.elapsed)
    release.set()
    verify_id_token(compact, cache=cache)
    release.clear()
    fetching.clear()
    provider.calls.clear()
    provider.elapsed += 60

    def miss(number):
        start.wait(timeout=5)
        with pytest.raises(TokenVerificationError):
            cache.signing_key(f"unknown-{number}", "RS256")

    with ThreadPoolExecutor(max_workers=12) as pool:
        futures = [pool.submit(miss, number) for number in range(12)]
        try:
            assert fetching.wait(5)
        finally:
            release.set()
        for future in futures:
            future.result(timeout=5)
    assert provider.calls == [KEYS]
    provider.elapsed += 59
    for number in range(100):
        with pytest.raises(TokenVerificationError):
            cache.signing_key(f"more-{number}", "RS256")
    assert provider.calls == [KEYS]
    provider.keys[0]["kid"] = "rotated"
    provider.elapsed += 1
    verify_id_token(token(signers, headers={"kid": "rotated"}), cache=cache)
    refused(compact, cache)
    assert provider.calls == [KEYS, KEYS]


def test_normal_ttl_and_removed_key(provider, signers):
    compact = token(signers)
    verify_id_token(compact, cache=provider.cache)
    provider.elapsed = 500
    refused(token(signers, headers={"kid": "unknown"}), provider.cache)
    provider.keys.pop(0)
    provider.elapsed = 599
    verify_id_token(compact, cache=provider.cache)
    assert provider.calls == [METADATA, KEYS, KEYS]
    provider.elapsed = 600
    refused(compact, provider.cache)
    assert provider.calls == [METADATA, KEYS, KEYS, METADATA, KEYS]


def test_stale_horizon_and_failed_refresh_cooldown(provider, signers):
    compact = token(signers)
    verify_id_token(compact, cache=provider.cache)
    provider.down = True
    provider.elapsed = 600
    verify_id_token(compact, cache=provider.cache)
    # Expired discovery fails closed even when a key endpoint was previously validated.
    assert provider.calls == [METADATA, KEYS, METADATA]
    provider.elapsed = 86400
    verify_id_token(compact, cache=provider.cache)
    provider.elapsed += 1
    with pytest.raises(IssuerUnavailableError, match="^exchange unavailable$") as exc:
        verify_id_token(compact, cache=provider.cache)
    assert exc.value.status == 503
    provider.down = False
    provider.elapsed += 59
    verify_id_token(compact, cache=provider.cache)


@pytest.mark.parametrize("failure", [TimeoutError, RuntimeError])
def test_unknown_kid_outage_and_recovery(provider, signers, monkeypatch, failure):
    verify_id_token(token(signers), cache=provider.cache)
    unknown = token(signers, headers={"kid": "unknown"})
    provider.elapsed = jwks.REFETCH_INTERVAL

    def fail(url, limit):
        provider.elapsed += 7
        raise failure()

    transport = MagicMock(side_effect=fail)
    monkeypatch.setattr(provider.cache, "_fetch", transport)
    for elapsed in (60, 67, 126):
        provider.elapsed = elapsed
        with pytest.raises(IssuerUnavailableError) as exc:
            verify_id_token(unknown, cache=provider.cache)
        assert exc.value.status == 503
        transport.assert_called_once_with(KEYS, jwks.MAX_JWKS)

    transport.side_effect = provider.fetch
    provider.elapsed = 127
    refused(unknown, provider.cache)
    provider.elapsed += 59
    refused(unknown, provider.cache)
    assert transport.call_count == 2


@pytest.mark.parametrize("replacement", ["empty", "enc", "duplicate"])
def test_unusable_jwks_preserves_original_stale_horizon(provider, signers, replacement):
    compact = token(signers)
    verify_id_token(compact, cache=provider.cache)
    key = provider.keys[0]
    provider.keys = {"empty": [], "enc": [{**key, "use": "enc"}], "duplicate": [key, key]}[
        replacement
    ]
    with pytest.raises(IssuerUnavailableError):
        JwksCache(ISSUER, fetch=provider.fetch).signing_key("RS256", "RS256")
    provider.elapsed = jwks.MAX_AGE
    verify_id_token(compact, cache=provider.cache)
    with pytest.raises(IssuerUnavailableError):
        provider.cache.signing_key("unknown", "RS256")
    provider.elapsed += 1
    with pytest.raises(IssuerUnavailableError):
        verify_id_token(compact, cache=provider.cache)
    assert provider.calls == [METADATA, KEYS] * 3


@pytest.mark.parametrize("host", ["127.0.0.1", "169.254.169.254", "[::1]", "127.1", "2130706433"])
def test_ip_literal_issuer_is_rejected(host):
    with pytest.raises(ValueError):
        JwksCache(f"https://{host}/realm")


@pytest.mark.parametrize(
    "endpoint",
    [
        "http://identity.invalid/k",
        "//identity.invalid/k",
        "https://other.test/k",
        "https://identity.invalid:444/k",
        "https://user@identity.invalid/k",
        KEYS + "?q",
        KEYS + "#fragment",
        KEYS + "/../k",
        KEYS + "/%2f",
        KEYS + "\n",
        "https://identity.invalid\\@other.test/k",
        None,
    ],
)
def test_untrusted_discovery_destination_never_fetched(provider, signers, endpoint):
    provider.metadata["jwks_uri"] = endpoint
    with pytest.raises(IssuerUnavailableError):
        verify_id_token(token(signers), cache=provider.cache)
    assert provider.calls == [METADATA]


def test_pinned_issuer_and_discovery_issuer_must_be_valid(provider, signers):
    with pytest.raises(ValueError):
        JwksCache(ISSUER.replace("https:", "http:"))
    provider.metadata["issuer"] = ISSUER + "/other"
    with pytest.raises(IssuerUnavailableError):
        verify_id_token(token(signers), cache=provider.cache)
    assert provider.calls == [METADATA]


def test_direct_transport_discovers_and_reads_pinned_keys(monkeypatch, provider, signers):
    connect = MagicMock()
    monkeypatch.setattr(jwks, "HTTPSConnection", connect)
    conn = connect.return_value
    response = conn.getresponse.return_value.__enter__.return_value
    response.status, response.length = 200, None
    response.read.side_effect = [
        json.dumps(provider.metadata).encode(),
        json.dumps({"keys": provider.keys}).encode(),
    ]
    verify_id_token(token(signers), cache=JwksCache(ISSUER))
    assert [call.args[:2] for call in conn.request.call_args_list] == [
        ("GET", "/realms/synthetic/.well-known/openid-configuration"),
        ("GET", "/realms/synthetic/protocol/openid-connect/certs"),
    ]
    assert [call.args for call in response.read.call_args_list] == [(65537,), (262145,)]


def test_discovery_and_keys_share_one_deadline(monkeypatch, provider, signers):
    conn = MagicMock()
    monkeypatch.setattr(jwks, "HTTPSConnection", MagicMock(return_value=conn))
    monkeypatch.setattr(jwks, "time", MagicMock(monotonic=lambda: provider.elapsed))
    response = conn.getresponse.return_value.__enter__.return_value
    response.status, response.length = 200, None
    bodies = iter([provider.metadata, {"keys": provider.keys}])

    def read(limit):
        provider.elapsed += 2
        return json.dumps(next(bodies)).encode()

    response.read.side_effect = read
    with pytest.raises(IssuerUnavailableError):
        verify_id_token(token(signers), cache=JwksCache(ISSUER))
    assert response.read.call_count == 2


@pytest.mark.parametrize("age", [jwks.REFETCH_INTERVAL, jwks.TTL])
def test_known_key_verifies_while_dns_is_stalled(monkeypatch, provider, signers, age):
    compact = token(signers)
    verify_id_token(compact, cache=provider.cache)
    provider.elapsed = age
    entered, release = Event(), Event()

    def stalled_dns(*args, **kwargs):
        entered.set()
        release.wait(5)
        raise OSError("lookup failed")

    resolver = MagicMock(side_effect=stalled_dns)
    monkeypatch.setattr(socket, "getaddrinfo", resolver)
    monkeypatch.setattr(jwks, "HTTP_TIMEOUT", 0.6)
    monkeypatch.setattr(provider.cache, "_fetch", None)
    with ThreadPoolExecutor(max_workers=2) as pool:
        miss = pool.submit(provider.cache.signing_key, "unknown", "RS256")
        try:
            assert entered.wait(1)
            hit = pool.submit(verify_id_token, compact, cache=provider.cache)
            assert hit.result(timeout=0.3).issuer == ISSUER
            assert not miss.done()
            with pytest.raises(IssuerUnavailableError):
                miss.result(timeout=1)
            provider.elapsed += jwks.REFETCH_INTERVAL
            with pytest.raises(IssuerUnavailableError):
                provider.cache.signing_key("unknown", "RS256")
            resolver.assert_called_once()
        finally:
            release.set()
            with jwks._transport_lock:
                pass  # The resolver has unwound before the next test starts.


@pytest.mark.parametrize("stage", ["connect", "getresponse"])
def test_deadline_interrupts_tls_read(monkeypatch, stage):
    conn = MagicMock()
    monkeypatch.setattr(jwks, "HTTPSConnection", MagicMock(return_value=conn))
    monkeypatch.setattr(jwks, "HTTP_TIMEOUT", 0.2)
    client, peer = socket.socketpair()
    context = ssl.create_default_context()
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    with (
        peer,
        context.wrap_socket(
            client, server_hostname="identity.invalid", do_handshake_on_connect=False
        ) as tls,
    ):
        conn.sock = tls
        tls_shutdown = MagicMock(wraps=tls.shutdown)
        monkeypatch.setattr(tls, "shutdown", tls_shutdown)
        read_ended = Event()

        def stalled():
            if stage == "getresponse":
                conn.sock = None  # HTTPConnection may detach a response's socket.
            assert tls.read(1) == b""  # Descriptor shutdown ends the blocking TLS read.
            read_ended.set()
            raise OSError("peer closed")

        getattr(conn, stage).side_effect = stalled
        with pytest.raises(IssuerUnavailableError):
            jwks._fetch(KEYS, 100)
        assert read_ended.wait(1)
        tls_shutdown.assert_not_called()
        with jwks._transport_lock:
            conn.close.assert_called_once()


@pytest.mark.parametrize(
    ("status", "length", "body"),
    [
        (302, 0, b""),
        (500, 0, b""),
        (200, 101, b""),
        (200, None, b"a" * 101),
        (200, 80, b"short"),
    ],
)
def test_transport_rejects_redirects_errors_and_large_bodies(monkeypatch, status, length, body):
    connect = MagicMock()
    monkeypatch.setattr(jwks, "HTTPSConnection", connect)
    response = connect.return_value.getresponse.return_value.__enter__.return_value
    response.status, response.length = status, length
    response.read.return_value = body
    with pytest.raises(IssuerUnavailableError):
        jwks._fetch(KEYS, 100)
    connect.assert_called_once()
    assert connect.call_args.args == ("identity.invalid",)
    assert 0 < connect.call_args.kwargs["timeout"] <= jwks.HTTP_TIMEOUT
    connect.return_value.request.assert_called_once()
    connect.return_value.close.assert_called_once()
    if status == 200 and (length is None or length <= 100):
        response.read.assert_called_once_with(101)
    else:
        response.read.assert_not_called()
