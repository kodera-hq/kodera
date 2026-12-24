"""Comprehensive H4.2 tests: pure-Python RIFF/WebP sanitizer, confidential 403 refusals,
Send Later & Personal Reminder dispatchers (lock-free Matrix send, mid-flight revocation &
GDPR Art. 17 erasure cutoffs + compensating redact), Kodera Labs preferences, and API writer ACL.
"""

from __future__ import annotations

import base64
import json
import struct
from dataclasses import replace
from datetime import timedelta
from typing import Any
from uuid import uuid4

import pytest
from customer_http_fixtures import http_signer as http_signer
from django.core.management import call_command
from django.db import (
    DataError,
    IntegrityError,
    InterfaceError,
    OperationalError,
    connection,
    transaction,
)
from django.test import override_settings
from django.utils import timezone
from test_access_tokens import frozen_clock as frozen_clock
from test_intake_writer_role import INSUFFICIENT_PRIVILEGE, acting_as, refused
from workspace_safety.test_moderation import world as world
from workspace_safety.test_moderation_http import http as http

from apps.e2ee.models import Room as ConfidentialRoom
from apps.identity import services as identity_services
from apps.notifications import reminder_dispatcher, services as notification_services
from apps.notifications.models import Notification, PersonalReminder
from apps.orgs.account_erasure_services import begin_account_erasure, purge_account_core
from apps.orgs.erasure_services import advance_erasure, begin_erasure, database_now
from apps.orgs.privacy_models import PrivacyErasure
from apps.workspaces import experience, scheduled_dispatcher, services as workspace_services
from apps.workspaces.custom_emojis import (
    CustomEmojiValidationError,
    sanitize_custom_emoji_webp,
    validate_shortcode,
    verify_custom_emoji_webp_clean,
)
from apps.workspaces.models import (
    Channel,
    MemberWorkspacePreference,
    ResourcePolicy,
    ResourcePolicyRule,
    ScheduledMessage,
    Workspace,
    WorkspaceCustomEmoji,
    WorkspaceMemberRestriction,
)
from apps.workspaces.moderation import RefusalError
from core.db import api_writer_role
from dev.api_writer_role import grant_statements

pytestmark = pytest.mark.django_db(transaction=True)


def _riff_chunk(fourcc: bytes, payload: bytes) -> bytes:
    pad = b"\x00" if (len(payload) & 1) else b""
    return fourcc + struct.pack("<I", len(payload)) + payload + pad


def _build_riff_webp(chunks: list[tuple[bytes, bytes]]) -> bytes:
    body = b"WEBP" + b"".join(_riff_chunk(tag, data) for tag, data in chunks)
    return b"RIFF" + struct.pack("<I", len(body)) + body


def _vp8_lossy_payload(width: int = 64, height: int = 64) -> bytes:
    # Uncompressed 3-byte frame tag (keyframe bit 0 == 0) + 0x9d 0x01 0x2a + 16-bit dims + 4 bytes
    frame_tag = b"\x10\x00\x00"
    start_code = b"\x9d\x01\x2a"
    dims = struct.pack("<HH", width & 0x3FFF, height & 0x3FFF)
    return frame_tag + start_code + dims + b"\x01\x02\x03"  # odd length (13 bytes) to test padding!


def _vp8l_lossless_payload(width: int = 48, height: int = 32) -> bytes:
    bits = ((width - 1) & 0x3FFF) | (((height - 1) & 0x3FFF) << 14)
    return b"\x2f" + struct.pack("<I", bits) + b"\xaa\xbb"


def _vp8x_header(flags: int, width: int = 64, height: int = 64) -> bytes:
    w_m1 = (width - 1).to_bytes(3, "little")
    h_m1 = (height - 1).to_bytes(3, "little")
    return bytes([flags, 0, 0, 0]) + w_m1 + h_m1


def _auth_headers(token: str, *, key: str | None = None) -> dict[str, str]:
    headers = {"HTTP_AUTHORIZATION": f"Bearer {token}"}
    if key is not None:
        headers["HTTP_IDEMPOTENCY_KEY"] = key
    return headers


def _create_channel(
    workspace: Workspace,
    *,
    name: str = "General",
    is_confidential: bool = False,
) -> Channel:
    policy = ResourcePolicy.objects.create(workspace=workspace, visibility="organisation")
    if workspace.default_policy_id is None:
        Workspace.objects.filter(pk=workspace.id).update(default_policy=policy)
    next_pos = Channel.objects.filter(workspace=workspace, category__isnull=True).count() + 1
    return Channel.objects.create(
        workspace=workspace,
        name=name,
        kind="text",
        lifecycle="active",
        room_state="ready",
        position=next_pos,
        policy_mode="explicit",
        explicit_policy=policy,
        is_confidential=is_confidential,
    )


class FakeMatrixReplayTransport:
    def __init__(
        self,
        *,
        on_send: Any = None,
        room_overrides: dict[str, str] | None = None,
    ) -> None:
        self.sent: list[dict[str, Any]] = []
        self.redacted: list[dict[str, Any]] = []
        self.in_atomic_during_send: list[bool] = []
        self.in_atomic_during_resolve: list[bool] = []
        self._on_send = on_send
        self._room_overrides = dict(room_overrides or {})

    def resolve_channel_room(self, channel_id: Any) -> str:
        self.in_atomic_during_resolve.append(connection.in_atomic_block)
        override = self._room_overrides.get(str(channel_id))
        if override is not None:
            return override
        return f"!room-{channel_id}:acme.kodera.io"

    def send_message(self, *, room_id: str, txn_id: str, content: dict[str, Any]) -> str:
        self.in_atomic_during_send.append(connection.in_atomic_block)
        event_id = f"$evt-{len(self.sent) + 1}"
        self.sent.append(
            {
                "room_id": room_id,
                "txn_id": txn_id,
                "content": content,
                "event_id": event_id,
            }
        )
        if self._on_send is not None:
            self._on_send(room_id, txn_id, event_id)
        return event_id

    def redact_message(
        self, *, room_id: str, event_id: str, txn_id: str, reason: str = "authority_revoked"
    ) -> str:
        redact_id = f"$redact-{len(self.redacted) + 1}"
        self.redacted.append(
            {
                "room_id": room_id,
                "event_id": event_id,
                "txn_id": txn_id,
                "reason": reason,
            }
        )
        return redact_id


# ------------------------------------------------ 1. Pure-Python RIFF/WebP Sanitizer ---


def test_pure_python_webp_sanitizer_strips_exif_xmp_iccp_clears_vp8x_bits_and_pads() -> None:
    # Extended VP8X with ICCP (0x20), Alpha (0x10), EXIF (0x08), XMP (0x04), Animation (0x02).
    dirty_flags = 0x20 | 0x10 | 0x08 | 0x04 | 0x02
    anmf_frame = (
        (0).to_bytes(3, "little")
        + (0).to_bytes(3, "little")
        + (63).to_bytes(3, "little")
        + (63).to_bytes(3, "little")
        + (80).to_bytes(3, "little")
        + b"\x00"
        + _riff_chunk(b"VP8 ", _vp8_lossy_payload(64, 64))
    )
    dirty_webp = _build_riff_webp(
        [
            (b"VP8X", _vp8x_header(dirty_flags, 64, 64)),
            (b"ICCP", b"fake-icc-color-profile-payload"),
            (b"ANIM", b"\x00\x00\x00\x00\x00\x00"),
            (b"ANMF", anmf_frame),
            (b"EXIF", b"Exif\x00\x00GPS-coordinates-secret"),
            (b"XMP ", b"<?xpacket begin=''?><x:xmpmeta>author</x:xmpmeta>"),
        ]
    )

    result = sanitize_custom_emoji_webp(dirty_webp)
    assert result.width == 64
    assert result.height == 64
    assert result.animated is True
    assert len(result.sha256) == 64
    assert b"Exif" not in result.webp_bytes
    assert b"xmpmeta" not in result.webp_bytes
    assert b"fake-icc" not in result.webp_bytes
    assert b"EXIF" not in result.webp_bytes
    assert b"XMP " not in result.webp_bytes
    assert b"ICCP" not in result.webp_bytes

    # Verify RIFF header size matches exact payload length and VP8X metadata bits were cleared!
    riff_size = struct.unpack_from("<I", result.webp_bytes, 4)[0]
    assert riff_size == len(result.webp_bytes) - 8
    # VP8X flags at byte offset 20: only Alpha (0x10) | Animation (0x02) remain!
    assert result.webp_bytes[12:16] == b"VP8X"
    assert result.webp_bytes[20] == (0x10 | 0x02)
    verify_custom_emoji_webp_clean(result.webp_bytes)


def test_webp_sanitizer_rejects_oversized_dimensions_polyglots_and_reserved_shortcodes() -> None:
    # > 128px rejected across VP8, VP8L, and VP8X.
    too_wide_vp8 = _build_riff_webp([(b"VP8 ", _vp8_lossy_payload(129, 64))])
    with pytest.raises(CustomEmojiValidationError) as exc_info:
        sanitize_custom_emoji_webp(too_wide_vp8)
    assert exc_info.value.code == "invalid_dimensions"

    too_tall_vp8l = _build_riff_webp([(b"VP8L", _vp8l_lossless_payload(64, 140))])
    with pytest.raises(CustomEmojiValidationError) as exc_info2:
        sanitize_custom_emoji_webp(too_tall_vp8l)
    assert exc_info2.value.code == "invalid_dimensions"

    # SVG / HTML / script polyglot inside bitstream is refused!
    svg_polyglot = _build_riff_webp(
        [(b"VP8 ", _vp8_lossy_payload(32, 32) + b"<svg onload=alert(1)>")]
    )
    with pytest.raises(CustomEmojiValidationError) as exc_poly:
        sanitize_custom_emoji_webp(svg_polyglot)
    assert exc_poly.value.code == "polyglot_or_markup_refused"

    # Raw SVG bytes refused immediately.
    with pytest.raises(CustomEmojiValidationError):
        sanitize_custom_emoji_webp(b"<svg xmlns='http://www.w3.org/2000/svg'></svg>")

    # Oversized > 256 KiB refused.
    with pytest.raises(CustomEmojiValidationError) as exc_size:
        sanitize_custom_emoji_webp(b"RIFF" + b"\x00" * 270_000)
    assert exc_size.value.code == "size_out_of_bounds"

    # Reserved `kodera_*` shortcode refused!
    with pytest.raises(CustomEmojiValidationError) as exc_code:
        validate_shortcode("kodera_custom")
    assert exc_code.value.code == "reserved_shortcode_prefix"
    assert validate_shortcode("party_parrot") == "party_parrot"


# --------------------------------- 2. HTTP Endpoints, Confidential 403 & Writer ACL ---


