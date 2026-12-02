"""No real network is used: all DNS and socket answers are owned synthetic fixtures."""

import io
import ipaddress
import secrets
import socket
import time
from contextlib import nullcontext
from email.message import Message
from types import SimpleNamespace

import pytest

from apps.media import outbound, preview_guard, unfurl


@pytest.fixture(autouse=True)
def isolated_transport(monkeypatch):
    # Lease integration is exercised with independent PostgreSQL sessions in test_media_unfurl_capacity.
    monkeypatch.setattr(preview_guard, "cluster_lane", nullcontext)


def global_ip():
    while True:
        address = ipaddress.ip_address(secrets.randbits(32))
        if address.is_global and not address.is_multicast and not address.is_reserved:
            return str(address)


@pytest.mark.parametrize(
    "ip",
    [
        "127.0.0.1",
        "10.0.0.1",
        "172.16.0.1",
        "192.168.0.1",
        "100.64.0.1",
        "169.254.169.254",
        "0.0.0.1",
        "224.0.0.1",
        "240.0.0.1",
        "::1",
        "fc00::1",
        "fe80::1",
        "::ffff:127.0.0.1",
        "::ffff:8.8.8.8",
        "64:ff9b::a9fe:a9fe",
    ],
)
def test_private_reserved_and_translated_addresses_refuse(ip):
    with pytest.raises(outbound.BlockedTargetError):
        outbound.public_address(ip)


@pytest.mark.parametrize(
    "url",
    [
        "file:///etc/passwd",
        "ftp://example.org/a",
        "https://user:password@example.org/",
        "https://example.org:0/",
        "https://example.org:8443/",
        "https://example.org/%xx",
        "https://example.org\\@localhost/",
        "http://localhost/",
        "http://example.org/\r\n",
    ],
)
def test_url_syntax_cannot_bypass_the_transport_policy(url):
    with pytest.raises(outbound.BlockedTargetError):
        outbound.target(url)


def test_all_dns_answers_are_checked_before_any_connection(monkeypatch):
    allowed = global_ip()
    monkeypatch.setattr(
        socket,
        "getaddrinfo",
        lambda *args: [
            (socket.AF_INET, socket.SOCK_STREAM, socket.IPPROTO_TCP, "", (allowed, 443)),
            (socket.AF_INET, socket.SOCK_STREAM, socket.IPPROTO_TCP, "", ("127.0.0.1", 443)),
        ],
    )
    with pytest.raises(outbound.BlockedTargetError):
        outbound.addresses(outbound.target("https://example.org/"), time.monotonic() + 3)


class FakeSocket:
    def __init__(self, wire):
        self.wire, self.sent, self.connected, self.timeouts = wire, b"", None, []
        self.closed = False

    def settimeout(self, timeout):
        self.timeouts.append(timeout)

    def connect(self, address):
        self.connected = address

    def makefile(self, mode, buffering=0):
        return io.BytesIO(self.wire)

    def sendall(self, value):
        self.sent += value

    def close(self):
        self.closed = True


def test_dns_rebinding_cannot_change_the_pinned_tcp_address_or_tls_hostname(monkeypatch):
    approved = global_ip()
    calls = []

    def dns(*args):
        calls.append(args)
        value = approved if len(calls) == 1 else "127.0.0.1"
        return [(socket.AF_INET, socket.SOCK_STREAM, socket.IPPROTO_TCP, "", (value, 443))]

    wire = b"HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
    transport = FakeSocket(wire)
    sni = []
    context = SimpleNamespace(
        set_alpn_protocols=lambda _: None,
        wrap_socket=lambda raw, server_hostname: sni.append(server_hostname) or raw,
    )
    monkeypatch.setattr(socket, "getaddrinfo", dns)
    monkeypatch.setattr(socket, "socket", lambda *args: transport)
    monkeypatch.setattr(outbound.ssl, "create_default_context", lambda: context)
    result = unfurl.unfurl("https://example.org/")
    assert result["url"] == "https://example.org/"
    assert len(calls) == 1
    assert transport.connected == (approved, 443)
    assert sni == ["example.org"]
    assert b"Host: example.org\r\n" in transport.sent
    assert transport.closed


def response(body=b"", *, status=200, headers=None):
    message = Message()
    for key, value in (headers or {"Content-Type": "text/html"}).items():
        message[key] = value
    stream = io.BytesIO(body)
    result = SimpleNamespace(
        status=status, headers=message, chunked=False, received=0, closed=False
    )
    result.getheader = lambda key, default=None: message.get(key, default)

    def read(size):
        value = stream.read(size)
        result.received += len(value)
        return value

    result.read1 = read
    result.close = lambda: setattr(result, "closed", True)
    return result


