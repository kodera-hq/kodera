"""Atomic native-session admission and sign-out (ADR-0027). Startup remains dark until A4.

IC-6: dedicated-realm suspension/removal queues asynchronous access_off delivery.
The realm worker disables the user, ends sessions, revokes consents/offline grants
and verifies the result. Shared-realm/default-community organisations skip realm
disabling; Core/worker outages therefore carry no synchronous disable guarantee.
"""

import functools
import hashlib
import logging
import threading
from collections.abc import Callable
from time import monotonic, time as wall_time
from typing import Any

from .assertion import Signer, SigningKeyError, SigningRefusedError, require_signable
from .engines import EngineError
from .state import DEVICE_ID, JTI_RETENTION_S, WATERMARK_RETENTION_S, CutoffDeadlineError, State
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
# A worker abandoned at its deadline lives on until its call returns; past this many, a sign-out
# answers `unavailable` instead of starting another. The socket supervisor shares one limiter
# across its listeners, so a reconfiguration does not grant another 16.
SIGN_OUT_MAX_WORKERS = 16
# Each periodic pass has one elapsed-time budget and a call-count ceiling. Recovery progress
# and deletion intents survive a stop at either bound; no scan restarts at account zero.
SWEEP_DEADLINE_S = 20.0
SWEEP_MAX_CALLS = 64
DEVICE_LIFETIME_S = 24 * 3600
_ENVELOPES = {
    "admit": frozenset({"op", "sub", "jti", "exp", "iat", "device_id"}),
    "sign_out": frozenset({"op", "sub", "jti", "exp", "device_ids"}),
}


class _SignOutDeadlineError(Exception):
    """The sign-out's budget is spent before its next administrator call, or one call ran past
    its own limit."""


