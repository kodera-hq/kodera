"""Device, token, pusher and to-device lifecycle proofs on pinned Synapse."""

from __future__ import annotations

import base64
import json
import threading
from concurrent.futures import ThreadPoolExecutor
from dataclasses import replace
from urllib.parse import quote

from cryptography.hazmat.primitives.asymmetric import ed25519, x25519

from .identity import web_sign_in
from .matrix import Matrix, Session, installation
from .stack import (
    CLIENT,
    SECOND_SUBJECT,
    SECOND_USERNAME,
    SUBJECT,
    USERNAME,
    evidence,
    expect,
    require,
)

PEER = "10000000-0000-4000-8000-000000000002"
LAPSED = "10000000-0000-4000-8000-000000000003"
RATE = "10000000-0000-4000-8000-000000000004"


def assertion_boundaries(matrix: Matrix) -> None:
    for claim, value in (("iss", "wrong-issuer"), ("aud", "wrong-audience")):
        expect(matrix.jwt_login(SUBJECT, change={claim: value}), 403, f"wrong {claim}")
    expect(matrix.jwt_login(SUBJECT, age=151), 403, "150s assertion boundary")
    inside = expect(matrix.jwt_login(SUBJECT, age=148), 200, "assertion inside 150s")
    require("refresh_token" in inside and inside["device_id"] == "ASSERTION-CHECK", "JWT login")
    matrix.ok("POST", CLIENT + "/logout", {}, token=inside["access_token"])
    evidence("PASS Synapse ES256 assertions: wrong issuer/audience 403, age 151s 403, age 148s 200")


def forwarded_address(matrix: Matrix) -> None:
    matrix.account(RATE)
    first, second = "198.51.100.40", "198.51.100.41"
    for _ in range(5):
        expect(matrix.jwt_login(RATE, address=first), 200, "first forwarded address burst")
    expect(matrix.jwt_login(RATE, address=first), 429, "first forwarded address exhausted")
    expect(matrix.jwt_login(RATE, address=second), 200, "second forwarded address available")
    evidence("PASS IC-7 Synapse: forwarded address A accepted 5 then 429; address B accepted")


def expired_logout(matrix: Matrix) -> None:
    mxid = matrix.account(LAPSED)
    session = matrix.exchange(LAPSED, matrix.derive(LAPSED, installation()))
    matrix.push(session, "lapsed-pushkey")
    require(matrix.devices(mxid) == matrix.pushers(mxid) == {session.device}, "lapse precondition")
    matrix.age(session, 25)
    expect(matrix.whoami(session), 401, "access expired")
    result = matrix.refresh(session)
    require(result.status_code in {401, 403}, f"refresh after lapse HTTP {result.status_code}")
    require(
        matrix.devices(mxid) == matrix.pushers(mxid) == {session.device}, "lapse removed device"
    )
    matrix.ok("POST", CLIENT + "/logout", {}, token=session.access)
    matrix.gone(session)
    evidence(
        f"PASS IC-15: 25h elapsed; refresh {result.status_code}; logout 200, devices=0 pushers=0"
    )


