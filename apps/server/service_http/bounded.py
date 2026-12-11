"""HTTP header/body deadlines, connection bounds and canonical client keys."""

import ipaddress
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any

MAX_HEADER_LINE = 8 * 1024
MAX_HEADER_BYTES = 16 * 1024
MAX_HEADERS = 32
# A connection silent this long is cut off, and headers and body each have a whole-phase deadline.
READ_TIMEOUT_S = 10.0


class HeaderBoundsError(TimeoutError):
    """The request exceeded a line, count or aggregate header limit."""


class BoundedHeaderStream:
    """Wraps `rfile` so the entire request line + headers must arrive within `deadline_s`
    and within fixed line/count/byte bounds, defeating byte-drip slowloris before `do_POST`."""

    def __init__(
        self, raw: Any, connection: Any, deadline_s: float, *, max_line: int = MAX_HEADER_LINE
    ) -> None:
        self._max_line = max_line
        self._raw = raw
        self._conn = connection
        self._deadline = time.monotonic() + deadline_s
        self._buf = bytearray()
        self._header_bytes = 0
        self._lines = 0

    def readline(self, size: int = -1) -> bytes:
        limit = self._max_line if size < 0 else min(size, self._max_line + 1)
        while b"\n" not in self._buf and len(self._buf) < limit:
            remaining = self._deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError("header read deadline exceeded")
            self._conn.settimeout(remaining)
            chunk = self._raw.read1(4096)
            if not chunk:
                break
            self._buf += chunk
        nl = self._buf.find(b"\n")
        end = len(self._buf) if nl < 0 else min(nl + 1, limit)
        if size >= 0:
            end = min(end, size)
        line = bytes(self._buf[:end])
        del self._buf[:end]
        self._lines += 1
        self._header_bytes += len(line)
        if (
            len(line) > self._max_line
            or (nl < 0 and line and len(line) >= self._max_line)
            or self._lines > MAX_HEADERS + 2
            or self._header_bytes > MAX_HEADER_BYTES
        ):
            raise HeaderBoundsError("header bounds exceeded")
        return line

    def read1(self, size: int = -1) -> bytes:
        if self._buf:
            take = len(self._buf) if size < 0 else min(size, len(self._buf))
            out = bytes(self._buf[:take])
            del self._buf[:take]
            return out
        chunk: bytes = self._raw.read1(size)
        return chunk

    def close(self) -> None:
        self._raw.close()


def client_ip_key(address: str) -> str:
    ip = ipaddress.ip_address(address.split("%", 1)[0])
    if isinstance(ip, ipaddress.IPv6Address):
        if ip.ipv4_mapped is not None:
            return str(ip.ipv4_mapped)
        return str(ipaddress.ip_network(f"{ip}/64", strict=False))
    return str(ip)


_INTERNAL_PROXY_NETS = (
    ipaddress.ip_network("127.0.0.0/8"),
    ipaddress.ip_network("10.0.0.0/8"),
    ipaddress.ip_network("172.16.0.0/12"),
    ipaddress.ip_network("192.168.0.0/16"),
    ipaddress.ip_network("::1/128"),
    ipaddress.ip_network("fc00::/7"),
)


def is_proxy_peer(address: str) -> bool:
    try:
        ip = ipaddress.ip_address(address.split("%", 1)[0])
    except ValueError:
        return False
    if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
        ip = ip.ipv4_mapped
    return any(ip in net for net in _INTERNAL_PROXY_NETS)


class BoundedServer(ThreadingHTTPServer):
    """A thread per connection, never more than `workers` at once."""

    def __init__(
        self,
        address: tuple[str, int],
        handler: type[BaseHTTPRequestHandler],
        workers: int,
        max_per_ip: int = 8,
    ) -> None:
        self._slots = threading.BoundedSemaphore(workers)
        self._max_per_ip = max_per_ip
        self._ip_lock = threading.Lock()
        self._active_by_ip: dict[str, int] = {}
        super().__init__(address, handler)

    def process_request(self, request: Any, client_address: Any) -> None:
        raw_ip = client_address[0]
        key = None if is_proxy_peer(raw_ip) else client_ip_key(raw_ip)
        with self._ip_lock:
            admitted = key is None or self._active_by_ip.get(key, 0) < self._max_per_ip
            if admitted:
                admitted = self._slots.acquire(blocking=False)
            if admitted and key is not None:
                self._active_by_ip[key] = self._active_by_ip.get(key, 0) + 1
        if not admitted:
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, client_address)
        except BaseException:
            self._release_ip_slot(key)
            raise

    def process_request_thread(self, request: Any, client_address: Any) -> None:
        raw_ip = client_address[0]
        key = None if is_proxy_peer(raw_ip) else client_ip_key(raw_ip)
        try:
            super().process_request_thread(request, client_address)
        finally:
            self._release_ip_slot(key)

    def _release_ip_slot(self, key: str | None) -> None:
        with self._ip_lock:
            if key is not None:
                remaining = self._active_by_ip[key] - 1
                if remaining:
                    self._active_by_ip[key] = remaining
                else:
                    del self._active_by_ip[key]
            self._slots.release()


def read_bounded_body(
    handler: BaseHTTPRequestHandler, limit: int, deadline_s: float
) -> bytes | int:
    """The body, or the status that refuses it. A body that does not arrive whole before the
    deadline is refused (408) however slowly it trickles in."""
    if handler.headers.get("Transfer-Encoding"):
        return 411
    try:
        length = int(handler.headers.get("Content-Length", ""))
    except ValueError:
        return 411
    if not 0 < length <= limit:
        return 413
    deadline = time.monotonic() + deadline_s
    body = bytearray()
    try:
        while len(body) < length:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError
            handler.connection.settimeout(remaining)
            chunk = handler.rfile.read1(length - len(body))
            if not chunk:
                handler.close_connection = True
                return 400
            body += chunk
    except TimeoutError:
        handler.close_connection = True
        return 408
    return bytes(body)
