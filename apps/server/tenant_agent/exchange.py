"""Atomic native-session admission and sign-out (ADR-0027). Startup remains dark until A4.

IC-6: dedicated-realm suspension/removal queues asynchronous access_off delivery.
The realm worker disables the user, ends sessions, revokes consents/offline grants
and verifies the result. Shared-realm/default-community organisations skip realm
disabling; Core/worker outages therefore carry no synchronous disable guarantee.
"""

import bisect
import functools
import hashlib
import logging
import threading
from collections.abc import Callable, Iterator
from contextlib import ExitStack, contextmanager
from time import monotonic, time as wall_time
from typing import Any

from .assertion import Signer, SigningKeyError, SigningRefusedError, require_signable
from .docker_exec import ExecError
from .engines import EngineError
from .state import (
    DEVICE_ID,
    JTI_RETENTION_S,
    RESWEEP_DELAY_S,
    WATERMARK_RETENTION_S,
    CutoffDeadlineError,
    Resweep,
    State,
)
from .synapse import Synapse, SynapseUnavailableError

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
# All calls share one deadline. Discovery, recovery and re-sweeps also share a call budget.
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
                    # A member set Core sent is retained but not yet applied (A4).
                    or self.state.member_sync_hold() is not None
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
                    # A member set Core sent is retained but not yet applied (A4).
                    or self.state.member_sync_hold() is not None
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


class _DrainBudgetError(Exception):
    """Internal stop signal when a capped pre-enrollment drain reaches its sub-budget."""


class ExchangeSweeps:
    """A3's flag-independent cleanup. The member gate holds ledger entries across deletion and
    confirmation, ordering a waiting admission after the last remote deletion. HTTP has one
    deadline, as in sign-out, and never starts another call after that deadline.

    This class opens no socket. Its outcome reaches Core in the same pass (A4, IC-13).
    """

    def __init__(
        self,
        state: State,
        synapse: Synapse,
        marker: str | None,
        key_fingerprint: str | None,
        *,
        key_unavailable: bool = False,
    ) -> None:
        self.state, self.synapse = state, synapse
        self.marker, self.key_fingerprint = marker, key_fingerprint
        self.key_unavailable = key_unavailable
        self.admin_call_timeout = ADMIN_CALL_TIMEOUT_S
        self.deadline_s = SWEEP_DEADLINE_S
        self.max_calls = SWEEP_MAX_CALLS

    def run(self) -> bool:
        deadline = monotonic() + self.deadline_s
        generation = self.state.sweep_generation()
        owned = False
        try:
            owned = self.state.sweep_lock.acquire(timeout=max(0.0, deadline - monotonic()))
            if not owned:
                self.state.hold_sweep(generation=generation)
                return False
            return _SweepPass(self, deadline).run()
        except Exception:
            # Even a gate timeout must outlive the non-sweep owner and a process restart.
            try:
                self.state.hold_sweep()
            except OSError:
                pass  # hold_sweep sets the in-memory latch before attempting storage
            log.warning("exchange sweep unavailable: cleanup remains pending")
            return False
        finally:
            if owned:
                self.state.sweep_lock.release()


