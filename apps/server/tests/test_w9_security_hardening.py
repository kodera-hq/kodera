"""Regression tests for Stage W9 surgical security & correctness hardening."""

from __future__ import annotations

from datetime import UTC, datetime, timedelta
from email import message_from_bytes
from email.policy import default as email_default_policy
from typing import Any
from unittest.mock import patch
from uuid import uuid4

import pytest
import time_machine
from customer_http_fixtures import http_signer as http_signer
from django.db import transaction
from django.test import override_settings
from django.utils import timezone
from test_customer_persistence_models import anchor, anchor_models
from workspace_safety.test_moderation import world as world

from apps.ai_gateway import services as ai_services
from apps.ai_gateway.adapters import (
    AiGatewayRefusalError,
    AiTranscriptionRequest,
    MistralAdapter,
    _build_multipart_audio,
)
from apps.ai_gateway.sealing import ByomSecretConfig, seal_byom_config
from apps.billing import boosts, monetization_services, vat, vip_connect
from apps.billing.payments.fake import FakePaymentsAdapter
from apps.calendar import services as calendar_services
from apps.calendar.errors import CalendarRefusalError
from apps.calendar.models import BookingPage
from apps.engine_intents import services as engine_services
from apps.engine_intents.models import EngineCommand
from apps.extensions import coexistence
from apps.extensions.models import CoexistenceReplayGuard
from apps.extensions.wire import ExtensionRefusedError, signature as sign_v1
from apps.identity import passport as passport_services
from apps.orgs.community import bootstrap_community_workspace, ensure_community_membership
from apps.support import community as community_support, ticket_mail
from apps.support.models import SupportTicket
from apps.support.tickets import TicketRateLimitedError, TicketRequest
from apps.workspaces.models import Channel, ResourcePolicy, Workspace, WorkspaceAiPolicy
from core.staff_api.scrubber import scrub_c1_text

pytestmark = pytest.mark.django_db(transaction=True)

WAIVER_STATEMENT = (
    "Je demande l'exécution immédiate du service numérique et renonce expressément "
    "à mon droit de rétractation de 14 jours conformément à l'article L221-28 du Code de la consommation."
)


def test_b2c_non_eu_zero_vat_checkout_requires_corroborated_location() -> None:
    models = anchor_models()
    org, _, _ = anchor(models, slug="w9-vat-org")
    ws = Workspace.objects.create(organisation_id=org.id)
    user = models.User.objects.create(email="buyer@w9.test", display_name="Buyer")
    now = timezone.now()
    provider = FakePaymentsAdapter()

    # 1. Uncorroborated non-EU B2C country ("CH", "US") is deterministically refused on Boosts & Marketplace.
    for unverified_non_eu in ("CH", "US"):
        with pytest.raises(boosts.BoostValidationError, match="corroborated"):
            boosts.create_boost_checkout(
                organisation_id=org.id,
                workspace_id=ws.id,
                purchaser_user_id=user.id,
                pack_code="boost-community",
                customer_kind="b2c",
                customer_country=unverified_non_eu,
                customer_legal_name="Buyer",
                customer_address_line1="Bahnhofstrasse 1",
                customer_postal_code="8001",
                customer_city="Zurich",
                idempotency_key=f"w9-boost-non-eu-{unverified_non_eu}-0001",
                return_url="https://app.localhost/billing",
                provider=provider,
                withdrawal_waiver_accepted=True,
                withdrawal_waiver_at=now,
                withdrawal_waiver_statement=WAIVER_STATEMENT,
            )

        with pytest.raises(vip_connect.VipConnectValidationError, match="corroborated"):
            monetization_services.issue_marketplace_connect_checkout_link(
                organisation_id=org.id,
                workspace_id=ws.id,
                entitlement_id=uuid4(),
                listing_slug="ext-w9",
                listing_title="W9 Extension",
                pricing_mode="one_time",
                price_excl_vat_minor=1500,
                seller_connect_account_id="acct_1SellerTest00001",
                platform_fee_bps=1000,
                buyer_user_id=user.id,
                customer_kind="b2c",
                buyer_country=unverified_non_eu,
                return_url="https://app.localhost/extensions",
                locale="fr",
                withdrawal_waiver_accepted=True,
                withdrawal_waiver_at=now.isoformat(),
                withdrawal_waiver_statement=WAIVER_STATEMENT,
                provider=provider,
            )

    # 2. Mismatched corroboration is refused; matching corroboration succeeds; EU OSS ("FI") succeeds.
    with pytest.raises(ValueError, match="conflicts"):
        vat.validate_b2c_checkout_country("CH", corroborated_country="FR")

    assert vat.validate_b2c_checkout_country("CH", corroborated_country="CH") == "CH"
    assert vat.validate_b2c_checkout_country("FI") == "FI"


