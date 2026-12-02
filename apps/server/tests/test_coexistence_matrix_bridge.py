"""Controlled external Matrix bridge acceptance and downgrade coverage."""

import hmac
import importlib
import json
from datetime import timedelta
from pathlib import Path
from unittest.mock import Mock

import pytest
from django.utils import timezone
from test_extension_migrator_coexistence import (
    FakeSynapseTransport,
    _create_channel,
    _sign_coexistence,
    world as world,
)
from workspace_safety.test_moderation import world as moderation_world  # noqa: F401

from apps.extensions import coexistence
from apps.extensions.models import CoexistenceBridge, CoexistenceReplayGuard
from apps.extensions.wire import ExtensionRefusedError
from apps.media import outbound


@pytest.fixture
def bridge(world, monkeypatch, request):
    org, workspace, _, tokens = world
    monkeypatch.setattr(
        outbound,
        "target",
        lambda url, **kwargs: outbound.Target(
            url=url, scheme="https", host="hooks.example.org", port=443, path="/coex"
        ),
    )
    source = getattr(request, "param", "matrix")
    return coexistence.create_bridge(
        verified=tokens[1],
        organisation_id=org.id,
        channel_id=_create_channel(workspace, name="matrix-external").id,
        source=source,
        external_workspace_id=" Matrix.Partner.org:8448 " if source == "matrix" else "T01",
        external_channel_id="!room:matrix.partner.org:8448" if source == "matrix" else "C01",
        outbound_endpoint="https://hooks.example.org/coex",
        signing_secret="s" * 36,
    )


@pytest.mark.django_db(transaction=True)
@pytest.mark.parametrize("wrapped", [False, True])
def test_matrix_bridge_creation_and_signed_event(bridge, wrapped):
    assert bridge.source == "matrix"
    assert bridge.external_workspace_id == "matrix.partner.org:8448"
    transport = FakeSynapseTransport()
    payload = {
        "origin": bridge.external_workspace_id,
        "room_id": bridge.external_channel_id,
        "event_id": "$event/with+punctuation:matrix.partner.org",
        "sender": "@camille:matrix.partner.org",
        "sender_display_name": "Camille",
        "content": {"msgtype": "m.text", "body": "External conversation"},
    }
    raw = json.dumps({"event": payload} if wrapped else payload).encode()
    args = dict(
        bridge_id=bridge.id,
        raw_body=raw,
        headers=_sign_coexistence("s" * 36, 1795000000, raw),
        now_ts=1795000000,
        matrix_transport=transport,
        room_id="!local:workspace.example",
    )
    assert coexistence.receive_webhook(**args)["accepted"] is True
    assert "External conversation" in transport.calls[0][2]["body"]
    assert "Camille" in transport.calls[0][2]["body"]
    with pytest.raises(ExtensionRefusedError, match="coexistence_event_replayed"):
        coexistence.receive_webhook(**args)


@pytest.mark.parametrize(
    "server,room,code",
    [
        (
            "matrix.local.example",
            "!room:matrix.local.example",
            "coexistence_self_homeserver_refused",
        ),
        (
            "matrix.local.example:8448",
            "!room:matrix.local.example:8448",
            "coexistence_self_homeserver_refused",
        ),
        ("matrix.partner.org", "#alias:matrix.partner.org", "coexistence_matrix_room_invalid"),
        ("matrix.partner.org", "!room:other.example", "coexistence_scope_mismatch"),
        ("localhost", "!room:localhost", "coexistence_matrix_server_invalid"),
        ("127.0.0.1", "!room:127.0.0.1", "coexistence_matrix_server_invalid"),
        ("192.0.2.1", "!room:192.0.2.1", "coexistence_matrix_server_invalid"),
        ("[::1]", "!room:localhost", "coexistence_matrix_server_invalid"),
    ],
)
def test_matrix_invalid_scope(settings, server, room, code):
    settings.KODERA_SYNAPSE_SERVER_NAME = "MATRIX.LOCAL.EXAMPLE:8448"
    with pytest.raises(ExtensionRefusedError, match=code) as exc:
        coexistence.create_bridge(
            verified=None,
            organisation_id=None,
            channel_id=None,
            source="matrix",
            external_workspace_id=server,
            external_channel_id=room,
            outbound_endpoint="https://hooks.example.org/coex",
            signing_secret="s" * 36,
        )
    assert exc.value.status == 422