class _SweepPass:
    def __init__(self, runner: ExchangeSweeps, deadline: float) -> None:
        self.runner, self.deadline = runner, deadline
        self.state, self.synapse = runner.state, runner.synapse
        self.calls = 0
        self.failed = runner.key_unavailable
        self.failed_targets: list[dict[str, Any]] = []
        self.enrolling = False
        self.cutoff = wall_time() - DEVICE_LIFETIME_S
        self._call_limit = runner.max_calls
        self._deadline = deadline

    @contextmanager
    def locked(self) -> Iterator[dict[str, Any]]:
        gate = self.state.member_gate()
        if not gate.acquire(timeout=max(0.0, self._deadline - monotonic())):
            if self._deadline < self.deadline and monotonic() < self.deadline:
                raise _DrainBudgetError
            raise _SignOutDeadlineError
        try:
            yield self.state.sweep_work()
        finally:
            gate.release()

    def call(self, operation: Callable[..., Any], *args: Any, paced: bool = True) -> Any:
        if paced:
            if self.calls >= self._call_limit:
                raise (
                    _DrainBudgetError
                    if self._call_limit < self.runner.max_calls
                    else _SweepPendingError
                )
            self.calls += 1
        sub_capped = self._deadline < self.deadline
        left = self._deadline - monotonic()
        if left <= 0:
            raise (
                _DrainBudgetError
                if sub_capped and monotonic() < self.deadline
                else _SignOutDeadlineError
            )
        limit = min(self.runner.admin_call_timeout, left)
        started = monotonic()
        try:
            result = operation(*args, timeout=limit, cancelled=None)
        except SynapseUnavailableError:
            if left < self.runner.admin_call_timeout or (
                sub_capped and monotonic() < self.deadline and monotonic() >= self._deadline
            ):
                raise (
                    _DrainBudgetError
                    if sub_capped and monotonic() < self.deadline
                    else _SignOutDeadlineError
                ) from None
            raise
        if monotonic() >= self._deadline:
            raise (
                _DrainBudgetError
                if sub_capped and monotonic() < self.deadline
                else _SignOutDeadlineError
            )
        if monotonic() - started > limit:
            raise EngineError("sweep call timed out")
        return result

    def prepare(self, work: dict[str, Any]) -> dict[str, Resweep]:
        marker, key = self.runner.marker, self.runner.key_fingerprint
        recovery = work["recovery"]
        if self.runner.key_unavailable:
            stale = self.state.known_stale_devices(self.cutoff)
        else:
            if marker is None:
                raise ValueError("missing ledger marker")
            ledger = self.state.exchanged_devices(marker, key)
            stale = {
                d: e.user_id for d, e in (ledger or {}).items() if e.admitted_at <= self.cutoff
            }
            identity = hashlib.sha256(marker.encode()).hexdigest()
            if (ledger is None or recovery is not None) and (
                recovery is None or recovery["marker"] != identity or recovery["key"] != key
            ):
                recovery = {
                    "marker": identity,
                    "key": key,
                    "cursor": 0,
                    "accounts": [],
                    "tail": [],
                    "end": False,
                }

        now = wall_time()
        pending = {
            u: r
            for u, r in self.state.pending_resweeps().items()
            if r.deactivated_at is None or now - r.deactivated_at >= RESWEEP_DELAY_S
        }
        if stale or recovery or work["targets"] or self.failed or pending:
            if not work["blocked"]:
                work["blocked"] = True
                self.state.keep_sweep_work(work)
        before = work["targets"]
        targets = []
        by_user: dict[str, set[str]] = {}
        for target in before:
            if target["kind"] == "stale":
                by_user.setdefault(target["user"], set()).update(target["devices"])
            else:
                targets.append(target)
        for device, user in stale.items():
            by_user.setdefault(user, set()).add(device)
        for user, device_ids in by_user.items():
            devices = sorted(device_ids)
            targets.extend(
                {"kind": "stale", "user": user, "devices": devices[start : start + 16]}
                for start in range(0, len(devices), 16)
            )
        if before != targets or recovery != work["recovery"]:
            work["targets"] = targets
            work["recovery"] = recovery
            self.state.keep_sweep_work(work)

        return pending

    def enroll_resweeps(self, pending: dict[str, Resweep]) -> None:
        work = self.state.sweep_work()
        # A pre-release snapshot still needs its separate scheduled listing at 170 s.
        queued = {
            (t["user"], t["recorded_at"])
            for t in work["targets"]
            if t["kind"] == "resweep" and not t.get("before_release")
        }
        current = self.state.pending_resweeps() if pending else {}
        users = sorted(
            u
            for u, entry in pending.items()
            if current.get(u) == entry and (u, entry.recorded_at) not in queued
        )
        start = bisect.bisect_right(users, work.get("resweep_after", ""))
        last = None
        for user in users[start:] + users[:start]:
            entry = pending[user]
            needed = 1 if entry.deactivated_at is None else 2
            if self.calls + needed > self.runner.max_calls or monotonic() >= self.deadline:
                self.failed = True
                break
            remaining_at_start = self.deadline - monotonic()
            try:
                if entry.deactivated_at is None:
                    account = self.call(self.synapse.account, user)
                    if account is not None and account.get("deactivated") is not True:
                        last = user
                        continue
                    devices = None
                else:
                    listed = self.call(self.synapse.devices, user)
                    pushers = self.call(self.synapse.pushers, user) or []
                    devices = sorted(
                        set(listed) | {p["device_id"] for p in pushers if p["device_id"]}
                    )
            except _SweepPendingError:
                self.failed = True
                break
            except _SignOutDeadlineError:
                self.failed = True
                # Advance past a user granted a full admin timeout (or full lead slot >= 2.5s);
                # never skip an account truncated by a short remaining pass deadline.
                if remaining_at_start >= self.runner.admin_call_timeout or (
                    last is None and remaining_at_start >= self.runner.admin_call_timeout / 4
                ):
                    last = user
                break
            except (EngineError, ExecError):
                self.failed = True
                last = user
                continue
            last = user
            with self.locked() as work:
                # A release or a new deactivation may have overtaken the listing.
                if self.state.pending_resweeps().get(user) != entry or any(
                    t["kind"] == "resweep"
                    and not t.get("before_release")
                    and t["user"] == user
                    and t["recorded_at"] == entry.recorded_at
                    for t in work["targets"]
                ):
                    continue
                if devices is None:
                    self.state.stamp_resweep(user, now=wall_time())
                    continue
                target = {
                    "kind": "resweep",
                    "user": user,
                    "devices": devices,
                    "recorded_at": entry.recorded_at,
                }
                work["targets"].append(target)
                self.state.keep_sweep_work(work)
            self.drain([target])
        if self.failed and last is not None:
            with self.locked() as work:
                if work.get("resweep_after") != last:
                    work["resweep_after"] = last
                    self.state.keep_sweep_work(work)

    def delete_batch(self, target: dict[str, Any]) -> bool:
        """Under the member gate, confirm one bounded batch. True completes the target."""
        user, kind = target["user"], target["kind"]
        localpart, _, server = user.removeprefix("@").partition(":")
        self.synapse._exchanged_account(user)
        if kind != "resweep":
            require_signable(localpart, localpart)
        if user != self.synapse.user_id(localpart) or server != self.synapse.server_name:
            raise ValueError("sweep account is not managed")
        if kind == "resweep":
            return self.resweep_batch(user, target)

        if not target["devices"]:
            return True
        if kind == "stale" and len(target["devices"]) > 1:
            batch = tuple(target["devices"][:16])
            if not all(DEVICE_ID.fullmatch(device) for device in batch):
                raise ValueError("invalid expiry batch")
            self.call(self.synapse.delete_resweep_devices, user, batch, paced=False)
            remaining = set(self.call(self.synapse.devices, user, paced=False))
            pushers = self.call(self.synapse.pushers, user, paced=False) or []
            remaining.update(p["device_id"] for p in pushers)
            clean = set(batch) - remaining
            self.state.forget_known_stale_devices(clean, user, self.cutoff)
            target["devices"] = [d for d in target["devices"] if d not in clean]
            if remaining.intersection(batch):
                raise EngineError("sweep cleanup remains pending")
            return not target["devices"]

        paced = kind != "stale"
        if paced and self.calls + 3 > self._call_limit:
            raise (
                _DrainBudgetError
                if self._call_limit < self.runner.max_calls
                else _SweepPendingError
            )
        device = target["devices"][0]
        self.call(self.synapse.delete_device, user, device, paced=paced)
        if self.call(self.synapse.device, user, device, paced=paced) is not None:
            raise EngineError("sweep device remains")
        pushers = self.call(self.synapse.pushers, user, paced=paced) or []
        if any(p["device_id"] == device for p in pushers):
            raise EngineError("sweep pusher remains")
        if kind == "stale":
            self.state.forget_known_stale_devices({device}, user, self.cutoff)
        del target["devices"][0]
        return not target["devices"]

    def resweep_batch(self, user: str, target: dict[str, Any]) -> bool:
        # Keep the entire device list until the final pusher check, including across restart.
        entry = self.state.pending_resweeps().get(user)
        if entry is None and not target.get("before_release"):
            return True
        if entry is not None and entry.recorded_at != target["recorded_at"]:
            return True
        offset = target.get("offset", 0)
        batch = tuple(target["devices"][offset : offset + 16])
        if batch:
            if self.calls + 3 > self._call_limit:
                raise (
                    _DrainBudgetError
                    if self._call_limit < self.runner.max_calls
                    else _SweepPendingError
                )
            # ADR-0016 gives tenant_agent sole lifecycle ownership under resweep_lock.
            # Synapse v2 cannot make POST delete_devices conditional on this GET account
            # if an out-of-band administrator reactivates the account between calls.
            account = self.call(self.synapse.account, user)
            if account is not None and account.get("deactivated") is False:
                self.state.cancel_resweep(user)
                return True
            if account is not None and account.get("deactivated") is not True:
                raise EngineError("re-sweep account state is unknown")
            if account is not None:
                self.call(self.synapse.delete_resweep_devices, user, batch)
            remaining = self.call(self.synapse.devices, user)
            if any(d in remaining for d in batch):
                raise EngineError("re-sweep device remains")
            target["offset"] = offset + len(batch)
            return False
        if target.get("before_release"):
            # Release discovery or confirmation may itself have failed. A fresh listing
            # retries it. Completing this snapshot never consumes the scheduled listing.
            if self.calls + 2 > self._call_limit:
                raise (
                    _DrainBudgetError
                    if self._call_limit < self.runner.max_calls
                    else _SweepPendingError
                )
            remaining = set(self.call(self.synapse.devices, user))
            pushers = self.call(self.synapse.pushers, user) or []
            remaining.update(p["device_id"] for p in pushers if p["device_id"])
            if remaining:
                target.update(devices=sorted(remaining), offset=0)
                if offset == 0:
                    # Save newly discovered devices for a guarded deletion.
                    return False
                raise EngineError("re-sweep before release remains pending")
        else:
            pushers = self.call(self.synapse.pushers, user) or []
            lingering = {p["device_id"] for p in pushers if p.get("device_id")}
            if target["devices"]:
                lingering.intersection_update(target["devices"])
            if lingering:
                target.update(devices=sorted(lingering), offset=0)
                raise EngineError("re-sweep pusher remains")
            self.state.complete_resweep(user, recorded_at=target["recorded_at"])
        return True

    @staticmethod
    def _next_batch_calls(target: dict[str, Any]) -> int:
        if target["kind"] == "resweep":
            if target["devices"][target.get("offset", 0) :]:
                return 3
            return 2 if target.get("before_release") else 1
        if target["kind"] == "stale":
            return 0
        return 3 if target["devices"] else 0

    def drain(
        self,
        targets: list[dict[str, Any]],
        *,
        call_limit: int | None = None,
        deadline: float | None = None,
    ) -> bool:
        prev_calls, prev_deadline = self._call_limit, self._deadline
        if call_limit is not None:
            self._call_limit = min(self.runner.max_calls, call_limit)
        if deadline is not None:
            self._deadline = min(self.deadline, deadline)
        try:
            for target in targets:
                while True:
                    next_calls = self._next_batch_calls(target)
                    calls_exhausted = next_calls > 0 and self.calls + next_calls > self._call_limit
                    if calls_exhausted or monotonic() >= self._deadline:
                        if self._deadline < self.deadline and monotonic() < self.deadline:
                            return False
                        if self._call_limit < self.runner.max_calls and calls_exhausted:
                            return False
                        break
                    with ExitStack() as locks:
                        if target["kind"] == "resweep":
                            account_lock = self.state.resweep_lock(target["user"])
                            if not account_lock.acquire(blocking=False):
                                break  # converge owns this account; other targets can still run
                            locks.callback(account_lock.release)
                        work = locks.enter_context(self.locked())
                        if target not in work["targets"]:
                            break  # cancelled by release between batches
                        index = work["targets"].index(target)
                        target = work["targets"][index]
                        try:
                            completed = self.delete_batch(target)
                        except _DrainBudgetError:
                            work["targets"].append(work["targets"].pop(index))
                            self.state.keep_sweep_work(work)
                            return False
                        except _SweepPendingError:
                            break
                        except (EngineError, ExecError, ValueError, SigningRefusedError):
                            self.failed = True
                            self.failed_targets.append(target)
                            # Give other paced targets first access to the next pass's budget.
                            work["targets"].append(work["targets"].pop(index))
                            self.state.keep_sweep_work(work)
                            log.warning("exchange sweep unavailable: cleanup remains pending")
                            break
                        if completed:
                            # Active-account cancellation also removed any older batches on disk.
                            if target["kind"] == "resweep":
                                work = self.state.sweep_work()
                            if target in work["targets"]:
                                work["targets"].remove(target)
                        if completed and self.finish_if_clean(work):
                            return True
                        if (
                            not completed
                            and target["kind"] != "stale"
                            and target in work["targets"]
                        ):
                            work["targets"].append(
                                work["targets"].pop(work["targets"].index(target))
                            )
                        self.state.keep_sweep_work(work)
                        if completed:
                            break
                        next_calls = self._next_batch_calls(target)
                        if (self._deadline < self.deadline and monotonic() >= self._deadline) or (
                            self._call_limit < self.runner.max_calls
                            and next_calls > 0
                            and self.calls + next_calls > self._call_limit
                        ):
                            return False
            return False
        except _DrainBudgetError:
            return False
        finally:
            self._call_limit, self._deadline = prev_calls, prev_deadline

    def recover(self) -> None:
        # Only the sweep owner changes scan progress. Discovery HTTP runs outside the member
        # gate; re-read work under the gate to preserve cancellations between calls.
        while True:
            recovery = self.state.sweep_work()["recovery"]
            if recovery is None:
                return
            accounts = recovery["accounts"]
            targets = []
            if accounts:
                user = accounts.pop(0)
                devices = self.call(self.synapse.devices, user)
                targets = [
                    {"kind": "recovery", "user": user, "devices": [d]}
                    for d in devices
                    if DEVICE_ID.fullmatch(d)
                ]
            elif recovery["end"]:
                with self.locked() as work:
                    if any(t["kind"] == "recovery" for t in work["targets"]):
                        return
                    if self.runner.marker is None:
                        raise ValueError("missing ledger marker")
                    self.state.bind_exchanged_devices(
                        self.runner.marker, self.runner.key_fingerprint
                    )
                    work["recovery"] = None
                    self.state.keep_sweep_work(work)
                return
            else:
                users, cursor, tail, names = self.call(
                    self.synapse.managed_accounts, recovery["cursor"]
                )
                boundary = recovery["tail"]
                if boundary and not set(boundary).intersection(names):
                    # An offset can move past unseen accounts when earlier rows are purged.
                    # Discard this page and fetch again at the rewound offset, including zero.
                    recovery["cursor"] = max(0, recovery["cursor"] - 25)
                    recovery["end"] = False
                    if recovery["cursor"] == 0:
                        recovery["tail"] = []
                else:
                    recovery["accounts"] = [u for u in users if u not in boundary]
                    recovery["tail"] = tail
                    recovery["end"] = cursor is None
                    if cursor is not None:
                        recovery["cursor"] = cursor
            with self.locked() as work:
                work["recovery"] = recovery
                work["targets"].extend(targets)
                self.state.keep_sweep_work(work)
            self.drain(targets)

    def finish_if_clean(self, work: dict[str, Any]) -> bool:
        if self.failed or self.enrolling or work["targets"] or work["recovery"]:
            return False
        if work["blocked"]:
            work.pop("resweep_after", None)
            work["blocked"] = False
            self.state.keep_sweep_work(work)
        self.state.finish_sweep()
        return True

    def run(self) -> bool:
        with self.locked() as work:
            pending = self.prepare(work)
        self.enrolling = bool(pending)
        targets = self.state.sweep_work()["targets"]
        if self.drain([t for t in targets if t["kind"] == "stale"]):
            return True
        queued_other = [t for t in targets if t["kind"] != "stale"]
        queued_resweep = {
            (t["user"], t["recorded_at"])
            for t in queued_other
            if t["kind"] == "resweep" and not t.get("before_release")
        }
        has_unenrolled = any((u, e.recorded_at) not in queued_resweep for u, e in pending.items())
        if queued_other and has_unenrolled:
            now_m = monotonic()
            half_calls = self.calls + max(4, (self.runner.max_calls - self.calls) // 2)
            half_deadline = now_m + max(0.0, (self.deadline - now_m) / 2)
            if self.drain(queued_other, call_limit=half_calls, deadline=half_deadline):
                return True
        self.enroll_resweeps(pending)
        self.enrolling = False
        remaining = [
            t
            for t in self.state.sweep_work()["targets"]
            if t["kind"] != "stale" and t not in self.failed_targets
        ]
        if self.drain(remaining):
            return True
        if not self.runner.key_unavailable:
            try:
                self.recover()
            except _SweepPendingError:
                return False
        with self.locked() as work:
            return self.finish_if_clean(work)