def late_logout_flag_off(matrix: Matrix) -> None:
    flow = matrix.ok("GET", CLIENT + "/login")["flows"]
    require(all(item["type"] != "org.matrix.login.jwt" for item in flow), "JWT flag still enabled")
    matrix.account(SECOND_SUBJECT)
    old = web_sign_in(matrix, SUBJECT, "FALLBACK-OLD", username=USERNAME)
    key = "shared-fallback-pushkey"
    matrix.push(old, key, append=False)
    started, release = threading.Event(), threading.Event()

    def delayed_logout() -> None:
        started.set()
        require(release.wait(30), "old logout never released")
        matrix.ok("POST", CLIENT + "/logout", {}, token=old.access)

    with ThreadPoolExecutor(max_workers=1) as pool:
        future = pool.submit(delayed_logout)
        try:
            require(started.wait(5), "old logout did not start")
            new = web_sign_in(matrix, SECOND_SUBJECT, "FALLBACK-NEW", username=SECOND_USERNAME)
            matrix.push(new, key, append=False)
            require(new.device in matrix.pushers(new.user), "new shared pusher was not registered")
            require(old.device not in matrix.pushers(old.user), "old shared pusher still attached")
        finally:
            release.set()
        future.result(timeout=15)
    matrix.gone(old)
    expect(matrix.whoami(new), 200, "new fallback session")
    pushers = matrix.ok("GET", CLIENT + "/pushers", token=new.access)["pushers"]
    require(
        new.device in matrix.devices(new.user)
        and new.device in matrix.pushers(new.user)
        and any(p["pushkey"] == key for p in pushers),
        "old logout removed the new session's shared pusher",
    )

    same_old = web_sign_in(matrix, SUBJECT, "FALLBACK-SAME-OLD", username=USERNAME)
    same_key = "shared-same-subject-pushkey"
    matrix.push(same_old, same_key, append=False)
    same_new = web_sign_in(matrix, SUBJECT, "FALLBACK-SAME-NEW", username=USERNAME)
    matrix.push(same_new, same_key, append=False)
    # Pin Synapse's same-subject behavior: pushers/set keeps old device ownership, so a late old logout removes it.
    require(
        same_old.device in matrix.pushers(same_new.user)
        and same_new.device not in matrix.pushers(same_new.user),
        "Synapse unexpectedly reassigned same-subject pusher before old logout",
    )
    matrix.ok("POST", CLIENT + "/logout", {}, token=same_old.access)
    matrix.gone(same_old)
    expect(matrix.whoami(same_new), 200, "same-subject replacement session")
    require(
        same_new.device not in matrix.pushers(same_new.user),
        "same-subject shared pusher survived late old logout without prior unbind",
    )
    matrix.push(same_new, same_key, append=False)
    require(same_new.device in matrix.pushers(same_new.user), "same-subject pusher after logout")
    matrix.ok("POST", CLIENT + "/logout", {}, token=same_new.access)
    matrix.gone(same_new)

    evidence(
        "PASS IC-16: JWT off, single append=false pushers/set; cross-subject late old logout 200 "
        "kept new device and shared pusher; same-subject single registration stayed on old device "
        "until old logout removed it, pinning why IC-16 completes logout first"
    )


def _b64(value: bytes) -> str:
    return base64.b64encode(value).decode("ascii").rstrip("=")


