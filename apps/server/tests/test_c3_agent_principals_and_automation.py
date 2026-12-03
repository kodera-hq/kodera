"""PostgreSQL acceptance for scoped principals and declarative community rules."""

import hashlib
from datetime import timedelta
from unittest.mock import patch
from uuid import UUID, uuid4

import pytest
from customer_http_fixtures import http_signer as http_signer
from django.db import IntegrityError, connection, transaction
from django.db.migrations.executor import MigrationExecutor
from django.utils import timezone
from test_h4_1_marketplace_and_widgets import _create_channel, world as world  # noqa: F401
from workspace_safety.test_moderation import world as moderation_world  # noqa: F401

from apps.audit.models import AuditEvent
from apps.e2ee.models import Room
from apps.extensions import (
    agent_principals as agents,
    community_automation as automation,
    retention,
    services,
)
from apps.extensions.models import AgentPrincipal, CommunityAutomationRule
from apps.extensions.wire import ExtensionRefusedError
from apps.workspaces.models import WorkspaceRole
from core.db.api_writer_role import grant_statements

pytestmark = pytest.mark.django_db(transaction=True)


@pytest.fixture
def context(world):
    org, workspace, members, tokens = world
    channel = _create_channel(workspace, name="public")
    return org, workspace, members, tokens, channel


def create(context, **changes):
    org, _, _, tokens, channel = context
    return agents.create_principal(
        verified=tokens[0],
        organisation_id=org.id,
        **{
            "slug": "helper-agent",
            "display_name": "Helper",
            "allowed_scopes": ["messages:write"],
            "allowed_channel_ids": [str(channel.id)],
            **changes,
        },
    )


def rule(context, kind="moderation", **changes):
    org, _, _, tokens, _ = context
    return automation.create_rule(
        verified=tokens[0],
        organisation_id=org.id,
        **{"name": "Community rule", "kind": kind, "config": configs(context)[kind], **changes},
    )


def configs(context):
    return {
        "onboarding": {
            "welcomeTemplate": "Welcome",
            "checklistItems": ["Introduce yourself"],
            "assignableRoleIds": [],
        },
        "moderation": {
            "blockedDomains": ["Spam.Example"],
            "blockedTerms": ["literal spam"],
            "maxLinksPerMessage": 2,
            "maxMentionsPerMessage": 2,
            "action": "quarantine",
        },
        "scheduled_digest": {
            "cadence": "weekly",
            "hourUtc": 9,
            "headline": "Weekly news",
            "includeChannelIds": [str(context[4].id)],
        },
        "slash_command": {
            "command": "/welcome",
            "description": "Welcome",
            "responseTemplate": "Read our guide",
            "ephemeral": True,
        },
    }


def refusal(status, fn, **kwargs):
    with pytest.raises(ExtensionRefusedError) as error:
        fn(**kwargs)
    assert error.value.status == status
    return error.value.reason