def test_ai_gateway_byom_to_mistral_switch_clears_secret_and_multipart_boundary_is_csprng(
    world: Any,
) -> None:
    org, ws, _, tokens = world
    owner_token = tokens[0]
    member_token = tokens[3]
    policy = ResourcePolicy.objects.create(workspace=ws, visibility="organisation")
    Workspace.objects.filter(pk=ws.id).update(default_policy=policy)
    channel = Channel.objects.create(
        workspace=ws,
        kind="text",
        name="general",
        position=0,
        lifecycle="active",
        room_state="ready",
        policy_mode="explicit",
        explicit_policy=policy,
        ai_enabled=True,
    )
    seal_key = b"\x42" * 32

    with override_settings(
        KODERA_AI_GATEWAY_ENABLED=True,
        KODERA_AI_SEAL_KEY=seal_key,
        KODERA_AI_MISTRAL_API_KEY="operator-mistral-platform-key",
    ):
        ai_services.update_member_ai_consent(
            verified=member_token,
            organisation_id=org.id,
            body={"enabled": True},
            request_id=str(uuid4()),
        )
        saved_byom = ai_services.update_workspace_ai_policy(
            verified=owner_token,
            organisation_id=org.id,
            body={
                "enabled": True,
                "provider": "byom",
                "providerRegion": "eu",
                "byomConfig": {
                    "endpoint": "https://byom.eu.acme.example/v1",
                    "model": "qwen-coder",
                    "apiKey": "tenant-private-byom-secret",
                    "region": "eu",
                },
            },
            request_id=str(uuid4()),
        )
        assert saved_byom["hasByomConfig"] is True

        # Switching provider from "byom" -> "mistral" without passing clearByomConfig must purge BYOM secret!
        switched = ai_services.update_workspace_ai_policy(
            verified=owner_token,
            organisation_id=org.id,
            body={
                "enabled": True,
                "provider": "mistral",
                "providerRegion": "eu",
                "model": "mistral-small-latest",
            },
            request_id=str(uuid4()),
        )
        assert switched["hasByomConfig"] is False
        policy_row = WorkspaceAiPolicy.objects.get(organisation=org)
        assert bytes(policy_row.sealed_byom_config) == b""

        admitted = ai_services.evaluate_ai_gate(
            verified=member_token,
            organisation_id=org.id,
            channel_id=channel.id,
        )
        assert isinstance(admitted.adapter, MistralAdapter)
        assert admitted.adapter.credential is not None
        assert admitted.adapter.credential.api_key == "operator-mistral-platform-key"

        # Pre-patch 4-key ciphertext (`provider=None`) on an existing `mistral` policy continues working!
        legacy_mistral_blob = seal_byom_config(
            seal_key,
            organisation_id=org.id,
            workspace_id=ws.id,
            config=ByomSecretConfig(
                endpoint="https://byom.eu.acme.example/v1",
                model="mistral-small-latest",
                api_key="legacy-tenant-mistral-key",
                region="eu",
                provider=None,
            ),
        )
        WorkspaceAiPolicy.objects.filter(pk=policy_row.pk).update(
            sealed_byom_config=legacy_mistral_blob
        )
        admitted_legacy = ai_services.evaluate_ai_gate(
            verified=member_token,
            organisation_id=org.id,
            channel_id=channel.id,
        )
        assert isinstance(admitted_legacy.adapter, MistralAdapter)
        assert admitted_legacy.adapter.credential is not None
        assert admitted_legacy.adapter.credential.api_key == "legacy-tenant-mistral-key"

        # Defense-in-depth: BYOM bytes explicitly sealed for `provider="byom"` are refused on `mistral`,
        # and Mistral bytes explicitly sealed for `provider="mistral"` are refused on `byom`!
        stale_byom_blob = seal_byom_config(
            seal_key,
            organisation_id=org.id,
            workspace_id=ws.id,
            config=ByomSecretConfig(
                endpoint="https://byom.eu.acme.example/v1",
                model="qwen-coder",
                api_key="stale-byom-secret",
                region="eu",
                provider="byom",
            ),
        )
        WorkspaceAiPolicy.objects.filter(pk=policy_row.pk).update(
            sealed_byom_config=stale_byom_blob
        )
        with pytest.raises(AiGatewayRefusalError) as mismatch_err:
            ai_services.evaluate_ai_gate(
                verified=member_token,
                organisation_id=org.id,
                channel_id=channel.id,
            )
        assert mismatch_err.value.status == 403

        mistral_tagged_blob = seal_byom_config(
            seal_key,
            organisation_id=org.id,
            workspace_id=ws.id,
            config=ByomSecretConfig(
                endpoint="https://byom.eu.acme.example/v1",
                model="mistral-small-latest",
                api_key="mistral-only-secret",
                region="eu",
                provider="mistral",
            ),
        )
        WorkspaceAiPolicy.objects.filter(pk=policy_row.pk).update(
            provider="byom", sealed_byom_config=mistral_tagged_blob
        )
        with pytest.raises(AiGatewayRefusalError) as rev_mismatch_err:
            ai_services.evaluate_ai_gate(
                verified=member_token,
                organisation_id=org.id,
                channel_id=channel.id,
            )
        assert rev_mismatch_err.value.status == 403

    # Multipart audio transcription uses CSPRNG boundary and prevents field injection from payload bytes.
    crafted_audio = (
        b"OggS\x00\x02\r\n--koderaAiVoiceBoundary7f9a2c\r\n"
        b'Content-Disposition: form-data; name="model"\r\n\r\n'
        b"other-model\r\n--koderaAiVoiceBoundary7f9a2c--"
    )
    tx_req = AiTranscriptionRequest(
        audio_bytes=crafted_audio,
        content_type="audio/ogg",
        filename="note.ogg",
        model="voxtral-mini-latest",
        language="fr",
    )
    body_1, ct_1 = _build_multipart_audio(tx_req)
    body_2, ct_2 = _build_multipart_audio(tx_req)
    assert ct_1 != ct_2
    assert "koderaAiVoiceBoundary7f9a2c" not in ct_1

    mime_msg = message_from_bytes(
        f"Content-Type: {ct_1}\r\nMIME-Version: 1.0\r\n\r\n".encode("ascii") + body_1,
        policy=email_default_policy,
    )
    parts = list(mime_msg.iter_parts())
    field_names = [part.get_param("name", header="content-disposition") for part in parts]
    assert field_names == ["model", "language", "file"]
    assert parts[0].get_content().strip() == "voxtral-mini-latest"
    assert parts[2].get_payload(decode=True) == crafted_audio


