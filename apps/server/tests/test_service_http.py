"""Shared HTTP limits retain the standalone listeners' admission and read semantics."""

import ast
import io
import os
import subprocess
import sys
from email.message import Message
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock

import pytest

import service_http
from dev.image_context import image_tree
from service_http import (
    MAX_HEADER_BYTES,
    MAX_HEADER_LINE,
    MAX_HEADERS,
    BoundedHeaderStream,
    BoundedServer,
    GrantLimiter,
    HeaderBoundsError,
    client_ip_key,
    is_proxy_peer,
    read_bounded_body,
)


def test_public_api_and_legacy_room_access_defaults():
    from room_access import server

    assert set(service_http.__all__) == {
        "GRANT_KEYS",
        "GRANT_WINDOW_S",
        "GRANTS_PER_MINUTE",
        "MAX_HEADER_BYTES",
        "MAX_HEADER_LINE",
        "MAX_HEADERS",
        "READ_TIMEOUT_S",
        "BoundedHeaderStream",
        "BoundedServer",
        "GrantLimiter",
        "HeaderBoundsError",
        "client_ip_key",
        "is_proxy_peer",
        "read_bounded_body",
    }
    for name, value in {
        "GRANT_KEYS": 20_000,
        "GRANT_WINDOW_S": 60.0,
        "GRANTS_PER_MINUTE": 30,
        "MAX_HEADER_BYTES": 16 * 1024,
        "MAX_HEADER_LINE": 8 * 1024,
        "MAX_HEADERS": 32,
        "READ_TIMEOUT_S": 10.0,
    }.items():
        assert getattr(service_http, name) == getattr(server, name) == value
    assert server.GrantLimiter is GrantLimiter
    assert server._BoundedServer is BoundedServer
    assert server._BoundedHeaderStream is BoundedHeaderStream
    assert server._read is read_bounded_body
    assert server._client_ip_key is client_ip_key
    assert server._is_proxy_peer is is_proxy_peer


def test_rolling_limit_rounds_up_expires_at_horizon_and_does_not_charge_refusals():
    now = [0.0]
    limiter = GrantLimiter(2, clock=lambda: now[0])
    assert limiter.wait("one") is None
    now[0] = 0.5
    assert limiter.wait("one") is None
    now[0] = 1.1
    assert limiter.wait("one") == 59
    now[0] = 59.9
    assert limiter.wait("one") == 1
    now[0] = 60.0
    assert limiter.wait("one") is None
    assert limiter.wait("one") == 1
    now[0] = 60.5
    assert limiter.wait("one") is None


def test_credential_and_identity_namespaces_are_separate_and_credentials_are_hashed():
    limiter = GrantLimiter(1)
    assert limiter.credential("synthetic-credential") is None
    assert limiter.identity("synthetic-credential") is None
    assert limiter.credential("synthetic-credential") == 60
    assert limiter.identity("synthetic-credential") == 60
    assert all(
        "synthetic-credential" not in key
        for key in limiter._buckets
        if key.startswith("credential:")
    )


def test_limiter_evicts_idle_keys_before_recently_used_keys():
    now = [0.0]
    limiter = GrantLimiter(1, max_keys=2, clock=lambda: now[0])
    assert limiter.wait("idle") is None
    now[0] = 10
    assert limiter.wait("active") is None
    now[0] = 60
    assert limiter.wait("idle") is None  # The expired bucket is now the most recently used.
    now[0] = 70
    assert limiter.wait("new") is None
    assert limiter.wait("idle") == 50  # Idle eviction kept this more recent bucket.
    assert limiter.wait("active") is None
    assert len(limiter._buckets) == 2
    assert limiter.wait("new") is None  # LRU eviction removed it when active was recreated.


@pytest.mark.parametrize("limit", [0, -1])
def test_limiter_refuses_nonpositive_limit(limit):
    with pytest.raises(ValueError, match="at least one"):
        GrantLimiter(limit)


def test_preserved_buckets_expire_in_last_charge_order():
    now = 0.0
    limiter = GrantLimiter(2, max_keys=2, clock=lambda: now, preserve_active=True)
    assert limiter.wait("a") is None
    now = 1.0
    assert limiter.wait("b") is None
    now = 2.0
    assert limiter.wait("a") is None
    assert limiter.wait("c") == 59
    now = 60.0
    assert limiter.wait("c") == 1
    now = 61.0
    assert limiter.wait("c") is None
    assert limiter.wait("a") is None
    assert limiter.wait("a") == 1


