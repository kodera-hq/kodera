"""Storage descriptors cannot escape scope or accept unverified provider metadata."""

import hashlib
import json
import secrets
from dataclasses import replace
from datetime import UTC, datetime
from types import SimpleNamespace
from urllib.parse import parse_qs, urlsplit
from uuid import uuid4

import pytest

from apps.media import storage_worker
from apps.media.storage import (
    ObjectDescriptor,
    S3Credential,
    S3Location,
    StorageRefusedError,
    disposition,
    presign,
)
from apps.media.storage_gateway import Gateway, message


def obj():
    return ObjectDescriptor(
        uuid4(),
        uuid4(),
        "example.txt",
        "text/plain",
        42,
        hashlib.sha256(secrets.token_bytes(42)).hexdigest(),
    )


@pytest.mark.parametrize(
    "change",
    [
        {"filename": "../outside"},
        {"filename": "bad\r\nheader"},
        {"filename": "bad\\path"},
        {"content_type": "text/html"},
        {"content_type": "image/svg+xml"},
        {"content_type": {}},
        {"size_bytes": True},
        {"size_bytes": 0},
        {"size_bytes": 26214401},
        {"sha256": "invalid"},
        {"organisation_id": "../outside"},
    ],
)
def test_upload_descriptor_refuses_unsafe_claims(change):
    with pytest.raises(StorageRefusedError):
        replace(obj(), **change)


def test_only_ids_form_object_keys_and_upload_headers_bind_the_claims():
    upload = obj()
    credential = S3Credential(secrets.token_hex(12), secrets.token_urlsafe(32))
    location = S3Location("https://storage.example.org", "example-bucket", "fr-par")
    url, headers = presign(location, credential, upload, method="PUT", now=datetime.now(UTC))
    assert (
        upload.key == f"organisations/{upload.organisation_id}/attachments/{upload.attachment_id}"
    )
    assert upload.filename not in urlsplit(url).path
    assert headers["content-length"] == str(upload.size_bytes)
    assert headers["content-type"] == upload.content_type
    assert headers["x-amz-checksum-sha256"] == upload.checksum
    assert headers["content-disposition"].startswith("attachment;")
    signed = parse_qs(urlsplit(url).query)["X-Amz-SignedHeaders"][0].split(";")
    assert set(signed) == {"host", *headers}
    assert credential.secret_key not in url
    assert credential.secret_key not in repr(credential)
    download, _ = presign(location, credential, upload, method="GET", now=datetime.now(UTC))
    assert parse_qs(urlsplit(download).query)["response-content-disposition"] == ["attachment"]
    assert "\r" not in disposition("été.txt")


def test_worker_reloads_a_rotated_mounted_credential_and_refuses_escaped_symlink(tmp_path):
    upload = obj()
    path = tmp_path / str(upload.organisation_id)
    worker = storage_worker.StorageWorker(storage_worker.DirectorySource(tmp_path))
    data = {
        "endpoint": "https://storage.example.org",
        "bucket": "example-bucket",
        "region": "fr-par",
        "accessKey": secrets.token_hex(12),
        "secretKey": secrets.token_urlsafe(32),
    }
    path.write_text(json.dumps(data))
    first = worker.execute({"operation": "upload", "object": message(upload)})
    data["accessKey"] = secrets.token_hex(12)
    path.write_text(json.dumps(data))
    second = worker.execute({"operation": "upload", "object": message(upload)})
    assert first["url"] != second["url"]
    assert data["accessKey"] in second["url"]
    path.unlink()
    path.symlink_to(tmp_path.parent / str(uuid4()))
    with pytest.raises(StorageRefusedError):
        worker.execute({"operation": "upload", "object": message(upload)})


