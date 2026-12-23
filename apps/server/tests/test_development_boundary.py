"""Read the effective development configuration, not comments promising isolation."""

import copy
import importlib
import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

import pytest
import yaml

from dev.image_context import image_files, image_tree

ROOT = Path(__file__).resolve().parents[1]


def resolved_compose():
    docker = shutil.which("docker")
    if docker is None:
        raise RuntimeError("Docker Compose CLI is required for boundary acceptance")
    # Compose config is read-only and does not contact the Docker daemon.
    result = subprocess.run(  # noqa: S603
        [
            docker,
            "compose",
            "-f",
            str(ROOT / "compose.yaml"),
            "--profile",
            "app",
            "--profile",
            "worker",
            "config",
            "--format",
            "json",
            "--no-env-resolution",
        ],
        capture_output=True,
        text=True,
        check=True,
        timeout=15,
    )
    return json.loads(result.stdout)


def assert_mount_boundary(services):
    assert not services["api"].get("volumes"), "API must not mount host files"
    for mount in services["worker"].get("volumes", []):
        assert mount["source"] == str(ROOT / "dev/fakebin")
        assert mount["target"] == "/fakebin" and mount["read_only"]
    for name in ("api", "worker"):
        for mount in services[name].get("volumes", []):
            assert mount.get("source") != str(ROOT), f"{name} mounts the entire repository"
            assert mount.get("source") != "/var/run/docker.sock", f"{name} mounts Docker socket"
        assert not services[name].get("privileged", False)
        assert services[name]["read_only"]
        assert services[name]["cap_drop"] == ["ALL"]
        assert "no-new-privileges:true" in services[name]["security_opt"]


def assert_no_bulk_environment(services):
    for name in ("api", "worker"):
        assert not services[name].get("env_file"), (
            "bulk application environment files are forbidden"
        )


def test_worker_has_no_bulk_environment_file():
    # Compose omits nonexistent optional env_file entries from resolved output.
    # Inspect declarations too, without opening any declared environment file.
    declaration = yaml.safe_load((ROOT / "compose.yaml").read_text())
    assert not declaration.get("include"), "application config must be declared locally"
    for name in ("api", "worker"):
        assert not declaration["services"][name].get("extends"), (
            "application config must be declared locally"
        )
    assert_no_bulk_environment(declaration["services"])
    assert_no_bulk_environment(resolved_compose()["services"])


