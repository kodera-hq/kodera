"""Bounded, process-local rolling rate limits."""

import hashlib
import math
import threading
import time
from collections import OrderedDict, deque
from collections.abc import Callable

GRANTS_PER_MINUTE = 30
GRANT_WINDOW_S = 60.0
GRANT_KEYS = 20_000


class GrantLimiter:
    """A rolling window of admitted requests per key, in this process.

    Credentials are keyed by digest; resolved identities use a separate namespace. A refused
    request records nothing, so hammering a full bucket does not extend the wait. Memory is
    bounded: past `max_keys` the idle buckets go first, then the least recently used.
    """

    def __init__(
        self,
        limit: int = GRANTS_PER_MINUTE,
        *,
        window_s: float = GRANT_WINDOW_S,
        max_keys: int = GRANT_KEYS,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        if limit < 1:
            raise ValueError("the grant limit is at least one per minute")
        self.limit = limit
        self._window_s = window_s
        self._max_keys = max_keys
        self._clock = clock
        self._lock = threading.Lock()
        self._buckets: OrderedDict[str, deque[float]] = OrderedDict()

    def wait(self, key: str) -> int | None:
        """None when the request is admitted (and recorded); else the seconds to wait."""
        with self._lock:
            now = self._clock()
            horizon = now - self._window_s
            bucket = self._buckets.get(key)
            if bucket is None:
                bucket = self._buckets[key] = deque()
                self._bound(horizon)
            else:
                self._buckets.move_to_end(key)
            while bucket and bucket[0] <= horizon:
                bucket.popleft()
            if len(bucket) >= self.limit:
                oldest = bucket[len(bucket) - self.limit]
                return max(1, math.ceil(oldest + self._window_s - now))
            bucket.append(now)
            return None

    def credential(self, matrix_token: str) -> int | None:
        return self.wait("credential:" + hashlib.sha256(matrix_token.encode()).hexdigest())

    def identity(self, user_id: str) -> int | None:
        return self.wait("identity:" + user_id)

    def _bound(self, horizon: float) -> None:
        if len(self._buckets) <= self._max_keys:
            return
        for idle in [key for key, kept in self._buckets.items() if not kept or kept[-1] <= horizon]:
            del self._buckets[idle]
        while len(self._buckets) > self._max_keys:
            self._buckets.popitem(last=False)
