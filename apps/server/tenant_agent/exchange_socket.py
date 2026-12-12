"""Bounded Unix RPC transport. `python -m tenant_agent run` owns the supervisor (A4)."""

import contextlib
import fcntl
import json
import logging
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
from .exchange import SIGN_OUT_MAX_WORKERS, Exchange
from .state import State, ledger_marker
from .synapse import Synapse

MAX_PAYLOAD = 8192
FRAME_TIMEOUT_S = 2.0
log = logging.getLogger("tenant_agent.exchange_socket")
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
            flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
            try:
                child = os.open(component, flags, dir_fd=fd)
            except FileNotFoundError:
                with contextlib.suppress(FileExistsError):
                    os.mkdir(component, 0o750, dir_fd=fd)
                child = os.open(component, flags, dir_fd=fd)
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
        super().__init__(str(path), _Handler, bind_and_activate=False)

    def process_request(self, request: Any, client_address: Any) -> None:
        if not self.slots.acquire(blocking=False):
            log.warning("exchange transport refused: worker capacity")
            self.shutdown_request(request)
            return
        with self.clients_lock:
            self.clients.add(request)
        try:
            super().process_request(request, client_address)
        except BaseException:
            with self.clients_lock:
                self.clients.discard(request)
            try:
                request.close()
            finally:
                self.slots.release()
            raise

    def process_request_thread(self, request: Any, client_address: Any) -> None:
        try:
            super().process_request_thread(request, client_address)
        finally:
            with self.clients_lock:
                self.clients.discard(request)
            self.slots.release()

    def handle_error(self, request: Any, client_address: Any) -> None:
        # socketserver's default traceback includes request context: never print it.
        log.warning("exchange transport unavailable: request handler failure")


class _Handler(socketserver.BaseRequestHandler):
    def handle(self) -> None:
        server: _Server = self.server  # type: ignore[assignment]
        peer: socket.socket = self.request
        try:
            if peer_uid(peer, server.hook) != server.uid:
                log.warning("exchange transport refused: peer identity")
                return
            deadline = time.monotonic() + server.frame_timeout
            size = struct.unpack("!I", _read(peer, 4, deadline))[0]
            # Unsigned fixed-width decoding cannot overflow; negative encodings exceed the cap.
            if not 1 <= size <= MAX_PAYLOAD:
                log.warning("exchange transport refused: frame size")
                return
            request = json.loads(_read(peer, size, deadline))
            if not isinstance(request, dict):
                log.warning("exchange transport refused: frame shape")
                return
            response = json.dumps(server.exchange.dispatch(request)).encode()
            if len(response) > MAX_PAYLOAD:
                log.warning("exchange transport refused: response size")
                return
            peer.settimeout(server.frame_timeout)
            peer.sendall(struct.pack("!I", len(response)) + response)
        except (OSError, ValueError, RecursionError, struct.error):
            log.warning("exchange transport refused: unreadable frame")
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
        self._leaf: tuple[int, int] | None = None  # the bound leaf's `(st_dev, st_ino)`
        self._lock_fd: int | None = None
        # One sign-out worker cap for every listener this supervisor runs: a stalled worker
        # outlives `stop()`, so a reconfiguration must not grant a fresh allowance.
        self._sign_out_workers = threading.BoundedSemaphore(SIGN_OUT_MAX_WORKERS)

    @property
    def serving(self) -> bool:
        """Whether a listener is bound and reachable right now: `False` when unconfigured,
        stopped, failed to bind, when its accept thread has died, or when the socket leaf on
        disk is gone or is no longer the one it bound (clients connect by path)."""
        server, thread, config, identity = self._server, self._thread, self._config, self._leaf
        if (
            server is None
            or thread is None
            or not thread.is_alive()
            or not server.exchange.enabled
            or config is None
            or config.exchange_socket is None
            or identity is None
        ):
            return False
        try:
            info = os.lstat(config.exchange_socket)
        except OSError:
            return False
        return stat.S_ISSOCK(info.st_mode) and (info.st_dev, info.st_ino) == identity

    def reconcile(self, config: Config) -> None:
        """Called by the `run` loop's lifecycle owner; it never starts itself. Serves only with
        all three FL2 settings, and stops the listener when any of them is withdrawn."""
        fields = (
            "exchange_socket",
            "exchange_signing_key",
            "exchange_peer_uid",
            "exchange_ledger_marker",
            "matrix_server_name",
        )
        if self._config is not None and all(
            getattr(config, field) == getattr(self._config, field) for field in fields
        ):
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
        lock_fd = None
        inode = None
        try:
            # Keep the no-follow lock open for the listener's entire lifetime. Only its
            # holder may reclaim a stale socket in this owner-controlled directory.
            lock_fd = os.open(
                path.name + ".lock", os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600, dir_fd=directory
            )
            info = os.fstat(lock_fd)
            if (
                not stat.S_ISREG(info.st_mode)
                or info.st_uid != os.geteuid()
                or info.st_nlink != 1
                or stat.S_IMODE(info.st_mode) & 0o077
            ):
                raise OSError("socket lock must be owner-controlled")
            fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            try:
                info = os.stat(path.name, dir_fd=directory, follow_symlinks=False)
            except FileNotFoundError:
                pass
            else:
                if not stat.S_ISSOCK(info.st_mode) or info.st_uid != os.geteuid():
                    raise OSError("socket leaf must be an owned socket")
                os.unlink(path.name, dir_fd=directory)
            exchange = Exchange(
                self.state, self.synapse, signer, marker, sign_out_workers=self._sign_out_workers
            )
            server = _Server(path, exchange, uid, self.credentials, self.frame_timeout)
            server.server_bind()
            bound = os.stat(path.name, dir_fd=directory, follow_symlinks=False)
            inode, leaf = bound.st_ino, (bound.st_dev, bound.st_ino)
            os.chmod(path.name, 0o660, dir_fd=directory)
            server.server_activate()
            thread = threading.Thread(
                target=lambda: server.serve_forever(poll_interval=0.05), daemon=True
            )
            thread.start()
        except BaseException:
            try:
                if server is not None:
                    server.server_close()
                if inode is not None:
                    with contextlib.suppress(FileNotFoundError):
                        info = os.stat(path.name, dir_fd=directory, follow_symlinks=False)
                        if info.st_ino == inode and stat.S_ISSOCK(info.st_mode):
                            os.unlink(path.name, dir_fd=directory)
            finally:
                if lock_fd is not None:
                    os.close(lock_fd)
                os.close(directory)
            raise
        self._directory_fd, self._server, self._config = directory, server, config
        self._thread, self._lock_fd, self._inode, self._leaf = thread, lock_fd, inode, leaf

    def stop(self) -> None:
        server = self._server
        if server is None:
            return
        with self.state.member_gate():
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
        try:
            if directory is not None and self._config is not None:
                path = self._config.exchange_socket
                if path is not None:
                    with contextlib.suppress(FileNotFoundError):
                        info = os.stat(path.name, dir_fd=directory, follow_symlinks=False)
                        if info.st_ino == self._inode and stat.S_ISSOCK(info.st_mode):
                            os.unlink(path.name, dir_fd=directory)
        finally:
            if directory is not None:
                os.close(directory)
            if self._lock_fd is not None:
                os.close(self._lock_fd)
            self._server = self._thread = self._config = self._directory_fd = self._inode = None
            self._leaf = None
            self._lock_fd = None