def assert_image_boundary(ignore):
    assert "**" in ignore, "image build context must default to excluding inputs"
    assert "!config/settings/*.py" in ignore
    included = ignore.index("!config/settings/*.py")
    for name in (
        "test.py",
        "e2e.py",
        "e2e_operator.py",
        "job_queue.py",
        "deploy_operator.py",
        "deploy_worker.py",
        "deploy_push_worker.py",
    ):
        assert "config/settings/" + name in ignore[included + 1 :], (
            "the image carries "
            + name
            + ", a test/operator settings profile that permits the job-queue mutant flags"
        )
    permitted = {
        "!Dockerfile",
        "!pyproject.toml",
        "!uv.lock",
        "!manage.py",
        "!config/*.py",
        "!config/settings/*.py",
        "!core/__init__.py",
        "!core/health.py",
        "!core/well_known.py",
        "!core/staff_api/__init__.py",
        "!core/staff_api/apps.py",
        "!core/staff_api/audit.py",
        "!core/staff_api/auth.py",
        "!core/staff_api/errors.py",
        "!core/staff_api/middleware.py",
        "!core/staff_api/models.py",
        "!core/staff_api/reconcile.py",
        "!core/staff_api/scrubber.py",
        "!core/staff_api/services.py",
        "!core/staff_api/urls.py",
        "!core/staff_api/views.py",
        "!core/api/__init__.py",
        "!core/api/scopes.py",
        "!core/api/problems.py",
        "!core/api/lanes.py",
        "!core/api/edge.py",
        "!core/api/edition.py",
        "!core/api/ee_billing.py",
        "!core/api/errors.py",
        "!core/api/pagination.py",
        "!core/db/__init__.py",
        "!core/db/ids.py",
        "!core/db/models.py",
        "!core/db/functions.py",
        "!core/db/ee_erasure.py",
        "!core/db/api_writer_role.py",
        "!core/db/api_database_boundary.py",
        "!core/db/role_acl.py",
        "!core/sealing.py",
        "!core/logs.py",
        "!core/faults.py",
        "!core/links.py",
        "!core/api/guarded_replay.py",
        "!core/api/idempotency.py",
        "!core/idempotency/__init__.py",
        "!core/idempotency/apps.py",
        "!core/idempotency/fingerprint.py",
        "!core/idempotency/models.py",
        "!core/idempotency/store.py",
        "!core/passport/__init__.py",
        "!core/passport/outbox.py",
        "!core/passport/tokens.py",
        "!services/__init__.py",
        "!services/identity/__init__.py",
        "!services/identity/access_tokens.py",
        "!services/identity/trusted_issuers.py",
        "!services/identity/discovery_input.py",
        "!services/identity/discovery_policy.py",
        "!services/workspace_policy/__init__.py",
        "!services/workspace_policy/projection.py",
        "!apps/__init__.py",
        "!apps/identity/__init__.py",
        "!apps/identity/apps.py",
        "!apps/identity/models.py",
        "!apps/identity/selectors.py",
        "!apps/identity/services.py",
        "!apps/identity/api/__init__.py",
        "!apps/identity/api/permissions.py",
        "!apps/identity/api/serializers.py",
        "!apps/identity/api/views.py",
        "!apps/identity/api/discovery.py",
        "!apps/identity/api/discovery_permissions.py",
        "!apps/identity/api/passport.py",
        "!apps/identity/discovery.py",
        "!apps/identity/discovery_db.py",
        "!apps/identity/discovery_quotas.py",
        "!apps/identity/passport.py",
        "!apps/identity/staff.py",
        "!apps/identity/staff_roles.py",
        "!apps/orgs/community.py",
        "!apps/support/api/community.py",
        "!apps/support/community.py",
        "!apps/support/triage.py",
        "!apps/identity/community.py",
        "!apps/tenancy/community.py",
        "!apps/workspaces/community.py",
        "!apps/orgs/__init__.py",
        "!apps/orgs/apps.py",
        "!apps/orgs/models.py",
        "!apps/orgs/privacy_models.py",
        "!apps/orgs/selectors.py",
        "!apps/orgs/detail_selectors.py",
        "!apps/orgs/detail_services.py",
        "!apps/orgs/discovery_selectors.py",
        "!apps/orgs/api/__init__.py",
        "!apps/orgs/api/detail.py",
        "!apps/orgs/api/detail_permissions.py",
        "!apps/orgs/api/detail_serializers.py",
        "!apps/orgs/membership_selectors.py",
        "!apps/orgs/membership_services.py",
        "!apps/orgs/membership_pagination.py",
        "!apps/orgs/api/memberships.py",
        "!apps/orgs/api/membership_permissions.py",
        "!apps/orgs/api/membership_serializers.py",
        "!apps/orgs/membership_lifecycle.py",
        "!apps/orgs/member_set_hooks.py",
        "!apps/outbox/__init__.py",
        "!apps/outbox/realm_enqueue.py",
        "!apps/orgs/api/membership_detail.py",
        "!apps/orgs/invitations.py",
        "!apps/orgs/api/invitations.py",
        "!apps/orgs/api/invitation_permissions.py",
        "!apps/identity/invited.py",
        "!apps/orgs/notice_contacts.py",
        "!apps/orgs/api/notice_contacts.py",
        "!apps/orgs/api/notice_contact_permissions.py",
        "!apps/orgs/intake_services.py",
        "!apps/orgs/api/intake.py",
        "!apps/orgs/api/intake_permissions.py",
        "!apps/orgs/api/intake_serializers.py",
        "!apps/jobs/__init__.py",
        "!apps/jobs/_enqueue.py",
        "!apps/jobs/apps.py",
        "!apps/jobs/keys.py",
        "!apps/jobs/kinds.py",
        "!apps/jobs/locks.py",
        "!apps/jobs/models.py",
        "!apps/jobs/mutants.py",
        "!apps/jobs/selectors.py",
        "!apps/jobs/transactions.py",
        "!apps/orgs/actor_selectors.py",
        "!apps/orgs/authority_selectors.py",
        "!apps/orgs/bootstrap_selectors.py",
        "!apps/orgs/bootstrap_services.py",
        "!apps/orgs/claim_readiness.py",
        "!apps/orgs/api/bootstrap.py",
        "!apps/orgs/api/bootstrap_permissions.py",
        "!apps/orgs/api/bootstrap_serializers.py",
        "!apps/orgs/claim_consumption.py",
        "!apps/orgs/claim_tokens.py",
        "!apps/orgs/api/owner_claims.py",
        "!apps/orgs/api/owner_claim_permissions.py",
        "!apps/orgs/api/owner_claim_serializers.py",
        "!apps/jobs/types.py",
        "!apps/audit/__init__.py",
        "!apps/audit/apps.py",
        "!apps/audit/models.py",
        "!apps/audit/selectors.py",
        "!apps/audit/services.py",
        "!apps/workspaces/__init__.py",
        "!apps/workspaces/apps.py",
        "!apps/workspaces/models.py",
        "!apps/workspaces/selectors.py",
        "!apps/workspaces/services.py",
        "!apps/workspaces/quotas.py",
        "!apps/workspaces/quota_http.py",
        "!apps/workspaces/api/quotas.py",
        "!apps/workspaces/setup.py",
        "!apps/workspaces/structure.py",
        "!apps/workspaces/initialise.py",
        "!apps/workspaces/instant_claim.py",
        "!apps/workspaces/self_serve.py",
        "!apps/workspaces/warm_pool.py",
        "!apps/workspaces/templates.py",
        "!apps/workspaces/administration.py",
        "!apps/workspaces/bridges.py",
        "!apps/workspaces/capabilities.py",
        "!apps/workspaces/channel_access.py",
        "!apps/workspaces/channel_order.py",
        "!apps/workspaces/channel_sets.py",
        "!apps/workspaces/role_overrides.py",
        "!apps/workspaces/guest_http.py",
        "!apps/workspaces/logo.py",
        "!apps/workspaces/vip_entitlements.py",
        "!apps/workspaces/api/__init__.py",
        "!apps/workspaces/api/bridges.py",
        "!apps/workspaces/api/permissions.py",
        "!apps/workspaces/api/serializers.py",
        "!apps/workspaces/api/views.py",
        "!apps/workspaces/api/instant_claim.py",
        "!apps/workspaces/api/self_serve.py",
        "!apps/workspaces/api/administration.py",
        "!apps/workspaces/api/responses.py",
        "!tenant_agent/__init__.py",
        "!tenant_agent/__main__.py",
        "!tenant_agent/agent.py",
        "!tenant_agent/assertion.py",
        "!tenant_agent/exchange.py",
        "!tenant_agent/exchange_socket.py",
        "!tenant_agent/channels.py",
        "!tenant_agent/config.py",
        "!tenant_agent/core_api.py",
        "!tenant_agent/docker_exec.py",
        "!tenant_agent/engines.py",
        "!tenant_agent/federation.py",
        "!tenant_agent/guard.py",
        "!tenant_agent/handlers.py",
        "!tenant_agent/state.py",
        "!tenant_agent/synapse.py",
        "!tenant_agent/webhook.py",
        "!room_access/__init__.py",
        "!room_access/__main__.py",
        "!room_access/clients.py",
        "!room_access/config.py",
        "!room_access/rooms.py",
        "!room_access/server.py",
        "!room_access/service.py",
        "!service_http/__init__.py",
        "!service_http/limiter.py",
        "!service_http/bounded.py",
        "!matrix_session/__init__.py",
        "!matrix_session/__main__.py",
        "!matrix_session/agent_client.py",
        "!matrix_session/config.py",
        "!matrix_session/device.py",
        "!matrix_session/id_token.py",
        "!matrix_session/jwks.py",
        "!matrix_session/limits.py",
        "!matrix_session/logging.py",
        "!matrix_session/problems.py",
        "!matrix_session/server.py",
        "!matrix_session/synapse_login.py",
        "!apps/billing/__init__.py",
        "!apps/billing/apps.py",
        "!apps/billing/callers.py",
        "!apps/billing/actors.py",
        "!apps/billing/configuration.py",
        "!apps/billing/events.py",
        "!apps/billing/models.py",
        "!apps/billing/api/downloads.py",
        "!apps/billing/api/vat_status.py",
        "!apps/billing/artifacts.py",
        "!apps/billing/documents.py",
        "!apps/billing/downloads.py",
        "!apps/billing/integrity.py",
        "!apps/billing/vies.py",
        "!apps/billing/money.py",
        "!apps/billing/states.py",
        "!apps/billing/vat.py",
        "!apps/billing/boosts.py",
        "!apps/billing/vip_connect.py",
        "!apps/billing/dac7.py",
        "!apps/billing/monetization_services.py",
        "!apps/billing/sovereign_settlement.py",
        "!apps/billing/api/monetization.py",
        "!apps/billing/services.py",
        "!apps/billing/selectors.py",
        "!apps/billing/access.py",
        "!apps/billing/pagination.py",
        "!apps/billing/representations.py",
        "!apps/billing/tenant_reads.py",
        "!apps/billing/switch.py",
        "!apps/billing/unbilled.py",
        "!apps/billing/api/__init__.py",
        "!apps/billing/api/permissions.py",
        "!apps/billing/api/views.py",
        "!apps/billing/api/tenants.py",
        "!apps/billing/api/create_tenant.py",
        "!apps/legal/__init__.py",
        "!apps/legal/apps.py",
        "!apps/legal/models.py",
        "!apps/legal/services.py",
        "!apps/legal/api/__init__.py",
        "!apps/legal/api/permissions.py",
        "!apps/legal/api/views.py",
        "!apps/tenancy/__init__.py",
        "!apps/tenancy/apps.py",
        "!apps/tenancy/matrix_exchange.py",
        "!apps/tenancy/models.py",
        "!apps/tenancy/services.py",
        "!apps/tenancy/selectors.py",
        "!apps/billing/api/order_request.py",
        "!apps/billing/payments/__init__.py",
        "!apps/billing/payments/port.py",
        "!apps/billing/payments/fake.py",
        "!apps/billing/payments/stripe.py",
        "!apps/billing/payments/stripe_webhook.py",
        "!apps/billing/payments/services.py",
        "!apps/billing/api/webhooks.py",
        "!apps/billing/slug_availability.py",
        "!apps/billing/api/slug_availability.py",
        "!apps/billing/api/membership_count.py",
        "!apps/billing/membership_count.py",
        "!apps/billing/api/help_context.py",
        "!apps/engine_intents/__init__.py",
        "!apps/engine_intents/apps.py",
        "!apps/engine_intents/models.py",
        "!apps/engine_intents/services.py",
        "!apps/engine_intents/selectors.py",
        "!apps/engine_intents/channel_sets.py",
        "!apps/engine_intents/channel_hooks.py",
        "!apps/engine_intents/api/__init__.py",
        "!apps/engine_intents/api/permissions.py",
        "!apps/engine_intents/api/views.py",
        "!apps/support/__init__.py",
        "!apps/support/apps.py",
        "!apps/support/models.py",
        "!apps/support/bug_reports.py",
        "!apps/support/tickets.py",
        "!apps/support/api/__init__.py",
        "!apps/support/api/permissions.py",
        "!apps/support/api/views.py",
        "!apps/orgs/workspace_members.py",
        "!apps/orgs/privacy_selectors.py",
        "!apps/orgs/lifecycle_models.py",
        "!apps/orgs/activity.py",
        "!apps/orgs/ops_events.py",
        "!apps/orgs/workspace_deletion.py",
        "!apps/orgs/api/privacy.py",
        "!apps/workspaces/blocks.py",
        "!apps/workspaces/governance.py",
        "!apps/workspaces/iam.py",
        "!apps/workspaces/iam_validation.py",
        "!apps/workspaces/moderation.py",
        "!apps/workspaces/moderation_policy.py",
        "!apps/workspaces/moderation_wire.py",
        "!apps/workspaces/security_posture.py",
        "!apps/workspaces/custom_emojis.py",
        "!apps/workspaces/experience.py",
        "!apps/workspaces/api/experience.py",
        "!apps/workspaces/matrix_senders.py",
        "!apps/workspaces/api/iam.py",
        "!apps/workspaces/api/moderation.py",
        "!apps/workspaces/api/moderation_urls.py",
        "!apps/workspaces/api/security_posture.py",
        "!apps/media/__init__.py",
        "!apps/media/apps.py",
        "!apps/media/models.py",
        "!apps/media/context.py",
        "!apps/media/outbound.py",
        "!apps/media/unfurl.py",
        "!apps/media/preview_guard.py",
        "!apps/media/storage.py",
        "!apps/media/storage_gateway.py",
        "!apps/media/storage_protocol.py",
        "!apps/media/storage_worker.py",
        "!apps/media/services.py",
        "!apps/media/api/__init__.py",
        "!apps/media/api/http.py",
        "!apps/media/api/responses.py",
        "!apps/media/api/urls.py",
        "!apps/media/api/views.py",
        "!apps/notifications/__init__.py",
        "!apps/notifications/apps.py",
        "!apps/notifications/gateway.py",
        "!apps/notifications/models.py",
        "!apps/notifications/push.py",
        "!apps/notifications/services.py",
        "!apps/notifications/validation.py",
        "!apps/notifications/api/__init__.py",
        "!apps/notifications/api/http.py",
        "!apps/notifications/api/responses.py",
        "!apps/notifications/api/urls.py",
        "!apps/notifications/api/views.py",
        "!apps/proximity/__init__.py",
        "!apps/proximity/services.py",
        "!apps/proximity/authority.py",
        "!apps/proximity/broker_rpc.py",
        "!apps/proximity/api/__init__.py",
        "!apps/proximity/api/http.py",
        "!apps/proximity/api/permissions.py",
        "!apps/proximity/api/urls.py",
        "!apps/proximity/api/views.py",
        "!apps/confidential/__init__.py",
        "!apps/confidential/apps.py",
        "!apps/confidential/models.py",
        "!apps/confidential/services.py",
        "!apps/confidential/api/__init__.py",
        "!apps/confidential/api/views.py",
        "!apps/e2ee/__init__.py",
        "!apps/e2ee/apps.py",
        "!apps/e2ee/models.py",
        "!apps/e2ee/selectors.py",
        "!apps/e2ee/services.py",
        "!apps/e2ee/api/__init__.py",
        "!apps/e2ee/api/gate.py",
        "!apps/e2ee/api/http.py",
        "!apps/e2ee/api/responses.py",
        "!apps/e2ee/api/urls.py",
        "!apps/e2ee/api/views.py",
        "!apps/workspaces/ai_policy.py",
        "!apps/ai_gateway/__init__.py",
        "!apps/ai_gateway/apps.py",
        "!apps/ai_gateway/models.py",
        "!apps/ai_gateway/adapters.py",
        "!apps/ai_gateway/sealing.py",
        "!apps/ai_gateway/services.py",
        "!apps/ai_gateway/call_captions.py",
        "!apps/ai_gateway/api/__init__.py",
        "!apps/ai_gateway/api/http.py",
        "!apps/ai_gateway/api/permissions.py",
        "!apps/ai_gateway/api/responses.py",
        "!apps/ai_gateway/api/urls.py",
        "!apps/ai_gateway/api/views.py",
        "!apps/calendar/__init__.py",
        "!apps/calendar/apps.py",
        "!apps/calendar/booking.py",
        "!apps/calendar/caldav_sync.py",
        "!apps/calendar/errors.py",
        "!apps/calendar/ics.py",
        "!apps/calendar/models.py",
        "!apps/calendar/sealing.py",
        "!apps/calendar/services.py",
        "!apps/calendar/api/__init__.py",
        "!apps/calendar/api/http.py",
        "!apps/calendar/api/permissions.py",
        "!apps/calendar/api/responses.py",
        "!apps/calendar/api/urls.py",
        "!apps/calendar/api/views.py",
        "!apps/extensions/__init__.py",
        "!apps/extensions/apps.py",
        "!apps/extensions/models.py",
        "!apps/extensions/expiry.py",
        "!apps/extensions/wire.py",
        "!apps/extensions/services.py",
        "!apps/extensions/import_parsers.py",
        "!apps/extensions/member_matching.py",
        "!apps/extensions/imports.py",
        "!apps/extensions/posture.py",
        "!apps/extensions/coexistence.py",
        "!apps/extensions/marketplace.py",
        "!apps/extensions/widgets.py",
        "!apps/extensions/agent_principals.py",
        "!apps/extensions/community_automation.py",
        "!apps/extensions/api/__init__.py",
        "!apps/extensions/api/http.py",
        "!apps/extensions/api/permissions.py",
        "!apps/extensions/api/urls.py",
        "!apps/extensions/api/views.py",
        "!apps/docs/__init__.py",
        "!apps/docs/apps.py",
        "!apps/docs/access.py",
        "!apps/docs/configuration.py",
        "!apps/docs/engine.py",
        "!apps/docs/errors.py",
        "!apps/docs/models.py",
        "!apps/docs/role_grants.py",
        "!apps/docs/collection_schema.py",
        "!apps/docs/collections.py",
        "!apps/docs/api/collections.py",
        "!apps/docs/services.py",
        "!apps/docs/templates.py",
        "!apps/docs/tickets.py",
        "!apps/docs/titles.py",
        "!apps/docs/tree.py",
        "!apps/docs/api/__init__.py",
        "!apps/docs/api/http.py",
        "!apps/docs/api/role_grants.py",
        "!apps/docs/api/responses.py",
        "!apps/docs/api/urls.py",
        "!apps/docs/api/views.py",
    }
    assert {line for line in ignore if line.startswith("!")} == permitted, (
        "build inputs differ from the exact runtime allowlist"
    )


