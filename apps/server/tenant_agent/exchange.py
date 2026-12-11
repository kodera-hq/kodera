"""Atomic native-session admission (ADR-0027). Startup remains dark until A4.

IC-6: dedicated-realm suspension/removal queues asynchronous access_off delivery.
The realm worker disables the user, ends sessions, revokes consents/offline grants
and verifies the result. Shared-realm/default-community organisations skip realm
disabling; Core/worker outages therefore carry no synchronous disable guarantee.
"""

import logging
from time import time as wall_time
from typing import Any

from .assertion import Signer, SigningKeyError, SigningRefusedError, require_signable
from .engines import EngineError
from .state import DEVICE_ID, WATERMARK_RETENTION_S, State
from .synapse import Synapse

log = logging.getLogger("tenant_agent")
# No negative-age tolerance: a backward wall-clock step makes the pull stale.
PULL_MAX_AGE_S = 600


class Exchange:
    def __init__(self, state: State, synapse: Synapse, signer: Signer, marker: str) -> None:
        self.state, self.synapse, self.signer, self.marker = state, synapse, signer, marker
        self.enabled = True

    def dispatch(self, request: dict[str, Any]) -> dict[str, Any]:
        # An explicit operation table lets A2b add sign_out without exposing other methods.
        if request.get("op") != "admit" or set(request) != {
            "op",
            "sub",
            "jti",
            "exp",
            "iat",
            "device_id",
        }:
            log.warning("exchange refused: invalid operation envelope")
            return {"status": "not-ready"}
        return self.admit(**{key: value for key, value in request.items() if key != "op"})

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

            # A2b/A3 must use this gate for sign-out/deletion before final publication.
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