def test_agent_token_one_time_rotation_revoke_and_attributed_receipt(context):
    org, _, members, tokens, channel = context
    created = create(context, allowed_scopes=["messages:write", "threads:write", "messages:write"])
    secret = created.pop("accessToken")
    row = AgentPrincipal.objects.get(id=created["id"])
    assert row.sponsor_membership_id == members[0].id
    assert row.token_sha256 == hashlib.sha256(secret.encode()).hexdigest()
    assert row.allowed_scopes == ["messages:write", "threads:write"]
    assert (
        "accessToken"
        not in agents.list_principals(verified=tokens[0], organisation_id=org.id)["principals"][0]
    )
    with patch.object(agents.hmac, "compare_digest", wraps=agents.hmac.compare_digest) as compare:
        receipt = agents.dispatch_agent_message(
            raw_token=secret,
            channel_id=channel.id,
            body=" @room @ROOM @Everyone @hErE ",
            thread_root_event_id="$root",
        )
        compare.assert_called_once_with(row.token_sha256, row.token_sha256)
    assert receipt["sanitizedBody"] == "@\u200broom @\u200bROOM @\u200bEveryone @\u200bhErE"
    refusal(
        422,
        agents.dispatch_agent_message,
        raw_token=secret,
        channel_id=channel.id,
        body="bidi \u202e override",
    )
    audit = AuditEvent.objects.get(action="extension.agent_principal_acted")
    assert audit.metadata == {
        "principal_id": str(row.id),
        "sponsor_membership_id": str(members[0].id),
        "channel_id": str(channel.id),
        "scope": "threads:write",
    }
    rotated = agents.rotate_principal_token(
        verified=tokens[0], organisation_id=org.id, principal_id=row.id
    )
    refusal(
        401, agents.dispatch_agent_message, raw_token=secret, channel_id=channel.id, body="Hello"
    )
    agents.dispatch_agent_message(
        raw_token=rotated["accessToken"], channel_id=channel.id, body="Hello"
    )
    agents.revoke_principal(verified=tokens[0], organisation_id=org.id, principal_id=row.id)
    refusal(
        401,
        agents.dispatch_agent_message,
        raw_token=rotated["accessToken"],
        channel_id=channel.id,
        body="Hello",
    )


@pytest.mark.parametrize(
    "change",
    [
        {"slug": "A"},
        {"display_name": ""},
        {"description": "x" * 281},
        {"allowed_scopes": []},
        {"allowed_scopes": ["billing:write"]},
        {"allowed_channel_ids": []},
        {"allowed_channel_ids": [str(uuid4())]},
        {"rate_limit_per_minute": 601},
        {"rate_limit_per_minute": True},
    ],
)
def test_agent_validation(context, change):
    refusal(422, create, context=context, **change)
    assert not AgentPrincipal.objects.exists()


@pytest.mark.parametrize("e2ee", [False, True])
def test_confidential_channel_refused_at_creation_and_after_creation(context, e2ee):
    org, _, _, _, channel = context
    created = create(context)
    if e2ee:
        Room.objects.create(
            organisation_id=org.id, channel=channel, algorithm="io.kodera.mls.v1", epoch=0
        )
    else:
        # Simulate a legacy confidentiality transition; current storage makes this flag immutable.
        with connection.cursor() as cursor:
            cursor.execute(
                "ALTER TABLE workspaces_channel DISABLE TRIGGER channel_confidential_immutable"
            )
            try:
                cursor.execute(
                    "UPDATE workspaces_channel SET is_confidential=true WHERE id=%s", [channel.id]
                )
            finally:
                cursor.execute(
                    "ALTER TABLE workspaces_channel ENABLE TRIGGER channel_confidential_immutable"
                )
    refusal(422, create, context=context, slug="second-agent")
    refusal(
        403,
        agents.dispatch_agent_message,
        raw_token=created["accessToken"],
        channel_id=channel.id,
        body="Hello",
    )
    assert not AuditEvent.objects.filter(action="extension.agent_principal_acted").exists()


@pytest.mark.parametrize("field,value", [("role", "org_member"), ("state", "suspended")])
def test_sponsor_departure_or_demotion_blocks_agent(context, field, value):
    org, _, members, tokens, channel = context
    created = agents.create_principal(
        verified=tokens[1],
        organisation_id=org.id,
        slug="admin-helper",
        display_name="Helper",
        allowed_scopes=["messages:write"],
        allowed_channel_ids=[str(channel.id)],
    )
    sponsor = members[1]
    setattr(sponsor, field, value)
    sponsor.save(update_fields=[field])
    refusal(
        403,
        agents.dispatch_agent_message,
        raw_token=created["accessToken"],
        channel_id=context[4].id,
        body="Hello",
    )