def test_environments_and_published_ports_are_explicit():
    services = resolved_compose()["services"]
    assert set(services["api"]["environment"]) == {
        "DATABASE_URL",
        "DJANGO_SETTINGS_MODULE",
        "DJANGO_DEBUG",
        "DJANGO_ALLOWED_HOSTS",
        "DJANGO_SECRET_KEY",
    }
    assert set(services["worker"]["environment"]) == {
        "DATABASE_URL",
        "DJANGO_SETTINGS_MODULE",
        "FAKE_TOFU_FAIL",
        "FAKE_BIN_LOG",
        "PATH",
    }
    assert not services["api"].get("env_file")
    # The worker's one network is internal and holds the database alone (tests/worker, WK-07).
    assert "network_mode" not in services["worker"]
    assert set(services["worker"]["networks"]) == {"worker-db"}
    assert not services["worker"].get("ports")
    assert services["worker"]["profiles"] == ["worker"]
    for service in services.values():
        for port in service.get("ports", []):
            assert port["host_ip"] == "127.0.0.1"


def test_application_has_no_repository_bind():
    assert_mount_boundary(resolved_compose()["services"])


def test_image_build_context_is_allowlisted():
    assert_image_boundary((ROOT / ".dockerignore").read_text().splitlines())


def test_mount_guard_refuses_a_restored_repository_bind():
    services = copy.deepcopy(resolved_compose()["services"])
    services["api"]["volumes"] = [{"type": "bind", "source": str(ROOT), "target": "/app"}]
    with pytest.raises(AssertionError, match="API must not mount host files"):
        assert_mount_boundary(services)


@pytest.mark.parametrize(
    "exception",
    [
        "!**",
        "!.env",
        "!.git",
        "!worker/**",
        "!core/",
        "!config/",
        "!apps/**",
        "!services/**",
        "!apps/identity/migrations/*.py",
    ],
)
def test_image_guard_refuses_widened_input_exceptions(exception):
    ignore = (ROOT / ".dockerignore").read_text().splitlines() + [exception]
    with pytest.raises(
        AssertionError, match="build inputs differ from the exact runtime allowlist"
    ):
        assert_image_boundary(ignore)


if __name__ == "__main__":
    test_application_has_no_repository_bind()
    test_worker_has_no_bulk_environment_file()
    test_image_build_context_is_allowlisted()
    test_environments_and_published_ports_are_explicit()


@pytest.mark.parametrize("service", ["api", "worker"])
def test_environment_guard_refuses_bulk_files(service):
    services = {"api": {}, "worker": {}}
    services[service]["env_file"] = ["synthetic.env"]
    with pytest.raises(AssertionError, match="bulk application environment files are forbidden"):
        assert_no_bulk_environment(services)


