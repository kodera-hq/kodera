"""Bounded Unix RPC transport. A4 will wire the supervisor into the process lifecycle."""

import contextlib
import json
import os
import socket
import socketserver
import stat
import struct
import sys
import threading
import time
from collections.abc import Callable
from pathlib import Path
from typing import Any

from .assertion import Signer
from .config import Config
from .exchange import Exchange
from .state import State, ledger_marker
from .synapse import Synapse

MAX_PAYLOAD = 8192
FRAME_TIMEOUT_S = 2.0
PeerCredentials = Callable[[socket.socket], int]


def peer_uid(peer: socket.socket, hook: PeerCredentials | None = None) -> int:
    """Linux always verifies kernel SO_PEERCRED, even if a test/platform hook is supplied."""
    if sys.platform == "linux":
        raw = peer.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, struct.calcsize("iII"))
        _, uid, _ = struct.unpack("iII", raw)
        return uid
    if hook is None:
        raise OSError("peer credentials unavailable on this platform")
    return hook(peer)


def _read(peer: socket.socket, size: int, deadline: float) -> bytes:
    data = bytearray()
    while len(data) < size:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("frame deadline exhausted")
        peer.settimeout(remaining)
        chunk = peer.recv(size - len(data))
        if not chunk:
            raise OSError("incomplete frame")
        data.extend(chunk)
    return bytes(data)


def _directory(path: Path) -> int:
    """Pin every directory with O_NOFOLLOW; only an owner-controlled leaf may hold the socket."""
    if not path.is_absolute() or ".." in path.parts:
        raise ValueError("socket path must be absolute")
    fd = os.open("/", os.O_RDONLY | os.O_DIRECTORY)
    try:
        for component in path.parent.parts[1:]:
            with contextlib.suppress(FileExistsError):
                os.mkdir(component, 0o750, dir_fd=fd)
            child = os.open(component, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=fd)
            os.close(fd)
            fd = child
            info = os.fstat(fd)
            if info.st_uid not in (0, os.geteuid()):
                raise ValueError("socket ancestor has an untrusted owner")
            # A root-owned sticky directory (e.g. /tmp) cannot replace our owned child.
            if info.st_mode & 0o022 and not (info.st_uid == 0 and info.st_mode & stat.S_ISVTX):
                raise ValueError("socket ancestor is writable by other users")
        info = os.fstat(fd)
        if info.st_uid != os.geteuid() or stat.S_IMODE(info.st_mode) & 0o027:
            raise ValueError("socket directory must be owner-controlled with mode 0750 or stricter")
        return fd
    except BaseException:
        os.close(fd)
        raise


class _Server(socketserver.ThreadingMixIn, socketserver.UnixStreamServer):
    daemon_threads = True
    block_on_close = False

    def __init__(
        self,
        path: Path,
        exchange: Exchange,
        uid: int,
        hook: PeerCredentials | None,
        timeout: float,
    ) -> None:
        self.exchange, self.uid, self.hook, self.frame_timeout = exchange, uid, hook, timeout
        self.slots = threading.BoundedSemaphore(16)
        self.clients: set[socket.socket] = set()
        self.clients_lock = threading.Lock()
        super().__init__(str(path), _Handler)

    def process_request(self, request: Any, client_address: Any) -> None:
        if not self.slots.acquire(blocking=False):
            self.shutdown_request(request)
            return
        with self.clients_lock:
            self.clients.add(request)
        super().process_request(request, client_address)

    def process_request_thread(self, request: Any, client_address: Any) -> None:
        try:
            super().process_request_thread(request, client_address)
        finally:
            with self.clients_lock:
                self.clients.discard(request)
            self.slots.release()

    def handle_error(self, request: Any, client_address: Any) -> None:
        # socketserver's default traceback includes request context: never print it.
        pass


class _Handler(socketserver.BaseRequestHandler):
    def handle(self) -> None:
        server: _Server = self.server  # type: ignore[assignment]
        peer: socket.socket = self.request
        try:
            if peer_uid(peer, server.hook) != server.uid:
                return
            deadline = time.monotonic() + server.frame_timeout
            size = struct.unpack("!I", _read(peer, 4, deadline))[0]
            # Unsigned fixed-width decoding cannot overflow; negative encodings exceed the cap.
            if not 1 <= size <= MAX_PAYLOAD:
                return
            request = json.loads(_read(peer, size, deadline))
            if not isinstance(request, dict):
                return
            response = json.dumps(server.exchange.dispatch(request)).encode()
            if len(response) > MAX_PAYLOAD:
                return
            peer.settimeout(server.frame_timeout)
            peer.sendall(struct.pack("!I", len(response)) + response)
        except (OSError, ValueError, RecursionError, struct.error):
            return


class SocketSupervisor:
    def __init__(
        self,
        state: State,
        synapse: Synapse,
        *,
        credentials: PeerCredentials | None = None,
        frame_timeout: float = FRAME_TIMEOUT_S,
    ) -> None:
        if frame_timeout <= 0:
            raise ValueError("a positive frame deadline is required")
        self.state, self.synapse = state, synapse
        self.credentials, self.frame_timeout = credentials, frame_timeout
        self._server: _Server | None = None
        self._thread: threading.Thread | None = None
        self._config: Config | None = None
        self._directory_fd: int | None = None
        self._inode: int | None = None

    def reconcile(self, config: Config) -> None:
        """Called by the future lifecycle owner when FL2 settings change; never starts itself."""
        if config == self._config:
            return
        self.stop()
        if not config.exchange_socket_configured:
            return
        path, key, uid = (
            config.exchange_socket,
            config.exchange_signing_key,
            config.exchange_peer_uid,
        )
        if path is None or key is None or uid is None or not 0 <= uid < 2**32 - 1:
            raise ValueError("incomplete socket configuration")
        signer = Signer.load(key, config.matrix_server_name)
        marker = ledger_marker(config.exchange_ledger_marker)
        if marker is None:
            raise ValueError("the ledger marker is required")
        directory = _directory(path)
        server = None
        try:
            exchange = Exchange(self.state, self.synapse, signer, marker)
            server = _Server(path, exchange, uid, self.credentials, self.frame_timeout)
            self._inode = os.stat(path.name, dir_fd=directory, follow_symlinks=False).st_ino
            # bind refuses an existing leaf; its directory permits no other writer.
            os.chmod(path.name, 0o660, dir_fd=directory)
        except BaseException:
            if server is not None:
                server.server_close()
                os.unlink(path.name, dir_fd=directory)
            os.close(directory)
            raise
        self._directory_fd, self._server, self._config = directory, server, config
        self._thread = threading.Thread(
            target=lambda: server.serve_forever(poll_interval=0.05), daemon=True
        )
        self._thread.start()

    def stop(self) -> None:
        server = self._server
        if server is None:
            return
        server.exchange.enabled = False
        server.shutdown()
        with server.clients_lock:
            for peer in server.clients:
                with contextlib.suppress(OSError):
                    peer.shutdown(socket.SHUT_RDWR)
        server.server_close()
        if self._thread is not None:
            self._thread.join()
        directory = self._directory_fd
        if directory is not None and self._config is not None:
            path = self._config.exchange_socket
            if path is not None:
                with contextlib.suppress(FileNotFoundError):
                    info = os.stat(path.name, dir_fd=directory, follow_symlinks=False)
                    if info.st_ino == self._inode and stat.S_ISSOCK(info.st_mode):
                        os.unlink(path.name, dir_fd=directory)
            os.close(directory)
        self._server = self._thread = self._config = self._directory_fd = self._inode = None