def test_passport_magic_link_collapses_ipv6_slash_64_subnet(settings: Any) -> None:
    settings.KODERA_PASSPORT_HMAC_KEY = "passport-w9-hmac-secret-32bytes-minimum!!"
    settings.KODERA_PASSPORT_IP_RATE_LIMIT = 5
    settings.KODERA_PASSPORT_EMAIL_RATE_LIMIT = 50

    for host_idx in range(1, 6):
        passport_services._charge_rate_limits(
            peer=f"2001:db8:abcd:42::{host_idx:x}",
            email_normalized=f"user-{host_idx}@acme.fr",
        )

    # 6th request from a different /128 inside the SAME /64 is rate-limited under scope="ip"!
    with pytest.raises(passport_services.PassportRateLimitedError) as exc_info:
        passport_services._charge_rate_limits(
            peer="2001:db8:abcd:42::ffff",
            email_normalized="user-6@acme.fr",
        )
    assert exc_info.value.scope == "ip"

    # A distinct /64 subnet remains unaffected!
    quota_other = passport_services._charge_rate_limits(
        peer="2001:db8:abcd:43::1",
        email_normalized="user-other@acme.fr",
    )
    assert quota_other.remaining == 4


def test_community_support_sanitizes_reply_to_and_enforces_aggregate_hourly_cap(
    settings: Any, monkeypatch: Any
) -> None:
    import os

    from apps.outbox.mail.transport import MailTransport
    from services.identity.access_tokens import VerifiedAccessToken

    settings.KODERA_SUPPORT_MAILBOX = "support@kodera.io"
    settings.KODERA_OUTBOX_SEAL_KEY = os.urandom(32)
    settings.KODERA_MAIL_TRANSPORT = MailTransport(
        host="mailpit",
        port=1025,
        starttls=False,
        username=None,
        password=None,
        sender="Kodera <no-reply@notify.localhost>",
        reply_to="support@kodera.io",
    )

    models = anchor_models()
    owner_user = models.User.objects.create(email="comm-owner@kodera.test", enabled=True)
    issuer = "https://identity.customer.test/realms/community"
    settings.KODERA_DEFAULT_COMMUNITY_ORG_SLUG = "community"
    settings.KODERA_DEFAULT_COMMUNITY_ISSUER = issuer
    monkeypatch.setattr("apps.orgs.community.is_trusted_issuer", lambda *args, **kwargs: True)
    bootstrap_community_workspace(owner_user_id=owner_user.id)

    def _comm_token(sub: str, email: str) -> VerifiedAccessToken:
        return VerifiedAccessToken(
            issuer=issuer,
            subject=sub,
            audience=("kodera-server",),
            issued_at=1,
            expires_at=9999999999,
            not_before=None,
            amr=None,
            acr=None,
            auth_time=None,
            email_verified=True,
            email=email,
        )

    # 1. Malformed/refusable user email falls back to reply_to_email=None so mail outbox succeeds.
    verified = _comm_token("comm-bad-mail-sub", "valid-init@acme.test")
    ensure_community_membership(verified=verified)
    models.User.objects.filter(email__iexact="valid-init@acme.test").update(email="not valid@email")

    opened = community_support.open_community_ticket(
        verified=verified,
        request=TicketRequest(
            subject="Besoin d'aide",
            body="Mon adresse comporte un format non standard.",
            category="calls",
            severity="degraded",
            organisation_id=None,
            tenant_id=None,
            contact_email=None,
            locale="fr",
        ),
    )
    stored = SupportTicket.objects.get(id=opened["id"])
    assert stored.reply_to_email is None
    mail_report = ticket_mail.run_support_ticket_mails()
    assert stored.id in mail_report.enqueued

    # 2. Aggregate hourly cap across the shared Community organisation prevents multi-account queue flood.
    with patch.object(community_support, "PER_COMMUNITY_ORGANISATION", 3):
        for idx in range(2):
            sub_ver = _comm_token(f"comm-flood-sub-{idx}", f"flood-{idx}@acme.test")
            ensure_community_membership(verified=sub_ver)
            community_support.open_community_ticket(
                verified=sub_ver,
                request=TicketRequest(
                    subject=f"Ticket {idx}",
                    body="Message test",
                    category="calls",
                    severity="degraded",
                    organisation_id=None,
                    tenant_id=None,
                    contact_email=None,
                    locale="fr",
                ),
            )
        overflow_ver = _comm_token("comm-flood-sub-overflow", "flood-overflow@acme.test")
        ensure_community_membership(verified=overflow_ver)
        with pytest.raises(TicketRateLimitedError):
            community_support.open_community_ticket(
                verified=overflow_ver,
                request=TicketRequest(
                    subject="Overflow",
                    body="Should hit aggregate cap",
                    category="calls",
                    severity="degraded",
                    organisation_id=None,
                    tenant_id=None,
                    contact_email=None,
                    locale="fr",
                ),
            )


