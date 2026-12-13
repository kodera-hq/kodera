"""Live Matrix operations and SQLite observations for the disposable homeserver."""

from __future__ import annotations

import json
import secrets
import subprocess
import time
from dataclasses import dataclass
from itertools import count
from urllib.parse import quote

import httpx
import jwt

from matrix_session.device import device_id
from matrix_session.server import Ready
from matrix_session.synapse_login import SynapseLogin
from tenant_agent.synapse import Synapse

from .stack import CLIENT, SERVER, Stack, expect, require

HOUR_MS = 3_600_000
ADMIN = "/_synapse/admin"


def user(subject: str) -> str:
    return f"@{subject}:{SERVER}"


def installation() -> str:
    return secrets.token_urlsafe(16)


@dataclass(frozen=True, repr=False)
class Session:
    user: str
    device: str
    access: str
    refresh: str


class Matrix:
    def __init__(self, stack: Stack, client: httpx.Client) -> None:
        self.stack = stack
        self.client = client
        subprocess.run(  # noqa: S603 - fixed Compose command for this disposable stack
            [
                *stack.command,
                "exec",
                "-T",
                "synapse",
                "register_new_matrix_user",
                "-u",
                "live-admin",
                "--password-file",
                "/dev/stdin",
                "-a",
                "-c",
                "/config/homeserver.json",
                "http://127.0.0.1:8008",
            ],
            env=stack.env,
            input=stack.admin_password,
            capture_output=True,
            text=True,
            check=True,
            timeout=30,
        )
        self.token = self.ok(
            "POST",
            CLIENT + "/login",
            {
                "type": "m.login.password",
                "identifier": {"type": "m.id.user", "user": "live-admin"},
                "password": stack.admin_password,
            },
        )["access_token"]
        self.agent = Synapse(stack.matrix, self.token, SERVER)
        self.login = SynapseLogin(stack.matrix)
        self.addresses = count(1)

    def request(
        self,
        method: str,
        path: str,
        body: dict | None = None,
        *,
        token: str = "",
        address: str | None = None,
    ) -> httpx.Response:
        headers = {"Authorization": f"Bearer {token}"} if token else {}
        if address is not None:
            headers["X-Forwarded-For"] = address
        return self.client.request(method, self.stack.matrix + path, json=body, headers=headers)

    def ok(
        self,
        method: str,
        path: str,
        body: dict | None = None,
        *,
        token: str = "",
        status: int = 200,
    ) -> dict:
        return expect(self.request(method, path, body, token=token), status, f"{method} {path}")

    def account(self, subject: str) -> str:
        mxid = user(subject)
        require(self.agent.create_account(mxid, subject), "agent did not create an SSO binding")
        require(self.agent.bound_user(subject) == mxid, "auth_providers lookup lost the binding")
        return mxid

    def derive(self, subject: str, install: str) -> str:
        return device_id(SERVER, self.stack.issuer, subject, install, "app")

    def exchange(
        self,
        subject: str,
        device: str,
        assertion: str | None = None,
        *,
        upstream: SynapseLogin | None = None,
    ) -> Session:
        assertion = assertion or self.stack.signer.sign(localpart=subject, sub=subject)
        session = (upstream or self.login)(
            Ready(user(subject), assertion),
            device,
            "Exchange Live",
            f"192.0.2.{next(self.addresses)}",
            "exchange-live",
        )
        return Session(
            session.user_id, session.device_id, session.access_token, session.refresh_token
        )

    def jwt_login(
        self,
        subject: str,
        *,
        age: int = 0,
        change: dict[str, str] | None = None,
        address: str = "198.51.100.11",
    ) -> httpx.Response:
        token = self.stack.signer.sign(localpart=subject, sub=subject, now=int(time.time()) - age)
        if change:
            claims = jwt.decode(token, options={"verify_signature": False})
            token = jwt.encode(claims | change, self.stack.key, algorithm="ES256")
        return self.request(
            "POST",
            CLIENT + "/login",
            {
                "type": "org.matrix.login.jwt",
                "token": token,
                "device_id": "ASSERTION-CHECK",
                "refresh_token": True,
            },
            address=address,
        )

    def refresh(self, session: Session) -> httpx.Response:
        return self.request("POST", CLIENT + "/refresh", {"refresh_token": session.refresh})

    def whoami(self, session: Session) -> httpx.Response:
        return self.request("GET", CLIENT + "/account/whoami", token=session.access)

    def push(self, session: Session, pushkey: str, *, append: bool = True) -> None:
        self.ok(
            "POST",
            CLIENT + "/pushers/set",
            {
                "kind": "http",
                "app_id": "test.exchange",
                "app_display_name": "Exchange Live",
                "device_display_name": "Exchange Live",
                "pushkey": pushkey,
                "lang": "en",
                "append": append,
                "data": {"url": "http://receiver:8080/_matrix/push/v1/notify"},
            },
            token=session.access,
        )

    def pushers(self, mxid: str) -> set[str]:
        pushers = self.agent.pushers(mxid, timeout=5)
        if pushers is None:
            raise RuntimeError("pusher listing has no account")
        return {pusher["device_id"] for pusher in pushers}

    def devices(self, mxid: str) -> set[str]:
        response = self.ok(
            "GET", f"{ADMIN}/v2/users/{quote(mxid, safe='')}/devices", token=self.token
        )
        return {item["device_id"] for item in response["devices"]}

    def storage(self, sql: str, args: tuple = (), *, write: bool = False) -> list:
        script = (
            "import json, sqlite3, sys;"
            "db = sqlite3.connect('/data/homeserver.db');"
            "sql, args, write = json.load(sys.stdin);"
            "db.execute('PRAGMA query_only=ON') if not write else None;"
            "print(json.dumps(db.execute(sql, args).fetchall()));"
            "db.commit()"
        )
        result = subprocess_storage(self.stack, script, json.dumps([sql, args, write]))
        return json.loads(result)

    def age(self, session: Session, hours: int) -> None:
        """Rebase just this device's stored deadlines by the elapsed test time."""
        for table, field in (
            ("access_tokens", "valid_until_ms"),
            ("refresh_tokens", "expiry_ts"),
        ):
            self.storage(
                f"UPDATE {table} SET {field} = {field} - ? WHERE user_id = ? AND device_id = ?",  # noqa: S608 - table and column from fixed pairs
                (hours * HOUR_MS, session.user, session.device),
                write=True,
            )
        # The access token lookup is cached by Synapse.
        self.stack.compose("restart", "synapse")
        self.stack.wait(self.stack.matrix + "/_matrix/client/versions")

    def counts(self, session: Session) -> dict[str, int]:
        counts = {}
        for table, user_column in (
            ("devices", "user_id"),
            ("access_tokens", "user_id"),
            ("refresh_tokens", "user_id"),
            ("e2e_device_keys_json", "user_id"),
            ("e2e_one_time_keys_json", "user_id"),
            ("device_inbox", "user_id"),
            ("pushers", "user_name"),
        ):
            rows = self.storage(
                f"SELECT count(*) FROM {table} WHERE {user_column} = ? AND device_id = ?",  # noqa: S608 - table and column from fixed pairs
                (session.user, session.device),
            )
            counts[table] = rows[0][0]
        return counts

    def gone(self, session: Session) -> None:
        require(not any(self.counts(session).values()), "device still has live storage rows")
        require(session.device not in self.devices(session.user), "admin still lists the device")
        require(session.device not in self.pushers(session.user), "admin still lists the pusher")
        expect(self.whoami(session), 401, "deleted access token")
        expect(self.refresh(session), 401, "deleted refresh token")


def subprocess_storage(stack: Stack, script: str, payload: str) -> str:
    # SQL parameters travel over stdin rather than the container command line.
    return subprocess.run(  # noqa: S603 - fixed Compose command for this disposable stack
        [*stack.command, "exec", "-T", "synapse", "python", "-c", script],
        env=stack.env,
        input=payload,
        capture_output=True,
        text=True,
        check=True,
        timeout=15,
    ).stdout