@pytest.mark.parametrize(
    "change",
    [
        {"status": 404},
        {"content-length": "43"},
        {"content-type": "text/html"},
        {"x-amz-checksum-sha256": "invalid"},
        {"x-amz-checksum-sha256": None},
        {"x-amz-checksum-type": "COMPOSITE"},
        {"duplicate": True},
    ],
)
def test_completion_refuses_wrong_or_missing_actual_object_facts(monkeypatch, change):
    upload = obj()
    facts = {
        "content-length": str(upload.size_bytes),
        "content-type": upload.content_type,
        "x-amz-checksum-sha256": upload.checksum,
    }
    facts.update({k: v for k, v in change.items() if k not in {"status", "duplicate"}})
    pairs = [(k, v) for k, v in facts.items() if v is not None]
    if change.get("duplicate"):
        pairs.append(("Content-Length", str(upload.size_bytes)))
    response = SimpleNamespace(
        status=change.get("status", 200),
        getheaders=lambda: pairs,
        getheader=lambda k: facts.get(k),
        close=lambda: None,
    )
    calls = []

    def fetch(destination, **kwargs):
        calls.append(kwargs)
        return SimpleNamespace(close=lambda: None), response

    monkeypatch.setattr(storage_worker.outbound, "request", fetch)
    with pytest.raises(StorageRefusedError):
        storage_worker._verify(
            S3Location("https://storage.example.org", "example-bucket", "fr-par"),
            S3Credential(secrets.token_hex(12), secrets.token_urlsafe(32)),
            upload,
        )
    assert calls[0]["method"] == "HEAD"
    assert calls[0]["headers"]["x-amz-checksum-mode"] == "ENABLED"


def test_absent_gateway_is_refused_without_fallback(tmp_path):
    with pytest.raises(StorageRefusedError):
        Gateway(None)
    with pytest.raises(StorageRefusedError):
        Gateway(str(tmp_path / "missing")).call("upload", obj())


@pytest.fixture
def socket_directory():
    import tempfile
    from pathlib import Path

    with tempfile.TemporaryDirectory(prefix="km-", dir="/tmp") as path:
        yield Path(path)


def test_api_delegates_over_private_socket_without_receiving_storage_secret(
    tmp_path, socket_directory
):
    import stat
    import threading

    upload = obj()
    directory = tmp_path / "mounted"
    directory.mkdir()
    secret = secrets.token_urlsafe(32)
    (directory / str(upload.organisation_id)).write_text(
        json.dumps(
            {
                "endpoint": "https://storage.example.org",
                "bucket": "example-bucket",
                "region": "fr-par",
                "accessKey": secrets.token_hex(12),
                "secretKey": secret,
            }
        )
    )
    socket_path = socket_directory / "signer.sock"
    server = storage_worker.bind(socket_path, storage_worker.DirectorySource(directory))
    thread = threading.Thread(target=lambda: server.serve_forever(poll_interval=0.01), daemon=True)
    thread.start()
    try:
        result = Gateway(str(socket_path)).call("upload", upload)
        assert set(result) == {"url", "headers", "expiresAt"}
        assert secret not in json.dumps(result)
        assert upload.key in result["url"]
        assert stat.S_IMODE(socket_path.stat().st_mode) == 0o600
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=2)
    assert not thread.is_alive()


@pytest.mark.parametrize(
    "environment",
    [
        {"SCW_AUTH_KEY": "placeholder"},
        {"SOPS_AGE_KEY_FILE": "placeholder"},
        {"DJANGO_DEBUG": "true"},
        {"DJANGO_SETTINGS_MODULE": "other.profile"},
        {"KODERA_FAULT_TEST": "1"},
    ],
)
def test_worker_startup_reuses_the_deployed_environment_refusals(
    monkeypatch, environment, tmp_path
):
    import sys

    monkeypatch.setattr(
        sys,
        "argv",
        [
            "media-worker",
            "--socket",
            str(tmp_path / "example.sock"),
            "--secret-directory",
            str(tmp_path / "mounted"),
        ],
    )
    monkeypatch.setattr(
        storage_worker, "serve", lambda *args: pytest.fail("unsafe worker reached its socket")
    )
    with pytest.raises(SystemExit) as failure:
        storage_worker.main(environment)
    assert failure.value.code == 2