def _signed(document: dict, session: Session, key: ed25519.Ed25519PrivateKey) -> dict:
    canonical = json.dumps(document, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
    signed = _b64(key.sign(canonical.encode()))
    return {**document, "signatures": {session.user: {f"ed25519:{session.device}": signed}}}


def upload(matrix: Matrix, session: Session, key: ed25519.Ed25519PrivateKey) -> tuple[dict, dict]:
    device = _signed(
        {
            "user_id": session.user,
            "device_id": session.device,
            "algorithms": ["m.olm.v1.curve25519-aes-sha2", "m.megolm.v1.aes-sha2"],
            "keys": {
                f"ed25519:{session.device}": _b64(key.public_key().public_bytes_raw()),
                f"curve25519:{session.device}": _b64(
                    x25519.X25519PrivateKey.generate().public_key().public_bytes_raw()
                ),
            },
        },
        session,
        key,
    )
    one_time = _signed(
        {"key": _b64(x25519.X25519PrivateKey.generate().public_key().public_bytes_raw())},
        session,
        key,
    )
    answer = matrix.ok(
        "POST",
        CLIENT + "/keys/upload",
        {"device_keys": device, "one_time_keys": {"signed_curve25519:proof": one_time}},
        token=session.access,
    )
    require(answer["one_time_key_counts"]["signed_curve25519"] > 0, "one-time key upload")
    return device, one_time


def to_device(matrix: Matrix, peer: Session, target: Session, text: str) -> None:
    matrix.ok(
        "PUT",
        CLIENT + "/sendToDevice/test.exchange.proof/" + text,
        {"messages": {target.user: {target.device: {"proof": text}}}},
        token=peer.access,
    )


def sync(matrix: Matrix, session: Session, since: str | None = None) -> dict:
    query = "?timeout=0" if since is None else "?timeout=0&since=" + quote(since, safe="")
    return matrix.ok("GET", CLIENT + "/sync" + query, token=session.access)


def keys(matrix: Matrix, peer: Session, target: Session) -> dict:
    return matrix.ok(
        "POST",
        CLIENT + "/keys/query",
        {"device_keys": {target.user: [target.device]}},
        token=peer.access,
    )["device_keys"].get(target.user, {})


def stable_device(matrix: Matrix) -> None:
    install = installation()
    device = matrix.derive(SUBJECT, install)
    first = matrix.exchange(SUBJECT, device)
    require(matrix.devices(first.user) == {device}, "exchange did not retain a single named device")
    matrix.push(first, "stable-pushkey")
    require(matrix.pushers(first.user) == {device}, "initial pusher registration")
    matrix.age(first, 20)
    expect(matrix.whoami(first), 401, "first 5m access expired at 20h")
    rotated = expect(matrix.refresh(first), 200, "first 24h refresh still live at 20h")
    refreshed = replace(first, access=rotated["access_token"], refresh=rotated["refresh_token"])
    expect(matrix.whoami(refreshed), 200, "refreshed first chain")
    second = matrix.exchange(SUBJECT, matrix.derive(SUBJECT, install))
    require(second.device == first.device, "20h re-exchange changed device")
    require(matrix.devices(first.user) == {device}, "20h re-exchange multiplied devices")
    first_access = matrix.whoami(refreshed).status_code
    first_refresh = matrix.refresh(refreshed).status_code
    require(first_access in {200, 401} and first_refresh in {200, 401, 403}, "first chain status")
    pusher = "retained" if device in matrix.pushers(first.user) else "dropped"
    evidence(
        f"PASS IC-17(a): 20h refresh live, same device_id, devices=1, "
        f"first chain access={first_access} refresh={first_refresh}; JWT re-login pusher={pusher}"
    )

    matrix.account(PEER)
    peer = matrix.exchange(PEER, matrix.derive(PEER, installation()))
    room = matrix.ok(
        "POST",
        CLIENT + "/createRoom",
        {"invite": [first.user], "preset": "private_chat"},
        token=peer.access,
    )["room_id"]
    matrix.ok("POST", CLIENT + f"/join/{quote(room, safe='')}", {}, token=second.access)
    peer_cursor = sync(matrix, peer)["next_batch"]
    signing_key = ed25519.Ed25519PrivateKey.generate()
    uploaded, one_time = upload(matrix, second, signing_key)
    require(keys(matrix, peer, second)[device]["keys"] == uploaded["keys"], "peer device key query")
    peer_sync = sync(matrix, peer, peer_cursor)
    require(first.user in peer_sync["device_lists"]["changed"], "peer missed device key change")
    matrix.push(second, "stable-pushkey")
    to_device(matrix, peer, second, "before-delete")
    count = matrix.ok("POST", CLIENT + "/keys/upload", {}, token=second.access)
    unclaimed = count["one_time_key_counts"]["signed_curve25519"]
    otk_rows = matrix.storage(
        "SELECT key_json FROM e2e_one_time_keys_json "
        "WHERE user_id = ? AND device_id = ? AND algorithm = ? AND key_id = ?",
        (second.user, device, "signed_curve25519", "proof"),
    )
    require(
        len(otk_rows) == 1 and json.loads(otk_rows[0][0]) == one_time,
        "stored one-time key mismatch",
    )
    before = matrix.counts(second)
    require(unclaimed > 0 and all(before.values()), "deletion precondition is incomplete")

    matrix.agent.delete_device(second.user, device, timeout=5)
    matrix.gone(second)
    require(not keys(matrix, peer, second), "peer query still finds swept device keys")
    third = matrix.exchange(SUBJECT, matrix.derive(SUBJECT, install))
    require(third.device == device, "return after deletion changed device ID")
    # Keep the test client's encryption identity when it republishes the device keys.
    matrix.ok("POST", CLIENT + "/keys/upload", {"device_keys": uploaded}, token=third.access)
    to_device(matrix, peer, third, "after-delete")
    received = sync(matrix, third)["to_device"]["events"]
    require(
        [event["content"]["proof"] for event in received if event["type"] == "test.exchange.proof"]
        == ["after-delete"],
        "peer message did not reach restored device, or deleted inbox survived",
    )
    evidence(
        f"PASS IC-17(b): unclaimed one-time keys={unclaimed}; deletion cleared all 7 row classes; "
        "same device_id, same published keys, prior peer delivered new to-device event"
    )