class Exchange:
    def __init__(
        self,
        state: State,
        synapse: Synapse,
        signer: Signer,
        marker: str,
        *,
        max_sign_out_workers: int = SIGN_OUT_MAX_WORKERS,
        sign_out_workers: threading.BoundedSemaphore | None = None,
    ) -> None:
        self.state, self.synapse, self.signer, self.marker = state, synapse, signer, marker
        self.enabled = True
        self.admin_call_timeout = ADMIN_CALL_TIMEOUT_S
        self.sign_out_deadline = SIGN_OUT_DEADLINE_S
        self._sign_out_workers = (
            sign_out_workers
            if sign_out_workers is not None
            else threading.BoundedSemaphore(max_sign_out_workers)
        )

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
                    or self.state.sweep_blocked()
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
                    or self.state.sweep_blocked()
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
            RecursionError,
            SigningKeyError,
        ):
            # No exception text: a provider's response or request could carry credentials.
            log.warning("exchange unavailable: lookup or durable state failure")
            return {"status": "unavailable"}

    def sign_out(self, sub: str, jti: str, exp: int, device_ids: list[str]) -> dict[str, Any]:
        """ADR-0027 `sign_out`: watermarks first, then delete each device, then confirm that no
        listed device and no pusher it registered remains. `done` only once all are confirmed;
        otherwise `unavailable`, and the watermarks stay (IC-1). Membership and the pull's age
        are not consulted: a sign-out only removes access, so it serves an ended member too.

        The request is checked here; everything that can wait (the member gate, the state lock,
        both durable writes and every administrator call) runs in a worker joined at the answer
        deadline, which it is told of when the caller stops waiting."""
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
        now = wall_time()
        if exp > now + WATERMARK_RETENTION_S or exp + JTI_RETENTION_S <= now:
            log.warning("exchange sign-out refused: expiry outside retention")
            return {"status": "unavailable"}
        if not self.enabled:
            return {"status": "unavailable"}
        deadline = started + self.sign_out_deadline - SIGN_OUT_ANSWER_MARGIN_S
        # Taken before anything is written: a capped request burns nothing, and can be retried.
        if not self._sign_out_workers.acquire(blocking=False):
            log.warning("exchange sign-out unavailable: worker capacity")
            return {"status": "unavailable"}
        cancelled = threading.Event()
        answer: list[str] = []

        def work() -> None:
            try:
                answer.append(
                    self._sign_out_within(
                        sub, jti, exp, user_id, tuple(device_ids), deadline, cancelled
                    )
                )
            except (_SignOutDeadlineError, CutoffDeadlineError):
                log.warning("exchange sign-out unavailable: deadline exhausted")
            except Exception:
                # Any failure, logged without its text: an answer or request could carry a token.
                log.warning("exchange sign-out unavailable: administrator call failed")
            finally:
                self._sign_out_workers.release()

        worker = threading.Thread(target=work, name="exchange-sign-out", daemon=True)
        try:
            worker.start()
        except RuntimeError:
            # No thread, so `work` never runs to release its slot.
            self._sign_out_workers.release()
            log.warning("exchange sign-out unavailable: worker capacity")
            return {"status": "unavailable"}
        worker.join(max(0.0, deadline - monotonic()))
        if worker.is_alive():
            # Before anything else: the worker publishes nothing and calls nothing after this.
            cancelled.set()
            log.warning("exchange sign-out unavailable: deadline exhausted")
            return {"status": "unavailable"}
        return {"status": answer[0] if answer else "unavailable"}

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

    @staticmethod
    def _remaining(deadline: float, cancelled: threading.Event | None) -> float:
        left = deadline - monotonic()
        if left <= 0 or (cancelled is not None and cancelled.is_set()):
            raise _SignOutDeadlineError
        return left

    def _sign_out_within(
        self,
        sub: str,
        jti: str,
        exp: int,
        user_id: str,
        devices: tuple[str, ...],
        deadline: float,
        cancelled: threading.Event,
    ) -> str:
        """The worker: the cutoff under the gate, then the administrator calls, each started only
        while the deadline holds and the caller still waits."""
        # The gate orders the watermark against `admit`'s final check; it is released before
        # any HTTP call, so a stalled Synapse never holds a member-set update. Waiting for it is
        # bounded too: a roster sweep may hold it across a slow LiveKit removal.
        gate = self.state.member_gate()
        if not gate.acquire(timeout=self._remaining(deadline, cancelled)):
            raise _SignOutDeadlineError
        try:
            self._remaining(deadline, cancelled)
            if not self.enabled:
                return "unavailable"
            # Durable and monotonic before any deletion, then the `jti`: an interrupted or failed
            # sign-out never leaves a device re-admittable with a token issued before it, and an
            # identical retry of one interrupted after its `jti` landed still completes.
            try:
                recorded = self.state.record_sign_out_cutoff(
                    jti,
                    exp,
                    devices,
                    sub=sub,
                    now=wall_time(),
                    deadline=deadline,
                    cancelled=cancelled,
                )
            except (OSError, ValueError, TypeError, KeyError, OverflowError):
                log.warning("exchange sign-out unavailable: durable state failure")
                return "unavailable"
            if not recorded:
                return "replayed"
        finally:
            gate.release()
        self._remaining(deadline, cancelled)
        if self._delete_and_confirm(sub, user_id, devices, deadline, cancelled):
            return "done"
        return "unavailable"

    def _delete_and_confirm(
        self,
        sub: str,
        user_id: str,
        devices: tuple[str, ...],
        deadline: float,
        cancelled: threading.Event | None = None,
    ) -> bool:
        def call(operation: Callable[..., Any], *args: Any) -> Any:
            # Each call gets at most 10 s of what remains, measured as elapsed time: an answer
            # that arrives after its own limit counts as no answer, whatever it says. None starts
            # once the caller has stopped waiting, and the transport stops at that moment too.
            limit = min(self.admin_call_timeout, self._remaining(deadline, cancelled))
            call_started = monotonic()
            result = operation(*args, timeout=limit, cancelled=cancelled)
            if monotonic() - call_started > limit:
                raise _SignOutDeadlineError
            return result

        # The account `admit` would admit to, under the provider Synapse offers now (never the
        # one cached for `admit`): only an exact binding authorises a deletion. An ambiguous
        # provider, an inconclusive lookup or another account refuses before any deletion.
        provider = call(functools.partial(self.synapse.sso_provider, fresh=True))
        if provider is None:
            log.warning("exchange sign-out unavailable: no single sign-in provider")
            return False
        bound = call(self.synapse.bound_user_strict, sub, provider)
        if bound is not None and bound != user_id:
            log.warning("exchange sign-out refused: mismatched account binding")
            return False
        if bound is None:
            # Synapse confirms no binding (never signed in, or the account is gone): nothing is
            # deleted, since the requester's ownership is unproven. `done` only if no listed
            # device and no pusher of one is there to delete.
            if self._remaining_target(call, user_id, devices) is not None:
                log.warning("exchange sign-out unavailable: a target remains without a binding")
                return False
            return True
        for device in devices:
            call(self.synapse.delete_device, user_id, device)
        remaining = self._remaining_target(call, user_id, devices)
        if remaining == "device":
            log.warning("exchange sign-out unavailable: a device remains")
            return False
        if remaining == "pusher":
            log.warning("exchange sign-out unavailable: a pusher remains")
            return False
        return True

    def _remaining_target(
        self, call: Callable[..., Any], user_id: str, devices: tuple[str, ...]
    ) -> str | None:
        """Read-only: `"device"` if a listed device is still on the account, `"pusher"` if a
        pusher one of them registered is, otherwise None."""
        for device in devices:
            if call(self.synapse.device, user_id, device) is not None:
                return "device"
        pushers = call(self.synapse.pushers, user_id)
        if pushers is not None and any(pusher["device_id"] in devices for pusher in pushers):
            return "pusher"
        return None