def test_evict_oldest_replaces_the_least_recently_charged_active_bucket():
    limiter = GrantLimiter(2, max_keys=2, clock=lambda: 0.0, evict_oldest=True)
    for key in ("a", "b", "b", "a"):
        assert limiter.wait(key) is None
    assert limiter.wait("b") == 60  # A refusal does not refresh its position.
    assert limiter.wait("c") is None
    assert limiter.wait("a") == 60
    assert limiter.wait("b") is None
    assert len(limiter._buckets) == 2


@pytest.mark.parametrize("mode", ["preserve_active", "evict_oldest"])
def test_charge_order_requires_space_for_a_key(mode):
    with pytest.raises(ValueError, match="at least one key"):
        GrantLimiter(max_keys=0, **{mode: True})


def test_cannot_preserve_and_evict_active_keys():
    with pytest.raises(ValueError, match="mutually exclusive"):
        GrantLimiter(preserve_active=True, evict_oldest=True)


@pytest.mark.parametrize(
    ("address", "key", "proxy"),
    [
        ("192.0.2.1", "192.0.2.1", False),
        ("::ffff:192.0.2.1", "192.0.2.1", False),
        ("2001:db8:1:2::7%eth0", "2001:db8:1:2::/64", False),
        ("127.0.0.2", "127.0.0.2", True),
        ("10.1.2.3", "10.1.2.3", True),
        ("172.16.0.1", "172.16.0.1", True),
        ("172.32.0.1", "172.32.0.1", False),
        ("192.168.1.1", "192.168.1.1", True),
        ("::ffff:10.1.2.3", "10.1.2.3", True),
        ("::1", "::/64", True),
        ("fd00::7", "fd00::/64", True),
        ("fe80::1%eth0", "fe80::/64", False),
        ("169.254.1.1", "169.254.1.1", False),
    ],
)
def test_client_keys_and_proxy_ranges(address, key, proxy):
    assert client_ip_key(address) == key
    assert is_proxy_peer(address) is proxy


def test_invalid_client_address_is_not_a_proxy():
    assert not is_proxy_peer("invalid")
    with pytest.raises(ValueError):
        client_ip_key("invalid")


def test_headers_keep_prefetched_body_and_close_the_underlying_stream():
    raw, connection = io.BytesIO(b"POST / HTTP/1.1\r\nX: y\r\n\r\nbody"), Mock()
    stream = BoundedHeaderStream(raw, connection, 10)
    assert stream.readline(65537) == b"POST / HTTP/1.1\r\n"
    assert stream.readline() == b"X: y\r\n"
    assert stream.readline() == b"\r\n"
    assert stream.read1(2) == b"bo"
    assert stream.read1() == b"dy"
    assert stream.read1() == b""
    connection.settimeout.assert_called_once()
    stream.close()
    assert raw.closed


@pytest.mark.parametrize(
    "data",
    [
        b"x" * (MAX_HEADER_LINE + 1) + b"\n",
        b"x" * MAX_HEADER_LINE,
        b"x\n" * (MAX_HEADERS + 3),
        (b"x" * (MAX_HEADER_LINE - 1) + b"\n") * 2 + b"\n",
    ],
)
def test_header_line_count_and_total_byte_bounds(data):
    stream = BoundedHeaderStream(io.BytesIO(data), Mock(), 10)
    with pytest.raises(TimeoutError, match="header bounds"):
        while stream.readline(65537):
            pass


def test_header_bounds_are_inclusive():
    stream = BoundedHeaderStream(io.BytesIO((b"x" * (MAX_HEADER_LINE - 1) + b"\n") * 2), Mock(), 10)
    assert len(stream.readline(65537)) == MAX_HEADER_LINE
    assert len(stream.readline(65537)) == MAX_HEADER_LINE
    assert stream._header_bytes == MAX_HEADER_BYTES
    stream = BoundedHeaderStream(io.BytesIO(b"\n" * (MAX_HEADERS + 2)), Mock(), 10)
    assert all(stream.readline() == b"\n" for _ in range(MAX_HEADERS + 2))


def test_configured_line_bound_raises_a_distinct_header_error():
    stream = BoundedHeaderStream(io.BytesIO(b"abc\nlong\n"), Mock(), 10, max_line=4)
    assert stream.readline(65537) == b"abc\n"
    with pytest.raises(HeaderBoundsError):
        stream.readline(65537)