def test_agent_rate_limit_scope_channel_and_invalid_auth(context):
    created = create(context, rate_limit_per_minute=1)
    dispatch = {"raw_token": created["accessToken"], "channel_id": context[4].id, "body": "Hello"}
    for token in ["", "kda_wrong", "kda_" + "0" * 48]:
        refusal(401, agents.dispatch_agent_message, **{**dispatch, "raw_token": token})
    refusal(403, agents.dispatch_agent_message, **{**dispatch, "channel_id": uuid4()})
    refusal(403, agents.dispatch_agent_message, **dispatch, thread_root_event_id="$root")
    refusal(422, agents.dispatch_agent_message, **{**dispatch, "body": " "})
    agents.dispatch_agent_message(**dispatch)
    refusal(429, agents.dispatch_agent_message, **dispatch)
    AgentPrincipal.objects.filter(id=created["id"]).update(
        window_started_at=timezone.now() - timedelta(minutes=2)
    )
    agents.dispatch_agent_message(**dispatch)


@pytest.mark.parametrize("kind", ["onboarding", "moderation", "scheduled_digest", "slash_command"])
def test_declarative_crud_validation_and_no_mutation(context, kind, settings):
    settings.KODERA_BILLING_ENABLED = False
    created = rule(context, kind)
    org, _, _, tokens, channel = context
    before = list(CommunityAutomationRule.objects.values())
    event = {
        "onboarding": "member_joined",
        "moderation": "message_posted",
        "scheduled_digest": "message_posted",
        "slash_command": "slash_command",
    }[kind]
    count = AuditEvent.objects.count()
    first = automation.evaluate_rules(
        verified=tokens[0],
        organisation_id=org.id,
        event_type=event,
        channel_id=channel.id,
        message_body="literal spam https://sub.spam.example/x",
        slash_command="/welcome",
    )
    assert first == automation.evaluate_rules(
        verified=tokens[0],
        organisation_id=org.id,
        event_type=event,
        channel_id=channel.id,
        message_body="literal spam https://sub.spam.example/x",
        slash_command="/welcome",
    )
    assert list(CommunityAutomationRule.objects.values()) == before
    assert AuditEvent.objects.count() == count
    assert bool(first["matchedRules"]) is (kind != "scheduled_digest")
    if kind == "moderation":
        assert first["decision"] == "quarantine"
    args = {"verified": tokens[0], "organisation_id": org.id, "rule_id": UUID(created["id"])}
    automation.update_rule(**args, enabled=False, name="Changed")
    automation.revoke_rule(**args)
    refusal(404, automation.update_rule, **args, enabled=True)
    refusal(
        422, rule, context=context, kind=kind, config={**configs(context)[kind], "regex": "(a+)+$"}
    )


@pytest.mark.parametrize(
    "kind,field,value",
    [
        ("onboarding", "welcomeTemplate", ""),
        ("onboarding", "checklistItems", ["x"] * 9),
        ("moderation", "maxLinksPerMessage", True),
        ("moderation", "blockedTerms", ["x"]),
        ("moderation", "blockedDomains", ["https://example.org"]),
        ("moderation", "action", "execute"),
        ("scheduled_digest", "hourUtc", 24),
        ("slash_command", "command", "/A"),
        ("slash_command", "ephemeral", "true"),
    ],
)
def test_closed_config_validation(context, kind, field, value):
    refusal(422, rule, context=context, kind=kind, config={**configs(context)[kind], field: value})


