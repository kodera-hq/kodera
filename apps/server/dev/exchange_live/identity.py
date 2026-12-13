"""Obtain and verify tokens from the disposable Keycloak realm."""

from __future__ import annotations

import html
import json
import re
import time
from pathlib import Path
from urllib.parse import parse_qs, urljoin, urlsplit

import httpx
import jwt

from .matrix import Matrix, Session, user
from .stack import CLIENT, NATIVE, SUBJECT, USERNAME, Stack, evidence, expect, require

OIDC = "/protocol/openid-connect"
CALLBACK = "http://127.0.0.1/exchange-proof"


def _key(jwks: dict, compact: str) -> jwt.PyJWK:
    header = jwt.get_unverified_header(compact)
    keys = [key for key in jwks["keys"] if key["kid"] == header["kid"]]
    require(len(keys) == 1, "token did not select one public realm key")
    result = jwt.PyJWK.from_dict(keys[0])
    require(result.algorithm_name == "RS256", "unexpected realm signing algorithm")
    return result


def decode(stack: Stack, jwks: dict, compact: str) -> dict:
    return jwt.decode(
        compact, _key(jwks, compact), algorithms=["RS256"], issuer=stack.issuer, audience=NATIVE
    )


def grants(stack: Stack, client: httpx.Client, jwks: dict) -> dict[str, str]:
    endpoint = stack.issuer + OIDC + "/token"
    captures = {}
    online_refresh = ""
    for mode, scope in (("online", "openid"), ("offline", "openid offline_access")):
        issued = expect(
            client.post(
                endpoint,
                data={
                    "client_id": NATIVE,
                    "grant_type": "password",
                    "username": USERNAME,
                    "password": stack.password,
                    "scope": scope,
                },
            ),
            200,
            f"Keycloak {mode} grant",
        )
        refreshed = expect(
            client.post(
                endpoint,
                data={
                    "client_id": NATIVE,
                    "grant_type": "refresh_token",
                    "refresh_token": issued["refresh_token"],
                },
            ),
            200,
            f"Keycloak {mode} refresh",
        )
        compact = refreshed["id_token"]
        claims = decode(stack, jwks, compact)
        previous = decode(stack, jwks, issued["id_token"])
        require(
            claims["typ"] == "ID"
            and claims["sub"] == SUBJECT
            and claims["azp"] == NATIVE
            and bool(claims["jti"])
            and claims["jti"] != previous["jti"],
            f"Keycloak {mode} refreshed ID token claims",
        )
        refresh_type = jwt.decode(issued["refresh_token"], options={"verify_signature": False})[
            "typ"
        ]
        require(refresh_type == ("Offline" if mode == "offline" else "Refresh"), "grant type")
        captures[mode] = compact
        if mode == "online":
            online_refresh = refreshed["refresh_token"]
        evidence(f"PASS Keycloak {mode} refresh: typ=ID, jti present and rotated, azp={NATIVE}")

    expect(
        client.post(
            stack.issuer + OIDC + "/logout",
            data={"client_id": NATIVE, "refresh_token": online_refresh},
        ),
        204,
        "Keycloak online session logout",
    )
    for _ in range(20):
        compact = stack.compose(
            "exec",
            "-T",
            "receiver",
            "sh",
            "-c",
            "if test -s /capture/logout.jwt; then cat /capture/logout.jwt; fi",
            capture=True,
        ).strip()
        if compact:
            break
        time.sleep(0.25)
    else:
        raise RuntimeError("no back-channel logout token from Keycloak")
    logout = decode(stack, jwks, compact)
    require(
        logout["typ"] == "Logout" and bool(logout["jti"]) and ("sid" in logout or "sub" in logout),
        "Keycloak logout token claims",
    )
    require(
        "http://schemas.openid.net/event/backchannel-logout" in logout["events"],
        "back-channel logout event missing",
    )
    captures["logout"] = compact
    evidence("PASS Keycloak back-channel: verified signature and typ=Logout")
    return captures


def web_sign_in(matrix: Matrix, subject: str, device: str, *, username: str = USERNAME) -> Session:
    stack = matrix.stack
    # Follow the browser's real cookie and redirect flow up to the mock client's callback.
    with httpx.Client(trust_env=False, timeout=10) as browser:
        start = browser.get(
            stack.matrix + CLIENT + "/login/sso/redirect",
            params={"redirectUrl": CALLBACK},
        )
        require(start.is_redirect, "Synapse did not redirect to realm sign-in")
        page = browser.get(start.headers["location"], follow_redirects=True)
        form = re.search(r'<form\b[^>]*\baction="([^"]+)"', page.text)
        if form is None:
            raise RuntimeError("Keycloak browser login form missing")
        action = urljoin(str(page.url), html.unescape(form[1]))
        require(urlsplit(action)[:2] == urlsplit(stack.issuer)[:2], "foreign form target")
        # Keycloak treats loopback as a secure browser context. CookieJar does not.
        # The only cleartext origins in this flow are the two local stack listeners.
        for cookie in browser.cookies.jar:
            if cookie.domain == "127.0.0.1":
                cookie.secure = False
        response = browser.post(action, data={"username": username, "password": stack.password})
        require(
            response.is_redirect, f"Keycloak browser sign-in returned HTTP {response.status_code}"
        )
        location = response.headers["location"]
        require(location.startswith(stack.matrix + "/"), "foreign OIDC callback")
        callback = browser.get(location)
        require(callback.is_redirect, "Synapse did not complete OIDC sign-in")
        client_callback = callback.headers["location"]
        require(
            client_callback.partition("?")[0] == CALLBACK,
            "Synapse did not return to the test client",
        )
        token = parse_qs(urlsplit(client_callback).query)["loginToken"][0]
    result = matrix.ok(
        "POST",
        CLIENT + "/login",
        {"type": "m.login.token", "token": token, "device_id": device, "refresh_token": True},
    )
    require(result["user_id"] == user(subject) and result["device_id"] == device, "web binding")
    return Session(
        result["user_id"], result["device_id"], result["access_token"], result["refresh_token"]
    )


def write_fixtures(directory: Path, captures: dict[str, str], jwks: dict) -> None:
    private_fields = {"d", "p", "q", "dp", "dq", "qi", "oth", "k"}
    require(not any(private_fields & key.keys() for key in jwks["keys"]), "non-public JWKS")
    directory.mkdir(exist_ok=True)
    (directory / "keycloak-jwks.json").write_text(json.dumps(jwks, indent=2) + "\n")
    (directory / "keycloak-tokens.json").write_text(json.dumps(captures, indent=2) + "\n")