@override_settings(
    ROOT_URLCONF="config.customer_urls",
    KODERA_MATRIX_REPLAY_TRANSPORT_FACTORY=FakeMatrixReplayTransport,
)
def test_http_endpoints_confidential_403_webp_headers_and_api_writer_acl(
    world: Any,
    http: Any,
) -> None:
    org, workspace, _, _ = world
    client, credentials = http
    owner_cred = credentials[0]
    member_cred = credentials[3]

    open_ch = _create_channel(workspace, name="Open Chat", is_confidential=False)
    conf_ch = _create_channel(workspace, name="Vault Chat", is_confidential=True)
    e2ee_backed_ch = _create_channel(workspace, name="MLS Backed", is_confidential=False)
    ConfidentialRoom.objects.create(
        organisation=org,
        channel=e2ee_backed_ch,
        algorithm="io.kodera.mls.v1",
    )

    role = f"exp_api_writer_{uuid4().hex[:12]}"
    with connection.cursor() as cursor:
        cursor.execute(f'CREATE ROLE "{role}" NOLOGIN NOINHERIT')
        for statement in grant_statements(role):
            cursor.execute(statement)

    dirty_lossless = _build_riff_webp(
        [
            (b"VP8X", _vp8x_header(0x08, 48, 32)),
            (b"VP8L", _vp8l_lossless_payload(48, 32)),
            (b"EXIF", b"Exif\x00\x00CameraSerial12345"),
        ]
    )
    b64_webp = base64.b64encode(dirty_lossless).decode("ascii")

    try:
        with acting_as(role):
            # 1) Member cannot create custom emoji (403); owner creates and strips EXIF (201).
            mem_emoji_resp = client.post(
                f"/api/v1/organisations/{org.id}/workspace/emojis",
                data=json.dumps({"shortcode": "ship_it", "webpBase64": b64_webp}),
                content_type="application/json",
                **_auth_headers(member_cred, key=str(uuid4())),
            )
            assert mem_emoji_resp.status_code == 403

            reserved_resp = client.post(
                f"/api/v1/organisations/{org.id}/workspace/emojis",
                data=json.dumps({"shortcode": "kodera_fake", "webpBase64": b64_webp}),
                content_type="application/json",
                **_auth_headers(owner_cred, key=str(uuid4())),
            )
            assert reserved_resp.status_code == 422

            create_emoji_resp = client.post(
                f"/api/v1/organisations/{org.id}/workspace/emojis",
                data=json.dumps({"shortcode": "ship_it", "webpBase64": b64_webp}),
                content_type="application/json",
                **_auth_headers(owner_cred, key=str(uuid4())),
            )
            assert create_emoji_resp.status_code == 201
            emoji_id = create_emoji_resp.json()["id"]

            # Authenticated member reads list & sanitized WebP blob with strict security headers.
            list_resp = client.get(
                f"/api/v1/organisations/{org.id}/workspace/emojis",
                **_auth_headers(member_cred),
            )
            assert list_resp.status_code == 200
            assert [item["shortcode"] for item in list_resp.json()["items"]] == ["ship_it"]

            blob_resp = client.get(
                f"/api/v1/organisations/{org.id}/workspace/emojis/{emoji_id}/blob",
                **_auth_headers(member_cred),
            )
            assert blob_resp.status_code == 200
            assert blob_resp["Content-Type"] == "image/webp"
            assert blob_resp["X-Content-Type-Options"] == "nosniff"
            assert blob_resp["Content-Security-Policy"] == "default-src 'none'"
            assert b"CameraSerial12345" not in blob_resp.content
            verify_custom_emoji_webp_clean(blob_resp.content)

            # 2) Confidential / E2EE channels refuse Send Later and Reminders with 403 confidential_channel_refused!
            future_iso = (timezone.now() + timedelta(hours=2)).isoformat()
            for target_ch in (conf_ch, e2ee_backed_ch):
                sched_conf = client.post(
                    f"/api/v1/organisations/{org.id}/workspace/scheduled-messages",
                    data=json.dumps(
                        {
                            "channelId": str(target_ch.id),
                            "roomId": f"!room-{target_ch.id}:acme.kodera.io",
                            "body": "Secret deferred text",
                            "deliverAt": future_iso,
                        }
                    ),
                    content_type="application/json",
                    **_auth_headers(member_cred, key=str(uuid4())),
                )
                assert sched_conf.status_code == 403
                assert sched_conf.json()["code"] == "confidential_channel_refused"

                rem_conf = client.post(
                    f"/api/v1/organisations/{org.id}/workspace/reminders",
                    data=json.dumps(
                        {
                            "channelId": str(target_ch.id),
                            "roomId": f"!room-{target_ch.id}:acme.kodera.io",
                            "targetEventId": "$evt-secret",
                            "note": "Check confidential room",
                            "remindAt": future_iso,
                        }
                    ),
                    content_type="application/json",
                    **_auth_headers(member_cred, key=str(uuid4())),
                )
                assert rem_conf.status_code == 403
                assert rem_conf.json()["code"] == "confidential_channel_refused"

            # 3) Ordinary plaintext channel allows Send Later & Reminders CRUD + Kodera Labs preferences.
            sched_ok = client.post(
                f"/api/v1/organisations/{org.id}/workspace/scheduled-messages",
                data=json.dumps(
                    {
                        "channelId": str(open_ch.id),
                        "roomId": f"!room-{open_ch.id}:acme.kodera.io",
                        "body": "Bonjour l'équipe !",
                        "deliverAt": future_iso,
                    }
                ),
                content_type="application/json",
                **_auth_headers(member_cred, key=str(uuid4())),
            )
            assert sched_ok.status_code == 201
            sched_id = sched_ok.json()["id"]
            assert sched_ok.json()["matrixTxnId"].startswith("kodera-sched-")

            assert (
                client.patch(
                    f"/api/v1/organisations/{org.id}/workspace/scheduled-messages/{sched_id}",
                    data=json.dumps({"body": "Missing If-Match"}),
                    content_type="application/json",
                    **_auth_headers(member_cred),
                ).status_code
                == 428
            )

            sched_patch = client.patch(
                f"/api/v1/organisations/{org.id}/workspace/scheduled-messages/{sched_id}",
                data=json.dumps({"body": "Bonjour mis à jour !"}),
                content_type="application/json",
                HTTP_IF_MATCH="*",
                **_auth_headers(member_cred),
            )
            assert sched_patch.status_code == 200
            assert sched_patch.json()["body"] == "Bonjour mis à jour !"

            sched_del = client.delete(
                f"/api/v1/organisations/{org.id}/workspace/scheduled-messages/{sched_id}",
                **_auth_headers(member_cred),
            )
            assert sched_del.status_code == 204

            rem_ok = client.post(
                f"/api/v1/organisations/{org.id}/workspace/reminders",
                data=json.dumps(
                    {
                        "channelId": str(open_ch.id),
                        "roomId": f"!room-{open_ch.id}:acme.kodera.io",
                        "targetEventId": "$evt-open-1",
                        "note": "Relire le compte-rendu",
                        "remindAt": future_iso,
                    }
                ),
                content_type="application/json",
                **_auth_headers(member_cred, key=str(uuid4())),
            )
            assert rem_ok.status_code == 201
            rem_id = rem_ok.json()["id"]

            rem_patch = client.patch(
                f"/api/v1/organisations/{org.id}/workspace/reminders/{rem_id}",
                data=json.dumps({"state": "completed"}),
                content_type="application/json",
                HTTP_IF_MATCH="*",
                **_auth_headers(member_cred),
            )
            assert rem_patch.status_code == 200
            assert rem_patch.json()["state"] == "completed"

            pref_patch = client.patch(
                f"/api/v1/organisations/{org.id}/workspace/preferences/me",
                data=json.dumps(
                    {
                        "labsFlags": {"send_later": False, "waiting_room_ambience": True},
                        "waitingRoomAmbience": True,
                    }
                ),
                content_type="application/json",
                HTTP_IF_MATCH="*",
                **_auth_headers(member_cred),
            )
            assert pref_patch.status_code == 200
            assert pref_patch.json()["labsFlags"]["send_later"] is False
            assert pref_patch.json()["waitingRoomAmbience"] is True

            # Owner revokes custom emoji -> 204, blob becomes 404.
            del_emoji = client.delete(
                f"/api/v1/organisations/{org.id}/workspace/emojis/{emoji_id}",
                **_auth_headers(owner_cred),
            )
            assert del_emoji.status_code == 204
            assert (
                client.get(
                    f"/api/v1/organisations/{org.id}/workspace/emojis/{emoji_id}/blob",
                    **_auth_headers(member_cred),
                ).status_code
                == 404
            )

            # 4) Least-privilege API writer role cannot DELETE rows or mutate worker lease columns!
            assert refused("DELETE FROM workspaces_scheduledmessage") == INSUFFICIENT_PRIVILEGE
            assert refused("DELETE FROM notifications_personalreminder") == INSUFFICIENT_PRIVILEGE
            assert (
                refused("UPDATE workspaces_scheduledmessage SET lease_id = gen_random_uuid()")
                == INSUFFICIENT_PRIVILEGE
            )
            assert (
                refused("UPDATE notifications_personalreminder SET lease_id = gen_random_uuid()")
                == INSUFFICIENT_PRIVILEGE
            )
    finally:
        with connection.cursor() as cursor:
            cursor.execute(f'DROP OWNED BY "{role}"')
            cursor.execute(f'DROP ROLE "{role}"')

    for table in (
        "workspaces_workspacecustomemoji",
        "workspaces_scheduledmessage",
        "workspaces_memberworkspacepreference",
        "notifications_personalreminder",
    ):
        assert table in api_writer_role.SELECT
        assert table in api_writer_role.INSERT
        assert table not in api_writer_role.DELETE


# ---------------- 3. Dispatchers, Mid-Flight Revocation, Erasure & Compensating Redact ---


@override_settings(KODERA_MATRIX_REPLAY_TRANSPORT_FACTORY=FakeMatrixReplayTransport)
def test_operator_dispatchers_enforce_profile_release_locks_and_compensating_redact(
    world: Any,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    org, workspace, members, tokens = world
    author = members[3]  # ordinary member
    open_ch = _create_channel(workspace, name="Announcements", is_confidential=False)

    # Non-operator profile is refused by both management commands.
    from django.apps import apps as django_apps
    from django.core.management.base import CommandError

    real_is_installed = django_apps.is_installed
    with monkeypatch.context() as mp:
        mp.setattr(
            django_apps, "is_installed", lambda app: app != "apps.jobs" and real_is_installed(app)
        )
        with pytest.raises(CommandError, match="not all installed"):
            call_command("dispatch_scheduled_messages", "--once")
        with pytest.raises(CommandError, match="not all installed"):
            call_command("dispatch_reminders", "--once")

    due_past = timezone.now() - timedelta(seconds=30)

    # Case A: Normal delivery releases DB locks before Matrix send and commits `delivered`.
    msg_ok = ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=open_ch,
        room_id=f"!room-{open_ch.id}:acme.kodera.io",
        author=author,
        body="Scheduled release note",
        deliver_at=due_past,
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
    )
    transport_ok = FakeMatrixReplayTransport()
    summary_ok = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=transport_ok, organisation_id=org.id, max_jobs=25
    )
    assert summary_ok["delivered"] == 1
    assert summary_ok["redacted_compensating"] == 0
    assert transport_ok.in_atomic_during_send == [False]
    msg_ok.refresh_from_db()
    assert msg_ok.state == "delivered"
    assert msg_ok.matrix_event_id == "$evt-1"

    # Case B: Mid-flight member ban while Matrix send is in flight -> compensating redact + `refused_policy`!
    msg_banned = ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=open_ch,
        room_id=f"!room-{open_ch.id}:acme.kodera.io",
        author=author,
        body="Should be redacted on mid-flight ban",
        deliver_at=due_past,
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
    )

    def _ban_mid_flight(_room: str, _txn: str, _evt: str) -> None:
        WorkspaceMemberRestriction.objects.create(
            workspace=workspace, membership=author, banned=True
        )

    transport_ban = FakeMatrixReplayTransport(on_send=_ban_mid_flight)
    summary_ban = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=transport_ban, organisation_id=org.id, max_jobs=25
    )
    assert summary_ban["refused_policy"] == 1
    assert summary_ban["redacted_compensating"] == 1
    assert len(transport_ban.redacted) == 1
    assert transport_ban.redacted[0]["event_id"] == "$evt-1"
    msg_banned.refresh_from_db()
    assert msg_banned.state == "refused_policy"
    assert msg_banned.failure_reason == "member_banned_or_kicked"

    # Clear restriction for next cases.
    WorkspaceMemberRestriction.objects.filter(workspace=workspace, membership=author).delete()

    # Case C: Mid-flight channel policy denial (`message.post` denied) -> compensating redact + `refused_policy`!
    msg_denied = ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=open_ch,
        room_id=f"!room-{open_ch.id}:acme.kodera.io",
        author=author,
        body="Should be redacted on mid-flight read-only policy",
        deliver_at=due_past,
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
    )

    def _deny_post_mid_flight(_room: str, _txn: str, _evt: str) -> None:
        assert open_ch.explicit_policy_id is not None
        ResourcePolicyRule.objects.create(
            policy_id=open_ch.explicit_policy_id,
            kind=ResourcePolicyRule.Kind.DENY_CAPABILITY,
            capability="message.post",
        )

    transport_deny = FakeMatrixReplayTransport(on_send=_deny_post_mid_flight)
    summary_deny = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=transport_deny, organisation_id=org.id, max_jobs=25
    )
    assert summary_deny["refused_policy"] == 1
    assert summary_deny["redacted_compensating"] == 1
    msg_denied.refresh_from_db()
    assert msg_denied.state == "refused_policy"
    assert msg_denied.failure_reason == "channel_post_denied"

    ResourcePolicyRule.objects.filter(
        policy_id=open_ch.explicit_policy_id, capability="message.post"
    ).delete()

    # Case D: Personal Reminder normal firing + inbox visibility, then mid-flight ban refusal!
    rem_ok = PersonalReminder.objects.create(
        organisation=org,
        membership=author,
        channel=open_ch,
        room_id=f"!room-{open_ch.id}:acme.kodera.io",
        target_event_id="$evt-remind-1",
        note="Follow up on PR",
        remind_at=due_past,
    )
    rem_summary = reminder_dispatcher.dispatch_reminders(organisation_id=org.id, max_jobs=25)
    assert rem_summary == {"fired": 1, "obsoleted": 0, "retryable": 0}
    rem_ok.refresh_from_db()
    assert rem_ok.state == "fired"
    assert rem_ok.notification_id is not None
    assert Notification.objects.filter(id=rem_ok.notification_id, kind="reminder").exists()

    inbox_page = notification_services.inbox(verified=tokens[3], cursor=None, limit=20)
    assert any(
        item["kind"] == "reminder" and item["resourceId"] == str(rem_ok.id)
        for item in inbox_page["data"]
    )

    rem_revoked = PersonalReminder.objects.create(
        organisation=org,
        membership=author,
        channel=open_ch,
        room_id=f"!room-{open_ch.id}:acme.kodera.io",
        target_event_id="$evt-remind-2",
        note="Revoked mid-flight",
        remind_at=due_past,
    )

    def _ban_before_reminder_fire(_job: Any) -> None:
        WorkspaceMemberRestriction.objects.create(
            workspace=workspace, membership=author, kicked=True
        )

    rem_rev_summary = reminder_dispatcher.dispatch_reminders(
        organisation_id=org.id, max_jobs=25, mid_flight_hook=_ban_before_reminder_fire
    )
    assert rem_rev_summary == {"fired": 0, "obsoleted": 1, "retryable": 0}
    rem_revoked.refresh_from_db()
    assert rem_revoked.state == "obsolete"
    assert rem_revoked.notification_id is None
    WorkspaceMemberRestriction.objects.filter(workspace=workspace, membership=author).delete()