def test_roles_and_scoped_rules_cannot_escalate(context):
    org, workspace, _, tokens, channel = context
    role_row = WorkspaceRole.objects.create(
        workspace=workspace,
        organisation_id=org.id,
        name="Delegated",
        slug="delegated",
        permissions=["manage_roles"],
    )
    config = {**configs(context)["onboarding"], "assignableRoleIds": [str(role_row.id)]}
    refusal(422, rule, context=context, kind="onboarding", config=config)
    role_row.permissions = ["message.post"]
    role_row.save(update_fields=["permissions"])
    rule(context, "onboarding", config=config, channel_id=channel.id)
    result = automation.evaluate_rules(
        verified=tokens[0], organisation_id=org.id, event_type="member_joined"
    )
    assert result["matchedRules"] == []
    Room.objects.create(
        organisation_id=org.id, channel=channel, algorithm="io.kodera.mls.v1", epoch=0
    )
    refusal(
        422,
        automation.evaluate_rules,
        verified=tokens[0],
        organisation_id=org.id,
        event_type="member_joined",
        channel_id=channel.id,
    )
    refusal(422, rule, context=context, kind="scheduled_digest")


def test_hosted_starter_gate_and_community_cap(context, settings):
    settings.KODERA_BILLING_ENABLED = True
    for _ in range(3):
        rule(context)
    refusal(402, rule, context=context)
    settings.KODERA_BILLING_ENABLED = False
    for _ in range(22):
        rule(context)
    refusal(422, rule, context=context)
    summary = automation.list_rules(verified=context[3][0], organisation_id=context[0].id)[
        "entitlement"
    ]
    assert summary == {
        "hostedBillingEnabled": False,
        "starterLimit": 3,
        "maxRules": 25,
        "activeCount": 25,
        "unlimitedUnlocked": True,
    }


def test_non_admin_and_command_uniqueness(context):
    org, _, _, tokens, _ = context
    refusal(403, agents.list_principals, verified=tokens[2], organisation_id=org.id)
    refusal(403, automation.list_rules, verified=tokens[2], organisation_id=org.id)
    rule(context, "slash_command")
    refusal(409, rule, context=context, kind="slash_command")


def test_writer_role_grants_and_scope_guard(context):
    from test_intake_writer_role import acting_as

    role = "automation_writer_" + uuid4().hex[:12]
    with connection.cursor() as cursor:
        cursor.execute(f'CREATE ROLE "{role}" NOLOGIN NOINHERIT')
        for statement in grant_statements(role):
            cursor.execute(statement)
    try:
        with acting_as(role):
            created = create(context)
            rule(context)
            agents.dispatch_agent_message(
                raw_token=created["accessToken"], channel_id=context[4].id, body="Hello"
            )
        with pytest.raises(IntegrityError, match="immutable"), transaction.atomic():
            AgentPrincipal.objects.filter(id=created["id"]).update(
                sponsor_membership_id=context[2][1].id
            )
        with pytest.raises(IntegrityError, match="retained"), transaction.atomic():
            AgentPrincipal.objects.get(id=created["id"]).delete()
        with pytest.raises(IntegrityError, match="scope"), transaction.atomic():
            CommunityAutomationRule.objects.update(organisation_id=uuid4())
    finally:
        with connection.cursor() as cursor:
            cursor.execute("RESET ROLE")
            cursor.execute(f'DROP OWNED BY "{role}"')
            cursor.execute(f'DROP ROLE "{role}"')


def test_cutoff_and_full_erasure(context, settings):
    from test_core_erasure import begin
    from test_extension_retention_worker import now

    settings.KODERA_BILLING_ENABLED = False
    org = context[0]
    created = create(context)
    rule(context)
    assert not retention.metadata_absent(organisation_id=org.id)
    erasure = begin(org, not_before=now())
    services.record_workspace_cutoff(organisation_id=org.id, cutoff_at=erasure.cutoff_at)
    assert not AgentPrincipal.objects.filter(revoked_at__isnull=True).exists()
    assert not CommunityAutomationRule.objects.filter(revoked_at__isnull=True).exists()
    refusal(
        410,
        agents.dispatch_agent_message,
        raw_token=created["accessToken"],
        channel_id=context[4].id,
        body="Hello",
    )
    for domain in erasure.inventory["required_domains"]:
        with connection.cursor() as cursor:
            cursor.execute(
                "SELECT public.privacy_record_absence(%s,%s,%s,%s,%s,%s)",
                [erasure.id, domain, erasure.cutoff_at, "c" * 64, "ABS-" + domain[:12], now()],
            )
    result = retention.worker_step(
        erasure_id=erasure.id,
        organisation_id=org.id,
        cutoff_at=erasure.cutoff_at,
        inventory_sha256=erasure.inventory_sha256,
    )
    assert result["metadata_complete"] and result["payloads_complete"]
    assert retention.metadata_absent(organisation_id=org.id)
    assert retention.local_payloads_absent(organisation_id=org.id)


