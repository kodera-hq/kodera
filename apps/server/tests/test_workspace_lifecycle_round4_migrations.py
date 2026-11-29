"""The replay and operator progress migrations restore their exact predecessor functions."""

import pytest
from django.db import connection
from django.db.migrations.executor import MigrationExecutor
from test_privacy_api import (
    frozen_clock as frozen_clock,
    http_signer as http_signer,
    world as world,
)

pytestmark = pytest.mark.django_db(transaction=True)


def definition(signature):
    with connection.cursor() as cursor:
        cursor.execute("SELECT pg_get_functiondef(%s::regprocedure)", [signature])
        return cursor.fetchone()[0]


def test_workspace_scope_migrations_roundtrip_cleanly():
    executor = MigrationExecutor(connection)
    leaves = executor.loader.graph.leaf_nodes()
    current_guard = definition("public.idempotency_privacy_cutoff_guard()")
    current_complete = definition("public.privacy_complete_erasure(uuid)")
    current_purge = definition("public.core_erasure_completeness_hook()")
    try:
        executor.migrate(
            [
                ("orgs", "0039_matrix_erasure_recovery_bindings"),
                ("idempotency", "0002_privacy_cutoff_guard"),
            ]
        )
        from importlib import import_module

        previous = import_module(
            "apps.orgs.migrations.0034_erasure_completeness_and_invitation_outbox"
        ).FORWARD
        original = previous[
            previous.index("CREATE OR REPLACE FUNCTION privacy_complete_erasure(") :
        ]
        original = original[: original.index("END $$;") + len("END $$;")]
        restored = definition("public.privacy_complete_erasure(uuid)")
        with connection.cursor() as cursor:
            cursor.execute(original)
        assert definition("public.privacy_complete_erasure(uuid)") == restored
        assert "idempotency_target_orgs" not in restored
        assert "idempotency_target_orgs" not in definition(
            "public.idempotency_privacy_cutoff_guard()"
        )
        assert "WHERE r.issuer = (SELECT o.issuer" in definition(
            "public.core_erasure_completeness_hook()"
        )
    finally:
        MigrationExecutor(connection).migrate(leaves)
    assert definition("public.privacy_complete_erasure(uuid)") == current_complete
    assert definition("public.idempotency_privacy_cutoff_guard()") == current_guard
    assert definition("public.core_erasure_completeness_hook()") == current_purge
    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT column_name FROM information_schema.columns WHERE table_schema='public' AND table_name='idempotency_record'"
        )
        assert {row[0] for row in cursor.fetchall()} == {
            "id",
            "issuer",
            "subject",
            "method",
            "path",
            "key_sha256",
            "body_sha256",
            "status",
            "content_type",
            "body",
            "location",
            "etag",
            "job_id",
            "created_at",
        }


@pytest.mark.parametrize("deletion_id", ["", "acknowledged-job"])
def test_pending_legacy_matrix_qualifications_require_workspace_revalidation(world, deletion_id):
    from test_workspace_lifecycle_and_finops_guard import matrix_scope

    from apps.orgs.lifecycle_models import MatrixErasureRoom

    org, channel, scope = matrix_scope(world)
    binding = MatrixErasureRoom.objects.create(
        erasure_id=scope.request_id,
        channel_id=channel.id,
        server_name="example.test",
        room_id="!legacy:example.test",
        local_only_verified=True,
        deletion_id=deletion_id,
    )
    executor = MigrationExecutor(connection)
    leaves = executor.loader.graph.leaf_nodes()
    try:
        executor.migrate([("orgs", "0040_workspace_replay_purge_scope")])
        MigrationExecutor(connection).migrate(leaves)
        binding.refresh_from_db()
        assert not binding.local_only_verified
        assert binding.deletion_id == deletion_id
        assert binding.room_id == "!legacy:example.test"
        assert binding.absent_at is None
    finally:
        MigrationExecutor(connection).migrate(leaves)


@pytest.mark.parametrize("organisation_policy", [None, "foreign"])
def test_legacy_acknowledged_existing_room_requires_fresh_ownership(world, organisation_policy):
    from unittest.mock import Mock

    from test_workspace_lifecycle_and_finops_guard import matrix_scope

    from apps.orgs.lifecycle_models import MatrixErasureRoom
    from apps.orgs.matrix_erasure import MatrixErasureHoldError, MatrixWorkspaceErasureAdapter

    org, channel, scope = matrix_scope(world)
    row = MatrixErasureRoom.objects.create(
        erasure_id=scope.request_id,
        channel_id=channel.id,
        server_name="example.test",
        room_id="!legacy:example.test",
        deletion_id="old-ack",
        local_only_verified=True,
    )
    executor = MigrationExecutor(connection)
    leaves = executor.loader.graph.leaf_nodes()
    try:
        executor.migrate([("orgs", "0040_workspace_replay_purge_scope")])
        MigrationExecutor(connection).migrate(leaves)
        row.refresh_from_db()
        assert not row.local_only_verified and row.deletion_id == "old-ack"
        remote = Mock(server_name="example.test")
        remote.resolve_for_erasure.return_value = row.room_id
        agent = "@agent:example.test"
        policy = {"channel_id": str(channel.id)}
        if organisation_policy:
            policy["organisation_id"] = organisation_policy

        def request(method, path, *args, **kwargs):
            assert method == "GET", "legacy acknowledgements cannot authorize DELETE"
            if path.endswith("/whoami"):
                return 200, {"user_id": agent}
            if path.endswith("/state"):
                return 200, {
                    "state": [
                        {
                            "type": "m.room.create",
                            "sender": agent,
                            "content": {"m.federate": False},
                        },
                        {"type": "io.kodera.room.policy", "sender": agent, "content": policy},
                    ]
                }
            return 200, {"results": []}

        remote.erasure_request.side_effect = request
        with pytest.raises(MatrixErasureHoldError, match="ownership unverifiable"):
            MatrixWorkspaceErasureAdapter(remote, org.issuer).erase_and_verify(scope)
        row.refresh_from_db()
        assert row.deletion_id == "old-ack" and row.absent_at is None
        assert row.unverifiable_reason == "unowned_or_cross_workspace_room"
    finally:
        MigrationExecutor(connection).migrate(leaves)


def test_upgrade_expires_exact_pre_binding_invite_preview_body():
    import json

    from test_workspace_lifecycle_round4 import post, workspace

    from core.idempotency.models import IdempotencyRecord

    org, _, _, _ = workspace("r6-legacy-preview")
    executor = MigrationExecutor(connection)
    leaves = executor.loader.graph.leaf_nodes()
    try:
        executor.migrate(
            [
                ("orgs", "0039_matrix_erasure_recovery_bindings"),
                ("idempotency", "0002_privacy_cutoff_guard"),
            ]
        )
        path = "/api/v1/workspace-invites/preview"
        legacy = json.dumps(
            {
                "organisationName": "Erased workspace name",
                "role": "org_member",
                "expiresAt": "2026-11-29T00:00:00Z",
            }
        ).encode()
        current = json.dumps(
            {"organisationId": str(org.id), "organisationName": "Current"}
        ).encode()
        assert post(org, path, "legacy-preview-0001", body=legacy).status_code == 201
        assert post(org, path, "current-preview-001", body=current).status_code == 201
        survivor = IdempotencyRecord.objects.get(body=current).pk
        MigrationExecutor(connection).migrate(leaves)
        assert not IdempotencyRecord.objects.filter(body=legacy).exists()
        assert IdempotencyRecord.objects.filter(pk=survivor, body=current).exists()
    finally:
        MigrationExecutor(connection).migrate(leaves)