@override_settings(KODERA_MATRIX_REPLAY_TRANSPORT_FACTORY=FakeMatrixReplayTransport)
def test_mid_flight_gdpr_erasure_refusal_restore_rehearsal_disarm_and_core_purge(
    world: Any,
) -> None:
    org, workspace, members, tokens = world
    owner = members[0]
    member = members[3]
    open_ch = _create_channel(workspace, name="General", is_confidential=False)

    clean_webp = sanitize_custom_emoji_webp(
        _build_riff_webp([(b"VP8L", _vp8l_lossless_payload(32, 32))])
    )
    WorkspaceCustomEmoji.objects.create(
        organisation=org,
        workspace=workspace,
        creator=owner,
        shortcode="team_wave",
        webp_bytes=clean_webp.webp_bytes,
        sha256=clean_webp.sha256,
        width=clean_webp.width,
        height=clean_webp.height,
        animated=False,
    )
    MemberWorkspacePreference.objects.create(
        organisation=org,
        workspace=workspace,
        membership=member,
        labs_flags={"send_later": True},
        waiting_room_ambience=True,
    )

    # Restore rehearsal disarms pending rows inside atomic block.
    sched_rehearsal = ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=open_ch,
        room_id="!room-reh:acme.kodera.io",
        author=owner,
        body="Rehearsal disarm check",
        deliver_at=timezone.now() + timedelta(hours=1),
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
    )
    rem_rehearsal = PersonalReminder.objects.create(
        organisation=org,
        membership=owner,
        channel=open_ch,
        room_id="!room-reh:acme.kodera.io",
        target_event_id="$evt-reh",
        note="Rehearsal reminder",
        remind_at=timezone.now() + timedelta(hours=1),
    )
    with transaction.atomic():
        now = timezone.now()
        ws_disarm = workspace_services.disarm_rehearsal_outbound(now=now)
        notif_disarm = notification_services.disarm_rehearsal_outbound(now=now)
    assert ws_disarm["scheduled_messages_disarmed"] == 1
    assert notif_disarm["personal_reminders_disarmed"] == 1
    sched_rehearsal.refresh_from_db()
    rem_rehearsal.refresh_from_db()
    assert sched_rehearsal.state == "obsolete"
    assert rem_rehearsal.state == "obsolete"

    # Mid-flight AccountErasure on `member` while ScheduledMessage is in-flight -> compensating redact + `obsolete`!
    due_past = timezone.now() - timedelta(seconds=20)
    sched_erased = ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=open_ch,
        room_id=f"!room-{open_ch.id}:acme.kodera.io",
        author=member,
        body="Erased mid-flight",
        deliver_at=due_past,
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
    )
    rem_erased = PersonalReminder.objects.create(
        organisation=org,
        membership=member,
        channel=open_ch,
        room_id=f"!room-{open_ch.id}:acme.kodera.io",
        target_event_id="$evt-erase",
        note="Erased reminder",
        remind_at=due_past,
    )
    operator_id = identity_services.ensure_rehearsal_operator_identity()
    erasure_holder: list[Any] = []

    def _admit_account_erasure_mid_flight(_room: str, _txn: str, _evt: str) -> None:
        fresh_tok = replace(tokens[3], auth_time=int(database_now().timestamp()))
        acct = begin_account_erasure(
            verified=fresh_tok,
            confirmation="delete",
            instruction_ref="ERA-101",
            instruction_sha256="a" * 64,
            purge_not_before=database_now(),
            actor_identity_id=operator_id,
        )
        erasure_holder.append(acct)

    transport_erase = FakeMatrixReplayTransport(on_send=_admit_account_erasure_mid_flight)
    sched_summary = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=transport_erase, organisation_id=org.id, max_jobs=25
    )
    assert sched_summary["obsoleted"] == 1
    assert sched_summary["redacted_compensating"] == 1
    sched_erased.refresh_from_db()
    assert sched_erased.state == "obsolete"
    assert sched_erased.failure_reason == "account_erasure_cutoff"

    # Reminder dispatcher also refuses delivery under AccountErasure cutoff!
    rem_summary = reminder_dispatcher.dispatch_reminders(organisation_id=org.id, max_jobs=25)
    assert rem_summary["obsoleted"] == 1
    rem_erased.refresh_from_db()
    assert rem_erased.state == "obsolete"

    # Purging account Core deletes member's ScheduledMessage, MemberWorkspacePreference, and PersonalReminder!
    purge_account_core(erasure_holder[0].id)
    assert workspace_services.count_residual_experience_rows_for_user(user_id=member.user_id) == 0
    assert notification_services.count_residual_rows_for_user(user_id=member.user_id) == 0

    # Full organisation Art. 17 erasure purges remaining custom emojis, scheduled messages, preferences & reminders!
    org_erasure = begin_erasure(
        organisation_id=org.id,
        instruction_ref="ORG-202",
        instruction_sha256="b" * 64,
        purge_not_before=database_now(),
        actor_identity_id=operator_id,
    )
    assert PrivacyErasure.objects.filter(pk=org_erasure.id).exists()
    progress = advance_erasure(org_erasure.id, {})
    assert progress["core_purged"] is True
    assert (
        workspace_services.count_residual_experience_rows_for_organisation(organisation_id=org.id)
        == 0
    )
    assert notification_services.count_residual_rows_for_organisation(organisation_id=org.id) == 0


@override_settings(
    ROOT_URLCONF="config.customer_urls",
    KODERA_MATRIX_REPLAY_TRANSPORT_FACTORY=FakeMatrixReplayTransport,
)
def test_p1_1_and_p2_1_room_channel_binding_idempotency_and_etag_concurrency(
    world: Any,
    http: Any,
) -> None:
    org, workspace, members, _ = world
    client, credentials = http
    owner_cred = credentials[0]
    member_cred = credentials[3]
    author = members[3]

    open_ch = _create_channel(workspace, name="Primary Plaintext", is_confidential=False)
    other_ch = _create_channel(workspace, name="Other Plaintext", is_confidential=False)
    future_iso = (timezone.now() + timedelta(hours=3)).isoformat()

    # --- P1-1: Unbound room-only requests & mismatched (channelId, roomId) are refused ---
    for path, extra in (
        (
            f"/api/v1/organisations/{org.id}/workspace/scheduled-messages",
            {"body": "Unbound room attempt", "deliverAt": future_iso},
        ),
        (
            f"/api/v1/organisations/{org.id}/workspace/reminders",
            {"targetEventId": "$evt-1", "note": "Unbound reminder", "remindAt": future_iso},
        ),
    ):
        unbound_resp = client.post(
            path,
            data=json.dumps({"roomId": "!unverified-secret:acme.kodera.io", **extra}),
            content_type="application/json",
            **_auth_headers(member_cred, key=str(uuid4())),
        )
        assert unbound_resp.status_code == 422
        assert unbound_resp.json()["code"] == "channel_binding_required"

        mismatch_resp = client.post(
            path,
            data=json.dumps(
                {
                    "channelId": str(open_ch.id),
                    "roomId": f"!room-{other_ch.id}:acme.kodera.io",
                    **extra,
                }
            ),
            content_type="application/json",
            **_auth_headers(member_cred, key=str(uuid4())),
        )
        assert mismatch_resp.status_code == 422
        assert mismatch_resp.json()["code"] == "channel_room_mismatch"

    # Dispatcher also refuses tampered DB rows whose room_id disagrees with channel binding!
    due_past = timezone.now() - timedelta(seconds=15)
    tampered_sched = ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=open_ch,
        room_id=f"!room-{other_ch.id}:acme.kodera.io",
        author=author,
        body="Tampered room target",
        deliver_at=due_past,
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
    )
    tampered_transport = FakeMatrixReplayTransport()
    tampered_summary = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=tampered_transport, organisation_id=org.id, max_jobs=10
    )
    assert tampered_summary["refused_policy"] == 1
    assert len(tampered_transport.sent) == 0
    tampered_sched.refresh_from_db()
    assert tampered_sched.state == "refused_policy"
    assert tampered_sched.failure_reason == "channel_room_mismatch"

    tampered_rem = PersonalReminder.objects.create(
        organisation=org,
        membership=author,
        channel=open_ch,
        room_id=f"!room-{other_ch.id}:acme.kodera.io",
        target_event_id="$evt-tampered",
        note="Tampered reminder",
        remind_at=due_past,
    )
    rem_summary = reminder_dispatcher.dispatch_reminders(organisation_id=org.id, max_jobs=10)
    assert rem_summary["obsoleted"] == 1
    tampered_rem.refresh_from_db()
    assert tampered_rem.state == "obsolete"

    # --- P2-1: Idempotency-Key replay/conflict on POST & ETag / If-Match 428/412 on PATCH ---
    clean_webp_b64 = base64.b64encode(
        _build_riff_webp([(b"VP8L", _vp8l_lossless_payload(32, 32))])
    ).decode("ascii")

    # Missing Idempotency-Key -> 400
    no_key = client.post(
        f"/api/v1/organisations/{org.id}/workspace/emojis",
        data=json.dumps({"shortcode": "idem_test", "webpBase64": clean_webp_b64}),
        content_type="application/json",
        **_auth_headers(owner_cred),
    )
    assert no_key.status_code == 400

    sched_key = f"sched-idem-{uuid4().hex}"
    sched_payload = {
        "channelId": str(open_ch.id),
        "body": "Idempotent Send Later",
        "deliverAt": future_iso,
    }
    s1 = client.post(
        f"/api/v1/organisations/{org.id}/workspace/scheduled-messages",
        data=json.dumps(sched_payload),
        content_type="application/json",
        **_auth_headers(member_cred, key=sched_key),
    )
    assert s1.status_code == 201
    assert "Idempotency-Replayed" not in s1
    s1_etag = s1["ETag"]
    assert s1_etag.startswith('"') and s1_etag.endswith('"')
    s1_id = s1.json()["id"]

    # Exact replay returns stored 201 + Idempotency-Replayed: true + same id
    s2 = client.post(
        f"/api/v1/organisations/{org.id}/workspace/scheduled-messages",
        data=json.dumps(sched_payload),
        content_type="application/json",
        **_auth_headers(member_cred, key=sched_key),
    )
    assert s2.status_code == 201
    assert s2["Idempotency-Replayed"] == "true"
    assert s2.json()["id"] == s1_id

    # Same Idempotency-Key with mutated body -> 409 conflict
    s_conflict = client.post(
        f"/api/v1/organisations/{org.id}/workspace/scheduled-messages",
        data=json.dumps({**sched_payload, "body": "Mutated payload"}),
        content_type="application/json",
        **_auth_headers(member_cred, key=sched_key),
    )
    assert s_conflict.status_code == 409

    # Stale If-Match on scheduled-message PATCH -> 412 precondition-failed with current_etag
    stale_patch = client.patch(
        f"/api/v1/organisations/{org.id}/workspace/scheduled-messages/{s1_id}",
        data=json.dumps({"body": "Stale attempt"}),
        content_type="application/json",
        HTTP_IF_MATCH='"0000000000000000000000000000000000000000000000000000000000000000"',
        **_auth_headers(member_cred),
    )
    assert stale_patch.status_code == 412
    assert stale_patch.json()["current_etag"] == s1_etag
    assert stale_patch["ETag"] == s1_etag

    # Matching If-Match -> 200 with rotated ETag
    fresh_patch = client.patch(
        f"/api/v1/organisations/{org.id}/workspace/scheduled-messages/{s1_id}",
        data=json.dumps({"body": "Updated with valid ETag"}),
        content_type="application/json",
        HTTP_IF_MATCH=s1_etag,
        **_auth_headers(member_cred),
    )
    assert fresh_patch.status_code == 200
    assert fresh_patch["ETag"] != s1_etag

    # Preferences GET returns ETag; missing If-Match -> 428; stale -> 412; valid -> 200
    pref_get = client.get(
        f"/api/v1/organisations/{org.id}/workspace/preferences/me",
        **_auth_headers(member_cred),
    )
    assert pref_get.status_code == 200
    pref_etag = pref_get["ETag"]
    assert (
        client.patch(
            f"/api/v1/organisations/{org.id}/workspace/preferences/me",
            data=json.dumps({"waitingRoomAmbience": True}),
            content_type="application/json",
            **_auth_headers(member_cred),
        ).status_code
        == 428
    )
    assert (
        client.patch(
            f"/api/v1/organisations/{org.id}/workspace/preferences/me",
            data=json.dumps({"waitingRoomAmbience": True}),
            content_type="application/json",
            HTTP_IF_MATCH='"stale-etag"',
            **_auth_headers(member_cred),
        ).status_code
        == 412
    )
    pref_ok = client.patch(
        f"/api/v1/organisations/{org.id}/workspace/preferences/me",
        data=json.dumps({"waitingRoomAmbience": True}),
        content_type="application/json",
        HTTP_IF_MATCH=pref_etag,
        **_auth_headers(member_cred),
    )
    assert pref_ok.status_code == 200
    assert pref_ok["ETag"] != pref_etag


