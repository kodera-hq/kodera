"""Google Drive & Microsoft Teams workspace importers and coexistence bridge tests.

1. Hermetic parser tests (no database required):
   - `google_drive` Takeout wrapper stripping (`Takeout/Drive/`), `.md`/`.txt`/`.html` Google Docs
     heading & list conversion with active `<script>`/`<svg>` stripping, and Google Sheets `.csv`
     typed Collection + row inference.
   - `microsoft_teams` Graph `19:...@thread.tacv2` channel IDs, HTML message body sanitization,
     `replyToId` thread parent linking, inline `from.user` / `from.application` discovery, and
     zero-privilege `external_admin_privilege_ignored` flagging on external owners/admins.
2. PostgreSQL integration tests (`@pytest.mark.django_db(transaction=True)`):
   - End-to-end `imports.preview`, `imports.execute` (`google_drive` hierarchical Docs + Collections),
     and `imports.execute_matrix_replay` (`microsoft_teams` room + thread replay).
   - `coexistence.create_bridge` + signed `coexistence.receive_inbound_event` for `microsoft_teams`
     with canonical `19:...@thread.tacv2` channel scope and HTML body sanitization.
"""

from __future__ import annotations

import hashlib
import io
import json
import time
import zipfile
from typing import Any
from uuid import UUID

import pytest

from apps.extensions import coexistence, import_parsers, imports
from apps.extensions.wire import ExtensionRefusedError


def _build_zip(entries: dict[str, str | bytes]) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for name, content in entries.items():
            raw = content.encode("utf-8") if isinstance(content, str) else content
            zf.writestr(name, raw)
    return buf.getvalue()


def test_google_drive_parser_strips_takeout_wrapper_converts_html_and_builds_csv_collections():
    raw = _build_zip(
        {
            "Takeout/Drive/Engineering/Architecture.html": (
                "<!doctype html><html><head><style>body{color:red}</style>"
                "<script>alert('xss')</script></head><body>"
                "<h1>System Architecture</h1>"
                "<p> Core control plane specification. </p>"
                "<ul><li>Zero trust edge</li><li>PostgreSQL isolation</li></ul>"
                "<svg><onload=evil()></svg></body></html>"
            ),
            "Takeout/Drive/Engineering/Runbook.md": "# Incident Runbook\n\nEscalate via SRE channel.",
            "Takeout/Drive/Finance/Budget.csv": (
                "Item,Amount,Approved,TargetDate\n"
                "PRO2-S Pool,290.50,true,2026-12-15\n"
                "Storage Tier,45.00,false,2026-12-20\n"
            ),
        }
    )
    parsed = import_parsers.parse("google_drive", raw)
    keys = [item.external_key for item in parsed.items]
    assert "google_drive:folder:Engineering" in keys
    assert "google_drive:folder:Finance" in keys
    assert "google_drive:page:Engineering/Architecture.html" in keys
    assert "google_drive:page:Engineering/Runbook.md" in keys
    assert "google_drive:page:Finance/Budget.csv" in keys
    assert "google_drive:row:Finance/Budget.csv:1" in keys
    assert "google_drive:row:Finance/Budget.csv:2" in keys

    arch_item = next(
        i
        for i in parsed.items
        if i.external_key == "google_drive:page:Engineering/Architecture.html"
    )
    assert arch_item.title == "Architecture"
    assert arch_item.parent_key == "google_drive:folder:Engineering"
    assert "# System Architecture" in arch_item.markdown
    assert "- Zero trust edge" in arch_item.markdown
    assert "alert" not in arch_item.markdown
    assert "svg" not in arch_item.markdown.lower()

    csv_table = next(
        i for i in parsed.items if i.external_key == "google_drive:page:Finance/Budget.csv"
    )
    prop_types = {p["name"]: p["type"] for p in csv_table.properties}
    assert prop_types == {
        "Item": "text",
        "Amount": "number",
        "Approved": "checkbox",
        "TargetDate": "date",
    }

    with pytest.raises(ExtensionRefusedError, match="import_google_drive_no_pages"):
        import_parsers.parse("google_drive", _build_zip({"Takeout/Drive/readme.bin": b"\x00\x01"}))