def test_header_deadline_covers_all_lines_and_byte_drips(monkeypatch):
    clock = Mock(side_effect=[0, 0, 9, 10])
    monkeypatch.setattr("service_http.bounded.time.monotonic", clock)
    raw = Mock()
    raw.read1.side_effect = [b"GET /\n", b"X"]
    connection = Mock()
    stream = BoundedHeaderStream(raw, connection, 10)
    assert stream.readline() == b"GET /\n"
    with pytest.raises(TimeoutError, match="deadline"):
        stream.readline()
    assert [call.args[0] for call in connection.settimeout.call_args_list] == [10, 1]


def body_handler(headers, raw=b"body"):
    message = Message()
    for name, value in headers.items():
        message[name] = value
    return SimpleNamespace(
        headers=message, connection=Mock(), rfile=io.BytesIO(raw), close_connection=False
    )


@pytest.mark.parametrize(
    ("headers", "status"),
    [
        ({}, 411),
        ({"Content-Length": "invalid"}, 411),
        ({"Content-Length": "4", "Transfer-Encoding": "chunked"}, 411),
        ({"Content-Length": "0"}, 413),
        ({"Content-Length": "-1"}, 413),
        ({"Content-Length": "5"}, 413),
    ],
)
def test_body_framing_is_refused_before_read(headers, status):
    handler = body_handler(headers)
    assert read_bounded_body(handler, 4, 10) == status
    assert handler.rfile.tell() == 0


def test_body_accepts_exact_limit_and_leaves_following_bytes():
    handler = body_handler({"Content-Length": "4"}, b"bodytail")
    assert read_bounded_body(handler, 4, 10) == b"body"
    assert handler.rfile.read() == b"tail"
    assert not handler.close_connection


def test_body_eof_closes_connection():
    handler = body_handler({"Content-Length": "4"}, b"bod")
    assert read_bounded_body(handler, 4, 10) == 400
    assert handler.close_connection


@pytest.mark.parametrize("socket_timeout", [False, True])
def test_body_deadline_is_absolute_and_timeout_closes_connection(monkeypatch, socket_timeout):
    monkeypatch.setattr("service_http.bounded.time.monotonic", Mock(side_effect=[0, 0, 9, 10]))
    handler = body_handler({"Content-Length": "4"})
    handler.rfile = Mock()
    handler.rfile.read1.side_effect = [b"b", TimeoutError()] if socket_timeout else [b"b", b"o"]
    assert read_bounded_body(handler, 4, 10) == 408
    assert handler.close_connection
    assert [call.args[0] for call in handler.connection.settimeout.call_args_list] == [10, 1]


def test_global_worker_bound_applies_to_proxy_peers_and_releases_after_failure(monkeypatch):
    monkeypatch.setattr(BoundedServer, "server_bind", lambda self: None)
    monkeypatch.setattr(BoundedServer, "server_activate", lambda self: None)
    dispatch = Mock()
    monkeypatch.setattr(ThreadingHTTPServer, "process_request", dispatch)
    monkeypatch.setattr(
        ThreadingHTTPServer,
        "process_request_thread",
        Mock(side_effect=RuntimeError("handler failed")),
    )
    listener = BoundedServer(("127.0.0.1", 0), BaseHTTPRequestHandler, 1)
    listener.shutdown_request = Mock()
    try:
        listener.process_request(Mock(), ("10.0.0.1", 1000))
        listener.process_request(Mock(), ("10.0.0.2", 1000))
        assert dispatch.call_count == 1
        listener.shutdown_request.assert_called_once()
        with pytest.raises(RuntimeError, match="handler failed"):
            listener.process_request_thread(Mock(), ("10.0.0.1", 1000))
        listener.process_request(Mock(), ("10.0.0.2", 1000))
        assert dispatch.call_count == 2
    finally:
        listener.server_close()