class _SweepPendingError(Exception):
    """The pass is paced; its remaining work is already durable."""


class ExchangeSweeps:
    """A3's flag-independent cleanup. The member gate holds ledger entries across deletion and
    confirmation, ordering a waiting admission after the last remote deletion. HTTP has one
    deadline, as in sign-out, and never starts another call after that deadline.

    This class opens no socket. A4 must wire failure reporting before starting a supervisor.
    """

    def __init__(
        self, state: State, synapse: Synapse, marker: str, key_fingerprint: str | None
    ) -> None:
        self.state, self.synapse = state, synapse
        self.marker, self.key_fingerprint = marker, key_fingerprint
        self.admin_call_timeout = ADMIN_CALL_TIMEOUT_S
        self.deadline_s = SWEEP_DEADLINE_S
        self.max_calls = SWEEP_MAX_CALLS

    def run(self) -> bool:
        deadline = monotonic() + self.deadline_s
        calls = 0

        def call(operation: Callable[..., Any], *args: Any) -> Any:
            nonlocal calls
            if calls >= self.max_calls:
                raise _SweepPendingError
            limit = min(self.admin_call_timeout, Exchange._remaining(deadline, None))
            calls += 1
            started = monotonic()
            result = operation(*args, timeout=limit, cancelled=None)
            if monotonic() - started > limit:
                raise _SignOutDeadlineError
            Exchange._remaining(deadline, None)
            return result

        def reserve_deletion() -> None:
            # Never spend the last calls deleting without enough calls left to confirm it.
            if calls + 3 > self.max_calls:
                raise _SweepPendingError
            Exchange._remaining(deadline, None)

        gate = self.state.member_gate()
        if not gate.acquire(timeout=max(0.0, deadline - monotonic())):
            return False  # an earlier pass still owns the gate and its durable hold
        try:
            work = self.state.sweep_work()
            work["blocked"] = True
            self.state.keep_sweep_work(work)

            def save() -> None:
                Exchange._remaining(deadline, None)
                self.state.keep_sweep_work(work)

            def drain() -> None:
                while work["targets"]:
                    target = work["targets"][0]
                    user, kind = target["user"], target["kind"]
                    # Even a corrupted ledger must not authorise a service/foreign account.
                    localpart, _, server = user.removeprefix("@").partition(":")
                    self.synapse._exchanged_account(user)
                    if kind != "resweep":
                        require_signable(localpart, localpart)
                    if (
                        user != self.synapse.user_id(localpart)
                        or server != self.synapse.server_name
                    ):
                        raise ValueError("sweep account is not managed")
                    while target["devices"]:
                        reserve_deletion()
                        devices = tuple(target["devices"][: 16 if kind == "resweep" else 1])
                        if kind == "resweep":
                            call(self.synapse.delete_resweep_devices, user, devices)
                            remaining = call(self.synapse.devices, user)
                            if any(d in remaining for d in devices):
                                raise EngineError("re-sweep device remains")
                        else:
                            call(self.synapse.delete_device, user, devices[0])
                            if call(self.synapse.device, user, devices[0]) is not None:
                                raise EngineError("sweep device remains")
                        pushers = call(self.synapse.pushers, user)
                        if pushers is not None and any(p["device_id"] in devices for p in pushers):
                            raise EngineError("sweep pusher remains")
                        if (
                            kind == "stale"
                            and self.state.exchanged_devices(self.marker, self.key_fingerprint)
                            is not None
                        ):
                            self.state.forget_exchanged_device(
                                devices[0], marker=self.marker, key_fingerprint=self.key_fingerprint
                            )
                        del target["devices"][: len(devices)]
                        save()
                    if kind == "resweep":
                        self.state.complete_resweep(user, recorded_at=target["recorded_at"])
                    work["targets"].pop(0)
                    save()

            # A device whose DELETE succeeded but confirmation failed remains here even if the
            # next listing no longer contains it. A lingering pusher can never disappear from work.
            drain()
            # Lost deactivation answers are observed here after restart. Once stamped, no
            # repeated account read or converge call can push the 170-second floor forward.
            for user, resweep in self.state.pending_resweeps().items():
                if resweep.deactivated_at is None:
                    account = call(self.synapse.account, user)
                    if account is None or account.get("deactivated") is True:
                        self.state.stamp_resweep(user, now=wall_time())
            for user in self.state.due_resweeps(now=wall_time()):
                recorded_at = self.state.pending_resweeps()[user].recorded_at
                devices = call(self.synapse.devices, user)
                work["targets"].append(
                    {
                        "user": user,
                        "devices": devices,
                        "kind": "resweep",
                        "recorded_at": recorded_at,
                    }
                )
                save()
                drain()
            ledger = self.state.exchanged_devices(self.marker, self.key_fingerprint)
            identity = hashlib.sha256(self.marker.encode()).hexdigest()
            recovery = work["recovery"]
            if (ledger is None or recovery is not None) and (
                recovery is None
                or recovery["marker"] != identity
                or recovery["key"] != self.key_fingerprint
            ):
                recovery = work["recovery"] = {
                    "marker": identity,
                    "key": self.key_fingerprint,
                    "cursor": 0,
                    "accounts": [],
                    "end": False,
                }
                save()
            if recovery is not None:
                while True:
                    if recovery["accounts"]:
                        user = recovery["accounts"][0]
                        devices = call(self.synapse.devices, user)
                        exchanged = [d for d in devices if DEVICE_ID.fullmatch(d) is not None]
                        if exchanged:
                            work["targets"].append(
                                {"user": user, "devices": exchanged, "kind": "recovery"}
                            )
                        recovery["accounts"].pop(0)
                        save()  # the listing's intent and cursor advance are one durable write
                        drain()
                    elif recovery["end"]:
                        # The hold remains durable through binding and clearing scan progress.
                        self.state.bind_exchanged_devices(self.marker, self.key_fingerprint)
                        work["recovery"] = None
                        save()
                        break
                    else:
                        users, cursor = call(self.synapse.managed_accounts, recovery["cursor"])
                        recovery["accounts"] = users
                        recovery["end"] = cursor is None
                        recovery["cursor"] = cursor if cursor is not None else recovery["cursor"]
                        save()
                ledger = self.state.exchanged_devices(self.marker, self.key_fingerprint)
            if ledger is None:
                raise ValueError("sweep ledger is not bound")
            now = wall_time()
            for device, entry in ledger.items():
                if now - entry.admitted_at >= DEVICE_LIFETIME_S:
                    work["targets"].append(
                        {"user": entry.user_id, "devices": [device], "kind": "stale"}
                    )
            save()
            drain()
            work["blocked"] = False
            save()
            return True
        except _SweepPendingError:
            return False
        except Exception:
            # No exception, subject, device, provider answer, key or request material is logged.
            log.warning("exchange sweep unavailable: cleanup remains pending")
            return False
        finally:
            gate.release()