def test_redirect_to_loopback_is_revalidated_before_connect(monkeypatch):
    redirect = response(status=302, headers={"Location": "http://169.254.169.254/latest/"})
    calls = []

    def fetch(destination, **kwargs):
        calls.append(destination.url)
        if len(calls) > 1:
            outbound.addresses(destination, kwargs["deadline"])
            raise AssertionError("private target was not refused")
        return SimpleNamespace(close=lambda: None), redirect

    monkeypatch.setattr(unfurl, "request", fetch)
    with pytest.raises(outbound.BlockedTargetError):
        unfurl.unfurl("https://example.org/")
    assert redirect.closed


def test_redirect_budget_allows_three_hops_and_refuses_fourth_or_non_web_port(monkeypatch):
    hops = [
        response(status=302, headers={"Location": "https://example.org/hop-1"}),
        response(status=302, headers={"Location": "https://example.org/hop-2"}),
        response(status=302, headers={"Location": "https://example.org/hop-3"}),
        response(b"<title>Reached</title>"),
    ]
    seen = []

    def fetch_three(destination, **kwargs):
        seen.append(destination.url)
        return SimpleNamespace(close=lambda: None), hops[len(seen) - 1]

    monkeypatch.setattr(unfurl, "request", fetch_three)
    result = unfurl.unfurl("https://example.org/start")
    assert result["canonicalUrl"] == "https://example.org/hop-3"
    assert result["title"] == "Reached"
    assert len(seen) == 4

    too_many = [
        response(status=302, headers={"Location": f"https://example.org/hop-{index}"})
        for index in range(1, 5)
    ]
    count = [0]

    def fetch_four(destination, **kwargs):
        index = count[0]
        count[0] += 1
        return SimpleNamespace(close=lambda: None), too_many[index]

    monkeypatch.setattr(unfurl, "request", fetch_four)
    with pytest.raises(outbound.BlockedTargetError):
        unfurl.unfurl("https://example.org/start")
    assert count[0] == 4

    bad_port = response(status=302, headers={"Location": "https://example.org:8443/next"})
    monkeypatch.setattr(
        unfurl, "request", lambda *args, **kwargs: (SimpleNamespace(close=lambda: None), bad_port)
    )
    with pytest.raises(outbound.BlockedTargetError):
        unfurl.unfurl("https://example.org/start")
    assert bad_port.closed


def test_large_unknown_length_body_is_capped_and_connection_closed(monkeypatch):
    answer = response(b"x" * (unfurl.MAX_BODY + 10000))
    monkeypatch.setattr(
        unfurl, "request", lambda *args, **kwargs: (SimpleNamespace(close=lambda: None), answer)
    )
    with pytest.raises(outbound.FetchError, match="fetch refused") as failure:
        unfurl.unfurl("https://example.org/")
    assert failure.value.reason == "too-large"
    assert answer.received == unfurl.MAX_BODY + 1
    assert answer.closed


def test_metadata_is_plain_text_and_private_canonical_and_unvalidated_image_are_omitted(
    monkeypatch,
):
    body = b"""<title>Fallback</title><meta property="og:title" content="&lt;script&gt;bad()&lt;/script&gt;Safe &lt;b&gt;title&lt;/b&gt;"><meta name="description" content="&lt;img src=x onerror=bad()&gt;Description"><link rel="canonical" href="http://127.0.0.1/private"><meta property="og:image" content="http://169.254.169.254/image">"""
    answer = response(body)
    monkeypatch.setattr(
        unfurl, "request", lambda *args, **kwargs: (SimpleNamespace(close=lambda: None), answer)
    )
    result = unfurl.unfurl("https://example.org/article")
    assert result["title"] == "Safe title"
    assert result["description"] == "Description"
    assert result["canonicalUrl"] == "https://example.org/article"
    assert "image" not in result


def _unfurl_body(monkeypatch, body: bytes, url: str = "https://example.org/article"):
    answer = response(body)
    monkeypatch.setattr(
        unfurl, "request", lambda *args, **kwargs: (SimpleNamespace(close=lambda: None), answer)
    )
    return unfurl.unfurl(url)


def test_metadata_falls_back_to_twitter_cards_and_application_name(monkeypatch):
    body = b"""<title>Ignored when a card names the page</title>
<meta name="twitter:title" content="Fix &lt;b&gt;flaky&lt;/b&gt; build">
<meta name="twitter:description" content="&lt;script&gt;steal()&lt;/script&gt;Retries the cache step">
<meta name="application-name" content="GitLab">"""
    result = _unfurl_body(monkeypatch, body)
    assert result["title"] == "Fix flaky build"
    assert result["description"] == "Retries the cache step"
    assert result["siteName"] == "GitLab"
    assert set(result) == {"url", "canonicalUrl", "title", "description", "siteName"}