@pytest.mark.parametrize(
    "status, result, mismatch",
    [
        (200, {"verified": 1}, False),
        (200, {"verified": False}, False),
        (409, {"error": "object verification failed"}, True),
        (503, {"error": "storage unavailable"}, False),
    ],
)
def test_gateway_distinguishes_object_mismatch_from_unavailable_or_invalid_reply(
    monkeypatch, tmp_path, status, result, mismatch
):
    from apps.media import storage_gateway
    from apps.media.storage import ObjectMismatchError

    class Connection:
        def __init__(self, path):
            self.closed = False

        def request(self, *args, **kwargs):
            pass

        def getresponse(self):
            return SimpleNamespace(
                status=status, read=lambda n: json.dumps(result).encode(), close=lambda: None
            )

        def close(self):
            self.closed = True

    monkeypatch.setattr(storage_gateway, "_Connection", Connection)
    with pytest.raises(StorageRefusedError) as failure:
        Gateway(str(tmp_path / "signer.sock")).call("verify", obj())
    assert isinstance(failure.value, ObjectMismatchError) is mismatch


def test_worker_delete_executes_signed_delete_then_verifies_head_404(
    tmp_path, socket_directory, monkeypatch
):
    """BUG-0021 & BUG-0025: delete_object performs signed DELETE followed by signed HEAD == 404."""
    import threading

    from apps.media import storage_gateway

    upload = obj()
    directory = tmp_path / "mounted"
    directory.mkdir()
    (directory / str(upload.organisation_id)).write_text(
        json.dumps(
            {
                "endpoint": "https://storage.example.org",
                "bucket": "example-bucket",
                "region": "fr-par",
                "accessKey": secrets.token_hex(12),
                "secretKey": secrets.token_urlsafe(32),
            }
        )
    )
    methods_seen: list[str] = []
    head_status = [404]

    def fake_request(destination, **kwargs):
        methods_seen.append(kwargs["method"])
        status = 204 if kwargs["method"] == "DELETE" else head_status[0]
        return SimpleNamespace(close=lambda: None), SimpleNamespace(
            status=status, close=lambda: None
        )

    monkeypatch.setattr(storage_worker.outbound, "request", fake_request)
    socket_path = socket_directory / "delete.sock"
    server = storage_worker.bind(socket_path, storage_worker.DirectorySource(directory))
    thread = threading.Thread(target=lambda: server.serve_forever(poll_interval=0.01), daemon=True)
    thread.start()
    try:
        assert storage_gateway.delete_object(upload.key, socket_path=str(socket_path)) == {
            "deleted": True
        }
        assert methods_seen == ["DELETE", "HEAD"]

        # Fail closed when post-DELETE HEAD still sees 200 OK instead of 404!
        methods_seen.clear()
        head_status[0] = 200
        with pytest.raises(StorageRefusedError):
            storage_gateway.delete_object(upload, socket_path=str(socket_path))
        assert methods_seen == ["DELETE", "HEAD"]
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=2)