def test_image_guard_refuses_the_test_profile_in_the_image():
    ignore = (ROOT / ".dockerignore").read_text().splitlines()
    ignore.remove("config/settings/test.py")
    with pytest.raises(AssertionError, match="permits the job-queue mutant flags"):
        assert_image_boundary(ignore)


def test_api_image_excludes_deployed_operator_profile_and_detects_restoration():
    profile = "config/settings/deploy_operator.py"
    assert (ROOT / profile).is_file(), "deployed operator profile missing"
    assert profile not in image_files(ROOT), "API image carries the deployed operator profile"
    rules = (ROOT / ".dockerignore").read_text().splitlines()
    rules.remove(profile)
    with pytest.raises(AssertionError, match="image carries deploy_operator.py"):
        assert_image_boundary(rules)


@pytest.mark.parametrize(
    "path", ["services/identity/access_tokens.py", "apps/extensions/expiry.py"]
)
def test_image_guard_refuses_missing_customer_runtime_source(path):
    ignore = (ROOT / ".dockerignore").read_text().splitlines()
    ignore.remove("!" + path)
    with pytest.raises(
        AssertionError, match="build inputs differ from the exact runtime allowlist"
    ):
        assert_image_boundary(ignore)


# -------------------------------------------------------------- what the image can start ----
# The image carries exactly what .dockerignore admits into the build context and the Dockerfile's
# runtime stage copies. A settings module the image is started with must need nothing else: a
# profile that installs an application package the allowlist does not admit stops the image at
# start-up, and no CI job builds or starts the image. These tests need no Docker: they copy the
# image's files and start each profile on them alone.

# The profiles the image is started with: the default of manage.py, config/wsgi.py and the compose
# `api` service, and the one the customer HTTP qualification selects, config.settings.e2e; and the
# deployable profile that one builds on, config.settings.customer_http.
IMAGE_SETTINGS = (
    "config.settings.customer_http",
    "config.settings.dev",
    "config.settings.e2e",
    "config.settings.deploy",
)
SETTINGS_DEFAULT = re.compile(r'setdefault\("DJANGO_SETTINGS_MODULE", "([a-z_.]+)"\)')

IMAGE_START = """
import json

try:
    import django

    django.setup()
    from django.urls import get_resolver

    get_resolver().url_patterns
    for status in (404, 500):
        assert callable(get_resolver().resolve_error_handler(status))
    import config.wsgi
except Exception as error:
    print(json.dumps({"started": False, "error": f"{type(error).__name__}: {error}"}))
else:
    print(json.dumps({"started": True}))
"""


OPERATOR_MODULES = (
    "apps/audit/privacy_events.py",
    "apps/identity/privacy_selectors.py",
    "apps/docs/privacy_selectors.py",
    "apps/billing/privacy_selectors.py",
    "apps/workspaces/privacy_selectors.py",
    "apps/billing/statutory.py",
    "apps/billing/management/commands/manage_statutory_retention.py",
    "apps/orgs/account_erasure_services.py",
    "apps/orgs/erasure_services.py",
    "apps/orgs/private_export_erasure.py",
    "apps/orgs/privacy_archives.py",
    "apps/orgs/privacy_core_sources.py",
    "apps/orgs/privacy_runtime.py",
    "apps/orgs/privacy_services.py",
    "apps/orgs/privacy_sources.py",
    "apps/orgs/privacy_storage.py",
    "apps/orgs/management/commands/erase_core_workspace.py",
    "apps/workspaces/quota_policy.py",
    "apps/workspaces/management/commands/configure_workspace_quotas.py",
    "apps/identity/command_principal.py",
    "apps/orgs/realm_bootstrap.py",
    "apps/orgs/realm_readiness.py",
    "apps/orgs/management/operator.py",
    "apps/orgs/management/commands/start_realm_bootstrap.py",
    "apps/orgs/management/commands/complete_realm_bootstrap.py",
    "apps/orgs/management/commands/requeue_realm_bootstrap.py",
    "apps/jobs/management/commands/sweep_jobs.py",
    "apps/tenancy/operator_status.py",
    "apps/tenancy/management/commands/tenant_status.py",
    "apps/tenancy/operator_exchange.py",
    "apps/tenancy/management/commands/matrix_session_exchange.py",
    "apps/tenancy/management/commands/sre_status.py",
    "apps/support/github_triage.py",
    "apps/support/management/commands/dispatch_bug_reports.py",
    "apps/support/services.py",
    "apps/orgs/restore_rehearsal.py",
    "apps/orgs/management/commands/rehearse_restore_guards.py",
    "apps/billing/management/commands/reconcile_finops_attribution.py",
    "apps/billing/sovereign_cell_activation.py",
    "apps/billing/management/commands/activate_sovereign_cell.py",
    "apps/workspaces/scheduled_dispatcher.py",
    "apps/workspaces/management/commands/dispatch_scheduled_messages.py",
    "apps/notifications/reminder_dispatcher.py",
    "apps/notifications/management/commands/dispatch_reminders.py",
)


def assert_operator_modules_excluded(files):
    assert set(OPERATOR_MODULES).isdisjoint(files), (
        "the API image must exclude the pilot's operator modules and staff constructor"
    )


def test_operator_modules_are_absent_from_the_effective_api_image():
    assert all((ROOT / path).is_file() for path in OPERATOR_MODULES)
    assert_operator_modules_excluded(image_files(ROOT))


@pytest.mark.parametrize("module", OPERATOR_MODULES)
def test_operator_image_boundary_refuses_each_restored_operator_module(tmp_path, module):
    (tmp_path / "Dockerfile").write_text((ROOT / "Dockerfile").read_text())
    (tmp_path / ".dockerignore").write_text((ROOT / ".dockerignore").read_text() + f"\n!{module}\n")
    restored = tmp_path / module
    restored.parent.mkdir(parents=True)
    restored.write_text("# Synthetic operator module fixture.\n")
    with pytest.raises(AssertionError, match="API image must exclude the pilot's operator"):
        assert_operator_modules_excluded(image_files(tmp_path))


def qualification_overlay(tree):
    """The legacy local provider profile is an explicit test-only overlay, never image input."""
    assert not (tree / "config/settings/e2e.py").exists()
    shutil.copy2(ROOT / "config/settings/e2e.py", tree / "config/settings/e2e.py")


def image_start_refusals(tree, modules=IMAGE_SETTINGS):
    """Why a settings module the image is started with does not start on the files in `tree`
    alone — Django set up, the URL configuration resolved, the WSGI application built — or []."""
    refusals = []
    for module in modules:
        result = subprocess.run(  # noqa: S603 - a fixed interpreter and script
            [sys.executable, "-c", IMAGE_START],
            cwd=tree,
            env={
                "PATH": os.environ.get("PATH", ""),
                "PYTHONPATH": str(tree),
                "PYTHONDONTWRITEBYTECODE": "1",
                "DJANGO_SETTINGS_MODULE": module,
                **(
                    {
                        "DJANGO_SECRET_KEY": "synthetic-deployment-only-" + "abc0123456789" * 5,
                        "DJANGO_ALLOWED_HOSTS": "api.synthetic.test",
                        "DATABASE_URL": "postgresql://synthetic:synthetic-pass@db/kodera_server",
                    }
                    if module == "config.settings.deploy"
                    else {}
                ),
            },
            capture_output=True,
            text=True,
            timeout=60,
            check=False,
        )
        lines = result.stdout.strip().splitlines()
        if result.returncode != 0 or not lines:
            raise AssertionError(f"{module} could not be started: {result.stderr[-2000:]}")
        report = json.loads(lines[-1])
        if not report["started"]:
            refusals.append(
                f"{module} does not start from the files the image carries: {report['error']}"
            )
    return refusals


def test_the_image_carries_what_the_settings_it_starts_need(tmp_path):
    files = image_tree(ROOT, tmp_path)
    assert "config/settings/e2e.py" not in files
    assert "config/settings/job_queue.py" not in files
    qualification_overlay(tmp_path)
    for module in set(IMAGE_SETTINGS) - {"config.settings.e2e"}:
        assert module.replace(".", "/") + ".py" in files, "the image's files were not copied"
    assert not (tmp_path / "tests").exists(), "the copy holds more than the image carries"
    assert not (tmp_path / "config/settings/test.py").exists(), "the image carries the test profile"
    assert image_start_refusals(tmp_path) == [], (
        "a settings module the image starts needs a file the image does not carry"
    )