def test_migration_round_trip_refuses_retained_rows(context):
    create(context)
    executor = MigrationExecutor(connection)
    latest = executor.loader.graph.leaf_nodes()
    try:
        with pytest.raises(IntegrityError, match="before rollback"):
            executor.migrate([("extensions", "0017_matrix_coexistence_bridge")])
        with connection.cursor() as cursor:
            for table in ("extensions_agentprincipal", "extensions_communityautomationrule"):
                cursor.execute(f"TRUNCATE {table} CASCADE")
        MigrationExecutor(connection).migrate([("extensions", "0017_matrix_coexistence_bridge")])
        MigrationExecutor(connection).migrate(
            [("extensions", "0018_agent_principals_and_community_automation")]
        )
    finally:
        MigrationExecutor(connection).migrate(latest)
    create(context)


def test_concurrent_dispatch_cannot_overspend_window(context):
    from concurrent.futures import ThreadPoolExecutor

    from django.db import close_old_connections

    created = create(context, rate_limit_per_minute=1)

    def send():
        close_old_connections()
        try:
            agents.dispatch_agent_message(
                raw_token=created["accessToken"], channel_id=context[4].id, body="Hello"
            )
            return 201
        except ExtensionRefusedError as error:
            return error.status
        finally:
            connection.close()

    with ThreadPoolExecutor(max_workers=2) as pool:
        statuses = list(pool.map(lambda _: send(), range(2)))
    assert sorted(statuses) == [201, 429]
    assert AuditEvent.objects.filter(action="extension.agent_principal_acted").count() == 1
    assert AgentPrincipal.objects.get(id=created["id"]).window_request_count == 1


def test_active_marketplace_entitlement_unlocks_hosted_rules(context, settings):
    from test_h4_1_marketplace_and_widgets import _sample_manifest

    from apps.extensions import marketplace

    settings.KODERA_BILLING_ENABLED = True
    org, _, _, tokens, _ = context
    listing = marketplace.publish_marketplace_listing(
        verified=tokens[0],
        organisation_id=org.id,
        slug="kodera-community-automation",
        title="Community Automation",
        summary="Declarative community rules",
        manifest=_sample_manifest("kodera-community-automation"),
        pricing_mode="free",
    )
    marketplace.checkout_marketplace_listing(
        verified=tokens[0],
        organisation_id=org.id,
        listing_id=UUID(listing["id"]),
        idempotency_key="automation-entitlement",
    )
    for _ in range(4):
        rule(context)
    assert automation.list_rules(verified=tokens[0], organisation_id=org.id)["entitlement"][
        "unlimitedUnlocked"
    ]


