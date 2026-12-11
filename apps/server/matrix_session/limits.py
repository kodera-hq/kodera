"""Admission budgets for a single tenant listener."""

import heapq
import ipaddress
import math
import threading
import time
from collections.abc import Callable

from service_http import GRANT_KEYS, GrantLimiter, client_ip_key

from .problems import ProblemError

LOGIN_BURST = 4
LOGIN_REFILL_S = 600


class Limits:
    def __init__(self, *, clock: Callable[[], float] = time.monotonic) -> None:
        self._addresses = GrantLimiter(40, clock=clock, preserve_active=True)
        self._subjects = GrantLimiter(30, clock=clock, preserve_active=True)
        self._clock = clock
        self._lock = threading.Lock()
        self._full_at: dict[str, float] = {}
        self._refills: list[tuple[float, str]] = []

    def address(self, peer: str, trusted_edges: frozenset[str], forwarded: list[str]) -> str:
        if peer not in trusted_edges or len(forwarded) != 1 or "%" in forwarded[0]:
            raise ProblemError(400)
        try:
            address = str(ipaddress.ip_address(forwarded[0]))
        except ValueError:
            raise ProblemError(400) from None
        wait = self._addresses.wait(client_ip_key(address))
        if wait is not None:
            raise ProblemError(429, retry_after=wait)
        return address

    def subject(self, subject: str) -> None:
        wait = self._subjects.identity(subject)
        if wait is not None:
            raise ProblemError(429, retry_after=wait)

    def login(self, subject: str) -> None:
        with self._lock:
            now = self._clock()
            # Each charge advances the subject's full-refill time. Superseded
            # entries can leave the heap even before their time arrives.
            while self._refills:
                refill, key = self._refills[0]
                if refill == self._full_at[key]:
                    if refill > now:
                        break
                    del self._full_at[key]
                heapq.heappop(self._refills)
            full = max(now, self._full_at.get(subject, now))
            wait = math.ceil(full - now - (LOGIN_BURST - 1) * LOGIN_REFILL_S)
            if wait > 0:
                raise ProblemError(429, retry_after=wait)
            if subject not in self._full_at and len(self._full_at) >= GRANT_KEYS:
                # Preserve outstanding debts under pressure.
                raise ProblemError(429, retry_after=math.ceil(self._refills[0][0] - now))
            full += LOGIN_REFILL_S
            self._full_at[subject] = full
            heapq.heappush(self._refills, (full, subject))