def test_microsoft_teams_parser_supports_graph_threads_html_bodies_and_ignores_external_admins():
    raw = _build_zip(
        {
            "channels.json": json.dumps(
                [
                    {
                        "id": "19:eng-architecture@thread.tacv2",
                        "displayName": "Architecture",
                        "description": "Core platform reviews",
                    }
                ]
            ),
            "users.json": json.dumps(
                [
                    {
                        "id": "aad-user-alice",
                        "displayName": "Alice Martin",
                        "mail": "alice@kodera-test.fr",
                        "roles": ["owner"],
                    }
                ]
            ),
            "Architecture/messages_01.json": json.dumps(
                {
                    "value": [
                        {
                            "id": "1760000100",
                            "createdDateTime": "2026-12-01T09:00:00Z",
                            "from": {
                                "user": {"id": "aad-user-alice", "displayName": "Alice Martin"}
                            },
                            "body": {
                                "contentType": "html",
                                "content": "<p> Kickoff @channel <script>evil()</script> review </p>",
                            },
                            "attachments": [{"id": "att-1"}],
                        },
                        {
                            "id": "1760000200",
                            "replyToId": "1760000100",
                            "createdDateTime": "2026-12-01T09:05:00Z",
                            "from": {
                                "user": {
                                    "id": "aad-user-bob",
                                    "displayName": "Bob Leroy",
                                    "userPrincipalName": "bob@kodera-test.fr",
                                    "isAdmin": True,
                                }
                            },
                            "body": {"contentType": "text", "content": "Thread reply looks good"},
                        },
                        {
                            "id": "1760000300",
                            "createdDateTime": "2026-12-01T09:06:00Z",
                            "from": {
                                "application": {"id": "teams-ci-bot", "displayName": "CI Bot"}
                            },
                            "body": {"contentType": "text", "content": "Build green"},
                        },
                    ]
                }
            ),
        }
    )
    parsed = import_parsers.parse("microsoft_teams", raw)
    assert len(parsed.channels) == 1
    assert parsed.channels[0].external_id == "19:eng-architecture@thread.tacv2"
    assert parsed.channels[0].name == "Architecture"
    assert parsed.omitted_assets == 1
    assert len(parsed.messages) == 3

    root_msg, reply_msg, bot_msg = parsed.messages
    assert root_msg.thread_parent_key is None
    assert "evil" not in root_msg.text
    assert "＠channel" in root_msg.text
    assert (
        reply_msg.thread_parent_key
        == "microsoft_teams:message:19:eng-architecture@thread.tacv2:1760000100"
    )
    assert bot_msg.author_external_id == "teams-ci-bot"

    users_by_id = {u.external_id: u for u in parsed.external_users}
    assert users_by_id["aad-user-alice"].had_external_admin_privilege is True
    assert users_by_id["aad-user-alice"].email == "alice@kodera-test.fr"
    assert users_by_id["aad-user-bob"].had_external_admin_privilege is True
    assert users_by_id["aad-user-bob"].email == "bob@kodera-test.fr"
    assert users_by_id["teams-ci-bot"].is_bot is True
    assert users_by_id["teams-ci-bot"].email is None

    # Duplicate message IDs and duplicate channel folders are refused.
    with pytest.raises(ExtensionRefusedError, match="import_duplicate_object"):
        import_parsers.parse(
            "microsoft_teams",
            _build_zip(
                {
                    "channels.json": json.dumps(
                        [
                            {"id": "19:ch1@thread.tacv2", "displayName": "General"},
                            {"id": "19:ch2@thread.tacv2", "displayName": "general"},
                        ]
                    ),
                    "General/messages.json": "[]",
                }
            ),
        )
    with pytest.raises(ExtensionRefusedError, match="import_duplicate_object"):
        import_parsers.parse(
            "microsoft_teams",
            _build_zip(
                {
                    "channels.json": json.dumps(
                        [{"id": "19:ch1@thread.tacv2", "displayName": "General"}]
                    ),
                    "General/messages.json": json.dumps(
                        [
                            {"id": "dup1", "text": "one"},
                            {"id": "dup1", "text": "two"},
                        ]
                    ),
                }
            ),
        )