def test_proximity_routes_start_from_effective_image_sources(tmp_path):
    files = image_tree(ROOT, tmp_path)
    assert "apps/proximity/api/views.py" in files
    assert "apps/proximity/services.py" in files
    assert image_start_refusals(tmp_path, modules=("config.settings.deploy",)) == []
    (tmp_path / "apps/proximity/services.py").unlink()
    assert image_start_refusals(tmp_path, modules=("config.settings.deploy",)) == [
        "config.settings.deploy does not start from the files the image carries: "
        "ModuleNotFoundError: No module named 'apps.proximity.services'"
    ], "the image-start guard admitted an incomplete mounted proximity package"


def test_the_image_start_check_fails_a_profile_that_installs_an_app_the_image_lacks(tmp_path):
    image_tree(ROOT, tmp_path)
    qualification_overlay(tmp_path)
    profile = tmp_path / "config/settings/persistence.py"
    text = profile.read_text()
    assert text.count('"apps.orgs"') == 1, "the mutation no longer finds the line it changes"
    # The image carries one module of the outbox, the realm access enqueue; the outbox's worker
    # side, its realm package among it, is installed by no profile the image starts and not carried.
    profile.write_text(text.replace('"apps.orgs"', '"apps.orgs", "apps.outbox.realm"'))
    assert image_start_refusals(tmp_path) == [
        "config.settings.customer_http does not start from the files the image carries: "
        "ModuleNotFoundError: No module named 'apps.outbox.realm'",
        "config.settings.e2e does not start from the files the image carries: "
        "ModuleNotFoundError: No module named 'apps.outbox.realm'",
    ], "the image start check passed a profile that installs an app the image does not carry"


def test_the_image_start_check_fails_a_route_whose_module_the_image_lacks(tmp_path):
    image_tree(ROOT, tmp_path)
    qualification_overlay(tmp_path)
    (tmp_path / "apps/identity/api/views.py").unlink()
    assert image_start_refusals(tmp_path) == [
        "config.settings.customer_http does not start from the files the image carries: "
        "ModuleNotFoundError: No module named 'apps.identity.api.views'",
        "config.settings.e2e does not start from the files the image carries: "
        "ModuleNotFoundError: No module named 'apps.identity.api.views'",
        "config.settings.deploy does not start from the files the image carries: "
        "ModuleNotFoundError: No module named 'apps.identity.api.views'",
    ], "the image start check passed a URL configuration whose view module is missing"


def test_the_image_start_check_covers_every_profile_the_image_is_started_with():
    compose = yaml.safe_load((ROOT / "compose.yaml").read_text())
    controller = importlib.import_module("dev.accept_customer_http")
    defaults = [
        SETTINGS_DEFAULT.search((ROOT / entry).read_text())
        for entry in ("manage.py", "config/wsgi.py")
    ]
    assert all(defaults), "an entry point no longer names its default settings module"
    started = {
        compose["services"]["api"]["environment"]["DJANGO_SETTINGS_MODULE"],
        controller.api_environment("synthetic-reader-only", "[]")["DJANGO_SETTINGS_MODULE"],
        *(found.group(1) for found in defaults),
    }
    assert started | {"config.settings.customer_http", "config.settings.deploy"} == set(
        IMAGE_SETTINGS
    ), "the image is started with a settings module the image start check does not start"


@pytest.mark.parametrize(
    "path",
    [
        "apps/orgs/membership_selectors.py",
        "apps/orgs/membership_services.py",
        "apps/orgs/membership_pagination.py",
        "apps/orgs/api/memberships.py",
        "apps/orgs/api/membership_permissions.py",
        "apps/orgs/api/membership_serializers.py",
        "apps/orgs/membership_lifecycle.py",
        "apps/orgs/member_set_hooks.py",
        "apps/outbox/realm_enqueue.py",
        "apps/orgs/api/membership_detail.py",
        "apps/orgs/notice_contacts.py",
        "apps/orgs/api/notice_contacts.py",
        "apps/orgs/api/notice_contact_permissions.py",
    ],
)
def test_image_guard_refuses_missing_directory_source(path):
    ignore = (ROOT / ".dockerignore").read_text().splitlines()
    ignore.remove("!" + path)
    with pytest.raises(
        AssertionError, match="build inputs differ from the exact runtime allowlist"
    ):
        assert_image_boundary(ignore)


@pytest.mark.parametrize(
    "path",
    [
        "core/api/errors.py",
        "apps/workspaces/instant_claim.py",
        "apps/workspaces/warm_pool.py",
        "apps/workspaces/templates.py",
        "apps/workspaces/api/instant_claim.py",
    ],
)
def test_image_guard_refuses_missing_error_or_instant_claim_source(path):
    assert path in image_files(ROOT), "the API image omits a served runtime module"
    ignore = (ROOT / ".dockerignore").read_text().splitlines()
    ignore.remove("!" + path)
    with pytest.raises(
        AssertionError, match="build inputs differ from the exact runtime allowlist"
    ):
        assert_image_boundary(ignore)


BOOTSTRAP_RUNTIME_MODULES = (
    "apps/orgs/bootstrap_selectors.py",
    "apps/orgs/bootstrap_services.py",
    "apps/orgs/claim_readiness.py",
    "apps/orgs/api/bootstrap.py",
    "apps/orgs/api/bootstrap_permissions.py",
    "apps/orgs/api/bootstrap_serializers.py",
)

BOOTSTRAP_PRIVATE_MODULES = (
    "apps/identity/owner_binding.py",
    "apps/orgs/owner_claims.py",
    "apps/orgs/claim_configuration.py",
    "apps/orgs/claim_contact.py",
    "apps/orgs/claim_delivery.py",
    "apps/orgs/claim_confirmation.py",
    "apps/orgs/management/commands/bind_intended_owner.py",
    "apps/orgs/management/commands/revoke_owner_claim.py",
    "apps/orgs/management/commands/reissue_owner_claim.py",
    "apps/orgs/management/commands/decide_claim_delivery.py",
    "apps/orgs/management/commands/confirm_owner_contact.py",
    "apps/outbox/sender.py",
)


def assert_bootstrap_private_sources_excluded(files):
    assert set(BOOTSTRAP_PRIVATE_MODULES).isdisjoint(files), (
        "the API image must exclude owner-claim operator, contact and delivery sources"
    )


@pytest.mark.parametrize("path", BOOTSTRAP_RUNTIME_MODULES)
def test_bootstrap_served_source_is_in_the_effective_image(path):
    assert (ROOT / path).is_file(), "the served bootstrap source does not exist"
    assert path in image_files(ROOT), "the effective image omits served bootstrap source"


@pytest.mark.parametrize("path", BOOTSTRAP_RUNTIME_MODULES)
def test_bootstrap_image_guard_refuses_each_missing_served_source(path):
    ignore = (ROOT / ".dockerignore").read_text().splitlines()
    ignore.remove("!" + path)
    with pytest.raises(
        AssertionError, match="build inputs differ from the exact runtime allowlist"
    ):
        assert_image_boundary(ignore)


def test_bootstrap_private_sources_are_absent_from_the_effective_image():
    assert_bootstrap_private_sources_excluded(image_files(ROOT))


@pytest.mark.parametrize("path", BOOTSTRAP_PRIVATE_MODULES)
def test_bootstrap_image_guard_refuses_each_restored_private_source(tmp_path, path):
    (tmp_path / "Dockerfile").write_text((ROOT / "Dockerfile").read_text())
    (tmp_path / ".dockerignore").write_text((ROOT / ".dockerignore").read_text() + f"\n!{path}\n")
    restored = tmp_path / path
    restored.parent.mkdir(parents=True)
    restored.write_text("# Synthetic excluded bootstrap source fixture.\n")
    with pytest.raises(AssertionError, match="API image must exclude owner-claim operator"):
        assert_bootstrap_private_sources_excluded(image_files(tmp_path))


def test_bootstrap_image_guard_refuses_fixture_build_input():
    ignore = (ROOT / ".dockerignore").read_text().splitlines()
    ignore.append("!tests/owner_claim_fixtures.py")
    with pytest.raises(
        AssertionError, match="build inputs differ from the exact runtime allowlist"
    ):
        assert_image_boundary(ignore)


