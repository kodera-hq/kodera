"""Atomic native-session admission and sign-out (ADR-0027). Startup remains dark until A4.

IC-6: dedicated-realm suspension/removal queues asynchronous access_off delivery.
The realm worker disables the user, ends sessions, revokes consents/offline grants
and verifies the result. Shared-realm/default-community organisations skip realm
disabling; Core/worker outages therefore carry no synchronous disable guarantee.
"""

import logging
import threading
from time import monotonic, time as wall_time
from typing import Any

from .assertion import Signer, SigningKeyError, SigningRefusedError, require_signable
from .engines import EngineError
from .state import DEVICE_ID, JTI_RETENTION_S, WATERMARK_RETENTION_S, State
from .synapse import Synapse

log = logging.getLogger("tenant_agent")
# No negative-age tolerance: a backward wall-clock step makes the pull stale.
PULL_MAX_AGE_S = 600
# IC-1: each administrator call of a sign-out times out at 10 s and the whole operation answers
# within 20 s, under the 30 s watermark margin. The remote phase ends a second early so that the
# answer frame still leaves inside the bound.
ADMIN_CALL_TIMEOUT_S = 10.0
SIGN_OUT_DEADLINE_S = 20.0
SIGN_OUT_ANSWER_MARGIN_S = 1.0
# The installation's `app` and `notifications` devices: never more per sign-out.
SIGN_OUT_MAX_DEVICES = 2
_ENVELOPES = {
    "admit": frozenset({"op", "sub", "jti", "exp", "iat", "device_id"}),
    "sign_out": frozenset({"op", "sub", "jti", "exp", "device_ids"}),
}


class _SignOutDeadlineError(Exception):
    """The sign-out's budget is spent before its next administrator call."""