def test_coexistence_outbound_echo_guard_expires_after_short_window_not_seven_days(
    world: Any, settings: Any, monkeypatch: Any
) -> None:
    from apps.media import outbound

    org, ws, _, tokens = world
    policy = ResourcePolicy.objects.create(workspace=ws, visibility="organisation")
    Workspace.objects.filter(pk=ws.id).update(default_policy=policy)
    channel = Channel.objects.create(
        workspace=ws,
        kind="text",
        name="coex",
        position=1,
        lifecycle="active",
        policy_mode="explicit",
        explicit_policy=policy,
        matrix_room_id="!w9coex:acme.kodera.io",
        room_state="ready",
    )
    monkeypatch.setattr(
        outbound,
        "target",
        lambda url, *, https_only=True: outbound.Target(
            url=url, scheme="https", host="hooks.example.org", port=443, path="/coex"
        ),
    )

    seal_key = b"\x55" * 32
    settings.KODERA_COEXISTENCE_SEAL_KEY = seal_key
    secret = "s" * 40
    bridge = coexistence.create_bridge(
        verified=tokens[1],
        organisation_id=org.id,
        channel_id=channel.id,
        source="slack",
        external_workspace_id="T_W9",
        external_channel_id="C_W9",
        outbound_endpoint="https://hooks.example.org/coex",
        signing_secret=secret,
    )

    now = timezone.now()
    echo_hash = coexistence.content_echo_sha256(bridge.id, "ok")
    guard = CoexistenceReplayGuard.objects.create(
        bridge=bridge,
        external_event_id="out:evt-1",
        event_sha256=echo_hash,
        direction="outbound",
        state="delivered",
        expires_at=now + timedelta(days=7),
    )

    def _inbound_payload(ev_id: str, at: datetime) -> tuple[bytes, dict[str, str], int]:
        ts = int(at.timestamp())
        raw = (
            '{"event_id":"'
            + ev_id
            + '","team_id":"T_W9","event":{"type":"message","channel":"C_W9","user":"U1","text":"ok"}}'
        ).encode("utf-8")
        sig = sign_v1(secret, ts, raw)
        return (
            raw,
            {
                "X-Kodera-Coexistence-Timestamp": str(ts),
                "X-Kodera-Coexistence-Signature": sig,
            },
            ts,
        )

    # Within 60s -> echo refused (409).
    raw_1, hdrs_1, ts_1 = _inbound_payload("EvImmediateEcho", now)
    with pytest.raises(ExtensionRefusedError, match="coexistence_echo_loop_refused"):
        coexistence.receive_webhook(
            bridge_id=bridge.id, raw_body=raw_1, headers=hdrs_1, now_ts=ts_1
        )

    # Delayed retry delivery after 3 minutes updates `updated_at` and re-arms the 60s anti-echo window!
    delayed_at = now + timedelta(minutes=3)
    with time_machine.travel(delayed_at, tick=False):
        guard.state = "delivered"
        guard.save(update_fields=["state", "updated_at"])
        raw_retry_echo, hdrs_retry_echo, ts_retry_echo = _inbound_payload(
            "EvDelayedRetryEcho", delayed_at + timedelta(seconds=15)
        )
    with time_machine.travel(delayed_at + timedelta(seconds=15), tick=False):
        with pytest.raises(ExtensionRefusedError, match="coexistence_echo_loop_refused"):
            coexistence.receive_webhook(
                bridge_id=bridge.id,
                raw_body=raw_retry_echo,
                headers=hdrs_retry_echo,
                now_ts=ts_retry_echo,
            )

    # After 2 more minutes past the latest `updated_at` -> identical external text "ok" is accepted!
    later = delayed_at + timedelta(minutes=2)
    with time_machine.travel(later, tick=False):
        raw_2, hdrs_2, ts_2 = _inbound_payload("EvGenuineReply", later)
        accepted = coexistence.receive_webhook(
            bridge_id=bridge.id, raw_body=raw_2, headers=hdrs_2, now_ts=ts_2
        )
    assert accepted["accepted"] is True
    assert CoexistenceReplayGuard.objects.get(pk=guard.pk).expires_at == now + timedelta(days=7)