def test_bootstrap_image_guard_refuses_restored_identity_creator(tmp_path):
    path = "apps/identity/owner_binding.py"
    assert path not in image_files(ROOT), "the API image carries the excluded identity creator"
    (tmp_path / "Dockerfile").write_text((ROOT / "Dockerfile").read_text())
    (tmp_path / ".dockerignore").write_text((ROOT / ".dockerignore").read_text() + f"\n!{path}\n")
    restored = tmp_path / path
    restored.parent.mkdir(parents=True)
    restored.write_text("# Synthetic excluded identity creator fixture.\n")
    with pytest.raises(AssertionError, match="API image must exclude owner-claim operator"):
        assert_bootstrap_private_sources_excluded(image_files(tmp_path))


CONSUMPTION_RUNTIME_MODULES = (
    "apps/orgs/claim_consumption.py",
    "apps/orgs/claim_tokens.py",
    "apps/orgs/api/owner_claims.py",
    "apps/orgs/api/owner_claim_permissions.py",
    "apps/orgs/api/owner_claim_serializers.py",
)


@pytest.mark.parametrize("path", CONSUMPTION_RUNTIME_MODULES)
def test_consumption_served_source_is_in_the_effective_image(path):
    assert (ROOT / path).is_file(), "the served consumption source does not exist"
    assert path in image_files(ROOT), "the effective image omits served consumption source"


def test_bootstrap_image_boundary_admits_pure_token_primitives(tmp_path):
    controller = importlib.import_module("dev.accept_bootstrap_http")
    path = tmp_path / "apps/orgs/claim_tokens.py"
    path.parent.mkdir(parents=True)
    shutil.copy2(ROOT / "apps/orgs/claim_tokens.py", path)
    # The image carries the realm access enqueue as its whole outbox (MEMBERSHIP_LIFECYCLE.md §6.1.1).
    (tmp_path / "apps/outbox").mkdir()
    for name in ("__init__.py", "realm_enqueue.py"):
        shutil.copy2(ROOT / "apps/outbox" / name, tmp_path / "apps/outbox" / name)
    controller.image_source_boundary(tmp_path)


@pytest.mark.parametrize("path", BOOTSTRAP_PRIVATE_MODULES)
def test_bootstrap_controller_refuses_restored_private_sources(tmp_path, path):
    controller = importlib.import_module("dev.accept_bootstrap_http")
    restored = tmp_path / path
    restored.parent.mkdir(parents=True, exist_ok=True)
    restored.write_text("# Synthetic forbidden source restoration.\n")
    with pytest.raises(AssertionError, match="bootstrap image source boundary refused"):
        controller.image_source_boundary(tmp_path)


@pytest.mark.parametrize("path", CONSUMPTION_RUNTIME_MODULES)
def test_consumption_image_guard_refuses_each_missing_served_source(path):
    ignore = (ROOT / ".dockerignore").read_text().splitlines()
    ignore.remove("!" + path)
    with pytest.raises(
        AssertionError, match="build inputs differ from the exact runtime allowlist"
    ):
        assert_image_boundary(ignore)


@pytest.mark.parametrize(
    "module",
    (
        "apps.identity.owner_binding",
        "apps.orgs.owner_claims",
        "apps.orgs.claim_contact",
        "apps.orgs.claim_configuration",
        "apps.orgs.claim_delivery",
        "apps.orgs.claim_confirmation",
    ),
)
def test_consumption_token_import_refuses_excluded_orchestration(tmp_path, module):
    image_tree(ROOT, tmp_path)
    qualification_overlay(tmp_path)
    pure = tmp_path / "apps/orgs/claim_tokens.py"
    pure.write_text(pure.read_text() + "\nimport " + module + "\n")
    refusals = image_start_refusals(tmp_path)
    assert len(refusals) == 3, "a profile bypassed the excluded token import"
    assert all(
        "ModuleNotFoundError: No module named '" + module + "'" in refusal for refusal in refusals
    ), "the mutation did not reach the actual token import"


# ------------------------------- the image qualifications agree with the image allowlist ----
# The three actual-image qualifications (production, bootstrap, consume) probe the running image
# for paths it must not carry. Each probe is checked here against the files the allowlist admits,
# so an allowlist change that a probe forbids fails here, without Docker, and not only in CI.

PRODUCTION_ABSENT = re.compile(r"assert not pathlib\.Path\('/app/([^']+)'\)\.exists\(\)")


def test_the_production_image_probe_forbids_nothing_the_image_carries(tmp_path):
    files = image_tree(ROOT, tmp_path)
    absent = PRODUCTION_ABSENT.findall((ROOT / "dev/accept_production_http.py").read_text())
    assert absent, "the production probe's absence checks were not found"
    carried = [
        path
        for path in absent
        if (tmp_path / path).exists() or any(f.startswith(path + "/") for f in files)
    ]
    assert carried == [], f"the production probe forbids paths the image carries: {carried}"
    # The image's outbox is exactly the realm access enqueue: the probe asserts its whole listing,
    # so an unlisted file (apps.py, a future module) fails it, and that listing is the image's.
    exact = re.search(
        r"OUTBOX_IN_IMAGE = (\[[^\]]*\])", (ROOT / "dev/accept_production_http.py").read_text()
    )
    assert exact, "the production probe does not assert the outbox's exact contents"
    import ast

    listed = sorted(ast.literal_eval(exact.group(1)))
    assert listed == ["__init__.py", "realm_enqueue.py"]
    assert sorted(p.name for p in (tmp_path / "apps/outbox").iterdir()) == listed


@pytest.mark.parametrize(
    "module", ["dev.accept_bootstrap_http", "dev.accept_owner_claim_consume_http"]
)
def test_the_bootstrap_and_consume_image_probes_accept_the_image_tree(tmp_path, module):
    import importlib

    probe = importlib.import_module(module)
    image_tree(ROOT, tmp_path)
    for name in getattr(probe, "IMAGE_REQUIRED", ()):
        (tmp_path / name).parent.mkdir(parents=True, exist_ok=True)
        (tmp_path / name).write_text("")  # the consume overlay's own sources, not under test here
    probe.image_source_boundary(str(tmp_path))  # raises when the probe refuses the tree
    for unexpected in ("apps.py", "sender.py"):  # any file the exact listing does not name
        (tmp_path / "apps/outbox" / unexpected).write_text("")
        with pytest.raises(BaseException):  # noqa: B017 - the probe's own refusal type
            probe.image_source_boundary(str(tmp_path))
        (tmp_path / "apps/outbox" / unexpected).unlink()


# ------------------------------------------- source pins between the dev controllers ----


def test_every_dev_controller_source_pin_matches_the_pinned_file():
    """The hosted qualifications refuse to run when a controller they pin changed. Recomputed here,
    without Docker, so a changed controller fails in the normal suite, not only in the image job."""
    import hashlib

    bootstrap = importlib.import_module("dev.accept_bootstrap_http")
    consume = importlib.import_module("dev.accept_owner_claim_consume_http")
    pins = {"dev/accept_production_http.py": [bootstrap.BASELINE_SHA256]}
    for path, digest in consume.BASELINES.items():
        pins.setdefault(path, []).append(digest)
    stale = [
        path
        for path, digests in pins.items()
        for digest in digests
        if hashlib.sha256((ROOT / path).read_bytes()).hexdigest() != digest
    ]
    assert stale == [], f"a dev controller pin is stale: {stale}"


EXTENSION_RUNTIME_SOURCES = (
    "apps/extensions/__init__.py",
    "apps/extensions/apps.py",
    "apps/extensions/models.py",
    "apps/extensions/expiry.py",
    "apps/extensions/wire.py",
    "apps/extensions/services.py",
    "apps/extensions/import_parsers.py",
    "apps/extensions/member_matching.py",
    "apps/extensions/imports.py",
    "apps/extensions/coexistence.py",
    "apps/extensions/marketplace.py",
    "apps/extensions/widgets.py",
    "apps/extensions/agent_principals.py",
    "apps/extensions/community_automation.py",
    "apps/extensions/api/__init__.py",
    "apps/extensions/api/http.py",
    "apps/extensions/api/permissions.py",
    "apps/extensions/api/urls.py",
    "apps/extensions/api/views.py",
)