class Exchange:
    def __init__(self, state: State, synapse: Synapse, signer: Signer, marker: str) -> None:
        self.state, self.synapse, self.signer, self.marker = state, synapse, signer, marker
        self.enabled = True
        self.admin_call_timeout = ADMIN_CALL_TIMEOUT_S
        self.sign_out_deadline = SIGN_OUT_DEADLINE_S

    def dispatch(self, request: dict[str, Any]) -> dict[str, Any]:
        # An explicit operation table: no other method is reachable through the socket.
        op = request.get("op")
        envelope = _ENVELOPES.get(op) if isinstance(op, str) else None
        if envelope is None or set(request) != envelope:
            log.warning("exchange refused: invalid operation envelope")
            # A sign-out is never answered with anything a client could read as done.
            return {"status": "unavailable" if op == "sign_out" else "not-ready"}
        arguments = {key: value for key, value in request.items() if key != "op"}
        return self.admit(**arguments) if op == "admit" else self.sign_out(**arguments)

    def admit(self, sub: str, jti: str, exp: int, iat: int, device_id: str) -> dict[str, Any]:
        if (
            not all(isinstance(value, str) and value for value in (sub, jti, device_id))
            or DEVICE_ID.fullmatch(device_id) is None
            or type(exp) is not int
            or type(iat) is not int
            or iat > exp
        ):
            return {"status": "not-ready"}
        try:
            # Only local checks and publication hold the gate; HTTP must never stall revocations.
            with self.state.member_gate():
                last_pull = self.state.last_pull()
                now = wall_time()
                if (
                    not self.enabled
                    or last_pull is None
                    or not 0 <= now - last_pull <= PULL_MAX_AGE_S
                ):
                    return {"status": "unavailable"}
                if exp > now + WATERMARK_RETENTION_S:
                    log.warning("exchange refused: expiry exceeds retention")
                    return {"status": "not-ready"}
                if exp + 60 <= now:
                    return {"status": "not-ready"}
                if not self.state.consume_jti(jti, exp, now=now):
                    return {"status": "replayed"}
                watermark = self.state.watermark(device_id, now=now)
                if watermark is not None and iat <= watermark + 30:
                    return {"status": "signed-out", "watermark": watermark}
                members = self.state.member_set()
                user_id = self.synapse.user_id(sub)
                if (members is not None and (sub in members.inactive or sub in members.erased)) or (
                    user_id is not None and user_id in self.state.erased_accounts()
                ):
                    return {"status": "ended"}
                if members is None or sub not in members.active or user_id is None:
                    return {"status": "not-ready"}
                localpart = user_id.removeprefix("@").split(":", 1)[0]
                require_signable(localpart, sub)
                snapshot = members
                erased = self.state.erased_accounts()

            bound_user = self.synapse.bound_user(sub)
            account = self.synapse.account(user_id) if bound_user == user_id else None

            # sign_out writes its watermarks under this gate; A3's deletions must hold it too.
            with self.state.member_gate():
                last_pull = self.state.last_pull()
                now = wall_time()
                if (
                    not self.enabled
                    or last_pull is None
                    or not 0 <= now - last_pull <= PULL_MAX_AGE_S
                ):
                    return {"status": "unavailable"}
                watermark = self.state.watermark(device_id, now=now)
                if watermark is not None and iat <= watermark + 30:
                    return {"status": "signed-out", "watermark": watermark}
                members = self.state.member_set()
                current_erased = self.state.erased_accounts()
                if members is None:
                    return {"status": "unavailable"}
                if sub in members.inactive or sub in members.erased or user_id in current_erased:
                    return {"status": "ended"}
                # Compare the whole snapshot too: even a same-revision replacement fails closed.
                if members != snapshot or current_erased != erased:
                    return {"status": "unavailable"}
                if sub not in members.active or exp + 60 <= now:
                    return {"status": "not-ready"}
                if bound_user != user_id:
                    log.warning("exchange refused: missing or mismatched account binding")
                    return {"status": "not-ready"}
                if account is None or account.get("deactivated") is not False:
                    return {"status": "not-ready"}
                # Never initialise a lost ledger here: A3 must recover its devices first.
                self.state.record_exchanged_device(
                    device_id,
                    user_id,
                    marker=self.marker,
                    key_fingerprint=self.signer.fingerprint,
                    now=now,
                )
                token = self.signer.sign(localpart=localpart, sub=sub, now=int(now))
                return {"status": "ready", "user_id": user_id, "assertion": token}
        except SigningRefusedError:
            log.warning("exchange refused: localpart signing rule")
            return {"status": "not-ready"}
        except (
            EngineError,
            OSError,
            ValueError,
            TypeError,
            KeyError,
            OverflowError,
            SigningKeyError,
        ):
            # No exception text: a provider's response or request could carry credentials.
            log.warning("exchange unavailable: lookup or durable state failure")
            return {"status": "unavailable"}

    def sign_out(self, sub: str, jti: str, exp: int, device_ids: list[str]) -> dict[str, Any]:
        """ADR-0027 `sign_out`: watermarks first, then delete each device, then confirm that no
        listed device and no pusher it registered remains. `done` only once all are confirmed;
        otherwise `unavailable`, and the watermarks stay (IC-1). Membership and the pull's age
        are not consulted: a sign-out only removes access, so it serves an ended member too."""
        started = monotonic()
        if (
            not all(isinstance(value, str) and value for value in (sub, jti))
            or type(exp) is not int
            or not isinstance(device_ids, list)
            or not 1 <= len(device_ids) <= SIGN_OUT_MAX_DEVICES
            or not all(
                isinstance(device, str) and DEVICE_ID.fullmatch(device) is not None
                for device in device_ids
            )
            or len(set(device_ids)) != len(device_ids)
        ):
            # IC-12: refused before any watermark, ledger or Synapse call.
            log.warning("exchange sign-out refused: invalid request")
            return {"status": "unavailable"}
        user_id = self._sign_out_account(sub)
        if user_id is None:
            log.warning("exchange sign-out refused: localpart signing rule")
            return {"status": "unavailable"}
        try:
            # The gate orders the watermark against `admit`'s final check; it is released before
            # any HTTP call, so a stalled Synapse never holds a member-set update.
            with self.state.member_gate():
                now = wall_time()
                if not self.enabled:
                    return {"status": "unavailable"}
                if exp > now + WATERMARK_RETENTION_S or exp + JTI_RETENTION_S <= now:
                    log.warning("exchange sign-out refused: expiry outside retention")
                    return {"status": "unavailable"}
                if not self.state.consume_jti(jti, exp, now=now):
                    return {"status": "replayed"}
                # Durable and monotonic before any deletion: an interrupted or failed sign-out
                # never leaves a device re-admittable with a token issued before it.
                self.state.write_watermarks(device_ids, now=now)
        except (OSError, ValueError, TypeError, KeyError, OverflowError):
            log.warning("exchange sign-out unavailable: durable state failure")
            return {"status": "unavailable"}
        deadline = started + self.sign_out_deadline - SIGN_OUT_ANSWER_MARGIN_S
        if self._remove_devices(user_id, tuple(device_ids), deadline):
            return {"status": "done"}
        return {"status": "unavailable"}

    def _sign_out_account(self, sub: str) -> str | None:
        """IC-12: the account `admit` resolves, under the same localpart rule, and only when the
        sub is already that canonical lowercase localpart; otherwise None."""
        user_id = self.synapse.user_id(sub)
        if user_id is None:
            return None
        localpart = user_id.removeprefix("@").split(":", 1)[0]
        try:
            if localpart != sub:
                raise SigningRefusedError("the sub is not its canonical localpart")
            require_signable(localpart, sub)
        except SigningRefusedError:
            return None
        return user_id

    def _remove_devices(self, user_id: str, devices: tuple[str, ...], deadline: float) -> bool:
        """Run the administrator calls in a worker joined at the deadline: a call that ignores its
        socket timeout (a stalled name lookup, a trickled answer) cannot hold the answer. A late
        worker only deletes; its result is ignored and it stops at its next call."""
        confirmed: list[bool] = []

        def work() -> None:
            try:
                confirmed.append(self._delete_and_confirm(user_id, devices, deadline))
            except _SignOutDeadlineError:
                log.warning("exchange sign-out unavailable: deadline exhausted")
            except Exception:
                # Any failure, logged without its text: an answer or request could carry a token.
                log.warning("exchange sign-out unavailable: administrator call failed")

        worker = threading.Thread(target=work, name="exchange-sign-out", daemon=True)
        worker.start()
        worker.join(max(0.0, deadline - monotonic()))
        if worker.is_alive():
            log.warning("exchange sign-out unavailable: deadline exhausted")
            return False
        return confirmed == [True]

    def _delete_and_confirm(self, user_id: str, devices: tuple[str, ...], deadline: float) -> bool:
        def timeout() -> float:
            remaining = deadline - monotonic()
            if remaining <= 0:
                raise _SignOutDeadlineError
            return min(self.admin_call_timeout, remaining)

        for device in devices:
            self.synapse.delete_device(user_id, device, timeout=timeout())
        for device in devices:
            if self.synapse.device(user_id, device, timeout=timeout()) is not None:
                log.warning("exchange sign-out unavailable: a device remains")
                return False
        pushers = self.synapse.pushers(user_id, timeout=timeout())
        if pushers is not None and any(pusher["device_id"] in devices for pusher in pushers):
            log.warning("exchange sign-out unavailable: a pusher remains")
            return False
        return True