@pytest.mark.parametrize(
    "patch",
    [
        {"content": {"msgtype": "m.notice", "body": "Notice"}},
        {"content": {"msgtype": "m.image", "body": "Image"}},
        {"content": {"msgtype": "m.text", "io.kodera.bridge_id": None}},
        {"unsigned": {"kodera_bridge_id": None}},
        {"sender": "@kodera-agent:partner.example"},
        {"sender": "@_kodera_worker:partner.example"},
    ],
)
@pytest.mark.django_db(transaction=True)
def test_matrix_echo_refused(bridge, patch):
    payload = {
        "origin": bridge.external_workspace_id,
        "room_id": bridge.external_channel_id,
        "event_id": "$echo",
        "sender": "@person:matrix.partner.org",
        "content": {"msgtype": "m.text", "body": "Echo"},
        **patch,
    }
    raw = json.dumps(payload).encode()
    with pytest.raises(ExtensionRefusedError, match="coexistence_echo_loop_refused") as exc:
        coexistence.receive_webhook(
            bridge_id=bridge.id,
            raw_body=raw,
            headers=_sign_coexistence("s" * 36, 1795000000, raw),
            now_ts=1795000000,
        )
    assert exc.value.status == 409


@pytest.mark.django_db(transaction=True)
def test_matrix_migration_reversible(bridge):
    from django.db import connection
    from django.db.migrations.executor import MigrationExecutor

    module = importlib.import_module("apps.extensions.migrations.0017_matrix_coexistence_bridge")
    assert module.Migration.dependencies == [("extensions", "0016_markdown_import_source")]
    source = Path(module.__file__).read_text()
    assert "lock_timeout='5s'" in source
    assert "statement_timeout='30s'" in source
    # Reverse with real bridge/replay data, then restore the latest schema for subsequent tests.
    guard = CoexistenceReplayGuard.objects.create(
        bridge=bridge,
        external_event_id="event",
        event_sha256="0" * 64,
        direction="inbound",
        state="queued",
        expires_at=timezone.now() + timedelta(days=1),
    )
    executor = MigrationExecutor(connection)
    latest = executor.loader.graph.leaf_nodes()
    try:
        executor.migrate([("extensions", "0016_markdown_import_source")])
        assert not CoexistenceBridge.objects.filter(source="matrix").exists()
        assert not CoexistenceReplayGuard.objects.filter(id=guard.id).exists()
    finally:
        MigrationExecutor(connection).migrate(latest)
    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT tgenabled FROM pg_trigger WHERE NOT tgisinternal "
            "AND tgrelid IN ('extensions_coexistencebridge'::regclass, "
            "'extensions_coexistencereplayguard'::regclass)"
        )
        triggers = cursor.fetchall()
    assert triggers and all(enabled == "O" for (enabled,) in triggers)


@pytest.mark.parametrize(
    "server,room",
    [
        ("matrix.partner.org", "!room:matrix.partner.org"),
        ("matrix.partner.org:8448", "!public/room:matrix.partner.org:8448"),
        (" MATRIX.PARTNER.ORG ", " !room:matrix.partner.org "),
    ],
)
def test_canonical_matrix_scope(server, room):
    ws, ch = coexistence._matrix_scope(server, room)
    assert ws == server.strip().lower()
    assert ch == room.strip()


@pytest.mark.parametrize("own", ["", None, "   "])
def test_unconfigured_local_server_refused(settings, own):
    settings.KODERA_SYNAPSE_SERVER_NAME = own
    settings.KODERA_MATRIX_DOMAIN_SUFFIX = own
    with pytest.raises(ExtensionRefusedError, match="coexistence_self_homeserver_refused") as exc:
        coexistence._matrix_scope("matrix.partner.org", "!room:matrix.partner.org")
    assert exc.value.status == 422