EXTENSION_PRIVATE_SOURCES = (
    "apps/extensions/dispatcher.py",
    "apps/extensions/digest.py",
    "apps/extensions/retention.py",
    "apps/extensions/management/caller.py",
    "apps/extensions/management/commands/dispatch_extensions.py",
    "apps/extensions/management/commands/dispatch_extension_coexistence.py",
    "apps/extensions/management/commands/import_workspace.py",
    "apps/extensions/management/commands/manage_extension.py",
    "apps/extensions/management/commands/purge_extension_payloads.py",
    "apps/extensions/management/commands/schedule_digest.py",
    "apps/extensions/management/commands/set_digest_consent.py",
)


def test_extension_image_carries_only_inert_registration():
    files = set(image_files(ROOT))
    assert set(EXTENSION_RUNTIME_SOURCES) <= files
    assert files.isdisjoint(EXTENSION_PRIVATE_SOURCES)


def test_extension_parent_directory_exception_is_not_an_inert_allowlist():
    ignore = (ROOT / ".dockerignore").read_text().splitlines()
    assert_image_boundary(ignore)
    ignore = [*ignore, "!apps/extensions/"]
    with pytest.raises(AssertionError, match="exact runtime allowlist"):
        assert_image_boundary(ignore)


@pytest.mark.parametrize(
    "dockerfile", ["Dockerfile", "Dockerfile.migrator", "Dockerfile.worker", "Dockerfile.push_worker"]
)
def test_every_docker_context_admits_upload_limits_and_required_preview_module(dockerfile):
    from dev.worker_boundary import worker_image_refusals

    files = image_files(ROOT, dockerfile)
    if "config/settings/base.py" in files:
        assert "config/upload_limits.py" in files
    if "config/deploy_wsgi.py" in files:
        assert "config/body_guard.py" in files
    if "apps/media/unfurl.py" in files:
        assert "apps/media/preview_guard.py" in files
    if dockerfile == "Dockerfile.worker":
        assert worker_image_refusals(files) == []


def test_worker_image_carries_the_complete_model_tree():
    from dev.worker_boundary import worker_image_refusals

    files = image_files(ROOT, "Dockerfile.worker")
    assert "apps/orgs/lifecycle_models.py" in files
    assert worker_image_refusals(files) == []
    assert any(
        "lifecycle_models" in error
        for error in worker_image_refusals(
            [path for path in files if path != "apps/orgs/lifecycle_models.py"]
        )
    )


PUSH_WORKER_IMPORT = """
import ast
import importlib
import os
import pathlib
import pkgutil
import sys
from unittest.mock import patch

import django

cwd = pathlib.Path.cwd().resolve()
django.setup()
from apps.notifications import dispatcher, providers, push
from apps.notifications.management.commands import dispatch_push

assert hasattr(dispatch_push, "Command")
assert hasattr(providers, "load_provider_registry_from_env")
assert hasattr(dispatcher, "dispatch_claim")
assert hasattr(push, "Result")

registry = providers.load_provider_registry_from_env(os.environ)
registry.close()

cmd = dispatch_push.Command()
parser = cmd.create_parser("manage.py", "dispatch_push")
parsed = parser.parse_args(["--key-file", "/run/secrets/vapid.pem", "--subject", "mailto:ops@kodera.io", "--max-jobs", "25"])
assert parsed.max_jobs == 25

# Exercise real Command.handle() inside the isolated image tree (empty outbox claim -> 0 jobs).
with patch.object(dispatch_push, "claim", return_value=None) as mocked_claim:
    cmd.handle(key_file=parsed.key_file, subject=parsed.subject, max_jobs=parsed.max_jobs)
    mocked_claim.assert_called_once()

# Verify no lazy/function-scoped imports inside push-worker runtime files point to modules
# that exist in the source tree (`ROOT`) but are omitted from the isolated image tree (`cwd`).
source_root = pathlib.Path(os.environ["PUSH_WORKER_TEST_SOURCE_ROOT"]).resolve()
runtime_paths = (
    "apps/notifications/management/commands/dispatch_push.py",
    "apps/notifications/dispatcher.py",
    "apps/notifications/providers.py",
    "apps/notifications/push.py",
    "apps/notifications/validation.py",
    "apps/media/outbound.py",
    "apps/media/preview_guard.py",
    "core/sealing.py",
    "core/logs.py",
)
for rel in runtime_paths:
    tree = ast.parse((cwd / rel).read_text())
    pkg_parts = rel.removesuffix(".py").split("/")[:-1]
    for node in ast.walk(tree):
        candidates: list[str] = []
        if isinstance(node, ast.Import):
            candidates.extend(alias.name for alias in node.names)
        elif isinstance(node, ast.ImportFrom):
            if node.level > 0:
                base = pkg_parts[: len(pkg_parts) - (node.level - 1)]
                mod = ".".join([*base, node.module]) if node.module else ".".join(base)
            else:
                mod = node.module or ""
            if mod:
                candidates.append(mod)
                for alias in node.names:
                    if alias.name != "*":
                        candidates.append(f"{mod}.{alias.name}")
        for target in candidates:
            if target.startswith(("apps.", "core.", "config.", "services.")) or target in {"apps", "core", "config", "services"}:
                p = target.replace(".", "/")
                exists_in_src = (source_root / f"{p}.py").is_file() or (source_root / p / "__init__.py").is_file()
                if exists_in_src:
                    assert (cwd / f"{p}.py").is_file() or (cwd / p / "__init__.py").is_file(), (
                        f"import {target!r} in {rel} exists in source tree but is missing from push-worker image"
                    )

for root_pkg in ("apps", "core", "services"):
    pkg = importlib.import_module(root_pkg)
    for modinfo in pkgutil.walk_packages(pkg.__path__, prefix=f"{root_pkg}."):
        importlib.import_module(modinfo.name)

for name, mod in list(sys.modules.items()):
    if name.startswith(("apps.", "core.", "config.", "services.")) or name in {"apps", "core", "config", "services"}:
        mod_file = getattr(mod, "__file__", None)
        if mod_file is not None:
            resolved = pathlib.Path(mod_file).resolve()
            assert resolved.is_relative_to(cwd), f"module {name} leaked from outside image tree: {resolved}"
        assert not name.endswith((".wsgi", ".asgi", ".urls")), f"HTTP module loaded: {name}"
    assert not (
        name == "core.staff_api"
        or name.startswith("core.staff_api.")
        or name == "worker"
        or name.startswith("worker.")
    ), f"forbidden module loaded: {name}"

print("push-worker-ok")
"""


def _parse_dockerfile_instructions(text: str) -> list[tuple[str, str]]:
    logical_lines: list[str] = []
    buf = ""
    for raw in text.splitlines():
        stripped = raw.strip()
        if not stripped or stripped.startswith("#"):
            continue
        if stripped.endswith("\\"):
            buf += stripped[:-1] + " "
        else:
            logical_lines.append((buf + stripped).strip())
            buf = ""
    if buf.strip():
        logical_lines.append(buf.strip())
    parsed: list[tuple[str, str]] = []
    for line in logical_lines:
        parts = line.split(None, 1)
        parsed.append((parts[0].upper(), parts[1] if len(parts) > 1 else ""))
    return parsed


