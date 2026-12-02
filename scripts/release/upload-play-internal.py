#!/usr/bin/env python3
"""Upload a signed Android App Bundle (.aab) to Google Play Internal Track.

Uses only Python 3 standard library + system `openssl` so CI runners require no
third-party Python packages to authenticate with a Google Play Service Account
JSON key and execute an atomic Android Publisher v3 Edits transaction:
  1. Exchange RS256-signed Service Account JWT at `token_uri` for a short-lived
     OAuth2 bearer token scoped to `androidpublisher`.
  2. Create a Play Console Edit (`POST .../applications/{package}/edits`).
  3. Upload the `.aab` (`POST .../upload/.../edits/{id}/bundles?uploadType=media`).
  4. Assign the returned `versionCode` to the `internal` track (`PUT .../tracks/internal`).
  5. Commit the Edit (`POST .../edits/{id}:commit`).

Usage:
  python3 scripts/release/upload-play-internal.py \
    --aab path/to/kodera-android.aab \
    --package io.kodera.app \
    --release-status draft
  python3 scripts/release/upload-play-internal.py --selftest
"""

from __future__ import annotations

import argparse
import base64
import http.server
import json
import os
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

ANDROID_PUBLISHER_SCOPE = "https://www.googleapis.com/auth/androidpublisher"
DEFAULT_API_ROOT = "https://androidpublisher.googleapis.com"
ALLOWED_PACKAGE = "io.kodera.app"
ALLOWED_TRACK = "internal"
ALLOWED_STATUSES = ("draft", "completed")


def _b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def sign_rs256_jwt(client_email: str, private_key_pem: str, token_uri: str, now: int | None = None) -> str:
    issued_at = int(time.time()) if now is None else now
    header = _b64url(json.dumps({"alg": "RS256", "typ": "JWT"}, separators=(",", ":")).encode("utf-8"))
    claims = _b64url(
        json.dumps(
            {
                "iss": client_email,
                "scope": ANDROID_PUBLISHER_SCOPE,
                "aud": token_uri,
                "iat": issued_at,
                "exp": issued_at + 300,
            },
            separators=(",", ":"),
        ).encode("utf-8")
    )
    signing_input = f"{header}.{claims}".encode("ascii")
    with tempfile.NamedTemporaryFile("w", suffix=".pem", delete=False, encoding="utf-8") as key_file:
        os.chmod(key_file.name, 0o600)
        key_file.write(private_key_pem)
        key_path = key_file.name
    try:
        proc = subprocess.run(
            ["openssl", "dgst", "-sha256", "-sign", key_path],
            input=signing_input,
            capture_output=True,
            check=True,
        )
    finally:
        try:
            os.unlink(key_path)
        except OSError:
            pass
    return f"{header}.{claims}.{_b64url(proc.stdout)}"