def test_open_graph_still_wins_over_every_fallback(monkeypatch):
    body = b"""<title>Page</title>
<meta property="og:title" content="OG title"><meta name="twitter:title" content="Card title">
<meta property="og:description" content="OG description">
<meta name="twitter:description" content="Card description">
<meta name="description" content="Meta description">
<meta property="og:site_name" content="GitHub"><meta name="application-name" content="Other">
<meta name="twitter:site" content="@other">"""
    result = _unfurl_body(monkeypatch, body)
    assert result["title"] == "OG title"
    assert result["description"] == "OG description"
    assert result["siteName"] == "GitHub"


def test_markup_only_sources_fall_through_to_the_next_one(monkeypatch):
    body = b"""<title>Real &amp; plain</title>
<meta property="og:title" content="&lt;script&gt;x()&lt;/script&gt;&lt;style&gt;b{}&lt;/style&gt;">
<meta property="og:description" content="   ">
<meta name="description" content="Kept">
<meta name="twitter:site" content="@linear">"""
    result = _unfurl_body(monkeypatch, body)
    assert result["title"] == "Real & plain"
    assert result["description"] == "Kept"
    assert result["siteName"] == "linear"


def test_labelled_developer_facts_stand_in_for_a_missing_description(monkeypatch):
    body = b"""<meta property="og:title" content="Add retries by octo &#183; Pull Request #42">
<meta name="octolytics-dimension-repository_nwo" content="octo/repo">
<meta name="twitter:label1" content="State"><meta name="twitter:data1" content="&lt;i&gt;Merged&lt;/i&gt;">
<meta name="twitter:label2" content="Reviews"><meta name="twitter:data2" content="">
<meta name="twitter:label3" content="Labels"><meta name="twitter:data3" content="ci">"""
    result = _unfurl_body(monkeypatch, body, "https://github.com/octo/repo/pull/42")
    assert result["title"] == "Add retries by octo \u00b7 Pull Request #42"
    assert result["description"] == "State: Merged \u00b7 Labels: ci"
    assert result["siteName"] == ""


def test_fallback_fields_stay_within_contract_bounds(monkeypatch):
    long_title = "t" * 4000
    long_text = "d" * 9000
    long_site = "s" * 900
    body = (
        f'<meta name="twitter:title" content="{long_title}">'
        f'<meta name="twitter:description" content="{long_text}">'
        f'<meta name="application-name" content="{long_site}">'
    ).encode()
    result = _unfurl_body(monkeypatch, body)
    assert len(result["title"]) == unfurl.MAX_TITLE == 512
    assert len(result["description"]) == unfurl.MAX_DESCRIPTION == 2000
    assert len(result["siteName"]) == unfurl.MAX_SITE_NAME == 255

    facts = "".join(
        f'<meta name="twitter:label{i}" content="{"L" * 500}">'
        f'<meta name="twitter:data{i}" content="{"D" * 500}">'
        for i in range(1, 10)
    ).encode()
    result = _unfurl_body(monkeypatch, facts)
    assert 0 < len(result["description"]) <= unfurl.MAX_DESCRIPTION
    assert result["description"].count(":") == unfurl.MAX_LABELLED_FACTS


def test_socket_file_retains_the_transport_until_response_close():
    left, right = socket.socketpair()
    try:
        transport = outbound._Transport(left, time.monotonic() + 1)
        reader = transport.makefile("rb")
        transport.close()
        right.sendall(b"ok")
        assert reader.read(2) == b"ok"
        reader.close()
    finally:
        left.close()
        right.close()


def test_tls_handshake_uses_only_the_time_left_after_tcp_connect(monkeypatch):
    now = [100.0]
    monkeypatch.setattr(outbound.time, "monotonic", lambda: now[0])
    wire = FakeSocket(b"")

    def connect(address):
        wire.connected = address
        now[0] = 102.9

    wire.connect = connect
    observed = []

    def tls(raw, server_hostname):
        observed.append(raw.timeouts[-1])
        return raw

    context = SimpleNamespace(set_alpn_protocols=lambda _: None, wrap_socket=tls)
    monkeypatch.setattr(outbound.socket, "socket", lambda *args: wire)
    monkeypatch.setattr(outbound.ssl, "create_default_context", lambda: context)
    destination = outbound.target("https://example.org/")
    approved = global_ip()
    connection = outbound.PinnedConnection(
        destination,
        [(socket.AF_INET, socket.SOCK_STREAM, socket.IPPROTO_TCP, "", (approved, 443))],
        103.0,
    )
    try:
        connection.connect()
        assert 0 < observed[0] < 0.11
    finally:
        connection.close()