def test_push_worker_image_boundary_and_isolated_import(tmp_path):
    dockerfile_text = (ROOT / "Dockerfile.push_worker").read_text()
    instructions = _parse_dockerfile_instructions(dockerfile_text)
    from_args = [arg for op, arg in instructions if op == "FROM"]
    assert len(from_args) == 3
    for arg in from_args:
        assert "@sha256:" in arg, f"unpinned FROM image: {arg}"
    user_args = [arg for op, arg in instructions if op == "USER"]
    assert user_args and user_args[-1] == "10001:10001"
    entrypoint_args = [arg for op, arg in instructions if op == "ENTRYPOINT"]
    assert entrypoint_args == ['["python", "manage.py", "dispatch_push"]']
    cmd_args = [arg for op, arg in instructions if op == "CMD"]
    assert cmd_args == ['["--help"]']
    env_blob = " ".join(arg for op, arg in instructions if op == "ENV")
    assert "DJANGO_SETTINGS_MODULE=config.settings.deploy_push_worker" in env_blob
    assert "keycloak" not in " ".join(arg for _, arg in instructions).lower()
    assert "kcadm" not in " ".join(arg for _, arg in instructions).lower()

    files = set(image_files(ROOT, "Dockerfile.push_worker"))
    assert {
        "manage.py",
        "config/settings/deploy_push_worker.py",
        "apps/notifications/management/commands/dispatch_push.py",
        "apps/notifications/providers.py",
        "apps/notifications/dispatcher.py",
        "apps/notifications/push.py",
        "apps/media/outbound.py",
        "core/logs.py",
    } <= files

    # Exact allowlist on config/settings/* so new deploy profiles cannot leak in.
    settings_files = {p for p in files if p.startswith("config/settings/")}
    assert settings_files == {
        "config/settings/__init__.py",
        "config/settings/base.py",
        "config/settings/deploy_push_worker.py",
    }, f"unexpected settings in push worker: {settings_files}"

    # Exact allowlist on core/api/* (pagination helper only; zero HTTP edge/middleware/errors).
    core_api_files = {p for p in files if p.startswith("core/api/")}
    assert core_api_files == {
        "core/api/__init__.py",
        "core/api/pagination.py",
    }, f"unexpected core/api modules in push worker: {core_api_files}"

    forbidden_suffixes = (
        "urls.py",
        "wsgi.py",
        "asgi.py",
        "views.py",
        "serializers.py",
        "permissions.py",
        "guest_http.py",
        "keycloak.py",
        "webhooks.py",
        "admin.py",
        "forms.py",
        "conftest.py",
        "factories.py",
    )
    for path in files:
        assert not path.startswith(
            (
                "worker/",
                "matrix_session/",
                "room_access/",
                "tenant_agent/",
                "dev/",
                "tests/",
                "core/staff_api/",
            )
        ), path
        assert not (path.startswith("apps/") and "/api/" in path), (
            f"HTTP API module leaked into push worker: {path}"
        )
        assert not path.endswith(forbidden_suffixes), f"forbidden module leaked into push worker: {path}"
        assert "/migrations/" not in path, f"migration leaked into push worker: {path}"
        if "/management/commands/" in path:
            assert path in {
                "apps/notifications/management/commands/__init__.py",
                "apps/notifications/management/commands/dispatch_push.py",
            }, f"non-push management command leaked into push worker: {path}"

    # Verify the isolated image tree boots Django under deploy_push_worker, loads providers,
    # validates CLI flags, and runs `manage.py dispatch_push --help` + `manage.py check`.
    import base64

    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat

    image_tree(ROOT, tmp_path, "Dockerfile.push_worker")
    vapid_pub_bytes = (
        ec.generate_private_key(ec.SECP256R1())
        .public_key()
        .public_bytes(Encoding.X962, PublicFormat.UncompressedPoint)
    )
    vapid_pub = base64.urlsafe_b64encode(vapid_pub_bytes).rstrip(b"=").decode("ascii")
    env = {
        "PATH": os.environ.get("PATH", ""),
        "PYTHONDONTWRITEBYTECODE": "1",
        "DJANGO_SETTINGS_MODULE": "config.settings.deploy_push_worker",
        "DATABASE_URL": "postgresql://kodera_push:synthetic-test-only@db.internal:5432/kodera_server",
        "KODERA_NOTIFICATION_SEAL_KEY": base64.b64encode(b"k" * 32).decode("ascii"),
        "KODERA_PUSH_VAPID_PUBLIC_KEY": vapid_pub,
        "PUSH_WORKER_TEST_SOURCE_ROOT": str(ROOT),
    }
    imported = subprocess.run(  # noqa: S603 - fixed interpreter and inline script
        [sys.executable, "-c", PUSH_WORKER_IMPORT],
        cwd=tmp_path,
        env=env,
        capture_output=True,
        text=True,
        timeout=60,
        check=False,
    )
    assert imported.returncode == 0, imported.stderr[-2500:]
    assert imported.stdout.strip().splitlines() == [
        "Processed 0 push outbox jobs",
        "push-worker-ok",
    ]

    help_run = subprocess.run(  # noqa: S603 - fixed interpreter and isolated manage.py
        [sys.executable, "manage.py", "dispatch_push", "--help"],
        cwd=tmp_path,
        env=env,
        capture_output=True,
        text=True,
        timeout=60,
        check=False,
    )
    assert help_run.returncode == 0, help_run.stderr[-2500:]
    assert "--key-file" in help_run.stdout and "--subject" in help_run.stdout

    check_run = subprocess.run(  # noqa: S603 - fixed interpreter and isolated manage.py
        [sys.executable, "manage.py", "check", "--tag", "security", "--tag", "caches"],
        cwd=tmp_path,
        env=env,
        capture_output=True,
        text=True,
        timeout=60,
        check=False,
    )
    assert check_run.returncode == 0, check_run.stderr[-2500:]


# ------------------------------------------------ the Matrix session exchange (ADR-0027) ----

MATRIX_SESSION_IMPORT = """
import importlib
import pathlib
import pkgutil
import sys

import matrix_session

root = pathlib.Path(matrix_session.__file__).parent
assert root.is_relative_to(pathlib.Path.cwd()), root
names = sorted(info.name for info in pkgutil.iter_modules([str(root)]))
for name in names:
    importlib.import_module("matrix_session." + name)
# No Django, no Core application, no development or operator code, no other service.
outside = {"django", "rest_framework", "apps", "core", "config", "dev", "tests", "worker"}
outside |= {"room_access", "tenant_agent"}
forbidden = sorted(name for name in sys.modules if name.split(".")[0] in outside)
assert forbidden == [], forbidden
print(",".join(names))
"""


def test_every_matrix_session_module_is_allowlisted_for_the_image():
    modules = sorted(path.name for path in (ROOT / "matrix_session").glob("*.py"))
    ignore = (ROOT / ".dockerignore").read_text().splitlines()
    assert (
        sorted(
            line.removeprefix("!matrix_session/")
            for line in ignore
            if line.startswith("!matrix_session/")
        )
        == modules
    ), "a matrix_session module is missing from, or stale in, the image allowlist"
    assert "COPY matrix_session/ ./matrix_session/" in (ROOT / "Dockerfile").read_text()


def test_matrix_session_imports_from_the_image_alone(tmp_path):
    files = image_tree(ROOT, tmp_path)
    assert {f"matrix_session/{name}" for name in ("__main__.py", "agent_client.py")} <= set(files)
    assert not (tmp_path / "dev").exists() and not (tmp_path / "tests").exists()
    environment = {"PATH": os.environ.get("PATH", ""), "PYTHONDONTWRITEBYTECODE": "1"}
    imported = subprocess.run(  # noqa: S603 - a fixed interpreter and script
        [sys.executable, "-c", MATRIX_SESSION_IMPORT],
        cwd=tmp_path,
        env=environment,
        capture_output=True,
        text=True,
        timeout=60,
        check=False,
    )
    assert imported.returncode == 0, imported.stderr[-2000:]
    assert imported.stdout.strip().split(",") == [
        "__main__",
        "agent_client",
        "config",
        "device",
        "id_token",
        "jwks",
        "limits",
        "logging",
        "problems",
        "server",
        "synapse_login",
    ]
    # The entry point starts from the image's files: with no issuer it stops before listening.
    started = subprocess.run(  # noqa: S603 - a fixed interpreter and module
        [sys.executable, "-m", "matrix_session"],
        cwd=tmp_path,
        env=environment,
        capture_output=True,
        text=True,
        timeout=60,
        check=False,
    )
    assert started.returncode == 2, started.stderr[-2000:]
    assert "MATRIX_SESSION_ISSUER names exactly one issuer" in started.stderr
    assert "Traceback" not in started.stderr


def test_matrix_session_image_import_fails_without_a_module(tmp_path):
    image_tree(ROOT, tmp_path)
    (tmp_path / "matrix_session/agent_client.py").unlink()
    imported = subprocess.run(  # noqa: S603 - a fixed interpreter and script
        [sys.executable, "-c", MATRIX_SESSION_IMPORT],
        cwd=tmp_path,
        env={"PATH": os.environ.get("PATH", ""), "PYTHONDONTWRITEBYTECODE": "1"},
        capture_output=True,
        text=True,
        timeout=60,
        check=False,
    )
    assert imported.returncode != 0
    assert "No module named 'matrix_session.agent_client'" in imported.stderr