def test_sixteen_concurrent_worker_rpcs_succeed_while_one_s3_head_blocks_3s(
    tmp_path, socket_directory, monkeypatch
):
    """BUG-0022: Bounded concurrent _UnixServer serves 16 RPCs while 1 verify HEAD blocks 3s."""
    import threading
    import time
    from concurrent.futures import ThreadPoolExecutor

    upload = obj()
    directory = tmp_path / "mounted"
    directory.mkdir()
    (directory / str(upload.organisation_id)).write_text(
        json.dumps(
            {
                "endpoint": "https://storage.example.org",
                "bucket": "example-bucket",
                "region": "fr-par",
                "accessKey": secrets.token_hex(12),
                "secretKey": secrets.token_urlsafe(32),
            }
        )
    )
    head_entered = threading.Event()

    def slow_verify(destination, **kwargs):
        head_entered.set()
        time.sleep(3.0)
        pairs = [
            ("content-length", str(upload.size_bytes)),
            ("content-type", upload.content_type),
            ("x-amz-checksum-sha256", upload.checksum),
        ]
        return SimpleNamespace(close=lambda: None), SimpleNamespace(
            status=200,
            getheaders=lambda: pairs,
            getheader=lambda k: None,
            close=lambda: None,
        )

    monkeypatch.setattr(storage_worker.outbound, "request", slow_verify)
    socket_path = socket_directory / "concurrent.sock"
    server = storage_worker.bind(socket_path, storage_worker.DirectorySource(directory))
    thread = threading.Thread(target=lambda: server.serve_forever(poll_interval=0.01), daemon=True)
    thread.start()
    try:
        gw = Gateway(str(socket_path))
        with ThreadPoolExecutor(max_workers=17) as pool:
            slow_fut = pool.submit(gw.call, "verify", upload)
            assert head_entered.wait(timeout=2.0)
            t0 = time.monotonic()
            fast_futs = [pool.submit(gw.call, "upload", upload) for _ in range(16)]
            fast_results = [f.result(timeout=2.0) for f in fast_futs]
            elapsed_fast = time.monotonic() - t0
            assert len(fast_results) == 16
            assert elapsed_fast < 2.0, (
                f"16 concurrent presigns blocked on slow HEAD ({elapsed_fast:.2f}s)"
            )
            assert slow_fut.result(timeout=5.0) == {"verified": True}
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=2)


def test_prefix_listing_signs_only_the_organisation_attachment_namespace():
    from apps.media.storage import presign_prefix_request

    organisation_id = uuid4()
    location = S3Location("https://storage.example.org", "synthetic-bucket", "fr-par")
    credential = S3Credential("synthetic", "synthetic-secret")
    url, headers = presign_prefix_request(
        location, credential, organisation_id, now=datetime.now(UTC), continuation="page-two"
    )
    parsed = urlsplit(url)
    query = parse_qs(parsed.query)
    assert parsed.path == "/synthetic-bucket"
    assert query["prefix"] == [f"organisations/{organisation_id}/attachments/"]
    assert query["continuation-token"] == ["page-two"]
    assert query["max-keys"] == ["10"]
    assert headers == {}
    with pytest.raises(StorageRefusedError):
        presign_prefix_request(
            location,
            credential,
            organisation_id,
            now=datetime.now(UTC),
            key=f"organisations/{uuid4()}/attachments/{uuid4()}",
        )


@pytest.mark.parametrize(
    "mutation",
    ["foreign-prefix", "foreign-key", "missing-token", "doctype", "utf16", "dot", "dotdot"],
)
def test_prefix_listing_refuses_untrusted_xml_and_namespace_escape(monkeypatch, mutation):
    organisation_id = uuid4()
    prefix = f"organisations/{organisation_id}/attachments/"
    key = prefix + str(uuid4())
    prefix_text = "organisations/elsewhere/attachments/" if mutation == "foreign-prefix" else prefix
    key_text = "organisations/elsewhere/attachments/key" if mutation == "foreign-key" else key
    if mutation in {"dot", "dotdot"}:
        key_text = prefix + ("./key" if mutation == "dot" else "../key")
    truncated = "true" if mutation == "missing-token" else "false"
    document = (
        f'<ListBucketResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">'
        f"<Prefix>{prefix_text}</Prefix><IsTruncated>{truncated}</IsTruncated>"
        f"<Contents><Key>{key_text}</Key></Contents></ListBucketResult>"
    )
    if mutation == "doctype":
        document = '<!DOCTYPE x [<!ENTITY x "expanded">]>' + document
    raw = document.encode("utf-16" if mutation == "utf16" else "utf-8")
    closed = []
    monkeypatch.setattr(
        storage_worker.outbound,
        "request",
        lambda *args, **kwargs: (
            SimpleNamespace(close=lambda: closed.append("connection")),
            SimpleNamespace(
                status=200, read=lambda size: raw, close=lambda: closed.append("response")
            ),
        ),
    )
    with pytest.raises(StorageRefusedError):
        storage_worker._prefix_request(
            S3Location("https://storage.example.org", "synthetic-bucket", "fr-par"),
            S3Credential("synthetic", "synthetic-secret"),
            organisation_id,
        )
    assert closed == ["response", "connection"]