@pytest.mark.django_db(transaction=True)
def test_gdrive_import_execution_and_msteams_replay_and_coexistence_bridge(settings, monkeypatch):
    from apps.docs.models import Collection, Document
    from apps.identity.models import Identity, User
    from apps.media import outbound
    from apps.orgs.models import Membership, Organisation
    from apps.workspaces.models import Channel, Workspace
    from services.identity.access_tokens import VerifiedAccessToken

    issuer = "https://auth.kodera.test/realms/connectors-org"
    now = int(time.time())
    settings.KODERA_COEXISTENCE_SEAL_KEY = hashlib.sha256(b"connectors-seal-key").digest()
    monkeypatch.setattr(outbound, "addresses", lambda host, port: ("93.184.216.34",))

    org = Organisation.objects.create(
        slug="connectors-org",
        realm="connectors-org",
        issuer=issuer,
        name="Connectors Org",
        state=Organisation.State.ACTIVE,
    )
    owner_user = User.objects.create(email="alice@kodera-test.fr", display_name="Alice")
    Identity.objects.create(
        user=owner_user,
        organisation=org,
        issuer=issuer,
        realm="connectors-org",
        subject="alice-sub",
        email="alice@kodera-test.fr",
        enabled=True,
    )
    Membership.objects.create(
        user=owner_user,
        organisation=org,
        role=Membership.Role.OWNER,
        state=Membership.State.ACTIVE,
    )
    ws = Workspace.objects.create(organisation=org, name="Connectors WS")
    ch = Channel.objects.create(workspace=ws, kind="text", name="architecture", position=0)

    verified = VerifiedAccessToken(
        issuer=issuer,
        subject="alice-sub",
        audience=("kodera-server",),
        issued_at=now,
        expires_at=now + 3600,
        not_before=None,
        amr=("pwd",),
        acr=None,
        auth_time=now,
        email="alice@kodera-test.fr",
        email_verified=True,
    )

    # 1. Google Drive preview + execute creates hierarchical Docs + typed CSV Collection.
    gdrive_zip = _build_zip(
        {
            "My Drive/Specs/Overview.html": "<h1>Overview</h1><p>Imported from Drive</p>",
            "My Drive/Specs/Roadmap.csv": "Milestone,Done\nU2 WarmPool,true\nConnectors,true\n",
        }
    )
    gd_preview = imports.preview(
        verified=verified, organisation_id=org.id, source="google_drive", raw=gdrive_zip
    )
    assert gd_preview["counts"]["docs_pages_total"] == 3  # folder Specs + Overview + Roadmap table
    assert gd_preview["counts"]["collections_total"] == 1
    assert gd_preview["counts"]["collection_rows_total"] == 2

    gd_exec = imports.execute(
        verified=verified,
        organisation_id=org.id,
        source="google_drive",
        raw=gdrive_zip,
        dry_run=False,
        limit=25,
    )
    assert gd_exec["complete"] is True
    assert Document.objects.filter(workspace=ws).count() == 5
    assert Collection.objects.filter(workspace=ws).count() == 1

    # 2. Microsoft Teams preview + Matrix replay with thread parent resolution.
    teams_zip = _build_zip(
        {
            "channels.json": json.dumps(
                [{"id": "19:eng-architecture@thread.tacv2", "displayName": "Architecture"}]
            ),
            "Architecture/messages.json": json.dumps(
                [
                    {
                        "id": "m100",
                        "createdDateTime": "2026-12-01T10:00:00Z",
                        "from": {
                            "user": {
                                "id": "u-alice",
                                "displayName": "Alice",
                                "mail": "alice@kodera-test.fr",
                                "roles": ["owner"],
                            }
                        },
                        "body": {"contentType": "html", "content": "<p>Root Teams post</p>"},
                    },
                    {
                        "id": "m101",
                        "replyToId": "m100",
                        "createdDateTime": "2026-12-01T10:02:00Z",
                        "from": {"user": {"id": "u-guest", "displayName": "External Guest"}},
                        "body": {"contentType": "text", "content": "Reply in Teams thread"},
                    },
                ]
            ),
        }
    )
    sent_events: list[tuple[str, str, dict[str, Any]]] = []

    class _FakeMatrix:
        def send_message(self, *, room_id: str, txn_id: str, content: dict[str, Any]) -> str:
            sent_events.append((room_id, txn_id, content))
            return f"$evt-{len(sent_events)}"

    ch_map: dict[str, UUID] = {"19:eng-architecture@thread.tacv2": ch.id}
    tm_preview = imports.preview(
        verified=verified,
        organisation_id=org.id,
        source="microsoft_teams",
        raw=teams_zip,
        channel_map=ch_map,
    )
    assert tm_preview["counts"]["messages_total"] == 2
    assert tm_preview["counts"]["thread_replies_total"] == 1
    assert tm_preview["counts"]["members_matched"] == 1
    assert "external_admin_privilege_ignored" in tm_preview["warnings"]

    tm_replay = imports.replay_matrix(
        verified=verified,
        organisation_id=org.id,
        source="microsoft_teams",
        raw=teams_zip,
        channel_map={"architecture": ch.id},
        matrix_transport=_FakeMatrix(),
        room_map={ch.id: "!arch:connectors-org.kodera.io"},
    )
    assert tm_replay["replayed_messages"] == 2
    assert len(sent_events) == 2
    assert sent_events[1][2]["m.relates_to"]["event_id"] == "$evt-1"

    # 3. Microsoft Teams live coexistence bridge creation + signed inbound Graph-shaped event.
    secret = "synthetic-msteams-coexistence-secret-0123456789"
    bridge = coexistence.create_bridge(
        verified=verified,
        organisation_id=org.id,
        channel_id=ch.id,
        source="microsoft_teams",
        external_workspace_id="01950000-0000-7000-8000-000000000088",
        external_channel_id="19:eng-architecture@thread.tacv2",
        outbound_endpoint="https://hooks.example.com/teams/bridge",
        signing_secret=secret,
    )
    assert bridge.source == "microsoft_teams"

    inbound_body = json.dumps(
        {
            "id": "teams-evt-001",
            "channelIdentity": {
                "teamId": "01950000-0000-7000-8000-000000000088",
                "channelId": "19:eng-architecture@thread.tacv2",
            },
            "from": {"user": {"id": "aad-camille", "displayName": "Camille"}},
            "body": {
                "contentType": "html",
                "content": "<div>Live Teams sync <script>x()</script></div>",
            },
        }
    ).encode("utf-8")
    sig = coexistence.sign_inbound_webhook(secret, now, inbound_body)
    receipt = coexistence.receive_webhook(
        bridge_id=bridge.id,
        headers={
            "X-Kodera-Coexistence-Timestamp": str(now),
            "X-Kodera-Coexistence-Signature": sig,
        },
        raw_body=inbound_body,
        matrix_transport=_FakeMatrix(),
        room_id="!arch:connectors-org.kodera.io",
        now_ts=now,
    )
    assert receipt["accepted"] is True
    assert receipt["status"] == "delivered"
    assert "Live Teams sync" in sent_events[-1][2]["body"]
    assert "script" not in sent_events[-1][2]["body"].lower()