@override_settings(ROOT_URLCONF="config.customer_urls")
def test_r2_opaque_synapse_room_resolution_outside_atomic_and_strict_strong_if_match(
    world: Any,
    http: Any,
    settings: Any,
) -> None:
    org, workspace, members, _ = world
    client, credentials = http
    member_cred = credentials[3]
    author = members[3]

    open_ch = _create_channel(workspace, name="Opaque Synapse Room", is_confidential=False)
    opaque_room_id = "!xK9pQ2opaqueSynapseRoom:acme.kodera.io"
    opaque_transport = FakeMatrixReplayTransport(room_overrides={str(open_ch.id): opaque_room_id})
    settings.KODERA_MATRIX_REPLAY_TRANSPORT_FACTORY = lambda: opaque_transport

    future_iso = (timezone.now() + timedelta(hours=2)).isoformat()

    # 1) Authoritative opaque Synapse room ID (`!opaque:domain`) is accepted on write paths AND
    # resolved strictly outside `transaction.atomic()` (`in_atomic_during_resolve == [False, ...]`)!
    sched_opaque = client.post(
        f"/api/v1/organisations/{org.id}/workspace/scheduled-messages",
        data=json.dumps(
            {
                "channelId": str(open_ch.id),
                "roomId": opaque_room_id,
                "body": "Opaque Synapse scheduled note",
                "deliverAt": future_iso,
            }
        ),
        content_type="application/json",
        **_auth_headers(member_cred, key=str(uuid4())),
    )
    assert sched_opaque.status_code == 201, sched_opaque.content
    assert sched_opaque.json()["roomId"] == opaque_room_id
    sched_id = sched_opaque.json()["id"]
    sched_etag = sched_opaque["ETag"]

    rem_opaque = client.post(
        f"/api/v1/organisations/{org.id}/workspace/reminders",
        data=json.dumps(
            {
                "channelId": str(open_ch.id),
                "roomId": opaque_room_id,
                "targetEventId": "$evt-opaque-1",
                "note": "Opaque Synapse reminder",
                "remindAt": future_iso,
            }
        ),
        content_type="application/json",
        **_auth_headers(member_cred, key=str(uuid4())),
    )
    assert rem_opaque.status_code == 201, rem_opaque.content
    assert rem_opaque.json()["roomId"] == opaque_room_id
    rem_id = rem_opaque.json()["id"]
    rem_etag = rem_opaque["ETag"]

    assert opaque_transport.in_atomic_during_resolve
    assert all(flag is False for flag in opaque_transport.in_atomic_during_resolve)

    # 2) Forged `!room-<channel.id>:<evil-domain>` strings NO LONGER bypass room verification!
    forged_room = f"!room-{open_ch.id}:evil.attacker.invalid"
    forged_sched = client.post(
        f"/api/v1/organisations/{org.id}/workspace/scheduled-messages",
        data=json.dumps(
            {
                "channelId": str(open_ch.id),
                "roomId": forged_room,
                "body": "Forged room attempt",
                "deliverAt": future_iso,
            }
        ),
        content_type="application/json",
        **_auth_headers(member_cred, key=str(uuid4())),
    )
    assert forged_sched.status_code == 422
    assert forged_sched.json()["code"] == "channel_room_mismatch"

    forged_rem = client.post(
        f"/api/v1/organisations/{org.id}/workspace/reminders",
        data=json.dumps(
            {
                "channelId": str(open_ch.id),
                "roomId": forged_room,
                "targetEventId": "$evt-forged-1",
                "note": "Forged room reminder",
                "remindAt": future_iso,
            }
        ),
        content_type="application/json",
        **_auth_headers(member_cred, key=str(uuid4())),
    )
    assert forged_rem.status_code == 422
    assert forged_rem.json()["code"] == "channel_room_mismatch"

    # 3) RFC 9110 §8.8.3 & §13.1.1 `If-Match`: weak validators (`W/"..."`) and non-matching `""`
    # fail with 412, malformed tokens fail with 400, AND comma-bearing quoted tags (`"previous,opaque"`)
    # plus empty strong tags (`""`) in multi-tag lists succeed with 200 OK (including `PATCH /reminders/{id}`
    # updating `remindAt` on an opaque Synapse room outside `transaction.atomic()`)!
    weak_sched = client.patch(
        f"/api/v1/organisations/{org.id}/workspace/scheduled-messages/{sched_id}",
        data=json.dumps({"body": "Weak validator must fail"}),
        content_type="application/json",
        HTTP_IF_MATCH=f"W/{sched_etag}",
        **_auth_headers(member_cred),
    )
    assert weak_sched.status_code == 412

    empty_only_sched = client.patch(
        f"/api/v1/organisations/{org.id}/workspace/scheduled-messages/{sched_id}",
        data=json.dumps({"body": "Empty strong tag alone must fail 412"}),
        content_type="application/json",
        HTTP_IF_MATCH='""',
        **_auth_headers(member_cred),
    )
    assert empty_only_sched.status_code == 412

    for bad_if_match in ('"unterminated', '*, "abc"', 'w/"lowercase"'):
        bad_resp = client.patch(
            f"/api/v1/organisations/{org.id}/workspace/scheduled-messages/{sched_id}",
            data=json.dumps({"body": "Malformed If-Match"}),
            content_type="application/json",
            HTTP_IF_MATCH=bad_if_match,
            **_auth_headers(member_cred),
        )
        assert bad_resp.status_code == 400

    comma_tag_sched = client.patch(
        f"/api/v1/organisations/{org.id}/workspace/scheduled-messages/{sched_id}",
        data=json.dumps({"body": "Opaque scheduled note updated via comma-list ETag"}),
        content_type="application/json",
        HTTP_IF_MATCH=f'"previous,opaque", {sched_etag}',
        **_auth_headers(member_cred),
    )
    assert comma_tag_sched.status_code == 200, comma_tag_sched.content

    weak_rem = client.patch(
        f"/api/v1/organisations/{org.id}/workspace/reminders/{rem_id}",
        data=json.dumps({"note": "Weak validator must fail"}),
        content_type="application/json",
        HTTP_IF_MATCH=f"W/{rem_etag}",
        **_auth_headers(member_cred),
    )
    assert weak_rem.status_code == 412

    opaque_transport.in_atomic_during_resolve.clear()
    updated_future_iso = (timezone.now() + timedelta(hours=3)).isoformat()
    patch_opaque_rem = client.patch(
        f"/api/v1/organisations/{org.id}/workspace/reminders/{rem_id}",
        data=json.dumps({"remindAt": updated_future_iso}),
        content_type="application/json",
        HTTP_IF_MATCH=f'"", "prior,tag", {rem_etag}',
        **_auth_headers(member_cred),
    )
    assert patch_opaque_rem.status_code == 200, patch_opaque_rem.content
    assert opaque_transport.in_atomic_during_resolve == [False]

    pref_get = client.get(
        f"/api/v1/organisations/{org.id}/workspace/preferences/me",
        **_auth_headers(member_cred),
    )
    assert pref_get.status_code == 200
    weak_pref = client.patch(
        f"/api/v1/organisations/{org.id}/workspace/preferences/me",
        data=json.dumps({"waitingRoomAmbience": True}),
        content_type="application/json",
        HTTP_IF_MATCH=f"W/{pref_get['ETag']}",
        **_auth_headers(member_cred),
    )
    assert weak_pref.status_code == 412

    # 4) Both dispatchers resolve opaque Synapse rooms outside DB transactions and reject forged `!room-<id>:*`!
    due_past = timezone.now() - timedelta(seconds=10)
    ScheduledMessage.objects.filter(id=sched_id).update(deliver_at=due_past)
    PersonalReminder.objects.filter(id=rem_id).update(remind_at=due_past)
    forged_row = PersonalReminder.objects.create(
        organisation=org,
        membership=author,
        channel=open_ch,
        room_id=forged_room,
        target_event_id="$evt-forged-disp",
        note="Tampered forged prefix",
        remind_at=due_past,
    )

    opaque_transport.in_atomic_during_resolve.clear()
    disp_sched = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=opaque_transport, organisation_id=org.id, max_jobs=10
    )
    assert disp_sched["delivered"] == 1
    assert opaque_transport.sent[-1]["room_id"] == opaque_room_id

    disp_rem = reminder_dispatcher.dispatch_reminders(
        organisation_id=org.id, max_jobs=10, matrix_client=opaque_transport
    )
    assert disp_rem == {"fired": 1, "obsoleted": 1, "retryable": 0}
    forged_row.refresh_from_db()
    assert forged_row.state == "obsolete"
    assert all(flag is False for flag in opaque_transport.in_atomic_during_resolve)


@override_settings(
    ROOT_URLCONF="config.customer_urls",
    KODERA_MATRIX_REPLAY_TRANSPORT_FACTORY=FakeMatrixReplayTransport,
)
def test_scheduled_default_listing_excludes_refused_policy_and_reminder_visibility_fails_closed(
    world: Any,
    http: Any,
) -> None:
    """Default Send Later listing excludes refused_policy; reminder inbox fails closed on confidential/unbound rows."""
    org, workspace, members, tokens = world
    client, credentials = http
    member = members[3]
    member_cred = credentials[3]
    member_token = tokens[3]
    open_ch = _create_channel(workspace, name="Open Reminder Channel", is_confidential=False)

    past_time = timezone.now() - timedelta(minutes=30)
    future_time = timezone.now() + timedelta(hours=2)

    # Seed 205 historical refused_policy rows earlier than one active pending row.
    ScheduledMessage.objects.bulk_create(
        [
            ScheduledMessage(
                organisation=org,
                workspace=workspace,
                channel=open_ch,
                room_id=f"!room-{open_ch.id}:acme.kodera.io",
                author=member,
                body=f"Historical refused {idx}",
                deliver_at=past_time + timedelta(seconds=idx),
                matrix_txn_id=f"kodera-sched-{uuid4().hex}",
                state="refused_policy",
                failure_reason="channel_post_denied",
            )
            for idx in range(205)
        ]
    )
    pending_row = ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=open_ch,
        room_id=f"!room-{open_ch.id}:acme.kodera.io",
        author=member,
        body="Active pending message",
        deliver_at=future_time,
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
        state="pending",
    )

    default_resp = client.get(
        f"/api/v1/organisations/{org.id}/workspace/scheduled-messages",
        **_auth_headers(member_cred),
    )
    assert default_resp.status_code == 200, default_resp.content
    default_items = default_resp.json()["items"]
    assert [item["id"] for item in default_items] == [str(pending_row.id)]

    terminal_resp = client.get(
        f"/api/v1/organisations/{org.id}/workspace/scheduled-messages?include_terminal=true",
        **_auth_headers(member_cred),
    )
    assert terminal_resp.status_code == 200, terminal_resp.content
    terminal_states = {item["state"] for item in terminal_resp.json()["items"]}
    assert "refused_policy" in terminal_states

    # Create two fired reminders: one bound to open_ch, one unbound (channel=None, room_id set).
    bound_rem = PersonalReminder.objects.create(
        organisation=org,
        membership=member,
        channel=open_ch,
        room_id=f"!room-{open_ch.id}:acme.kodera.io",
        target_event_id="$evt-bound",
        note="Bound reminder",
        remind_at=past_time,
        state="fired",
    )
    unbound_rem = PersonalReminder.objects.create(
        organisation=org,
        membership=member,
        channel=None,
        room_id="!orphan-room:acme.kodera.io",
        target_event_id="$evt-unbound",
        note="Unbound reminder",
        remind_at=past_time,
        state="fired",
    )
    bound_notif = Notification.objects.create(
        organisation=org,
        membership=member,
        kind="reminder",
        resource_id=bound_rem.id,
    )
    unbound_notif = Notification.objects.create(
        organisation=org,
        membership=member,
        kind="reminder",
        resource_id=unbound_rem.id,
    )

    # Before channel becomes confidential: bound reminder is visible, unbound channel=None fails closed.
    inbox_before = notification_services.inbox(verified=member_token, cursor=None, limit=50)
    ids_before = {item["id"] for item in inbox_before["data"]}
    assert str(bound_notif.id) in ids_before
    assert str(unbound_notif.id) not in ids_before

    # Once a ConfidentialRoom exists for open_ch, previously fired reminder notifications must be hidden.
    ConfidentialRoom.objects.create(
        organisation=org,
        channel=open_ch,
        algorithm="io.kodera.mls.v1",
    )
    inbox_after = notification_services.inbox(verified=member_token, cursor=None, limit=50)
    ids_after = {item["id"] for item in inbox_after["data"]}
    assert str(bound_notif.id) not in ids_after


def test_internal_url_openers_ignore_ambient_proxy_env(monkeypatch: pytest.MonkeyPatch) -> None:
    """Staff JWKS and Keycloak bootstrap openers must ignore ambient HTTP(S)_PROXY env vars."""
    import urllib.request

    from apps.orgs import realm_bootstrap
    from core.staff_api import auth as staff_auth

    monkeypatch.setenv("HTTP_PROXY", "http://127.0.0.1:9")
    monkeypatch.setenv("HTTPS_PROXY", "http://127.0.0.1:9")
    monkeypatch.setenv("http_proxy", "http://127.0.0.1:9")
    monkeypatch.setenv("https_proxy", "http://127.0.0.1:9")

    # Control: a default opener DOES install a ProxyHandler picking up the ambient env.
    ambient_opener: Any = urllib.request.build_opener()
    assert any(isinstance(h, urllib.request.ProxyHandler) for h in ambient_opener.handlers)

    # Hardened openers install zero ProxyHandler routes even when HTTP(S)_PROXY is set.
    jwks_opener: Any = staff_auth._build_jwks_opener()
    bootstrap_opener: Any = realm_bootstrap._build_bootstrap_opener()
    assert not any(isinstance(h, urllib.request.ProxyHandler) for h in jwks_opener.handlers)
    assert not any(isinstance(h, urllib.request.ProxyHandler) for h in bootstrap_opener.handlers)


@override_settings(
    KODERA_MATRIX_REPLAY_TRANSPORT_FACTORY=None,
    KODERA_SYNAPSE_URL="",
    KODERA_SYNAPSE_ADMIN_TOKEN="",
    KODERA_SYNAPSE_SERVER_NAME="",
)
def test_unconfigured_matrix_defers_due_room_reminder_without_obsoleting_or_starving(
    world: Any,
) -> None:
    """Unconfigured Matrix defers room-bound reminders without obsoleting or starving room-less rows."""
    org, workspace, members, _ = world
    author = members[1]
    open_ch = _create_channel(workspace, name="Ops Reminder", is_confidential=False)
    due_past = timezone.now() - timedelta(minutes=2)

    # Seed more than max_jobs=3 due room-bound reminders (including a SNOOZED row) before a room-less row.
    room_bound: list[PersonalReminder] = []
    for idx in range(5):
        room_bound.append(
            PersonalReminder.objects.create(
                organisation=org,
                membership=author,
                channel=open_ch,
                room_id=f"!room-{open_ch.id}:acme.kodera.io",
                target_event_id=f"$evt-unconf-{idx}",
                note=f"Keep pending {idx}",
                remind_at=due_past - timedelta(seconds=10 - idx),
                state=PersonalReminder.State.SNOOZED if idx == 0 else PersonalReminder.State.PENDING,
            )
        )
    roomless = PersonalReminder.objects.create(
        organisation=org,
        membership=author,
        channel=open_ch,
        room_id="",
        target_event_id="$evt-roomless",
        note="Room-less reminder must still fire on pass 1",
        remind_at=due_past,
    )

    summary = reminder_dispatcher.dispatch_reminders(organisation_id=org.id, max_jobs=3)
    assert summary == {"fired": 1, "obsoleted": 0, "retryable": 5}
    roomless.refresh_from_db()
    assert roomless.state == PersonalReminder.State.FIRED
    assert roomless.notification_id is not None
    room_bound[0].refresh_from_db()
    assert room_bound[0].state == PersonalReminder.State.SNOOZED
    for rem in room_bound[1:]:
        rem.refresh_from_db()
        assert rem.state == PersonalReminder.State.PENDING
        assert rem.lease_id is None
        assert rem.notification_id is None