def _http_json(
    method: str,
    url: str,
    *,
    headers: dict[str, str],
    body: bytes | None = None,
    timeout: int = 120,
) -> dict:
    req = urllib.request.Request(url, data=body, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8")
            return json.loads(raw) if raw.strip() else {}
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode("utf-8", "replace")[:400]
        raise RuntimeError(f"{method} {url} failed with HTTP {exc.code}: {detail}") from exc


def exchange_access_token(service_account: dict) -> str:
    client_email = str(service_account.get("client_email") or "").strip()
    private_key = str(service_account.get("private_key") or "").strip()
    token_uri = str(service_account.get("token_uri") or "https://oauth2.googleapis.com/token").strip()
    if not client_email or "BEGIN" not in private_key:
        raise ValueError("Service account JSON lacks client_email or PEM private_key")
    assertion = sign_rs256_jwt(client_email, private_key, token_uri)
    payload = urllib.parse.urlencode(
        {
            "grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer",
            "assertion": assertion,
        }
    ).encode("ascii")
    token_resp = _http_json(
        "POST",
        token_uri,
        headers={"Content-Type": "application/x-www-form-urlencoded"},
        body=payload,
        timeout=30,
    )
    access_token = str(token_resp.get("access_token") or "").strip()
    if not access_token:
        raise RuntimeError("OAuth2 token response omitted access_token")
    return access_token


def upload_bundle_to_internal_track(
    *,
    aab_path: Path,
    package_name: str,
    release_status: str,
    service_account: dict,
    api_root: str = DEFAULT_API_ROOT,
) -> dict:
    if package_name != ALLOWED_PACKAGE:
        raise ValueError(f"Refusing unexpected Android applicationId '{package_name}' (expected '{ALLOWED_PACKAGE}')")
    if release_status not in ALLOWED_STATUSES:
        raise ValueError(f"Unsupported Play release status '{release_status}'")
    if not aab_path.is_file() or aab_path.stat().st_size < 64:
        raise ValueError(f"AAB file '{aab_path}' is missing or empty")
    aab_bytes = aab_path.read_bytes()
    if aab_bytes[:4] != b"PK\x03\x04":
        raise ValueError(f"AAB file '{aab_path}' is not a valid ZIP/App Bundle archive")

    token = exchange_access_token(service_account)
    auth_json_headers = {
        "Authorization": f"Bearer {token}",
        "Content-Type": "application/json",
    }
    root = api_root.rstrip("/")
    pkg = urllib.parse.quote(package_name, safe="")

    edit = _http_json(
        "POST",
        f"{root}/androidpublisher/v3/applications/{pkg}/edits",
        headers=auth_json_headers,
        body=b"{}",
    )
    edit_id = str(edit.get("id") or "").strip()
    if not edit_id:
        raise RuntimeError("Play Edits API did not return an edit id")

    bundle = _http_json(
        "POST",
        f"{root}/upload/androidpublisher/v3/applications/{pkg}/edits/{urllib.parse.quote(edit_id, safe='')}/bundles?uploadType=media",
        headers={
            "Authorization": f"Bearer {token}",
            "Content-Type": "application/octet-stream",
        },
        body=aab_bytes,
        timeout=300,
    )
    version_code = bundle.get("versionCode")
    if not isinstance(version_code, int) or version_code < 1:
        raise RuntimeError(f"Play bundle upload returned invalid versionCode: {version_code!r}")

    track_body = json.dumps(
        {
            "track": ALLOWED_TRACK,
            "releases": [
                {
                    "status": release_status,
                    "versionCodes": [str(version_code)],
                }
            ],
        }
    ).encode("utf-8")
    _http_json(
        "PUT",
        f"{root}/androidpublisher/v3/applications/{pkg}/edits/{urllib.parse.quote(edit_id, safe='')}/tracks/{ALLOWED_TRACK}",
        headers=auth_json_headers,
        body=track_body,
    )
    _http_json(
        "POST",
        f"{root}/androidpublisher/v3/applications/{pkg}/edits/{urllib.parse.quote(edit_id, safe='')}:commit",
        headers=auth_json_headers,
        body=b"",
    )
    return {
        "package": package_name,
        "track": ALLOWED_TRACK,
        "status": release_status,
        "editId": edit_id,
        "versionCode": version_code,
    }


def _load_service_account_from_env() -> dict:
    raw_b64 = os.environ.get("GOOGLE_PLAY_SERVICE_ACCOUNT_JSON_B64", "").strip()
    raw_json = os.environ.get("GOOGLE_PLAY_SERVICE_ACCOUNT_JSON", "").strip()
    if raw_b64:
        decoded = base64.b64decode("".join(raw_b64.split())).decode("utf-8")
        return json.loads(decoded)
    if raw_json:
        return json.loads(raw_json)
    raise RuntimeError(
        "Missing GOOGLE_PLAY_SERVICE_ACCOUNT_JSON_B64 (or GOOGLE_PLAY_SERVICE_ACCOUNT_JSON) in environment"
    )


def run_selftest() -> int:
    with tempfile.TemporaryDirectory(prefix="play-upload-selftest-") as tmp:
        tmp_dir = Path(tmp)
        key_pem = subprocess.run(
            ["openssl", "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048"],
            capture_output=True,
            text=True,
            check=True,
        ).stdout
        aab_path = tmp_dir / "kodera-android.aab"
        aab_path.write_bytes(b"PK\x03\x04" + (b"\x00" * 128))

        calls: list[tuple[str, str, bytes]] = []

        class MockPlayHandler(http.server.BaseHTTPRequestHandler):
            def log_message(self, fmt: str, *args: object) -> None:
                return

            def _read_body(self) -> bytes:
                length = int(self.headers.get("Content-Length", "0"))
                return self.rfile.read(length) if length > 0 else b""

            def _send(self, code: int, payload: dict) -> None:
                raw = json.dumps(payload).encode("utf-8")
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

            def do_POST(self) -> None:
                body = self._read_body()
                calls.append(("POST", self.path, body))
                if self.path == "/token":
                    form = urllib.parse.parse_qs(body.decode("utf-8"))
                    assertion = form.get("assertion", [""])[0]
                    assert assertion.count(".") == 2
                    self._send(200, {"access_token": "mock-play-token"})
                    return
                if self.headers.get("Authorization") != "Bearer mock-play-token":
                    self._send(403, {"error": "forbidden"})
                    return
                if self.path == "/androidpublisher/v3/applications/io.kodera.app/edits":
                    self._send(200, {"id": "edit-42"})
                    return
                if self.path == "/upload/androidpublisher/v3/applications/io.kodera.app/edits/edit-42/bundles?uploadType=media":
                    assert body.startswith(b"PK\x03\x04")
                    self._send(200, {"versionCode": 3})
                    return
                if self.path == "/androidpublisher/v3/applications/io.kodera.app/edits/edit-42:commit":
                    self._send(200, {"id": "edit-42"})
                    return
                self._send(404, {"error": self.path})

            def do_PUT(self) -> None:
                body = self._read_body()
                calls.append(("PUT", self.path, body))
                if self.path == "/androidpublisher/v3/applications/io.kodera.app/edits/edit-42/tracks/internal":
                    parsed = json.loads(body.decode("utf-8"))
                    assert parsed["track"] == "internal"
                    assert parsed["releases"][0]["versionCodes"] == ["3"]
                    self._send(200, parsed)
                    return
                self._send(404, {"error": self.path})

        server = http.server.HTTPServer(("localhost", 0), MockPlayHandler)
        port = server.server_address[1]
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            sa = {
                "client_email": "play-publisher@kodera-release.iam.gserviceaccount.com",
                "private_key": key_pem,
                "token_uri": f"http://localhost:{port}/token",
            }
            result = upload_bundle_to_internal_track(
                aab_path=aab_path,
                package_name="io.kodera.app",
                release_status="draft",
                service_account=sa,
                api_root=f"http://localhost:{port}",
            )
            assert result == {
                "package": "io.kodera.app",
                "track": "internal",
                "status": "draft",
                "editId": "edit-42",
                "versionCode": 3,
            }
            assert [c[:2] for c in calls] == [
                ("POST", "/token"),
                ("POST", "/androidpublisher/v3/applications/io.kodera.app/edits"),
                ("POST", "/upload/androidpublisher/v3/applications/io.kodera.app/edits/edit-42/bundles?uploadType=media"),
                ("PUT", "/androidpublisher/v3/applications/io.kodera.app/edits/edit-42/tracks/internal"),
                ("POST", "/androidpublisher/v3/applications/io.kodera.app/edits/edit-42:commit"),
            ]
            try:
                upload_bundle_to_internal_track(
                    aab_path=aab_path,
                    package_name="io.other.app",
                    release_status="draft",
                    service_account=sa,
                    api_root=f"http://localhost:{port}",
                )
            except ValueError:
                pass
            else:
                raise AssertionError("Expected foreign package name refusal")
        finally:
            server.shutdown()
            server.server_close()
    print("upload-play-internal selftest passed: JWT signing, AAB upload, internal track assignment, and commit verified.")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--selftest", action="store_true", help="Run loopback end-to-end selftest")
    parser.add_argument("--aab", type=Path, help="Path to signed .aab file")
    parser.add_argument("--package", default=ALLOWED_PACKAGE, help="Android applicationId (io.kodera.app)")
    parser.add_argument(
        "--release-status",
        choices=ALLOWED_STATUSES,
        default="draft",
        help="Play internal track release status (draft or completed)",
    )
    args = parser.parse_args(argv)
    if args.selftest:
        return run_selftest()
    if args.aab is None:
        parser.error("--aab is required unless --selftest is set")
    sa = _load_service_account_from_env()
    outcome = upload_bundle_to_internal_track(
        aab_path=args.aab,
        package_name=args.package,
        release_status=args.release_status,
        service_account=sa,
    )
    print(
        f"Uploaded {outcome['package']} versionCode={outcome['versionCode']} "
        f"to Google Play '{outcome['track']}' track ({outcome['status']})."
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