def test_managed_tenant_domain_suffix_refused(settings):
    settings.KODERA_SYNAPSE_SERVER_NAME = ""
    settings.KODERA_MATRIX_DOMAIN_SUFFIX = "kodera.io"
    for target in ("kodera.io", "acme.kodera.io", "acme.kodera.io:8448"):
        with pytest.raises(
            ExtensionRefusedError, match="coexistence_self_homeserver_refused"
        ) as exc:
            coexistence._matrix_scope(target, f"!room:{target}")
        assert exc.value.status == 422


def test_matrix_identifier_hash_does_not_collapse_punctuation():
    assert coexistence._matrix_identifier("$event/one") != coexistence._matrix_identifier(
        "$event_one"
    )
    assert len(coexistence._matrix_identifier("$" + "x" * 1023)) <= 128
    with pytest.raises(ExtensionRefusedError):
        coexistence._matrix_identifier("$" + "x" * 1024)


def test_matrix_migration_state_matches_model():
    from django.db.migrations.loader import MigrationLoader
    from django.db.migrations.state import ModelState

    state = MigrationLoader(None).project_state(("extensions", "0017_matrix_coexistence_bridge"))
    assert (
        state.models[("extensions", "coexistencebridge")].options["constraints"]
        == ModelState.from_model(CoexistenceBridge).options["constraints"]
    )


@pytest.mark.parametrize(
    "patch",
    [
        {"content": {"msgtype": "m.notice", "body": "Notice"}},
        {"content": {"msgtype": "m.image"}},
        {"content": {"io.kodera.bridge_id": None}},
        {"unsigned": {"kodera_bridge_id": None}},
        {"sender": "@kodera-agent:partner.example"},
        {"sender": "@_kodera_worker:partner.example"},
    ],
)
def test_matrix_echo_markers_before_delivery(patch):
    assert coexistence._has_echo_markers(patch)
    assert coexistence._has_echo_markers({"event": patch})


def test_matrix_event_hmac_authenticates_exact_body():
    raw = json.dumps(
        {
            "event_id": "$event",
            "sender": "@person:partner.example",
            "content": {"msgtype": "m.text", "body": "Hello"},
        }
    ).encode()
    sig = coexistence.sign_inbound_webhook("s" * 36, 1795000000, raw)
    coexistence._verify_hmac_constant_time(
        scheme="v1", provided_sig=sig, secret="s" * 36, ts=1795000000, raw_body=raw
    )
    with pytest.raises(ExtensionRefusedError, match="coexistence_signature_invalid"):
        coexistence._verify_hmac_constant_time(
            scheme="v1", provided_sig=sig, secret="s" * 36, ts=1795000000, raw_body=raw + b" "
        )


@pytest.mark.parametrize("source", ["slack", "discord"])
def test_legacy_identifiers_remain_strict(source):
    with pytest.raises(ExtensionRefusedError):
        coexistence.create_bridge(
            verified=None,
            organisation_id=None,
            channel_id=None,
            source=source,
            external_workspace_id="partner.example:8448",
            external_channel_id="!room:partner.example:8448",
            outbound_endpoint="https://hooks.example.org/coex",
            signing_secret="s" * 36,
        )


def test_matrix_attribution_is_inert_text():
    from apps.extensions.member_matching import inert_author_attribution

    author_id = coexistence._matrix_identifier("@person:partner.example")
    text = inert_author_attribution("matrix", author_id, "Camille")
    assert text == f"Imported author: Camille (Matrix {author_id})"