@override_settings(
    KODERA_MATRIX_REPLAY_TRANSPORT_FACTORY=None,
    KODERA_SYNAPSE_URL="https://synapse.internal.example",
    KODERA_SYNAPSE_ADMIN_TOKEN="synthetic-admin-token",
    KODERA_SYNAPSE_SERVER_NAME="",
)
def test_partially_configured_synapse_without_server_name_defers_instead_of_obsoleting(
    world: Any,
) -> None:
    """Synapse URL + token with empty KODERA_SYNAPSE_SERVER_NAME must defer, never obsolete."""
    org, workspace, members, _ = world
    author = members[1]
    open_ch = _create_channel(workspace, name="Partial Synapse", is_confidential=False)
    due_past = timezone.now() - timedelta(minutes=2)

    rem = PersonalReminder.objects.create(
        organisation=org,
        membership=author,
        channel=open_ch,
        room_id=f"!room-{open_ch.id}:acme.kodera.io",
        target_event_id="$evt-partial-synapse",
        note="Do not obsolete when server_name empty",
        remind_at=due_past,
    )

    summary = reminder_dispatcher.dispatch_reminders(organisation_id=org.id, max_jobs=10)
    assert summary == {"fired": 0, "obsoleted": 0, "retryable": 1}
    rem.refresh_from_db()
    assert rem.state == PersonalReminder.State.PENDING
    assert rem.notification_id is None