@pytest.mark.parametrize("segment", ["./key", "../key", "key/.", "key/.."])
def test_prefix_delete_refuses_dot_segments(segment):
    from apps.media.storage import presign_prefix_request

    org = uuid4()
    with pytest.raises(StorageRefusedError):
        presign_prefix_request(
            S3Location("https://storage.example.org", "synthetic-bucket", "fr-par"),
            S3Credential("synthetic", "synthetic-secret"),
            org,
            now=datetime.now(UTC),
            key=f"organisations/{org}/attachments/{segment}",
        )


def test_prefix_worker_refuses_malformed_organisation_before_loading_credentials():
    source = SimpleNamespace(load=lambda org: pytest.fail("invalid ID reached credentials"))
    with pytest.raises(StorageRefusedError):
        storage_worker.StorageWorker(source).execute(
            {
                "operation": "attachment_prefix",
                "object": {"organisationId": "invalid", "continuation": None, "key": None},
            }
        )


@pytest.mark.parametrize("count", [10, 11])
def test_prefix_listing_page_limit_is_ten(monkeypatch, count):
    organisation_id = uuid4()
    prefix = f"organisations/{organisation_id}/attachments/"
    keys = [prefix + str(uuid4()) for _ in range(count)]
    contents = "".join(f"<Contents><Key>{key}</Key></Contents>" for key in keys)
    raw = (
        f'<ListBucketResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">'
        f"<Prefix>{prefix}</Prefix><IsTruncated>false</IsTruncated>{contents}"
        "</ListBucketResult>"
    ).encode()
    monkeypatch.setattr(
        storage_worker.outbound,
        "request",
        lambda *a, **k: (
            SimpleNamespace(close=lambda: None),
            SimpleNamespace(status=200, read=lambda n: raw, close=lambda: None),
        ),
    )

    def listing():
        return storage_worker._prefix_request(
            S3Location("https://storage.example.org", "synthetic-bucket", "fr-par"),
            S3Credential("synthetic", "synthetic-secret"),
            organisation_id,
        )

    if count == 10:
        assert listing() == (keys, None)
    else:
        with pytest.raises(StorageRefusedError):
            listing()


@pytest.mark.parametrize("chunked", [False, True])
def test_gateway_absolute_deadline_covers_delayed_second_chunk(monkeypatch, chunked):
    import contextlib
    import socket
    import threading
    import time

    from apps.media import storage_gateway

    # Socket-pair transport exercises the real HTTP parser and deadline-aware recv_into.
    pair = socket.socketpair()
    client_fd = pair[0].detach()
    client = storage_gateway._DeadlineSocket(socket.AF_UNIX, socket.SOCK_STREAM, fileno=client_fd)
    server = pair[1]

    def connect(connection):
        client.deadline = connection.deadline
        connection.sock = client

    monkeypatch.setattr(storage_gateway._Connection, "connect", connect)
    first_sent = threading.Event()
    second_sent = threading.Event()

    def serve():
        with server:
            server.recv(8192)
            time.sleep(0.05)
            if chunked:
                server.sendall(
                    b'HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nB\r\n{"deleted":\r\n'
                )
            else:
                server.sendall(b'HTTP/1.1 200 OK\r\nContent-Length: 17\r\n\r\n{"deleted":')
            first_sent.set()
            time.sleep(0.05)
            second_sent.set()
            with contextlib.suppress(OSError):
                server.sendall(b"6\r\n true}\r\n0\r\n\r\n" if chunked else b" true}")

    thread = threading.Thread(target=serve)
    thread.start()
    try:
        with pytest.raises(StorageRefusedError):
            Gateway("/synthetic/gateway.sock", deadline=time.monotonic() + 0.075).delete_object(
                obj()
            )
        assert first_sent.is_set()
        assert not second_sent.is_set(), "the absolute deadline must expire before the second chunk"
    finally:
        client.close()
        thread.join(timeout=2)