def test_timed_out_udp_dns_lookups_release_slots_immediately_and_isolate_pools():
    """BUG-0019 & BUG-0020: 4 timed-out UDP queries release slots on deadline so the 5th succeeds."""
    import ipaddress
    import struct
    import threading
    from concurrent.futures import ThreadPoolExecutor

    public = global_ip()
    public_bytes = ipaddress.IPv4Address(public).packed

    # Silent UDP socket simulating an unresponsive DNS server.
    silent = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    silent.bind(("127.0.0.1", 0))
    silent_port = silent.getsockname()[1]

    # Responsive local UDP DNS stub answering A=public and AAAA=NOERROR(0 answers).
    live = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    live.bind(("127.0.0.1", 0))
    live_port = live.getsockname()[1]
    stop = threading.Event()

    def responder():
        live.settimeout(0.05)
        while not stop.is_set():
            try:
                packet, addr = live.recvfrom(4096)
            except TimeoutError:
                continue
            except OSError:
                break
            if len(packet) < 12:
                continue
            txid = packet[:2]
            _, offset = outbound._decode_dns_name(packet, 12)
            qtype, _ = struct.unpack("!HH", packet[offset : offset + 4])
            question = packet[12 : offset + 4]
            if qtype == 1:
                header = txid + struct.pack("!HHHHH", 0x8180, 1, 1, 0, 0)
                answer = struct.pack("!HHHIH", 0xC00C, 1, 1, 60, 4) + public_bytes
                live.sendto(header + question + answer, addr)
            else:
                header = txid + struct.pack("!HHHHH", 0x8180, 1, 0, 0, 0)
                live.sendto(header + question, addr)

    worker = threading.Thread(target=responder, daemon=True)
    worker.start()
    dest = outbound.target("https://example.org/")
    try:
        # 4 concurrent timed-out lookups in the 4-slot unfurl pool; meanwhile webhook pool succeeds!
        def timed_out_unfurl(idx: int):
            with pytest.raises(outbound.PreSendFetchError) as err:
                outbound.addresses(
                    dest,
                    time.monotonic() + 0.35,
                    pool="unfurl",
                    scope_key=f"org-{idx}",
                    nameservers=[("127.0.0.1", silent_port)],
                )
            return err.value.reason

        with ThreadPoolExecutor(max_workers=5) as executor:
            futures = [executor.submit(timed_out_unfurl, idx) for idx in range(4)]
            # While unfurl's 4 slots are busy waiting on silent UDP, webhook pool is isolated:
            webhook_res = outbound.addresses(
                dest,
                time.monotonic() + 1.0,
                pool="webhook",
                nameservers=[("127.0.0.1", live_port)],
            )
            assert webhook_res[0][4] == (public, 443)
            reasons = [fut.result(timeout=3.0) for fut in futures]
            assert reasons == ["timeout"] * 4

        # Immediately after deadline expiry, all 4 unfurl slots are free for a 5th lookup:
        fifth = outbound.addresses(
            dest,
            time.monotonic() + 1.0,
            pool="unfurl",
            scope_key="org-5",
            nameservers=[("127.0.0.1", live_port)],
        )
        assert fifth == [
            (socket.AF_INET, socket.SOCK_STREAM, socket.IPPROTO_TCP, "", (public, 443))
        ]
    finally:
        stop.set()
        silent.close()
        live.close()
        worker.join(timeout=1.0)


@pytest.mark.parametrize(
    "host,ascii_host",
    [
        ("faß.example", "xn--fa-hia.example"),
        ("βόλος.example", "xn--nxasmm1c.example"),
        ("ＥＸＡＭＰＬＥ.org", "example.org"),
        ("EXAMPLE.org.", "example.org"),
        ("2606:4700:4700::1111", "2606:4700:4700::1111"),
    ],
)
def test_outbound_uses_nontransitional_idna2008(host, ascii_host):
    authority = f"[{host}]" if ":" in host else host
    destination = outbound.target(f"https://{authority}/")
    assert destination.host == ascii_host


@pytest.mark.parametrize(
    "host",
    [
        "bad_host.example",
        "-bad.example",
        "bad-.example",
        "xn--.example",
        "a..example",
        "a\u200d.example",
        "a" * 64 + ".example",
    ],
)
def test_outbound_idna_rejects_non_std3_labels(host):
    with pytest.raises(outbound.BlockedTargetError):
        outbound.target(f"https://{host}/")


def test_outbound_preserves_distinct_idna2008_names():
    assert (
        outbound.target("https://faß.example/").host
        != outbound.target("https://fass.example/").host
    )
    assert (
        outbound.target("https://βόλος.example/").host
        != outbound.target("https://βόλοσ.example/").host
    )