def test_admin_http_one_time_secrets_and_zero_mutation_simulator(context, settings, http_signer):
    import json
    import time

    from customer_http_fixtures import configure, token, trust_entry
    from django.test import Client

    from core.idempotency.models import IdempotencyRecord

    settings.KODERA_BILLING_ENABLED = False
    org, _, _, tokens, channel = context
    now = int(time.time())
    configure(settings, [trust_entry(http_signer, org.issuer, expires_at=now + 600)])
    bearer = token(
        http_signer,
        org.issuer,
        subject=tokens[0].subject,
        email_verified=True,
        iat=now,
        nbf=now,
        exp=now + 300,
    )
    headers = {"HTTP_AUTHORIZATION": "Bearer " + bearer, "content_type": "application/json"}
    client = Client()
    root = f"/api/v1/organisations/{org.id}/workspace/"
    created = client.post(
        root + "agent-principals",
        data=json.dumps(
            {
                "slug": "http-helper",
                "displayName": "Helper",
                "allowedScopes": ["messages:write"],
                "allowedChannelIds": [str(channel.id)],
            }
        ),
        **headers,
    )
    assert created.status_code == 201, created.content
    assert created["Cache-Control"] == "no-store"
    assert not IdempotencyRecord.objects.exists()
    row = created.json()
    listed = client.get(root + "agent-principals", HTTP_AUTHORIZATION="Bearer " + bearer)
    assert listed.status_code == 200 and "accessToken" not in listed.json()["principals"][0]
    rotated = client.post(root + f"agent-principals/{row['id']}/rotate", **headers)
    assert rotated.status_code == 200
    assert not IdempotencyRecord.objects.exists()
    for secret, expected in [(row["accessToken"], 401), (rotated.json()["accessToken"], 201)]:
        sent = client.post(
            "/api/v1/agent-principals/messages",
            data=json.dumps({"channelId": str(channel.id), "body": "@room hello"}),
            content_type="application/json",
            HTTP_AUTHORIZATION="Bearer " + secret,
        )
        assert sent.status_code == expected, sent.content
    added = client.post(
        root + "automation/rules",
        data=json.dumps(
            {"name": "Welcome", "kind": "onboarding", "config": configs(context)["onboarding"]}
        ),
        HTTP_IDEMPOTENCY_KEY=str(uuid4()),
        **headers,
    )
    assert added.status_code == 201, added.content
    count = IdempotencyRecord.objects.count()
    audit_count = AuditEvent.objects.count()
    evaluated = client.post(
        root + "automation/evaluate", data=json.dumps({"eventType": "member_joined"}), **headers
    )
    assert evaluated.status_code == 200 and evaluated.json()["onboardingPreview"]
    assert IdempotencyRecord.objects.count() == count
    assert AuditEvent.objects.count() == audit_count
    assert (
        client.patch(
            root + "automation/rules/" + added.json()["id"],
            data=json.dumps({"enabled": False}),
            **headers,
        ).status_code
        == 428
    )
    assert (
        client.patch(
            root + "automation/rules/" + added.json()["id"],
            data=json.dumps({"enabled": False}),
            HTTP_IF_MATCH='"stale"',
            **headers,
        ).status_code
        == 412
    )
    updated = client.patch(
        root + "automation/rules/" + added.json()["id"],
        data=json.dumps({"enabled": False, "channelId": None}),
        HTTP_IF_MATCH=added.headers["ETag"],
        **headers,
    )
    assert updated.status_code == 200 and updated.json()["enabled"] is False
    assert updated.headers["ETag"] != added.headers["ETag"]
    assert (
        client.delete(root + "automation/rules/" + added.json()["id"], **headers).status_code == 204
    )
    assert client.delete(root + "agent-principals/" + row["id"], **headers).status_code == 204


def test_literal_moderation_and_utf8_configuration_bound(context):
    config = {**configs(context)["moderation"], "blockedTerms": ["(a+)+$"], "action": "reject"}
    rule(context, config=config)
    common = {
        "verified": context[3][0],
        "organisation_id": context[0].id,
        "event_type": "message_posted",
    }
    assert automation.evaluate_rules(**common, message_body="a" * 3999 + "!")["decision"] == "allow"
    assert (
        automation.evaluate_rules(**common, message_body="literal (a+)+$")["decision"] == "reject"
    )
    refusal(
        422,
        rule,
        context=context,
        kind="onboarding",
        config={
            "welcomeTemplate": "🌿" * 1000,
            "checklistItems": ["🌿" * 140] * 8,
            "assignableRoleIds": [],
        },
    )