def test_dispatchers_prevent_same_pass_and_cross_pass_starvation_with_backoff_and_budget(
    world: Any, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Retryable failures back off durably without starving healthy rows, and budget_s bounds work."""
    from apps.workspaces.selectors import MatrixTransportError

    org, workspace, members, _ = world
    author = members[1]
    bad_ch = _create_channel(workspace, name="Flaky Channel", is_confidential=False)
    good_ch = _create_channel(workspace, name="Healthy Channel", is_confidential=False)
    due_past = timezone.now() - timedelta(minutes=5)

    class SelectiveClient:
        def __init__(self, *, mode: str = "resolve_fail") -> None:
            self.mode = mode
            self.resolve_calls: dict[Any, int] = {}
            self.send_calls: dict[str, int] = {}

        def resolve_channel_room(self, channel_id: Any) -> str | None:
            self.resolve_calls[channel_id] = self.resolve_calls.get(channel_id, 0) + 1
            if channel_id == bad_ch.id:
                if self.mode == "resolve_fail":
                    raise MatrixTransportError("synapse_timeout", retryable=True)
                if self.mode == "auth_401":
                    raise MatrixTransportError("matrix_http_401", retryable=False)
                if self.mode == "room_unready":
                    return None
            return f"!room-{channel_id}:acme.kodera.io"

        def send_message(self, *, room_id: str, txn_id: str, content: dict[str, Any]) -> str:
            self.send_calls[room_id] = self.send_calls.get(room_id, 0) + 1
            if room_id == f"!room-{bad_ch.id}:acme.kodera.io" and self.mode == "send_fail":
                raise MatrixTransportError("matrix_http_503", retryable=True)
            return f"$evt-{uuid4().hex[:8]}"

    # 1) Mixed failing + healthy reminders in one pass + SNOOZED preservation on 401/retryable.
    bad_rems = [
        PersonalReminder.objects.create(
            organisation=org,
            membership=author,
            channel=bad_ch,
            room_id=f"!room-{bad_ch.id}:acme.kodera.io",
            target_event_id=f"$evt-bad-rem-{idx}",
            note=f"Bad reminder {idx}",
            remind_at=due_past + timedelta(seconds=idx),
            state=PersonalReminder.State.SNOOZED if idx == 0 else PersonalReminder.State.PENDING,
        )
        for idx in range(4)
    ]
    good_rem = PersonalReminder.objects.create(
        organisation=org,
        membership=author,
        channel=good_ch,
        room_id=f"!room-{good_ch.id}:acme.kodera.io",
        target_event_id="$evt-good-rem",
        note="Healthy reminder behind failing rows",
        remind_at=due_past + timedelta(seconds=30),
    )

    # Pass 1 (max_jobs=3): defers first 3 bad rows with durable backoff (including 401 auth error).
    auth_client = SelectiveClient(mode="auth_401")
    p1 = reminder_dispatcher.dispatch_reminders(
        organisation_id=org.id, max_jobs=3, matrix_client=auth_client
    )
    assert p1 == {"fired": 0, "obsoleted": 0, "retryable": 3}
    bad_rems[0].refresh_from_db()
    assert bad_rems[0].state == PersonalReminder.State.SNOOZED
    assert bad_rems[0].retry_attempts == 1
    assert bad_rems[0].retry_after is not None and bad_rems[0].retry_after > timezone.now()
    assert bad_rems[0].remind_at == due_past

    # Pass 2 (max_jobs=3): skips backed-off rows, defers bad_rems[3], and FIRES good_rem!
    resolve_fail_client = SelectiveClient(mode="resolve_fail")
    p2 = reminder_dispatcher.dispatch_reminders(
        organisation_id=org.id, max_jobs=3, matrix_client=resolve_fail_client
    )
    assert p2 == {"fired": 1, "obsoleted": 0, "retryable": 1}
    assert resolve_fail_client.resolve_calls.get(bad_ch.id) == 1
    good_rem.refresh_from_db()
    assert good_rem.state == PersonalReminder.State.FIRED

    # Even once bad_rems' retry_after elapses, a fresh due reminder (retry_after IS NULL) jumps ahead.
    PersonalReminder.objects.filter(pk__in=[r.pk for r in bad_rems]).update(
        retry_after=timezone.now() - timedelta(seconds=1)
    )
    fresh_rem = PersonalReminder.objects.create(
        organisation=org,
        membership=author,
        channel=good_ch,
        room_id=f"!room-{good_ch.id}:acme.kodera.io",
        target_event_id="$evt-fresh-priority",
        note="Fresh reminder beats retrying rows",
        remind_at=due_past + timedelta(minutes=1),
    )
    p3 = reminder_dispatcher.dispatch_reminders(
        organisation_id=org.id, max_jobs=1, matrix_client=resolve_fail_client
    )
    assert p3 == {"fired": 1, "obsoleted": 0, "retryable": 0}
    fresh_rem.refresh_from_db()
    assert fresh_rem.state == PersonalReminder.State.FIRED

    # 2) ScheduledMessage: exercise room_unready + retryable send_message failure + cross-pass fairness.
    bad_sched_unready = ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=bad_ch,
        room_id=f"!room-{bad_ch.id}:acme.kodera.io",
        author=author,
        body="Unready room message",
        deliver_at=due_past,
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
    )
    good_sched = ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=good_ch,
        room_id=f"!room-{good_ch.id}:acme.kodera.io",
        author=author,
        body="Healthy message in same pass",
        deliver_at=due_past + timedelta(seconds=10),
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
    )
    unready_client = SelectiveClient(mode="room_unready")
    s1 = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=unready_client, organisation_id=org.id, max_jobs=5
    )
    assert s1["retryable"] == 1 and s1["delivered"] == 1
    assert unready_client.resolve_calls.get(bad_ch.id) == 1
    bad_sched_unready.refresh_from_db()
    assert bad_sched_unready.state == ScheduledMessage.State.PENDING
    assert bad_sched_unready.failure_reason == "room_unready"
    assert bad_sched_unready.retry_attempts == 1
    assert bad_sched_unready.retry_after is not None
    assert bad_sched_unready.deliver_at == due_past
    good_sched.refresh_from_db()
    assert good_sched.state == ScheduledMessage.State.DELIVERED

    # Exercise retryable send_message() failure (resolve succeeds, send raises 503).
    bad_sched_send = ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=bad_ch,
        room_id=f"!room-{bad_ch.id}:acme.kodera.io",
        author=author,
        body="Send 503 retryable message",
        deliver_at=due_past + timedelta(seconds=20),
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
    )
    send_fail_client = SelectiveClient(mode="send_fail")
    s2 = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=send_fail_client, organisation_id=org.id, max_jobs=5
    )
    assert s2["retryable"] == 1
    assert send_fail_client.send_calls.get(f"!room-{bad_ch.id}:acme.kodera.io") == 1
    bad_sched_send.refresh_from_db()
    assert bad_sched_send.state == ScheduledMessage.State.PENDING
    assert bad_sched_send.failure_reason == "matrix_http_503"
    assert bad_sched_send.retry_attempts == 1
    assert bad_sched_send.retry_after is not None

    # 3) Counter-based fake clock proves budget_s stops at exact deadline equality with fractional budget.
    PersonalReminder.objects.filter(organisation=org).delete()
    ScheduledMessage.objects.filter(organisation=org).delete()
    for idx in range(2):
        PersonalReminder.objects.create(
            organisation=org,
            membership=author,
            channel=good_ch,
            room_id=f"!room-{good_ch.id}:acme.kodera.io",
            target_event_id=f"$evt-budget-{idx}",
            note=f"Budgeted reminder {idx}",
            remind_at=due_past + timedelta(seconds=idx),
        )
        ScheduledMessage.objects.create(
            organisation=org,
            workspace=workspace,
            channel=good_ch,
            room_id=f"!room-{good_ch.id}:acme.kodera.io",
            author=author,
            body=f"Budgeted scheduled {idx}",
            deliver_at=due_past + timedelta(seconds=idx),
            matrix_txn_id=f"kodera-sched-{uuid4().hex}",
        )

    class StepClock:
        def __init__(self, start: float, step: float) -> None:
            self.value = start
            self.step = step
            self.calls = 0

        def __call__(self) -> float:
            # Call 1 sets deadline = start + 0.5; call 2 returns start + 0.25 (< deadline);
            # call 3 returns start + 0.5 (== deadline -> stops!).
            val = self.value + self.calls * self.step
            self.calls += 1
            return val

    ok_client = FakeMatrixReplayTransport()
    monkeypatch.setattr(reminder_dispatcher, "_monotonic", StepClock(100.0, 0.25))
    rem_budgeted = reminder_dispatcher.dispatch_reminders(
        organisation_id=org.id, max_jobs=10, budget_s=0.5, matrix_client=ok_client
    )
    assert rem_budgeted == {"fired": 1, "obsoleted": 0, "retryable": 0}
    assert (
        PersonalReminder.objects.filter(
            organisation=org, state=PersonalReminder.State.PENDING
        ).count()
        == 1
    )

    monkeypatch.setattr(scheduled_dispatcher, "_monotonic", StepClock(200.0, 0.25))
    sched_budgeted = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=ok_client, organisation_id=org.id, max_jobs=10, budget_s=0.5
    )
    assert sched_budgeted["delivered"] == 1
    assert (
        ScheduledMessage.objects.filter(
            organisation=org, state=ScheduledMessage.State.PENDING
        ).count()
        == 1
    )


def test_revoked_partner_binding_fails_closed_mid_flight_for_reminders_and_scheduled(
    world: Any,
) -> None:
    """Mid-flight partner agreement revocation must fail closed (never fall back to cached room)."""
    from django.db import transaction

    from apps.orgs.models import Organisation, SlugReservation
    from apps.workspaces.models import PartnerChannelAgreement, Workspace

    org, workspace, members, _ = world
    author = members[1]
    suffix = uuid4().hex[:8]
    with transaction.atomic():
        partner_org = Organisation.objects.create(
            name="Partner Org",
            slug=f"partner-{suffix}",
            realm=f"partner-{suffix}",
            issuer=f"https://id.partner.example/realms/partner-{suffix}",
        )
        SlugReservation.objects.create(
            organisation=partner_org, slug=partner_org.slug, state="provisional"
        )
    partner_ws = Workspace.objects.create(organisation=partner_org)
    local_ch = _create_channel(workspace, name="Partner Bridge", is_confidential=False)
    remote_ch = _create_channel(partner_ws, name="Remote Bridge", is_confidential=False)
    partner_room = f"!partner-{uuid4().hex[:8]}:acme.kodera.io"
    agreement = PartnerChannelAgreement.objects.create(
        organisation=org,
        partner_organisation=partner_org,
        channel=local_ch,
        partner_channel=remote_ch,
        matrix_room_id=partner_room,
        local_homeserver="local.example.org",
        partner_homeserver="peer.example.org",
    )
    PartnerChannelAgreement.objects.filter(pk=agreement.pk).update(state="active", revision=2)
    due_past = timezone.now() - timedelta(minutes=2)

    rem = PersonalReminder.objects.create(
        organisation=org,
        membership=author,
        channel=local_ch,
        room_id=partner_room,
        target_event_id="$evt-partner-rem",
        note="Partner reminder",
        remind_at=due_past,
    )

    def suspend_agreement(*_args: Any, **_kwargs: Any) -> None:
        PartnerChannelAgreement.objects.filter(pk=agreement.pk).update(
            state="suspended", revision=3
        )

    rem_summary = reminder_dispatcher.dispatch_reminders(
        organisation_id=org.id,
        max_jobs=5,
        matrix_client=FakeMatrixReplayTransport(),
        mid_flight_hook=suspend_agreement,
    )
    assert rem_summary == {"fired": 0, "obsoleted": 1, "retryable": 0}
    rem.refresh_from_db()
    assert rem.state == PersonalReminder.State.OBSOLETE
    assert rem.notification_id is None

    # Create a second active partner bridge and test mid-flight revocation during scheduled_dispatcher!
    local_ch_2 = _create_channel(workspace, name="Partner Bridge 2", is_confidential=False)
    remote_ch_2 = _create_channel(partner_ws, name="Remote Bridge 2", is_confidential=False)
    partner_room_2 = f"!partner2-{uuid4().hex[:8]}:acme.kodera.io"
    agreement_2 = PartnerChannelAgreement.objects.create(
        organisation=org,
        partner_organisation=partner_org,
        channel=local_ch_2,
        partner_channel=remote_ch_2,
        matrix_room_id=partner_room_2,
        local_homeserver="local.example.org",
        partner_homeserver="peer.example.org",
    )
    PartnerChannelAgreement.objects.filter(pk=agreement_2.pk).update(state="active", revision=2)

    def revoke_agreement(*_args: Any, **_kwargs: Any) -> None:
        PartnerChannelAgreement.objects.filter(pk=agreement_2.pk).update(
            state="revoked", revision=3
        )

    sched = ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=local_ch_2,
        room_id="",
        author=author,
        body="Partner scheduled message",
        deliver_at=due_past,
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
    )
    transport = FakeMatrixReplayTransport()
    sched_summary = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=transport,
        organisation_id=org.id,
        max_jobs=5,
        mid_flight_hook=revoke_agreement,
    )
    assert sched_summary["refused_policy"] == 1
    assert sched_summary["redacted_compensating"] == 1
    sched.refresh_from_db()
    assert sched.state == ScheduledMessage.State.REFUSED_POLICY
    assert sched.failure_reason == "channel_room_mismatch"


def test_stale_scheduled_worker_cannot_overwrite_replacement_lease(world: Any) -> None:
    """When a lease is taken over mid-operation, stale room_unready/send-error paths leave it intact."""
    from apps.workspaces.selectors import MatrixTransportError

    org, workspace, members, _ = world
    author = members[1]
    open_ch = _create_channel(workspace, name="Lease Race", is_confidential=False)
    due_past = timezone.now() - timedelta(minutes=2)

    replacement_lease = uuid4()
    replacement_expiry = timezone.now() + timedelta(minutes=5)

    # 1) Stale room_unready worker must not overwrite replacement lease.
    sched_unready = ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=open_ch,
        room_id=f"!room-{open_ch.id}:acme.kodera.io",
        author=author,
        body="Lease race room_unready",
        deliver_at=due_past,
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
    )

    class StealingUnreadyClient:
        def resolve_channel_room(self, channel_id: Any) -> str | None:
            ScheduledMessage.objects.filter(pk=sched_unready.pk).update(
                state=ScheduledMessage.State.IN_FLIGHT,
                lease_id=replacement_lease,
                lease_expires_at=replacement_expiry,
            )
            return None

    s_unready = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=StealingUnreadyClient(), organisation_id=org.id, max_jobs=5
    )
    assert s_unready["retryable"] == 0 and s_unready["obsoleted"] == 0
    sched_unready.refresh_from_db()
    assert sched_unready.state == ScheduledMessage.State.IN_FLIGHT
    assert sched_unready.lease_id == replacement_lease

    # 2) Stale send_message error worker must not overwrite replacement lease.
    sched_send = ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=open_ch,
        room_id=f"!room-{open_ch.id}:acme.kodera.io",
        author=author,
        body="Lease race send error",
        deliver_at=due_past + timedelta(seconds=1),
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
    )
    replacement_lease_2 = uuid4()

    class StealingSendErrorClient:
        def resolve_channel_room(self, channel_id: Any) -> str:
            return f"!room-{channel_id}:acme.kodera.io"

        def send_message(self, *, room_id: str, txn_id: str, content: dict[str, Any]) -> str:
            ScheduledMessage.objects.filter(pk=sched_send.pk).update(
                state=ScheduledMessage.State.IN_FLIGHT,
                lease_id=replacement_lease_2,
                lease_expires_at=replacement_expiry,
            )
            raise MatrixTransportError("matrix_http_503", retryable=True)

    s_send = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=StealingSendErrorClient(), organisation_id=org.id, max_jobs=5
    )
    assert s_send["retryable"] == 0 and s_send["refused_policy"] == 0
    sched_send.refresh_from_db()
    assert sched_send.state == ScheduledMessage.State.IN_FLIGHT
    assert sched_send.lease_id == replacement_lease_2

    # 3) Replacement worker delivers the shared idempotent txn_id while original worker is mid-send:
    # original worker must NOT redact the legitimately delivered event!
    sched_delivered_race = ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=open_ch,
        room_id=f"!room-{open_ch.id}:acme.kodera.io",
        author=author,
        body="Lease race delivered takeover",
        deliver_at=due_past + timedelta(seconds=2),
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
    )
    takeover_transport = FakeMatrixReplayTransport()

    def replacement_delivers(job: Any, event_id: str) -> None:
        ScheduledMessage.objects.filter(pk=job.id).update(
            state=ScheduledMessage.State.DELIVERED,
            matrix_event_id=event_id,
            lease_id=None,
            lease_expires_at=None,
        )

    s_takeover = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=takeover_transport,
        organisation_id=org.id,
        max_jobs=5,
        mid_flight_hook=replacement_delivers,
    )
    assert s_takeover["redacted_compensating"] == 0
    assert takeover_transport.redacted == []
    sched_delivered_race.refresh_from_db()
    assert sched_delivered_race.state == ScheduledMessage.State.DELIVERED

    # 4) Replacement worker holds an active IN_FLIGHT lease during original worker's post-send commit:
    # original worker must NOT redact the shared idempotent event!
    sched_inflight_race = ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=open_ch,
        room_id=f"!room-{open_ch.id}:acme.kodera.io",
        author=author,
        body="Lease race inflight takeover",
        deliver_at=due_past + timedelta(seconds=3),
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
    )
    replacement_lease_3 = uuid4()
    inflight_transport = FakeMatrixReplayTransport()

    def replacement_takes_lease(job: Any, _event_id: str) -> None:
        ScheduledMessage.objects.filter(pk=job.id).update(
            state=ScheduledMessage.State.IN_FLIGHT,
            lease_id=replacement_lease_3,
            lease_expires_at=replacement_expiry,
        )

    s_inflight = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=inflight_transport,
        organisation_id=org.id,
        max_jobs=5,
        mid_flight_hook=replacement_takes_lease,
    )
    assert s_inflight["redacted_compensating"] == 0
    assert inflight_transport.redacted == []
    sched_inflight_race.refresh_from_db()
    assert sched_inflight_race.state == ScheduledMessage.State.IN_FLIGHT
    assert sched_inflight_race.lease_id == replacement_lease_3

    # 5) Replacement worker returned row to PENDING before stale worker commits: must NOT redact!
    sched_pending_race = ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=open_ch,
        room_id=f"!room-{open_ch.id}:acme.kodera.io",
        author=author,
        body="Lease race pending takeover",
        deliver_at=due_past + timedelta(seconds=4),
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
    )
    pending_transport = FakeMatrixReplayTransport()

    def replacement_releases_to_pending(job: Any, _event_id: str) -> None:
        ScheduledMessage.objects.filter(pk=job.id).update(
            state=ScheduledMessage.State.PENDING,
            lease_id=None,
            lease_expires_at=None,
        )

    s_pending = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=pending_transport,
        organisation_id=org.id,
        max_jobs=5,
        mid_flight_hook=replacement_releases_to_pending,
    )
    assert s_pending["redacted_compensating"] == 0
    assert pending_transport.redacted == []
    sched_pending_race.refresh_from_db()
    assert sched_pending_race.state == ScheduledMessage.State.PENDING

    # 6) Post-send unexpected exception fails closed: compensating redaction + REFUSED_POLICY!
    ScheduledMessage.objects.filter(organisation=org).delete()
    sched_post_err = ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=open_ch,
        room_id=f"!room-{open_ch.id}:acme.kodera.io",
        author=author,
        body="Post-send commit crash",
        deliver_at=due_past,
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
    )
    post_err_transport = FakeMatrixReplayTransport()

    def boom_after_send(_job: Any, _event_id: str) -> None:
        raise RuntimeError("transient post-send failure")

    # Wait: mid_flight_hook runs before the post-send tx; trigger inside _evaluate_delivery_authority!
    from unittest.mock import patch

    with patch.object(
        scheduled_dispatcher,
        "_evaluate_delivery_authority",
        side_effect=[("ok", "", None), RuntimeError("db post-send error")],
    ):
        s_post_err = scheduled_dispatcher.dispatch_scheduled_messages(
            matrix_client=post_err_transport,
            organisation_id=org.id,
            max_jobs=5,
        )
    assert s_post_err["redacted_compensating"] == 1
    assert s_post_err["refused_policy"] == 1
    assert len(post_err_transport.redacted) == 1
    sched_post_err.refresh_from_db()
    assert sched_post_err.state == ScheduledMessage.State.REFUSED_POLICY
    assert sched_post_err.failure_reason == "commit_RuntimeError"


def _due_scheduled(world: Any, author: Any, channel: Channel) -> ScheduledMessage:
    org, workspace, _, _ = world
    return ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=channel,
        room_id=f"!room-{channel.id}:acme.kodera.io",
        author=author,
        body="Accepted by Matrix before the commit",
        deliver_at=timezone.now() - timedelta(minutes=2),
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
    )


def _fail_post_send_commit(
    monkeypatch: pytest.MonkeyPatch, error: Exception, *, org: Any, transport: Any
) -> dict[str, int]:
    """Dispatch once with `error` raised inside the post-send transaction, after authority passed."""

    def fail(**_kwargs: Any) -> None:
        raise error

    with monkeypatch.context() as patched:
        patched.setattr(scheduled_dispatcher, "lock_erasure_cutoff_fences", fail)
        return scheduled_dispatcher.dispatch_scheduled_messages(
            matrix_client=transport, organisation_id=org.id, max_jobs=5
        )


def _make_retry_due(row: ScheduledMessage) -> None:
    ScheduledMessage.objects.filter(pk=row.pk).update(
        retry_after=timezone.now() - timedelta(seconds=1)
    )


@pytest.mark.parametrize("error_type", [OperationalError, InterfaceError])
def test_scheduled_transient_commit_error_keeps_event_and_retries_only_the_commit(
    world: Any, monkeypatch: pytest.MonkeyPatch, error_type: type[Exception]
) -> None:
    org, workspace, members, _ = world
    row = _due_scheduled(world, members[1], _create_channel(workspace, name="Transient"))
    transport = FakeMatrixReplayTransport()

    failed = _fail_post_send_commit(
        monkeypatch, error_type("connection lost"), org=org, transport=transport
    )
    assert failed == {
        "delivered": 0,
        "refused_policy": 0,
        "obsoleted": 0,
        "retryable": 1,
        "redacted_compensating": 0,
    }
    row.refresh_from_db()
    assert row.state == ScheduledMessage.State.PENDING
    assert row.lease_id is None and row.lease_expires_at is None
    assert row.retry_after is not None and row.retry_after > timezone.now()
    assert row.retry_attempts == 1
    assert row.matrix_event_id == "$evt-1"
    assert row.failure_reason == f"commit_{error_type.__name__}"

    _make_retry_due(row)
    retried = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=transport, organisation_id=org.id, max_jobs=5
    )
    assert retried["delivered"] == 1
    row.refresh_from_db()
    assert row.state == ScheduledMessage.State.DELIVERED
    assert row.matrix_event_id == "$evt-1"
    assert row.failure_reason == ""
    assert len(transport.sent) == 1
    assert transport.redacted == []


def test_scheduled_transient_commit_errors_never_dead_letter_an_accepted_message(
    world: Any, monkeypatch: pytest.MonkeyPatch
) -> None:
    org, workspace, members, _ = world
    row = _due_scheduled(world, members[1], _create_channel(workspace, name="Long outage"))
    attempts = scheduled_dispatcher.MAX_RETRY_ATTEMPTS - 1
    ScheduledMessage.objects.filter(pk=row.pk).update(retry_attempts=attempts)
    transport = FakeMatrixReplayTransport()

    failed = _fail_post_send_commit(
        monkeypatch, OperationalError("failover"), org=org, transport=transport
    )
    assert failed["retryable"] == 1 and failed["refused_policy"] == 0
    row.refresh_from_db()
    assert row.state == ScheduledMessage.State.PENDING
    assert row.retry_attempts == attempts
    assert transport.redacted == []


def test_scheduled_unreachable_database_leaves_lease_for_same_txn_retry(
    world: Any, monkeypatch: pytest.MonkeyPatch
) -> None:
    org, workspace, members, _ = world
    row = _due_scheduled(world, members[1], _create_channel(workspace, name="DB down"))
    transport = FakeMatrixReplayTransport()

    def unreachable(*_args: Any, **_kwargs: Any) -> str:
        raise OperationalError("still down")

    with monkeypatch.context() as patched:
        patched.setattr(scheduled_dispatcher, "_release_scheduled_lease", unreachable)
        failed = _fail_post_send_commit(
            monkeypatch, OperationalError("down"), org=org, transport=transport
        )
    assert set(failed.values()) == {0}
    assert transport.redacted == []
    row.refresh_from_db()
    assert row.state == ScheduledMessage.State.IN_FLIGHT

    ScheduledMessage.objects.filter(pk=row.pk).update(
        lease_expires_at=timezone.now() - timedelta(seconds=1)
    )
    retried = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=transport, organisation_id=org.id, max_jobs=5
    )
    assert retried["delivered"] == 1
    assert [sent["txn_id"] for sent in transport.sent] == [row.matrix_txn_id] * 2
    assert transport.redacted == []


@pytest.mark.parametrize("revocation", ["ban", "erasure"])
def test_scheduled_revocation_during_commit_backoff_redacts_the_accepted_event(
    world: Any, monkeypatch: pytest.MonkeyPatch, revocation: str
) -> None:
    org, workspace, members, tokens = world
    author = members[3]
    row = _due_scheduled(world, author, _create_channel(workspace, name="Revoked later"))
    transport = FakeMatrixReplayTransport()
    _fail_post_send_commit(monkeypatch, OperationalError("down"), org=org, transport=transport)
    _make_retry_due(row)

    if revocation == "ban":
        WorkspaceMemberRestriction.objects.create(
            workspace=workspace, membership=author, banned=True
        )
        outcome, reason = "refused_policy", "member_banned_or_kicked"
    else:
        begin_account_erasure(
            verified=replace(tokens[3], auth_time=int(database_now().timestamp())),
            confirmation="delete",
            instruction_ref="ERA-201",
            instruction_sha256="c" * 64,
            purge_not_before=database_now(),
            actor_identity_id=identity_services.ensure_rehearsal_operator_identity(),
        )
        outcome, reason = "obsoleted", "account_erasure_cutoff"

    summary = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=transport, organisation_id=org.id, max_jobs=5
    )
    assert summary[outcome] == 1 and summary["redacted_compensating"] == 1
    assert len(transport.sent) == 1
    assert transport.redacted == [
        {
            "room_id": row.room_id,
            "event_id": "$evt-1",
            "txn_id": f"{row.matrix_txn_id}-redact",
            "reason": reason,
        }
    ]
    row.refresh_from_db()
    assert row.failure_reason == reason


@pytest.mark.parametrize("error_type", [OperationalError, DataError])
def test_scheduled_proven_refusal_redacts_even_when_its_commit_fails(
    world: Any, monkeypatch: pytest.MonkeyPatch, error_type: type[Exception]
) -> None:
    org, workspace, members, _ = world
    author = members[3]
    row = _due_scheduled(world, author, _create_channel(workspace, name="Refused then lost"))

    def ban(_room: str, _txn: str, _event: str) -> None:
        WorkspaceMemberRestriction.objects.create(
            workspace=workspace, membership=author, banned=True
        )

    transport = FakeMatrixReplayTransport(on_send=ban)
    finish = scheduled_dispatcher._finish_lease
    calls: list[str] = []

    def fail_first(job: Any, **kwargs: Any) -> bool:
        calls.append(kwargs["state"])
        if len(calls) == 1:
            raise error_type("write lost")
        return finish(job, **kwargs)

    monkeypatch.setattr(scheduled_dispatcher, "_finish_lease", fail_first)
    summary = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=transport, organisation_id=org.id, max_jobs=5
    )
    assert summary["refused_policy"] == 1 and summary["redacted_compensating"] == 1
    assert summary["retryable"] == 0
    assert [entry["event_id"] for entry in transport.redacted] == ["$evt-1"]
    row.refresh_from_db()
    assert row.state == ScheduledMessage.State.REFUSED_POLICY
    assert row.failure_reason == "member_banned_or_kicked"


@pytest.mark.parametrize("error_type", [IntegrityError, DataError])
def test_scheduled_deterministic_commit_error_still_fails_closed(
    world: Any, monkeypatch: pytest.MonkeyPatch, error_type: type[Exception]
) -> None:
    org, workspace, members, _ = world
    row = _due_scheduled(world, members[1], _create_channel(workspace, name="Deterministic"))
    transport = FakeMatrixReplayTransport()
    summary = _fail_post_send_commit(
        monkeypatch, error_type("rejected"), org=org, transport=transport
    )
    assert summary["refused_policy"] == 1 and summary["redacted_compensating"] == 1
    assert len(transport.redacted) == 1
    row.refresh_from_db()
    assert row.state == ScheduledMessage.State.REFUSED_POLICY
    assert row.failure_reason == f"commit_{error_type.__name__}"


def _begin_erasure(world: Any, scope: str, *, purge_not_before: Any) -> Any:
    """Admit an erasure cutoff for `members[3]` (`account`) or the whole organisation."""
    org, _, _, tokens = world
    admission: dict[str, Any] = {
        "instruction_ref": "ERA-301",
        "instruction_sha256": "d" * 64,
        "purge_not_before": purge_not_before,
        "actor_identity_id": identity_services.ensure_rehearsal_operator_identity(),
    }
    if scope == "organisation":
        return begin_erasure(organisation_id=org.id, **admission)
    return begin_account_erasure(
        verified=replace(tokens[3], auth_time=int(database_now().timestamp())),
        confirmation="delete",
        **admission,
    )


@pytest.mark.parametrize("error_type", [OperationalError, InterfaceError])
def test_scheduled_proven_refusal_survives_a_failed_cutoff_recheck(
    world: Any, monkeypatch: pytest.MonkeyPatch, error_type: type[Exception]
) -> None:
    org, workspace, members, _ = world
    author = members[1]
    row = _due_scheduled(world, author, _create_channel(workspace, name="Recheck lost"))
    transport = FakeMatrixReplayTransport()
    verdicts = iter([("ok", "", None), ("refused_policy", "member_muted", author.user_id)])

    def recheck_unavailable(**_kwargs: Any) -> str | None:
        raise error_type("connection lost")

    monkeypatch.setattr(
        scheduled_dispatcher, "_evaluate_delivery_authority", lambda **_kwargs: next(verdicts)
    )
    monkeypatch.setattr(scheduled_dispatcher, "privacy_cutoff_reason", recheck_unavailable)
    summary = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=transport, organisation_id=org.id, max_jobs=1
    )
    assert summary["refused_policy"] == 1 and summary["redacted_compensating"] == 1
    assert summary["retryable"] == 0
    assert [(entry["event_id"], entry["reason"]) for entry in transport.redacted] == [
        ("$evt-1", "member_muted")
    ]
    row.refresh_from_db()
    assert row.state == ScheduledMessage.State.REFUSED_POLICY
    assert row.failure_reason == "member_muted"


def test_scheduled_proven_refusal_redacts_when_the_refusal_can_never_be_stored(
    world: Any, monkeypatch: pytest.MonkeyPatch
) -> None:
    org, workspace, members, _ = world
    author = members[3]
    row = _due_scheduled(world, author, _create_channel(workspace, name="Refusal unstorable"))

    def ban(_room: str, _txn: str, _event: str) -> None:
        WorkspaceMemberRestriction.objects.create(
            workspace=workspace, membership=author, banned=True
        )

    def reject_write(*_args: Any, **_kwargs: Any) -> bool:
        raise DataError("rejected")

    transport = FakeMatrixReplayTransport(on_send=ban)
    monkeypatch.setattr(scheduled_dispatcher, "_finish_lease", reject_write)
    summary = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=transport, organisation_id=org.id, max_jobs=1
    )
    assert summary["refused_policy"] == 0 and summary["redacted_compensating"] == 1
    assert [entry["reason"] for entry in transport.redacted] == ["member_banned_or_kicked"]
    row.refresh_from_db()
    assert row.state == ScheduledMessage.State.IN_FLIGHT


@pytest.mark.parametrize("revoked", [False, True])
@pytest.mark.parametrize("over_cap", [-1, 0, 3])
def test_scheduled_expired_lease_on_accepted_event_is_never_dead_lettered(
    world: Any, over_cap: int, revoked: bool
) -> None:
    org, workspace, members, _ = world
    author = members[3]
    row = _due_scheduled(world, author, _create_channel(workspace, name="Accepted, lease lost"))
    attempts = scheduled_dispatcher.MAX_RETRY_ATTEMPTS + over_cap
    ScheduledMessage.objects.filter(pk=row.pk).update(
        state=ScheduledMessage.State.IN_FLIGHT,
        lease_id=uuid4(),
        lease_expires_at=timezone.now() - timedelta(seconds=1),
        matrix_event_id="$evt-accepted",
        retry_attempts=attempts,
    )
    if revoked:
        WorkspaceMemberRestriction.objects.create(
            workspace=workspace, membership=author, banned=True
        )
    transport = FakeMatrixReplayTransport()
    summary = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=transport, organisation_id=org.id, max_jobs=5
    )
    assert transport.sent == []
    row.refresh_from_db()
    assert row.retry_attempts == attempts
    if revoked:
        assert summary["refused_policy"] == 1 and summary["redacted_compensating"] == 1
        assert [entry["event_id"] for entry in transport.redacted] == ["$evt-accepted"]
        assert row.state == ScheduledMessage.State.REFUSED_POLICY
        assert row.failure_reason == "member_banned_or_kicked"
    else:
        assert summary["delivered"] == 1 and summary["refused_policy"] == 0
        assert transport.redacted == []
        assert row.state == ScheduledMessage.State.DELIVERED
        assert row.matrix_event_id == "$evt-accepted"


def test_scheduled_unexpected_error_on_accepted_event_is_never_dead_lettered(world: Any) -> None:
    org, workspace, members, _ = world
    row = _due_scheduled(world, members[1], _create_channel(workspace, name="Accepted, crash"))
    attempts = scheduled_dispatcher.MAX_RETRY_ATTEMPTS - 1
    ScheduledMessage.objects.filter(pk=row.pk).update(
        matrix_event_id="$evt-accepted", retry_attempts=attempts
    )

    class CrashingResolver(FakeMatrixReplayTransport):
        def resolve_channel_room(self, channel_id: Any) -> str:
            raise ValueError("corrupted upstream frame")

    summary = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=CrashingResolver(), organisation_id=org.id, max_jobs=5
    )
    assert summary["retryable"] == 1 and summary["refused_policy"] == 0
    row.refresh_from_db()
    assert row.state == ScheduledMessage.State.PENDING
    assert row.matrix_event_id == "$evt-accepted"
    assert row.retry_attempts == attempts


def test_scheduled_claimed_job_without_channel_redacts_its_accepted_event(world: Any) -> None:
    org, workspace, members, _ = world
    lease = uuid4()
    row = ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=None,
        room_id="!unbound:acme.kodera.io",
        author=members[1],
        body="Accepted without a channel binding",
        deliver_at=timezone.now() - timedelta(minutes=2),
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
        matrix_event_id="$evt-accepted",
        state=ScheduledMessage.State.IN_FLIGHT,
        lease_id=lease,
        lease_expires_at=timezone.now() + timedelta(minutes=1),
    )
    transport = FakeMatrixReplayTransport()
    counts = {"refused_policy": 0, "redacted_compensating": 0}
    scheduled_dispatcher._process_claimed_scheduled_job(
        job=scheduled_dispatcher.ClaimedScheduledJob(
            id=row.id,
            organisation_id=org.id,
            workspace_id=workspace.id,
            channel_id=None,
            room_id=row.room_id,
            author_id=row.author_id,
            body=row.body,
            mentions=(),
            thread_root_event_id="",
            matrix_txn_id=row.matrix_txn_id,
            lease_id=lease,
            retry_attempts=0,
            matrix_event_id=row.matrix_event_id,
        ),
        matrix_client=transport,
        mid_flight_hook=None,
        counts=counts,
        skipped_ids=set(),
    )
    assert counts == {"refused_policy": 1, "redacted_compensating": 1}
    assert transport.redacted == [
        {
            "room_id": "!unbound:acme.kodera.io",
            "event_id": "$evt-accepted",
            "txn_id": f"{row.matrix_txn_id}-redact",
            "reason": "channel_binding_required",
        }
    ]
    row.refresh_from_db()
    assert row.state == ScheduledMessage.State.REFUSED_POLICY
    assert row.failure_reason == "channel_binding_required"


@pytest.mark.parametrize("scope", ["account", "organisation"])
def test_scheduled_erasure_cutoff_redacts_accepted_event_without_waiting_for_backoff(
    world: Any, monkeypatch: pytest.MonkeyPatch, scope: str
) -> None:
    org, workspace, members, _ = world
    channel = _create_channel(workspace, name="Erased in backoff")
    row = _due_scheduled(world, members[3], channel)
    transport = FakeMatrixReplayTransport()
    _fail_post_send_commit(monkeypatch, OperationalError("down"), org=org, transport=transport)
    retry_after = timezone.now() + timedelta(minutes=10)
    ScheduledMessage.objects.filter(pk=row.pk).update(retry_after=retry_after)

    waiting = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=transport, organisation_id=org.id, max_jobs=5
    )
    assert set(waiting.values()) == {0}

    # Another message is already due: the erased author's event must still be handled first.
    _due_scheduled(world, members[1], channel)
    _begin_erasure(world, scope, purge_not_before=database_now() + timedelta(days=1))
    summary = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=transport, organisation_id=org.id, max_jobs=1
    )
    assert summary["obsoleted"] == 1 and summary["redacted_compensating"] == 1
    assert len(transport.sent) == 1
    assert transport.redacted == [
        {
            "room_id": row.room_id,
            "event_id": "$evt-1",
            "txn_id": f"{row.matrix_txn_id}-redact",
            "reason": f"{scope}_erasure_cutoff",
        }
    ]
    row.refresh_from_db()
    assert row.state == ScheduledMessage.State.OBSOLETE
    assert row.failure_reason == f"{scope}_erasure_cutoff"
    assert row.retry_after == retry_after > timezone.now()


@pytest.mark.parametrize("purged", [False, True])
def test_scheduled_erasure_found_while_recovering_redacts_at_once(world: Any, purged: bool) -> None:
    org, workspace, members, _ = world
    row = _due_scheduled(world, members[3], _create_channel(workspace, name="Erased in recovery"))
    transport = FakeMatrixReplayTransport()

    def erase_then_lose_connection(_job: Any, _event_id: str) -> None:
        erasure = _begin_erasure(world, "account", purge_not_before=database_now())
        if purged:
            purge_account_core(erasure.id)
        raise OperationalError("connection lost")

    summary = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=transport,
        organisation_id=org.id,
        max_jobs=5,
        mid_flight_hook=erase_then_lose_connection,
    )
    assert summary["obsoleted"] == 1 and summary["redacted_compensating"] == 1
    assert summary["retryable"] == 0
    reason = "erasure_purged" if purged else "account_erasure_cutoff"
    assert [(entry["event_id"], entry["reason"]) for entry in transport.redacted] == [
        ("$evt-1", reason)
    ]
    stored = ScheduledMessage.objects.filter(pk=row.pk).first()
    if purged:
        assert stored is None
    else:
        assert stored is not None
        assert stored.state == ScheduledMessage.State.OBSOLETE
        assert stored.failure_reason == reason


@pytest.mark.parametrize("error_type", [DataError, RuntimeError])
def test_scheduled_deterministic_requeue_error_fails_closed(
    world: Any, monkeypatch: pytest.MonkeyPatch, error_type: type[Exception]
) -> None:
    org, workspace, members, _ = world
    row = _due_scheduled(world, members[1], _create_channel(workspace, name="Requeue rejected"))
    transport = FakeMatrixReplayTransport()

    def reject_requeue(*_args: Any, **_kwargs: Any) -> str:
        raise error_type("rejected")

    monkeypatch.setattr(scheduled_dispatcher, "_release_scheduled_lease", reject_requeue)
    summary = _fail_post_send_commit(
        monkeypatch, OperationalError("down"), org=org, transport=transport
    )
    reason = f"requeue_{error_type.__name__}"
    assert summary["refused_policy"] == 1 and summary["redacted_compensating"] == 1
    assert [(entry["event_id"], entry["reason"]) for entry in transport.redacted] == [
        ("$evt-1", reason)
    ]
    row.refresh_from_db()
    assert row.state == ScheduledMessage.State.REFUSED_POLICY
    assert row.failure_reason == reason


def test_scheduled_redaction_count_excludes_failed_and_skipped_redactions(
    world: Any, monkeypatch: pytest.MonkeyPatch
) -> None:
    org, workspace, members, _ = world
    _due_scheduled(world, members[1], _create_channel(workspace, name="Redaction refused"))

    class RedactionRefused(FakeMatrixReplayTransport):
        def redact_message(
            self, *, room_id: str, event_id: str, txn_id: str, reason: str = "authority_revoked"
        ) -> str:
            raise RuntimeError("homeserver unavailable")

    summary = _fail_post_send_commit(
        monkeypatch, DataError("rejected"), org=org, transport=RedactionRefused()
    )
    assert summary["refused_policy"] == 1 and summary["redacted_compensating"] == 0

    class RedactionUnconfirmed(FakeMatrixReplayTransport):
        def redact_message(
            self, *, room_id: str, event_id: str, txn_id: str, reason: str = "authority_revoked"
        ) -> str | None:  # type: ignore[override]
            return None

    assert (
        scheduled_dispatcher.try_compensating_redact(
            RedactionUnconfirmed(),
            room_id="!room:acme.kodera.io",
            event_id="$evt-404",
            txn_id="txn-404",
            reason="revoked",
        )
        is False
    )

    transport = FakeMatrixReplayTransport()
    for room_id, event_id, accepted in (
        ("", "$evt-1", False),
        ("!room:acme.kodera.io", "", False),
        ("!room:acme.kodera.io", "$evt-1", True),
    ):
        assert (
            scheduled_dispatcher.try_compensating_redact(
                transport, room_id=room_id, event_id=event_id, txn_id="txn", reason="revoked"
            )
            is accepted
        )
    assert len(transport.redacted) == 1


@override_settings(KODERA_MATRIX_REPLAY_TRANSPORT_FACTORY=FakeMatrixReplayTransport)
def test_scheduled_message_awaiting_commit_retry_cannot_be_edited_or_cancelled(
    world: Any, monkeypatch: pytest.MonkeyPatch
) -> None:
    org, workspace, members, tokens = world
    row = _due_scheduled(world, members[3], _create_channel(workspace, name="Already sent"))
    _fail_post_send_commit(
        monkeypatch, OperationalError("down"), org=org, transport=FakeMatrixReplayTransport()
    )
    target: dict[str, Any] = {
        "verified": tokens[3],
        "organisation_id": org.id,
        "scheduled_message_id": row.id,
        "request_id": str(uuid4()),
    }
    with pytest.raises(RefusalError) as not_editable:
        experience.update_scheduled_message(**target, data={"body": "Too late"})
    assert (not_editable.value.status, not_editable.value.kind) == (
        409,
        "scheduled_message_not_editable",
    )
    with pytest.raises(RefusalError) as not_cancellable:
        experience.cancel_scheduled_message(**target)
    assert (not_cancellable.value.status, not_cancellable.value.kind) == (
        409,
        "scheduled_message_not_cancellable",
    )
    row.refresh_from_db()
    assert row.state == ScheduledMessage.State.PENDING


def test_claim_clears_retry_after_so_expired_lease_does_not_jump_ahead(world: Any) -> None:
    """Clearing retry_after on claim ensures an expired IN_FLIGHT retry orders by lease_expires_at."""
    org, workspace, members, _ = world
    author = members[1]
    ch_ok = _create_channel(workspace, name="Lease Expiry Order", is_confidential=False)
    now = timezone.now()

    # Row A had an older past retry_after; claim it (clearing retry_after) then expire its lease at now - 5s.
    row_a = PersonalReminder.objects.create(
        organisation=org,
        membership=author,
        channel=ch_ok,
        room_id=f"!room-{ch_ok.id}:acme.kodera.io",
        target_event_id="$evt-exp-a",
        note="Previously retried then crashed",
        remind_at=now - timedelta(minutes=10),
        retry_after=now - timedelta(minutes=5),
        retry_attempts=1,
    )
    status_a, job_a = reminder_dispatcher._claim_next_reminder(organisation_id=org.id)
    assert status_a == "claimed" and job_a is not None
    row_a.refresh_from_db()
    assert row_a.retry_after is None
    PersonalReminder.objects.filter(pk=row_a.pk).update(lease_expires_at=now - timedelta(seconds=5))

    # Row B is a fresh reminder due earlier (now - 2m) than row A's lease expiry (now - 5s): B must win!
    row_b = PersonalReminder.objects.create(
        organisation=org,
        membership=author,
        channel=ch_ok,
        room_id=f"!room-{ch_ok.id}:acme.kodera.io",
        target_event_id="$evt-exp-b",
        note="Earlier due fresh reminder",
        remind_at=now - timedelta(minutes=2),
    )
    res = reminder_dispatcher.dispatch_reminders(
        organisation_id=org.id, max_jobs=1, matrix_client=FakeMatrixReplayTransport()
    )
    assert res == {"fired": 1, "obsoleted": 0, "retryable": 0}
    row_a.refresh_from_db()
    row_b.refresh_from_db()
    assert row_b.state == PersonalReminder.State.FIRED
    assert row_a.state == PersonalReminder.State.IN_FLIGHT


def test_aging_prevents_retry_starvation_and_poison_pill_crash_is_isolated(world: Any) -> None:
    """Eligible retries age ahead of newer arrivals, and unexpected per-row crashes back off cleanly."""
    org, workspace, members, _ = world
    author = members[1]
    ch_ok = _create_channel(workspace, name="Aging OK", is_confidential=False)
    ch_crash = _create_channel(workspace, name="Poison Pill", is_confidential=False)
    now = timezone.now()

    # 1) Aging: retrying row whose retry_after (now - 2m) is older than a newer fresh arrival (now - 5s)
    # must win the max_jobs=1 slot so sustained fresh traffic cannot starve recovered retries!
    retrying_rem = PersonalReminder.objects.create(
        organisation=org,
        membership=author,
        channel=ch_ok,
        room_id=f"!room-{ch_ok.id}:acme.kodera.io",
        target_event_id="$evt-aging-retry",
        note="Recovered retry reminder",
        remind_at=now - timedelta(minutes=10),
        retry_after=now - timedelta(minutes=2),
        retry_attempts=1,
    )
    newer_rem = PersonalReminder.objects.create(
        organisation=org,
        membership=author,
        channel=ch_ok,
        room_id=f"!room-{ch_ok.id}:acme.kodera.io",
        target_event_id="$evt-aging-fresh",
        note="Newer fresh reminder",
        remind_at=now - timedelta(seconds=5),
    )
    ok_client = FakeMatrixReplayTransport()
    rem_aged = reminder_dispatcher.dispatch_reminders(
        organisation_id=org.id, max_jobs=1, matrix_client=ok_client
    )
    assert rem_aged == {"fired": 1, "obsoleted": 0, "retryable": 0}
    retrying_rem.refresh_from_db()
    newer_rem.refresh_from_db()
    assert retrying_rem.state == PersonalReminder.State.FIRED
    assert newer_rem.state == PersonalReminder.State.PENDING

    retrying_sched = ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=ch_ok,
        room_id=f"!room-{ch_ok.id}:acme.kodera.io",
        author=author,
        body="Recovered retry scheduled",
        deliver_at=now - timedelta(minutes=10),
        retry_after=now - timedelta(minutes=2),
        retry_attempts=1,
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
    )
    newer_sched = ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=ch_ok,
        room_id=f"!room-{ch_ok.id}:acme.kodera.io",
        author=author,
        body="Newer fresh scheduled",
        deliver_at=now - timedelta(seconds=5),
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
    )
    sched_aged = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=ok_client, organisation_id=org.id, max_jobs=1
    )
    assert sched_aged["delivered"] == 1
    retrying_sched.refresh_from_db()
    newer_sched.refresh_from_db()
    assert retrying_sched.state == ScheduledMessage.State.DELIVERED
    assert newer_sched.state == ScheduledMessage.State.PENDING

    # 2) Poison-pill isolation: unexpected exception on row 1 backs off row 1 and still processes row 2!
    PersonalReminder.objects.filter(organisation=org).delete()
    ScheduledMessage.objects.filter(organisation=org).delete()

    class PoisonPillClient:
        def resolve_channel_room(self, channel_id: Any) -> str:
            if channel_id == ch_crash.id:
                raise ValueError("corrupted upstream frame")
            return f"!room-{channel_id}:acme.kodera.io"

        def send_message(self, *, room_id: str, txn_id: str, content: dict[str, Any]) -> str:
            return f"$evt-{uuid4().hex[:8]}"

    bad_rem = PersonalReminder.objects.create(
        organisation=org,
        membership=author,
        channel=ch_crash,
        room_id=f"!room-{ch_crash.id}:acme.kodera.io",
        target_event_id="$evt-poison-r",
        note="Poison reminder",
        remind_at=now - timedelta(minutes=5),
    )
    healthy_rem = PersonalReminder.objects.create(
        organisation=org,
        membership=author,
        channel=ch_ok,
        room_id=f"!room-{ch_ok.id}:acme.kodera.io",
        target_event_id="$evt-healthy-r",
        note="Healthy reminder behind poison pill",
        remind_at=now - timedelta(minutes=1),
    )
    rem_poison = reminder_dispatcher.dispatch_reminders(
        organisation_id=org.id, max_jobs=5, matrix_client=PoisonPillClient()
    )
    assert rem_poison == {"fired": 1, "obsoleted": 0, "retryable": 1}
    bad_rem.refresh_from_db()
    healthy_rem.refresh_from_db()
    assert bad_rem.state == PersonalReminder.State.PENDING
    assert bad_rem.retry_attempts == 1 and bad_rem.retry_after is not None
    assert healthy_rem.state == PersonalReminder.State.FIRED

    bad_sched = ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=ch_crash,
        room_id=f"!room-{ch_crash.id}:acme.kodera.io",
        author=author,
        body="Poison scheduled",
        deliver_at=now - timedelta(minutes=5),
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
    )
    healthy_sched = ScheduledMessage.objects.create(
        organisation=org,
        workspace=workspace,
        channel=ch_ok,
        room_id=f"!room-{ch_ok.id}:acme.kodera.io",
        author=author,
        body="Healthy scheduled behind poison pill",
        deliver_at=now - timedelta(minutes=1),
        matrix_txn_id=f"kodera-sched-{uuid4().hex}",
    )
    sched_poison = scheduled_dispatcher.dispatch_scheduled_messages(
        matrix_client=PoisonPillClient(), organisation_id=org.id, max_jobs=5
    )
    assert sched_poison["delivered"] == 1 and sched_poison["retryable"] == 1
    bad_sched.refresh_from_db()
    healthy_sched.refresh_from_db()
    assert bad_sched.state == ScheduledMessage.State.PENDING
    assert bad_sched.retry_attempts == 1 and bad_sched.retry_after is not None
    assert bad_sched.failure_reason == "unexpected_ValueError"
    assert healthy_sched.state == ScheduledMessage.State.DELIVERED


@pytest.mark.parametrize(
    "bad_budget",
    [True, False, 0, 0.0, -1, 300.1, float("nan"), float("inf"), float("-inf"), "10"],
)
def test_dispatchers_reject_invalid_python_budget_s(bad_budget: Any) -> None:
    with pytest.raises(ValueError, match="budget_s"):
        reminder_dispatcher.dispatch_reminders(budget_s=bad_budget)
    with pytest.raises(ValueError, match="budget_s"):
        scheduled_dispatcher.dispatch_scheduled_messages(
            matrix_client=FakeMatrixReplayTransport(), budget_s=bad_budget
        )


@pytest.mark.parametrize("bad_budget", ["0", "301"])
def test_dispatch_commands_refuse_out_of_range_budget_s(bad_budget: str) -> None:
    from django.core.management.base import CommandError

    with pytest.raises(CommandError, match="budget-s must be between 1 and 300"):
        call_command("dispatch_reminders", "--once", "--budget-s", bad_budget)
    with pytest.raises(CommandError, match="budget-s must be between 1 and 300"):
        call_command("dispatch_scheduled_messages", "--once", "--budget-s", bad_budget)
