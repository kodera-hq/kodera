"""ADR-0027 device identity and in-process exclusion shared by both routes."""

import base64
import hashlib
import re
import threading
import time
from collections.abc import Iterator
from contextlib import ExitStack, contextmanager
from weakref import WeakValueDictionary

from .problems import ProblemError


def installation_id(value: object) -> str:
    if not isinstance(value, str) or not re.fullmatch(r"[A-Za-z0-9_-]{22,43}", value):
        raise ValueError("invalid installation ID")
    raw = base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))
    if base64.urlsafe_b64encode(raw).rstrip(b"=") != value.encode():
        raise ValueError("noncanonical installation ID")
    return value


def device_id(server_name: str, issuer: str, subject: str, installation: str, role: str) -> str:
    if role not in ("app", "notifications"):
        raise ValueError("invalid device role")
    fields = (
        "kodera-matrix-device/v1",
        server_name,
        issuer,
        subject,
        installation_id(installation),
        role,
    )
    digest = hashlib.sha256()
    for field in fields:
        raw = field.encode()
        digest.update(len(raw).to_bytes(4, "big") + raw)
    return "KDR" + base64.b32encode(digest.digest())[:26].decode()


class DeviceLocks:
    def __init__(self) -> None:
        self._guard = threading.Lock()
        self._locks: WeakValueDictionary[str, threading.Lock] = WeakValueDictionary()

    @contextmanager
    def hold(self, *devices: str, timeout_s: float = 25.0) -> Iterator[None]:
        # Strong references cover holders AND waiters. Idle entries disappear automatically.
        with self._guard:
            locks = []
            for device in sorted(set(devices)):
                lock = self._locks.get(device)
                if lock is None:
                    lock = self._locks[device] = threading.Lock()
                locks.append(lock)
        with ExitStack() as stack:
            deadline = time.monotonic() + timeout_s
            for lock in locks:
                if not lock.acquire(timeout=max(0.0, deadline - time.monotonic())):
                    raise ProblemError(503)
                stack.callback(lock.release)
            yield