def test_engine_intents_pull_returns_empty_if_credential_revoked_before_lock() -> None:
    models = anchor_models()
    org, _, _ = anchor(models, slug="w9-engine-org")
    user = models.User.objects.create(email="m1@w9.test")
    models.Identity.objects.create(
        user=user,
        organisation=org,
        issuer=org.issuer,
        realm=org.realm,
        subject="sub-w9-1",
        email=user.email,
    )
    models.Membership.objects.create(
        user=user,
        organisation=org,
        role="org_member",
        state="active",
        accepted_at=timezone.now(),
    )
    with transaction.atomic():
        engine_services.emit_member_set(organisation_id=org.id, reason="test")
    cred_id, raw_token = engine_services.issue_credential(organisation_id=org.id)
    authenticated = engine_services.authenticate(raw_token)
    assert authenticated is not None

    # Simulate concurrent revocation after authenticate() and before pull()'s row lock.
    engine_services.revoke_credential(credential_id=cred_id)
    pulled = engine_services.pull(authenticated, kinds=None, limit=5)
    assert pulled.commands == []
    assert (
        EngineCommand.objects.filter(
            credential_id=cred_id, state__in=("pending", "dispatched")
        ).count()
        == 0
    )


def test_scrub_c1_text_redacts_bare_key_value_passwords_and_api_keys() -> None:
    raw = (
        "Config failed: password=MySuperSecretPass123! and x_api_key: secret_key_value_98765 "
        'plus {"password":"jsonVal\'WithQuote99","api_key":"jsonApiKey8888"} '
        "plus https://app.example/cb?password=queryPass99&ok=1"
    )
    scrubbed = scrub_c1_text(raw)
    assert "MySuperSecretPass123!" not in scrubbed
    assert "secret_key_value_98765" not in scrubbed
    assert "jsonVal" not in scrubbed
    assert "WithQuote99" not in scrubbed
    assert "jsonApiKey8888" not in scrubbed
    assert "queryPass99" not in scrubbed
    assert "&ok=1" in scrubbed

    overlong_secret = "LongOpaqueSecretValue_" + ("Z" * 1500)
    overlong_scrubbed = scrub_c1_text(f'{{"client_secret": "{overlong_secret}"}}')
    assert "LongOpaqueSecretValue_" not in overlong_scrubbed
    assert "ZZZZZZZZ" not in overlong_scrubbed

    prefix = "A" * 3950
    truncated_secret = "TruncatedSecretAtBoundary_" + ("Q" * 300)
    truncated_scrubbed = scrub_c1_text(f'{prefix} "password": "{truncated_secret}"')
    assert "TruncatedSecretAtBoundary_" not in truncated_scrubbed
    assert "QQQQQQQQ" not in truncated_scrubbed

    # Truncation at MAX_SCRUB_LENGTH=4000 splitting an escape sequence (ending on a dangling '\').
    dangling_prefix = "B" * (4000 - len(' "password": "SplitEscapeSecret_99\\'))
    dangling_input = f'{dangling_prefix} "password": "SplitEscapeSecret_99\\"more'
    assert dangling_input[:4000].endswith("\\")
    dangling_scrubbed = scrub_c1_text(dangling_input)
    assert "SplitEscapeSecret_99" not in dangling_scrubbed