@pytest.mark.django_db(transaction=True)
@pytest.mark.parametrize("bridge", ["matrix", "slack", "discord"], indirect=True)
@pytest.mark.parametrize("queued", [False, True])
def test_inbound_mentions_and_outbound_echo_are_blocked(bridge, queued):
    payload = {
        "external_workspace_id": bridge.external_workspace_id,
        "external_channel_id": bridge.external_channel_id,
        "event_id": "mention-event",
        "sender": "@person:matrix.partner.org",
        "sender_display_name": "External @ROOM",
        "text": "Hello @room and @RoOm",
    }
    raw = json.dumps(payload).encode()
    transport = FakeSynapseTransport()
    coexistence.receive_webhook(
        bridge_id=bridge.id,
        raw_body=raw,
        headers=_sign_coexistence("s" * 36, 1795000000, raw),
        now_ts=1795000000,
        matrix_transport=None if queued else transport,
        room_id="!local:workspace.example",
    )
    if queued:
        # Older queued payloads must be sanitized again at the actual send boundary.
        CoexistenceReplayGuard.objects.filter(bridge=bridge).update(
            sanitized_payload={"body": "Legacy @ROOM and @room"}
        )
        result = coexistence.drain_coexistence_inbound(
            matrix_transport=transport,
            room_map={bridge.channel_id: "!local:workspace.example"},
        )
        assert result["delivered"] == 1
    assert len(transport.calls) == 1
    content = transport.calls[0][2]
    assert content["m.mentions"] == {}
    assert content["io.kodera.bridge_id"] == str(bridge.id)
    assert "@room" not in content["body"].lower()
    assert "＠room" in content["body"].lower() or "@\u200broom" in content["body"].lower()
    guard = CoexistenceReplayGuard.objects.get(bridge=bridge, direction="inbound")
    assert guard.matrix_event_id
    assert (
        coexistence.enqueue_outbound_coexistence(
            workspace_id=bridge.workspace_id,
            channel_id=bridge.channel_id,
            matrix_event_id=guard.matrix_event_id,
            sender="@person:workspace.example",
            sender_display_name="Member",
            text="Edited text with all metadata removed",
        )
        == []
    )
    assert not CoexistenceReplayGuard.objects.filter(bridge=bridge, direction="outbound").exists()


@pytest.mark.parametrize(
    "sender,metadata",
    [
        ("@_kodera_worker:local.example", None),
        ("@person:local.example", {"io.kodera.bridge_id": "bridge"}),
        ("@person:local.example", {"kodera_bridge_id": "bridge"}),
    ],
)
@pytest.mark.django_db
def test_outbound_sender_markers_refused(sender, metadata):
    assert (
        coexistence.enqueue_outbound_coexistence(
            workspace_id=None,
            channel_id=None,
            matrix_event_id="$event",
            sender=sender,
            sender_display_name="Member",
            text="Echo",
            metadata=metadata,
        )
        == []
    )


@pytest.mark.django_db(transaction=True)
@pytest.mark.parametrize("bridge", ["matrix", "slack", "discord"], indirect=True)
@pytest.mark.parametrize("scheme", ["v0", "v1"])
def test_signature_scheme_scoped_to_source(bridge, scheme):
    raw = b"{}"
    ts = 1795000000
    prefix = f"{ts}." if scheme == "v1" else f"v0:{ts}:"
    sig = scheme + "=" + hmac.digest(b"s" * 36, prefix.encode() + raw, "sha256").hex()
    args = dict(bridge_id=bridge.id, scheme=scheme, provided_sig=sig, ts=ts, raw_body=raw)
    if scheme == "v0" and bridge.source != "slack":
        with pytest.raises(ExtensionRefusedError, match="coexistence_signature_invalid") as exc:
            coexistence._verify_inbound_hmac_prelock(**args)
        assert exc.value.status == 401
    else:
        assert coexistence._verify_inbound_hmac_prelock(**args)[1].id == bridge.id


@pytest.mark.django_db(transaction=True)
@pytest.mark.parametrize("state,expected", [("active", None), ("cutoff", 410), ("revoked", 403)])
def test_lifecycle_checked_only_after_hmac(bridge, monkeypatch, state, expected):
    raw = b"{}"
    ts = 1795000000
    # The database normally wipes revoked secrets. Exercise a sealed lifecycle snapshot too.
    if state == "revoked":
        bridge.revoked_at = timezone.now()
    monkeypatch.setattr(
        coexistence.CoexistenceBridge.objects, "filter", lambda **kw: Mock(first=lambda: bridge)
    )
    cutoff_query = Mock()
    cutoff_query.exists.return_value = state == "cutoff"
    cutoff_filter = Mock(return_value=cutoff_query)
    monkeypatch.setattr(coexistence.WorkspaceCutoff.objects, "filter", cutoff_filter)
    args = dict(bridge_id=bridge.id, scheme="v1", ts=ts, raw_body=raw)
    with pytest.raises(ExtensionRefusedError, match="coexistence_signature_invalid") as exc:
        coexistence._verify_inbound_hmac_prelock(provided_sig="v1=" + "0" * 64, **args)
    assert exc.value.status == 401
    cutoff_filter.assert_not_called()
    sig = coexistence.sign_inbound_webhook("s" * 36, ts, raw)
    if expected is None:
        assert coexistence._verify_inbound_hmac_prelock(provided_sig=sig, **args)[1] == bridge
    else:
        with pytest.raises(ExtensionRefusedError) as exc:
            coexistence._verify_inbound_hmac_prelock(provided_sig=sig, **args)
        assert exc.value.status == expected