@pytest.mark.parametrize("address", ["192.0.2.1", "::ffff:192.0.2.1"])
def test_per_ip_cap_refuses_ninth_connection_and_releases_capacity(monkeypatch, address):
    monkeypatch.setattr(BoundedServer, "server_bind", lambda self: None)
    monkeypatch.setattr(BoundedServer, "server_activate", lambda self: None)
    dispatch = Mock()
    monkeypatch.setattr(ThreadingHTTPServer, "process_request", dispatch)
    monkeypatch.setattr(ThreadingHTTPServer, "process_request_thread", Mock())
    listener = BoundedServer(("127.0.0.1", 0), BaseHTTPRequestHandler, 64, max_per_ip=8)
    listener.shutdown_request = Mock()
    try:
        for port in range(1000, 1008):
            listener.process_request(Mock(), (address, port))
        assert dispatch.call_count == 8
        listener.shutdown_request.assert_not_called()
        refused = Mock()
        listener.process_request(refused, (address, 1008))
        assert dispatch.call_count == 8
        listener.shutdown_request.assert_called_once_with(refused)
        # A different public IP still has capacity; releasing one slot admits a retry.
        listener.process_request(Mock(), ("192.0.2.2", 1000))
        assert dispatch.call_count == 9
        listener.process_request_thread(Mock(), (address, 1000))
        listener.process_request(Mock(), (address, 1009))
        assert dispatch.call_count == 10
    finally:
        listener.server_close()


def test_ipv6_addresses_in_one_64_share_slots_but_other_prefixes_do_not(monkeypatch):
    monkeypatch.setattr(BoundedServer, "server_bind", lambda self: None)
    monkeypatch.setattr(BoundedServer, "server_activate", lambda self: None)
    dispatch = Mock()
    monkeypatch.setattr(ThreadingHTTPServer, "process_request", dispatch)
    monkeypatch.setattr(ThreadingHTTPServer, "process_request_thread", Mock())
    listener = BoundedServer(("127.0.0.1", 0), BaseHTTPRequestHandler, 64)
    listener.shutdown_request = Mock()
    try:
        for host in range(1, 9):
            listener.process_request(Mock(), (f"2001:db8:1:2::{host}", 1000))
        assert dispatch.call_count == 8
        listener.shutdown_request.assert_not_called()
        refused = Mock()
        listener.process_request(refused, ("2001:db8:1:2::9", 1000))
        assert dispatch.call_count == 8
        listener.shutdown_request.assert_called_once_with(refused)
        listener.process_request(Mock(), ("2001:db8:1:3::1", 1000))
        assert dispatch.call_count == 9
        listener.process_request_thread(Mock(), ("2001:db8:1:2::1", 1000))
        listener.process_request(Mock(), ("2001:db8:1:2::a", 1000))
        assert dispatch.call_count == 10
    finally:
        listener.server_close()


def test_shared_package_has_only_standard_library_and_own_imports():
    package = Path(service_http.__file__).parent
    for source in package.rglob("*.py"):
        for node in ast.walk(ast.parse(source.read_text())):
            if isinstance(node, ast.Import):
                names = [alias.name for alias in node.names]
            elif isinstance(node, ast.ImportFrom):
                if node.level:
                    continue
                names = [node.module or ""]
            else:
                continue
            assert all(
                name.split(".")[0] in sys.stdlib_module_names | {"service_http"} for name in names
            ), source
    # A fresh isolated interpreter also catches transitive and dynamic imports.
    script = """
import importlib.abc
import sys
class Boundary(importlib.abc.MetaPathFinder):
    def find_spec(self, fullname, path=None, target=None):
        if fullname.split('.')[0] not in sys.stdlib_module_names | {'service_http'}:
            raise AssertionError('unexpected dependency: ' + fullname)
sys.meta_path.insert(0, Boundary())
sys.path.insert(0, sys.argv[1])
import service_http
import service_http.bounded
import service_http.limiter
"""
    subprocess.run(  # noqa: S603 - fixed interpreter and synthetic script
        [sys.executable, "-I", "-c", script, str(package.parent)],
        check=True,
        capture_output=True,
        timeout=30,
    )


def test_shared_package_and_room_access_import_from_effective_image_sources(tmp_path):
    root = Path(__file__).resolve().parents[1]
    files = image_tree(root, tmp_path)
    assert {
        "service_http/__init__.py",
        "service_http/bounded.py",
        "service_http/limiter.py",
        "room_access/server.py",
    } <= set(files)
    script = """
import pathlib
import service_http
import room_access.server
assert pathlib.Path(service_http.__file__).is_relative_to(pathlib.Path.cwd())
assert room_access.server.GrantLimiter is service_http.GrantLimiter
assert room_access.server._BoundedServer is service_http.BoundedServer
"""
    subprocess.run(  # noqa: S603 - fixed interpreter and synthetic script
        [sys.executable, "-c", script],
        cwd=tmp_path,
        env={"PATH": os.environ.get("PATH", ""), "PYTHONDONTWRITEBYTECODE": "1"},
        check=True,
        capture_output=True,
        timeout=30,
    )