def test_scrub_c1_text_redacts_pem_blocks_linearly_on_unmatched_headers() -> None:
    import time

    from core.staff_api import scrubber

    assert not hasattr(scrubber, "PEM_PRIVATE_KEY_BLOCK_RE")

    begin_rsa = "-----BEGIN " + "RSA PRIVATE KEY-----"
    end_rsa = "-----END " + "RSA PRIVATE KEY-----"
    begin_key = "-----BEGIN " + "PRIVATE KEY-----"
    matched = scrub_c1_text(f"prefix {begin_rsa}\nMIIEowIBAAK\n{end_rsa} suffix")
    assert matched == "prefix [REDACTED_PRIVATE_KEY] suffix"

    unmatched = (f"{begin_key}x" * 140) + ("x" * 80)
    assert len(unmatched) == 4000
    started = time.perf_counter()
    scrubbed = scrub_c1_text(unmatched)
    elapsed = time.perf_counter() - started
    assert "BEGIN PRIVATE KEY" not in scrubbed
    assert "[REDACTED_PRIVATE_KEY]" in scrubbed
    assert elapsed < 0.05

    large_unmatched = f"{begin_key}x" * 1000
    large_started = time.perf_counter()
    assert scrubber._scrub_pem_private_key_blocks(large_unmatched) == large_unmatched
    assert (time.perf_counter() - large_started) < 0.05


def test_reserve_public_booking_slot_rejects_invalid_guest_before_locking_host(
    world: Any,
) -> None:
    org, ws, members, _ = world
    host = members[0]
    page = BookingPage.objects.create(
        organisation_id=org.id,
        workspace_id=ws.id,
        host_membership_id=host.id,
        slug="w9-host-slot",
        title="Consultation",
        duration_minutes=30,
        buffer_minutes=0,
        timezone="Europe/Paris",
        availability_windows=[{"weekday": 1, "start": "09:00", "end": "17:00"}],
        active=True,
    )
    with patch.object(calendar_services, "lock_erasure_cutoff_fences") as fence_spy:
        with pytest.raises(CalendarRefusalError) as exc_info:
            calendar_services.reserve_public_booking_slot(
                booking_slug=page.slug,
                body={
                    "guestName": "Alice",
                    "guestEmail": "not-an-email",
                    "startsAt": (datetime.now(tz=UTC) + timedelta(days=1)).isoformat(),
                },
            )
        assert exc_info.value.status == 422
        assert fence_spy.call_count == 0