@pytest.mark.django_db(transaction=True)
@pytest.mark.parametrize("state", ["absent", "wiped", "corrupted"])
@pytest.mark.parametrize("scheme", ["v0", "v1"])
def test_unverifiable_bridge_is_unauthenticated(bridge, monkeypatch, state, scheme):
    bridge.source = "slack"
    if state == "wiped":
        bridge.sealed_signing_secret = b""
        bridge.revoked_at = timezone.now()
    elif state == "corrupted":
        bridge.sealed_signing_secret = b"x" * 48
    monkeypatch.setattr(
        coexistence.CoexistenceBridge.objects,
        "filter",
        lambda **kw: Mock(first=lambda: None if state == "absent" else bridge),
    )
    cutoff_filter = Mock(side_effect=AssertionError("unauthenticated lifecycle read"))
    monkeypatch.setattr(coexistence.WorkspaceCutoff.objects, "filter", cutoff_filter)
    compare = Mock(wraps=hmac.compare_digest)
    monkeypatch.setattr(coexistence.hmac, "compare_digest", compare)
    with pytest.raises(ExtensionRefusedError, match="coexistence_signature_invalid") as exc:
        coexistence._verify_inbound_hmac_prelock(
            bridge_id=bridge.id,
            scheme=scheme,
            provided_sig=scheme + "=" + "0" * 64,
            ts=1795000000,
            raw_body=b"{}",
        )
    assert exc.value.status == 401
    expected, supplied = compare.call_args.args
    assert expected.startswith((scheme + "=").encode())
    assert len(expected) == len(supplied) == 67
    cutoff_filter.assert_not_called()


@pytest.mark.django_db(transaction=True)
def test_inbound_event_is_blocked_across_bridges_after_echo_window(bridge, world):
    org, _, _, tokens = world
    other = coexistence.create_bridge(
        verified=tokens[1],
        organisation_id=org.id,
        channel_id=bridge.channel_id,
        source="slack",
        external_workspace_id="T02",
        external_channel_id="C02",
        outbound_endpoint="https://hooks.example.org/coex",
        signing_secret="s" * 36,
    )
    guard = CoexistenceReplayGuard.objects.create(
        bridge=bridge,
        external_event_id="relayed-event",
        event_sha256="0" * 64,
        direction="inbound",
        state="delivered",
        matrix_event_id="$old-relay",
        expires_at=timezone.now() + timedelta(days=1),
    )
    CoexistenceReplayGuard.objects.filter(id=guard.id).update(
        updated_at=timezone.now() - timedelta(minutes=5)
    )
    assert (
        coexistence.enqueue_outbound_coexistence(
            workspace_id=other.workspace_id,
            channel_id=other.channel_id,
            matrix_event_id="$old-relay",
            sender="@person:local.example",
            sender_display_name="Member",
            text="Changed text",
        )
        == []
    )
    assert not CoexistenceReplayGuard.objects.filter(direction="outbound").exists()


@pytest.mark.django_db(transaction=True)
def test_database_refuses_mutable_matrix_room_alias(bridge):
    from django.db import IntegrityError, transaction

    from core.db.ids import new_uuid7

    bridge.id = new_uuid7()
    bridge.external_channel_id = "#alias:matrix.partner.org:8448"
    with transaction.atomic(), pytest.raises(IntegrityError) as exc:
        bridge.save(force_insert=True)
    assert exc.value.__cause__.diag.constraint_name == "extension_coexistence_ext_ids"
