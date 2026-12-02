"""Pre-body authentication and fair admission for the room-access listener."""

from email.message import Message
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from unittest.mock import Mock

import pytest

from room_access import server as room_server


@pytest.mark.parametrize(
    "bearer", ["", "Basic credentials", "Bearer ", "Bearer bad token", "Bearer " + "x" * 2048]
)
def test_invalid_authorization_is_refused_before_any_body_read(monkeypatch, bearer):
    monkeypatch.setattr(room_server._BoundedServer, "server_bind", lambda self: None)
    monkeypatch.setattr(room_server._BoundedServer, "server_activate", lambda self: None)
    listener = room_server.make_token_server("127.0.0.1", 0, Mock(), frozenset())
    read = Mock(side_effect=AssertionError("unauthenticated body was read"))
    monkeypatch.setattr(room_server, "_read", read)
    try:
        handler = listener.RequestHandlerClass.__new__(listener.RequestHandlerClass)
        handler.path = "/token"
        handler.headers = Message()
        handler.headers["Authorization"] = bearer
        handler.headers["Content-Length"] = "4096"
        handler._send = Mock()
        handler.do_POST()
        assert handler._send.call_args.args[0] == 401
        read.assert_not_called()
    finally:
        listener.server_close()


def test_credential_limit_is_checked_before_body_read(monkeypatch):
    monkeypatch.setattr(room_server._BoundedServer, "server_bind", lambda self: None)
    monkeypatch.setattr(room_server._BoundedServer, "server_activate", lambda self: None)
    limiter = room_server.GrantLimiter(1)
    assert limiter.credential("limited-token") is None
    listener = room_server.make_token_server("127.0.0.1", 0, Mock(), frozenset(), limiter=limiter)
    read = Mock(side_effect=AssertionError("rate-limited body was read"))
    monkeypatch.setattr(room_server, "_read", read)
    try:
        handler = listener.RequestHandlerClass.__new__(listener.RequestHandlerClass)
        handler.path = "/token"
        handler.headers = Message()
        handler.headers["Authorization"] = "Bearer limited-token"
        handler.headers["Content-Length"] = "4096"
        handler._rate_limited = Mock()
        handler.do_POST()
        handler._rate_limited.assert_called_once()
        read.assert_not_called()
    finally:
        listener.server_close()


def test_per_ip_slots_share_ipv6_prefix_and_release_on_completion_and_start_failure(monkeypatch):
    monkeypatch.setattr(room_server._BoundedServer, "server_bind", lambda self: None)
    monkeypatch.setattr(room_server._BoundedServer, "server_activate", lambda self: None)
    dispatch = Mock()
    monkeypatch.setattr(ThreadingHTTPServer, "process_request", dispatch)
    monkeypatch.setattr(ThreadingHTTPServer, "process_request_thread", Mock())
    listener = room_server._BoundedServer(("127.0.0.1", 0), BaseHTTPRequestHandler, 64)
    listener.shutdown_request = Mock()
    try:
        for host in range(1, 10):
            listener.process_request(Mock(), (f"2001:db8:1:2::{host}", 1000))
        assert dispatch.call_count == 8
        assert listener.shutdown_request.call_count == 1
        # Internal reverse-proxy peers (e.g. Caddy on edge bridge) are bounded only by global workers.
        for _ in range(12):
            listener.process_request(Mock(), ("172.18.0.2", 1000))
        assert dispatch.call_count == 20
        for _ in range(12):
            listener.process_request_thread(Mock(), ("172.18.0.2", 1000))
        listener.process_request(Mock(), ("2001:db8:1:3::1", 1000))
        assert dispatch.call_count == 21
        listener.process_request_thread(Mock(), ("2001:db8:1:2::1", 1000))
        listener.process_request(Mock(), ("2001:db8:1:2::10", 1000))
        assert dispatch.call_count == 22
        dispatch.side_effect = RuntimeError("thread could not start")
        with pytest.raises(RuntimeError):
            listener.process_request(Mock(), ("::ffff:192.0.2.1", 1000))
        assert "192.0.2.1" not in listener._active_by_ip
        assert room_server._client_ip_key("::ffff:192.0.2.1") == "192.0.2.1"
    finally:
        listener.server_close()
