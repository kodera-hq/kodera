"""Scoped sponsored principals and declarative automation with retained scope guards."""

import django.db.models.deletion
from django.db import migrations, models

import core.db.ids


class Migration(migrations.Migration):
    dependencies = [
        ("extensions", "0017_matrix_coexistence_bridge"),
        ("orgs", "0043_matrix_erasure_v1_completion_guard"),
        ("workspaces", "0024_matrix_v12_room_id_guards"),
    ]

    operations = [
        migrations.RunSQL(
            sql="SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';",
            reverse_sql="SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';",
        ),
        migrations.CreateModel(
            name="AgentPrincipal",
            fields=[
                (
                    "id",
                    models.UUIDField(
                        default=core.db.ids.new_uuid7,
                        editable=False,
                        primary_key=True,
                        serialize=False,
                    ),
                ),
                ("created_at", models.DateTimeField(auto_now_add=True)),
                ("updated_at", models.DateTimeField(auto_now=True)),
                ("slug", models.CharField(max_length=63)),
                ("display_name", models.CharField(max_length=80)),
                ("description", models.CharField(blank=True, default="", max_length=280)),
                ("allowed_scopes", models.JSONField(default=list)),
                ("allowed_channel_ids", models.JSONField(default=list)),
                ("rate_limit_per_minute", models.PositiveSmallIntegerField(default=60)),
                ("window_started_at", models.DateTimeField(blank=True, null=True)),
                ("window_request_count", models.PositiveSmallIntegerField(default=0)),
                ("token_prefix", models.CharField(max_length=24)),
                ("token_sha256", models.CharField(max_length=64, unique=True)),
                ("last_used_at", models.DateTimeField(blank=True, null=True)),
                ("revoked_at", models.DateTimeField(blank=True, null=True)),
                (
                    "organisation",
                    models.ForeignKey(
                        on_delete=django.db.models.deletion.RESTRICT,
                        related_name="+",
                        to="orgs.organisation",
                    ),
                ),
                (
                    "sponsor_membership",
                    models.ForeignKey(
                        on_delete=django.db.models.deletion.RESTRICT,
                        related_name="+",
                        to="orgs.membership",
                    ),
                ),
                (
                    "workspace",
                    models.ForeignKey(
                        on_delete=django.db.models.deletion.RESTRICT,
                        related_name="agent_principals",
                        to="workspaces.workspace",
                    ),
                ),
            ],
            options={
                "db_table": "extensions_agentprincipal",
                "constraints": [
                    models.UniqueConstraint(
                        condition=models.Q(("revoked_at__isnull", True)),
                        fields=("workspace", "slug"),
                        name="extension_agent_slug_active_once",
                    ),
                    models.CheckConstraint(
                        condition=models.Q(("slug__regex", "^[a-z0-9][a-z0-9-]{0,61}[a-z0-9]$")),
                        name="extension_agent_slug_shape",
                    ),
                    models.CheckConstraint(
                        condition=models.Q(
                            ("rate_limit_per_minute__gte", 1), ("rate_limit_per_minute__lte", 600)
                        ),
                        name="extension_agent_rate_limit",
                    ),
                    models.CheckConstraint(
                        condition=models.Q(("token_sha256__regex", "^[a-f0-9]{64}$")),
                        name="extension_agent_digest",
                    ),
                ],
            },
        ),
        migrations.CreateModel(
            name="CommunityAutomationRule",
            fields=[
                (
                    "id",
                    models.UUIDField(
                        default=core.db.ids.new_uuid7,
                        editable=False,
                        primary_key=True,
                        serialize=False,
                    ),
                ),
                ("created_at", models.DateTimeField(auto_now_add=True)),
                ("updated_at", models.DateTimeField(auto_now=True)),
                ("name", models.CharField(max_length=80)),
                ("kind", models.CharField(max_length=24)),
                ("enabled", models.BooleanField(default=True)),
                ("config", models.JSONField(default=dict)),
                ("revoked_at", models.DateTimeField(blank=True, null=True)),
                (
                    "channel",
                    models.ForeignKey(
                        blank=True,
                        null=True,
                        on_delete=django.db.models.deletion.RESTRICT,
                        related_name="+",
                        to="workspaces.channel",
                    ),
                ),
                (
                    "creator",
                    models.ForeignKey(
                        on_delete=django.db.models.deletion.RESTRICT,
                        related_name="+",
                        to="orgs.membership",
                    ),
                ),
                (
                    "organisation",
                    models.ForeignKey(
                        on_delete=django.db.models.deletion.RESTRICT,
                        related_name="+",
                        to="orgs.organisation",
                    ),
                ),
                (
                    "workspace",
                    models.ForeignKey(
                        on_delete=django.db.models.deletion.RESTRICT,
                        related_name="community_automation_rules",
                        to="workspaces.workspace",
                    ),
                ),
            ],
            options={
                "db_table": "extensions_communityautomationrule",
                "constraints": [
                    models.CheckConstraint(
                        condition=models.Q(
                            (
                                "kind__in",
                                ("onboarding", "moderation", "scheduled_digest", "slash_command"),
                            )
                        ),
                        name="extension_automation_kind",
                    ),
                    models.UniqueConstraint(
                        models.F("workspace"),
                        models.F("config__command"),
                        condition=models.Q(("kind", "slash_command"), ("revoked_at__isnull", True)),
                        name="extension_automation_command_once",
                    ),
                ],
            },
        ),
        migrations.RunSQL(
            sql="""CREATE OR REPLACE FUNCTION extension_erasure_allowed(p_org uuid) RETURNS boolean LANGUAGE sql SET search_path=pg_catalog,public AS $$
 SELECT p_org IS NOT NULL AND current_user=pg_get_userbyid((SELECT relowner FROM pg_class WHERE oid='public.extensions_installation'::regclass))
 AND EXISTS(SELECT 1 FROM public.extensions_workspacecutoff WHERE organisation_id=p_org)
 AND NOT EXISTS(SELECT 1 FROM public.extensions_installation i JOIN public.workspaces_workspace w ON w.id=i.workspace_id WHERE w.organisation_id=p_org AND i.revoked_at IS NULL)
 AND NOT EXISTS(SELECT 1 FROM public.extensions_delivery d JOIN public.extensions_installation i ON i.id=d.installation_id JOIN public.workspaces_workspace w ON w.id=i.workspace_id WHERE w.organisation_id=p_org AND (d.purged_at IS NULL OR octet_length(d.event)<>0))
 AND NOT EXISTS(SELECT 1 FROM public.extensions_coexistencebridge b JOIN public.workspaces_workspace w ON w.id=b.workspace_id WHERE w.organisation_id=p_org AND (b.revoked_at IS NULL OR octet_length(b.sealed_signing_secret)<>0))
 AND NOT EXISTS(SELECT 1 FROM public.extensions_coexistencereplayguard g JOIN public.extensions_coexistencebridge b ON b.id=g.bridge_id JOIN public.workspaces_workspace w ON w.id=b.workspace_id WHERE w.organisation_id=p_org AND g.sanitized_payload IS NOT NULL)
 AND NOT EXISTS(SELECT 1 FROM public.extensions_importedobject o JOIN public.workspaces_workspace w ON w.id=o.workspace_id WHERE w.organisation_id=p_org AND o.replay_payload IS NOT NULL)
 AND NOT EXISTS(SELECT 1 FROM public.extensions_extensionmarketplacelisting l WHERE l.organisation_id=p_org AND l.revoked_at IS NULL)
 AND NOT EXISTS(SELECT 1 FROM public.extensions_marketplaceentitlement e WHERE e.organisation_id=p_org AND (e.state NOT IN ('revoked','refunded') OR e.revoked_at IS NULL OR octet_length(e.sealed_signing_secret)<>0))
 AND NOT EXISTS(SELECT 1 FROM public.extensions_agentprincipal WHERE organisation_id=p_org AND revoked_at IS NULL)
 AND NOT EXISTS(SELECT 1 FROM public.extensions_communityautomationrule WHERE organisation_id=p_org AND revoked_at IS NULL)
 AND NOT EXISTS(SELECT 1 FROM public.extensions_widgetactionreceipt r WHERE r.organisation_id=p_org AND r.response_card IS NOT NULL);
$$;
REVOKE ALL ON FUNCTION extension_erasure_allowed(uuid) FROM PUBLIC;

CREATE OR REPLACE FUNCTION extension_scope_guard() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$
DECLARE org uuid; workspace uuid; old_json jsonb; actor_person uuid; has_cutoff boolean;
BEGIN
 IF TG_OP='DELETE' THEN
  old_json:=to_jsonb(OLD);
  IF TG_TABLE_NAME IN ('extensions_installation','extensions_importbatch','extensions_importedobject','extensions_coexistencebridge') THEN
   SELECT organisation_id INTO org FROM public.workspaces_workspace WHERE id=(old_json->>'workspace_id')::uuid;
  ELSIF TG_TABLE_NAME IN ('extensions_extensionmarketplacelisting','extensions_marketplaceentitlement','extensions_agentprincipal','extensions_communityautomationrule') THEN
   org:=(old_json->>'organisation_id')::uuid;
  ELSIF TG_TABLE_NAME='extensions_widgetactionreceipt' THEN
   IF (old_json->>'expires_at')::timestamptz<=statement_timestamp() THEN
    RETURN OLD;
   END IF;
   org:=(old_json->>'organisation_id')::uuid;
  ELSIF TG_TABLE_NAME='extensions_coexistencereplayguard' THEN
   IF (old_json->>'expires_at')::timestamptz<=statement_timestamp() THEN
    RETURN OLD;
   END IF;
   SELECT w.organisation_id INTO org FROM public.extensions_coexistencebridge b JOIN public.workspaces_workspace w ON w.id=b.workspace_id WHERE b.id=(old_json->>'bridge_id')::uuid;
  ELSIF TG_TABLE_NAME='extensions_delivery' THEN
   SELECT w.organisation_id INTO org FROM public.extensions_installation i JOIN public.workspaces_workspace w ON w.id=i.workspace_id WHERE i.id=(old_json->>'installation_id')::uuid;
  ELSIF TG_TABLE_NAME='extensions_deliveryattempt' THEN
   SELECT w.organisation_id INTO org FROM public.extensions_delivery d JOIN public.extensions_installation i ON i.id=d.installation_id JOIN public.workspaces_workspace w ON w.id=i.workspace_id WHERE d.id=(old_json->>'delivery_id')::uuid;
  ELSIF TG_TABLE_NAME='extensions_digestconsent' THEN
   SELECT organisation_id INTO org FROM public.orgs_membership WHERE id=(old_json->>'membership_id')::uuid;
  ELSIF TG_TABLE_NAME='extensions_digestjob' THEN
   SELECT m.organisation_id INTO org FROM public.extensions_digestconsent c JOIN public.orgs_membership m ON m.id=c.membership_id WHERE c.id=(old_json->>'consent_id')::uuid;
  END IF;
  IF NOT public.extension_erasure_allowed(org) THEN
   RAISE EXCEPTION 'Extension evidence is retained before authorized cutoff and payload purge' USING ERRCODE='23514'; END IF;
  RETURN OLD;
 END IF;


 IF TG_TABLE_NAME IN ('extensions_agentprincipal','extensions_communityautomationrule') THEN
  SELECT organisation_id INTO org FROM public.workspaces_workspace WHERE id=NEW.workspace_id;
  IF org IS NULL OR NEW.organisation_id IS DISTINCT FROM org THEN
   RAISE EXCEPTION 'Automation workspace scope invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' AND (NEW.id<>OLD.id OR NEW.created_at<>OLD.created_at OR NEW.organisation_id<>OLD.organisation_id OR NEW.workspace_id<>OLD.workspace_id
    OR (OLD.revoked_at IS NOT NULL AND (to_jsonb(OLD)-'updated_at') IS DISTINCT FROM (to_jsonb(NEW)-'updated_at'))) THEN
   RAISE EXCEPTION 'Automation identity immutable' USING ERRCODE='23514'; END IF;
  IF NEW.revoked_at IS NULL AND (EXISTS(SELECT 1 FROM public.extensions_workspacecutoff WHERE organisation_id=org)
    OR EXISTS(SELECT 1 FROM public.orgs_privacyerasure WHERE organisation_reference=org)) THEN
   RAISE EXCEPTION 'durable erasure cutoff refuses write' USING ERRCODE='23514'; END IF;
  IF TG_TABLE_NAME='extensions_agentprincipal' THEN
   IF NOT EXISTS(SELECT 1 FROM public.orgs_membership WHERE id=NEW.sponsor_membership_id AND organisation_id=org)
    OR (TG_OP='INSERT' AND NOT EXISTS(SELECT 1 FROM public.orgs_membership WHERE id=NEW.sponsor_membership_id AND organisation_id=org AND state='active' AND role IN ('org_owner','org_admin'))) THEN
    RAISE EXCEPTION 'Agent sponsor scope invalid' USING ERRCODE='23514'; END IF;
   IF TG_OP='UPDATE' AND (NEW.sponsor_membership_id<>OLD.sponsor_membership_id OR NEW.slug<>OLD.slug) THEN
    RAISE EXCEPTION 'Agent sponsor identity immutable' USING ERRCODE='23514'; END IF;
   IF jsonb_typeof(NEW.allowed_scopes)<>'array' OR jsonb_array_length(NEW.allowed_scopes) NOT BETWEEN 1 AND 8
    OR EXISTS(SELECT 1 FROM jsonb_array_elements_text(NEW.allowed_scopes) s WHERE s NOT IN ('messages:read','messages:write','threads:write','channels:read','docs:read','docs:write','ephemeral:write','commands:register'))
    OR jsonb_typeof(NEW.allowed_channel_ids)<>'array' OR jsonb_array_length(NEW.allowed_channel_ids) NOT BETWEEN 1 AND 50 THEN
    RAISE EXCEPTION 'Agent grants invalid' USING ERRCODE='23514'; END IF;
   IF TG_OP='INSERT' OR NEW.allowed_channel_ids IS DISTINCT FROM OLD.allowed_channel_ids THEN
    IF (SELECT count(*) FROM public.workspaces_channel c WHERE c.workspace_id=NEW.workspace_id AND NOT c.is_confidential
      AND c.id::text IN (SELECT jsonb_array_elements_text(NEW.allowed_channel_ids))
      AND NOT EXISTS(SELECT 1 FROM public.e2ee_room r WHERE r.channel_id=c.id))<>jsonb_array_length(NEW.allowed_channel_ids) THEN
     RAISE EXCEPTION 'Agent channel scope invalid' USING ERRCODE='23514'; END IF;
   END IF;
  ELSE
   IF NOT EXISTS(SELECT 1 FROM public.orgs_membership WHERE id=NEW.creator_id AND organisation_id=org)
    OR (NEW.channel_id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM public.workspaces_channel WHERE id=NEW.channel_id AND workspace_id=NEW.workspace_id)) THEN
    RAISE EXCEPTION 'Automation creator or channel scope invalid' USING ERRCODE='23514'; END IF;
   IF NEW.revoked_at IS NULL AND NEW.channel_id IS NOT NULL AND (
     EXISTS(SELECT 1 FROM public.workspaces_channel WHERE id=NEW.channel_id AND is_confidential)
     OR EXISTS(SELECT 1 FROM public.e2ee_room WHERE channel_id=NEW.channel_id)) THEN
    RAISE EXCEPTION 'Automation confidential channel forbidden' USING ERRCODE='23514'; END IF;
   IF TG_OP='UPDATE' AND (NEW.creator_id<>OLD.creator_id OR NEW.kind<>OLD.kind) THEN
    RAISE EXCEPTION 'Automation creator identity immutable' USING ERRCODE='23514'; END IF;
   IF jsonb_typeof(NEW.config)<>'object' OR octet_length(NEW.config::text)>16384 THEN
    RAISE EXCEPTION 'Automation configuration bound invalid' USING ERRCODE='23514'; END IF;
  END IF;
 ELSIF TG_TABLE_NAME='extensions_installation' THEN
  SELECT organisation_id INTO org FROM public.workspaces_workspace WHERE id=NEW.workspace_id;
  IF NOT EXISTS(SELECT 1 FROM public.orgs_membership WHERE id=NEW.creator_id AND organisation_id=org) THEN
   RAISE EXCEPTION 'Extension creator workspace binding invalid' USING ERRCODE='23514'; END IF;
  IF jsonb_typeof(NEW.events)<>'array' OR jsonb_array_length(NEW.events)>9 OR jsonb_array_length(NEW.events)=0
   OR EXISTS(SELECT 1 FROM jsonb_array_elements_text(NEW.events) AS e(value)
      WHERE value IS NULL OR value NOT IN ('command.invoked','message.created','message.deleted','release.published','ci.workflow_failed','incident.opened','incident.acknowledged','incident.resolved','widget.action')) THEN
   RAISE EXCEPTION 'Extension event grant invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' THEN
   IF NEW.workspace_id<>OLD.workspace_id OR NEW.creator_id<>OLD.creator_id OR NEW.endpoint<>OLD.endpoint OR NEW.events<>OLD.events
    OR (OLD.revoked_at IS NOT NULL AND to_jsonb(OLD) IS DISTINCT FROM to_jsonb(NEW)) THEN
    RAISE EXCEPTION 'Extension installation binding immutable' USING ERRCODE='23514'; END IF;
   IF NEW.generation<>OLD.generation AND (NEW.previous_generation IS DISTINCT FROM OLD.generation OR NEW.grace_expires_at<=statement_timestamp()
      OR NEW.grace_expires_at>statement_timestamp()+interval '1 day' OR OLD.grace_expires_at>statement_timestamp()) THEN
    RAISE EXCEPTION 'Extension rotation grace invalid' USING ERRCODE='23514'; END IF;
  END IF;
 ELSIF TG_TABLE_NAME='extensions_delivery' THEN
  IF NEW.event_key !~ '^[a-f0-9]{64}$' OR NEW.expires_at>NEW.created_at+interval '7 days' THEN
   RAISE EXCEPTION 'Extension payload expiry or key digest invalid' USING ERRCODE='23514'; END IF;
  IF NEW.purged_at IS NULL THEN
   IF octet_length(NEW.event)=0 OR octet_length(NEW.event)>131072 OR encode(sha256(NEW.event),'hex')<>NEW.event_sha256 THEN
    RAISE EXCEPTION 'Extension event digest invalid' USING ERRCODE='23514'; END IF;
  ELSE
   IF octet_length(NEW.event)<>0 OR NEW.purged_at<NEW.expires_at OR NEW.expires_at>statement_timestamp()
    OR NEW.state NOT IN ('delivered','dead_letter','obsolete') OR NEW.lease_id IS NOT NULL OR NEW.lease_expires_at IS NOT NULL THEN
    RAISE EXCEPTION 'Extension payload purge fence invalid' USING ERRCODE='23514'; END IF;
  END IF;
  IF TG_OP='UPDATE' AND (NEW.installation_id<>OLD.installation_id OR NEW.installation_version<>OLD.installation_version
    OR NEW.event_key<>OLD.event_key OR NEW.event_sha256<>OLD.event_sha256 OR NEW.created_at<>OLD.created_at OR NEW.expires_at>OLD.expires_at
    OR (OLD.purged_at IS NOT NULL AND (to_jsonb(OLD)-'updated_at') IS DISTINCT FROM (to_jsonb(NEW)-'updated_at'))
    OR (NEW.event<>OLD.event AND NOT (OLD.purged_at IS NULL AND NEW.purged_at IS NOT NULL AND octet_length(NEW.event)=0 AND OLD.expires_at<=statement_timestamp()))
    OR (OLD.state IN ('delivered','dead_letter','obsolete') AND
       (to_jsonb(OLD)-ARRAY['expires_at','event','purged_at','updated_at']) IS DISTINCT FROM
       (to_jsonb(NEW)-ARRAY['expires_at','event','purged_at','updated_at']))) THEN
   RAISE EXCEPTION 'Extension event evidence immutable' USING ERRCODE='23514'; END IF;
 ELSIF TG_TABLE_NAME='extensions_deliveryattempt' THEN
  IF TG_OP='UPDATE' AND ((to_jsonb(OLD)-ARRAY['outcome','response_status','updated_at']) IS DISTINCT FROM
     (to_jsonb(NEW)-ARRAY['outcome','response_status','updated_at']) OR OLD.outcome<>'started') THEN
   RAISE EXCEPTION 'Extension attempt evidence immutable' USING ERRCODE='23514'; END IF;
 ELSIF TG_TABLE_NAME='extensions_importbatch' THEN
  SELECT organisation_id INTO org FROM public.workspaces_workspace WHERE id=NEW.workspace_id;
  IF NEW.archive_sha256 !~ '^[a-f0-9]{64}$' OR octet_length(NEW.report::text)>1000000
    OR NOT EXISTS(SELECT 1 FROM public.orgs_membership WHERE id=NEW.creator_id AND organisation_id=org) THEN
   RAISE EXCEPTION 'Extension import batch binding invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' AND (to_jsonb(OLD)-ARRAY['report','state','updated_at']) IS DISTINCT FROM (to_jsonb(NEW)-ARRAY['report','state','updated_at']) THEN
   RAISE EXCEPTION 'Extension import source immutable' USING ERRCODE='23514'; END IF;
 ELSIF TG_TABLE_NAME='extensions_importedobject' THEN
  IF NEW.source_sha256 !~ '^[a-f0-9]{64}$'
   OR (NEW.document_id IS NULL AND NEW.channel_id IS NULL)
   OR (NEW.document_id IS NOT NULL AND NEW.channel_id IS NOT NULL)
   OR (NEW.document_id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM public.docs_document WHERE id=NEW.document_id AND workspace_id=NEW.workspace_id))
   OR (NEW.channel_id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM public.workspaces_channel WHERE id=NEW.channel_id AND workspace_id=NEW.workspace_id AND NOT is_confidential))
   OR (NEW.matrix_txn_id IS NOT NULL AND NEW.matrix_txn_id !~ '^kodera-imp-[0-9a-f]{32}$')
   OR (NEW.replay_payload IS NOT NULL AND octet_length(NEW.replay_payload::text)>262144)
   OR NOT EXISTS(SELECT 1 FROM public.extensions_importbatch WHERE id=NEW.batch_id AND workspace_id=NEW.workspace_id AND source=NEW.source)
   OR (NEW.collection_id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM public.docs_collection WHERE id=NEW.collection_id AND workspace_id=NEW.workspace_id)) THEN
   RAISE EXCEPTION 'Extension imported object workspace binding invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' THEN
   IF (to_jsonb(OLD)-'updated_at') IS NOT DISTINCT FROM (to_jsonb(NEW)-'updated_at') THEN
    RETURN NEW;
   END IF;
   IF OLD.document_id IS NOT NULL
    OR OLD.replay_state<>'queued_matrix'
    OR NEW.replay_state NOT IN ('replayed','obsolete')
    OR (to_jsonb(OLD)-ARRAY['replay_state','matrix_event_id','replay_payload','updated_at']) IS DISTINCT FROM
       (to_jsonb(NEW)-ARRAY['replay_state','matrix_event_id','replay_payload','updated_at']) THEN
    RAISE EXCEPTION 'Extension imported source evidence immutable' USING ERRCODE='23514';
   END IF;
  END IF;
 ELSIF TG_TABLE_NAME='extensions_coexistencebridge' THEN
  SELECT organisation_id INTO org FROM public.workspaces_workspace WHERE id=NEW.workspace_id;
  IF TG_OP='INSERT' AND (EXISTS(SELECT 1 FROM public.extensions_workspacecutoff WHERE organisation_id=org)
   OR (to_regclass('public.orgs_privacyerasure') IS NOT NULL AND EXISTS(SELECT 1 FROM public.orgs_privacyerasure WHERE organisation_reference=org))) THEN
   RAISE EXCEPTION 'durable erasure cutoff refuses write' USING ERRCODE='23514'; END IF;
  IF NOT EXISTS(SELECT 1 FROM public.orgs_membership WHERE id=NEW.creator_id AND organisation_id=org)
   OR NOT EXISTS(SELECT 1 FROM public.workspaces_channel WHERE id=NEW.channel_id AND workspace_id=NEW.workspace_id AND NOT is_confidential)
   OR (NEW.revoked_at IS NULL AND octet_length(NEW.sealed_signing_secret)<29)
   OR (NEW.revoked_at IS NOT NULL AND octet_length(NEW.sealed_signing_secret)<>0) THEN
   RAISE EXCEPTION 'Extension coexistence bridge binding invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' THEN
   IF NEW.workspace_id<>OLD.workspace_id OR NEW.channel_id<>OLD.channel_id OR NEW.creator_id<>OLD.creator_id
    OR NEW.source<>OLD.source OR NEW.external_workspace_id<>OLD.external_workspace_id
    OR NEW.external_channel_id<>OLD.external_channel_id OR NEW.outbound_endpoint<>OLD.outbound_endpoint THEN
    RAISE EXCEPTION 'resource authority binding immutable' USING ERRCODE='23514'; END IF;
   IF (OLD.revoked_at IS NOT NULL AND (to_jsonb(OLD)-'updated_at') IS DISTINCT FROM (to_jsonb(NEW)-'updated_at'))
    OR (NEW.revoked_at IS NULL AND NEW.sealed_signing_secret<>OLD.sealed_signing_secret) THEN
    RAISE EXCEPTION 'Extension coexistence bridge binding immutable' USING ERRCODE='23514'; END IF;
  END IF;
 ELSIF TG_TABLE_NAME='extensions_coexistencereplayguard' THEN
  SELECT w.organisation_id INTO org FROM public.extensions_coexistencebridge b JOIN public.workspaces_workspace w ON w.id=b.workspace_id WHERE b.id=NEW.bridge_id;
  IF org IS NULL THEN
   RAISE EXCEPTION 'Extension coexistence replay scope invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='INSERT' AND (EXISTS(SELECT 1 FROM public.extensions_workspacecutoff WHERE organisation_id=org)
   OR (to_regclass('public.orgs_privacyerasure') IS NOT NULL AND EXISTS(SELECT 1 FROM public.orgs_privacyerasure WHERE organisation_reference=org))) THEN
   RAISE EXCEPTION 'durable erasure cutoff refuses write' USING ERRCODE='23514'; END IF;
  IF NEW.expires_at>NEW.created_at+interval '7 days'
   OR (NEW.sanitized_payload IS NOT NULL AND octet_length(NEW.sanitized_payload::text)>262144) THEN
   RAISE EXCEPTION 'Extension coexistence replay TTL invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' AND (NEW.bridge_id<>OLD.bridge_id OR NEW.external_event_id<>OLD.external_event_id
   OR NEW.event_sha256<>OLD.event_sha256 OR NEW.direction<>OLD.direction OR NEW.created_at<>OLD.created_at
   OR NEW.expires_at>OLD.expires_at
   OR (OLD.state IN ('delivered','obsolete') AND
       (to_jsonb(OLD)-ARRAY['expires_at','sanitized_payload','updated_at']) IS DISTINCT FROM
       (to_jsonb(NEW)-ARRAY['expires_at','sanitized_payload','updated_at']))) THEN
   RAISE EXCEPTION 'resource authority binding immutable' USING ERRCODE='23514'; END IF;
 ELSIF TG_TABLE_NAME='extensions_extensionmarketplacelisting' THEN
  SELECT organisation_id INTO org FROM public.workspaces_workspace WHERE id=NEW.workspace_id;
  IF TG_OP='INSERT' AND (EXISTS(SELECT 1 FROM public.extensions_workspacecutoff WHERE organisation_id=org)
   OR (to_regclass('public.orgs_privacyerasure') IS NOT NULL AND EXISTS(SELECT 1 FROM public.orgs_privacyerasure WHERE organisation_reference=org))) THEN
   RAISE EXCEPTION 'durable erasure cutoff refuses write' USING ERRCODE='23514'; END IF;
  IF org IS NULL OR NEW.organisation_id<>org
   OR NOT EXISTS(SELECT 1 FROM public.orgs_membership WHERE id=NEW.creator_id AND organisation_id=org)
   OR octet_length(NEW.manifest::text)>65536 THEN
   RAISE EXCEPTION 'Extension marketplace listing binding invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' THEN
   IF NEW.organisation_id<>OLD.organisation_id OR NEW.workspace_id<>OLD.workspace_id
    OR NEW.creator_id<>OLD.creator_id OR NEW.slug<>OLD.slug THEN
    RAISE EXCEPTION 'resource authority binding immutable' USING ERRCODE='23514'; END IF;
   IF OLD.revoked_at IS NOT NULL AND (to_jsonb(OLD)-'updated_at') IS DISTINCT FROM (to_jsonb(NEW)-'updated_at') THEN
    RAISE EXCEPTION 'Extension marketplace listing binding immutable' USING ERRCODE='23514'; END IF;
  END IF;
 ELSIF TG_TABLE_NAME='extensions_marketplaceentitlement' THEN
  SELECT organisation_id INTO org FROM public.workspaces_workspace WHERE id=NEW.workspace_id;
  IF TG_OP='INSERT' AND (EXISTS(SELECT 1 FROM public.extensions_workspacecutoff WHERE organisation_id=org)
   OR (to_regclass('public.orgs_privacyerasure') IS NOT NULL AND EXISTS(SELECT 1 FROM public.orgs_privacyerasure WHERE organisation_reference=org))) THEN
   RAISE EXCEPTION 'durable erasure cutoff refuses write' USING ERRCODE='23514'; END IF;
  IF org IS NULL OR NEW.organisation_id<>org
   OR NOT EXISTS(SELECT 1 FROM public.orgs_membership WHERE id=NEW.buyer_membership_id AND organisation_id=org)
   OR NOT EXISTS(SELECT 1 FROM public.extensions_extensionmarketplacelisting WHERE id=NEW.listing_id AND workspace_id=NEW.workspace_id AND organisation_id=org)
   OR (NEW.installation_id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM public.extensions_installation WHERE id=NEW.installation_id AND workspace_id=NEW.workspace_id))
   OR (NEW.revoked_at IS NOT NULL AND octet_length(NEW.sealed_signing_secret)<>0) THEN
   RAISE EXCEPTION 'Extension marketplace entitlement binding invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' THEN
   IF NEW.organisation_id<>OLD.organisation_id OR NEW.workspace_id<>OLD.workspace_id
    OR NEW.listing_id<>OLD.listing_id THEN
    RAISE EXCEPTION 'resource authority binding immutable' USING ERRCODE='23514'; END IF;
   IF (OLD.state<>'pending' OR OLD.checkout_ref IS NOT NULL)
    AND (NEW.buyer_membership_id<>OLD.buyer_membership_id OR NEW.idempotency_key<>OLD.idempotency_key OR NEW.request_sha256<>OLD.request_sha256) THEN
    RAISE EXCEPTION 'resource authority binding immutable' USING ERRCODE='23514'; END IF;
   IF OLD.installation_id IS NOT NULL AND NEW.installation_id IS DISTINCT FROM OLD.installation_id THEN
    RAISE EXCEPTION 'Extension marketplace installation binding immutable' USING ERRCODE='23514'; END IF;
   IF OLD.payment_intent_id IS NOT NULL AND NEW.payment_intent_id IS DISTINCT FROM OLD.payment_intent_id THEN
    RAISE EXCEPTION 'Extension marketplace payment intent binding immutable' USING ERRCODE='23514'; END IF;
  END IF;
 ELSIF TG_TABLE_NAME='extensions_widgetactionreceipt' THEN
  SELECT organisation_id INTO org FROM public.workspaces_workspace WHERE id=NEW.workspace_id;
  SELECT user_id INTO actor_person FROM public.orgs_membership WHERE id=NEW.actor_membership_id;
  has_cutoff:=(
   EXISTS(SELECT 1 FROM public.extensions_workspacecutoff WHERE organisation_id=org)
   OR (to_regclass('public.orgs_privacyerasure') IS NOT NULL AND EXISTS(SELECT 1 FROM public.orgs_privacyerasure WHERE organisation_reference=org))
   OR (actor_person IS NOT NULL AND to_regclass('public.orgs_accounterasure') IS NOT NULL AND EXISTS(SELECT 1 FROM public.orgs_accounterasure WHERE user_reference=actor_person))
  );
  IF TG_OP='INSERT' AND has_cutoff THEN
   RAISE EXCEPTION 'durable erasure cutoff refuses write' USING ERRCODE='23514'; END IF;
  IF org IS NULL OR NEW.organisation_id<>org
   OR NOT EXISTS(SELECT 1 FROM public.orgs_membership WHERE id=NEW.actor_membership_id AND organisation_id=org)
   OR NOT EXISTS(SELECT 1 FROM public.workspaces_channel WHERE id=NEW.channel_id AND workspace_id=NEW.workspace_id AND NOT is_confidential)
   OR NOT EXISTS(SELECT 1 FROM public.extensions_installation WHERE id=NEW.installation_id AND workspace_id=NEW.workspace_id)
   OR ((TG_OP='INSERT' AND NEW.state='delivered') OR (TG_OP='UPDATE' AND NEW.state='delivered' AND OLD.state<>'delivered'))
      AND NOT EXISTS(SELECT 1 FROM public.extensions_installation WHERE id=NEW.installation_id AND workspace_id=NEW.workspace_id AND revoked_at IS NULL)
   OR NEW.expires_at>NEW.created_at+interval '7 days'
   OR (NEW.response_card IS NOT NULL AND octet_length(NEW.response_card::text)>16384) THEN
   RAISE EXCEPTION 'Extension widget action receipt binding invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' THEN
   IF NEW.organisation_id<>OLD.organisation_id OR NEW.workspace_id<>OLD.workspace_id
    OR NEW.channel_id<>OLD.channel_id OR NEW.installation_id<>OLD.installation_id
    OR NEW.actor_membership_id<>OLD.actor_membership_id OR NEW.widget_id<>OLD.widget_id
    OR NEW.action_id<>OLD.action_id OR NEW.idempotency_key<>OLD.idempotency_key
    OR NEW.request_sha256<>OLD.request_sha256 OR NEW.created_at<>OLD.created_at
    OR NEW.expires_at>OLD.expires_at THEN
    RAISE EXCEPTION 'resource authority binding immutable' USING ERRCODE='23514'; END IF;
   IF OLD.state<>'in_flight' AND (
    (to_jsonb(OLD)-ARRAY['expires_at','response_card','updated_at']) IS DISTINCT FROM
    (to_jsonb(NEW)-ARRAY['expires_at','response_card','updated_at'])
    OR (NEW.response_card IS NOT NULL AND NEW.response_card IS DISTINCT FROM OLD.response_card)
   ) THEN
    RAISE EXCEPTION 'Extension widget action receipt immutable' USING ERRCODE='23514'; END IF;
   IF has_cutoff AND (
    (NEW.state='delivered' AND OLD.state<>'delivered')
    OR (NEW.response_card IS NOT NULL AND NEW.response_card IS DISTINCT FROM OLD.response_card)
   ) THEN
    RAISE EXCEPTION 'durable erasure cutoff refuses write' USING ERRCODE='23514'; END IF;
  END IF;
 ELSIF TG_TABLE_NAME='extensions_digestconsent' THEN
  IF NOT EXISTS(SELECT 1 FROM public.orgs_membership m JOIN public.identity_identity i
    ON i.user_id=m.user_id AND i.organisation_id=m.organisation_id WHERE m.id=NEW.membership_id AND i.id=NEW.identity_id) THEN
   RAISE EXCEPTION 'Digest identity membership binding invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' AND NEW.membership_id<>OLD.membership_id THEN
   RAISE EXCEPTION 'Digest membership immutable' USING ERRCODE='23514'; END IF;
 ELSIF TG_TABLE_NAME='extensions_digestjob' THEN
  SELECT w.id,m.organisation_id INTO workspace,org FROM public.extensions_digestconsent c
   JOIN public.orgs_membership m ON m.id=c.membership_id JOIN public.workspaces_workspace w ON w.organisation_id=m.organisation_id
   WHERE c.id=NEW.consent_id;
  IF jsonb_typeof(NEW.document_ids)<>'array' OR jsonb_typeof(NEW.collection_ids)<>'array'
   OR jsonb_array_length(NEW.document_ids)>1000 OR jsonb_array_length(NEW.collection_ids)>1000
   OR (SELECT count(*) FROM public.docs_document d WHERE d.workspace_id=workspace AND d.id IN (SELECT value::uuid FROM jsonb_array_elements_text(NEW.document_ids)))<>jsonb_array_length(NEW.document_ids)
   OR (SELECT count(*) FROM public.docs_collection c WHERE c.workspace_id=workspace AND c.id IN (SELECT value::uuid FROM jsonb_array_elements_text(NEW.collection_ids)))<>jsonb_array_length(NEW.collection_ids)
   OR (NEW.delivery_id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM public.outbox_outboxdelivery d JOIN public.outbox_message m ON m.delivery_id=d.id WHERE d.id=NEW.delivery_id AND d.organisation_id=org AND m.template_id='workspace_digest')) THEN
   RAISE EXCEPTION 'Digest resources or delivery scope invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' AND ((to_jsonb(OLD)-ARRAY['state','delivery_id','updated_at']) IS DISTINCT FROM
      (to_jsonb(NEW)-ARRAY['state','delivery_id','updated_at']) OR OLD.delivery_id IS NOT NULL AND NEW.delivery_id IS DISTINCT FROM OLD.delivery_id) THEN
   RAISE EXCEPTION 'Digest queued evidence immutable' USING ERRCODE='23514'; END IF;
 END IF;
 RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION extension_scope_guard() FROM PUBLIC;

CREATE TRIGGER extension_scope_guard BEFORE INSERT OR UPDATE OR DELETE ON extensions_agentprincipal FOR EACH ROW EXECUTE FUNCTION extension_scope_guard();
CREATE TRIGGER extension_scope_guard BEFORE INSERT OR UPDATE OR DELETE ON extensions_communityautomationrule FOR EACH ROW EXECUTE FUNCTION extension_scope_guard();
CREATE OR REPLACE FUNCTION extension_cutoff_step(p_org uuid,p_cutoff timestamptz) RETURNS void
LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$
BEGIN
 IF NOT EXISTS(SELECT 1 FROM public.extensions_workspacecutoff WHERE organisation_id=p_org AND cutoff_at=p_cutoff) THEN
  RAISE EXCEPTION 'Automation cutoff marker required' USING ERRCODE='23514'; END IF;
 UPDATE public.extensions_agentprincipal SET revoked_at=p_cutoff,updated_at=clock_timestamp() WHERE organisation_id=p_org AND revoked_at IS NULL;
 UPDATE public.extensions_communityautomationrule SET revoked_at=p_cutoff,updated_at=clock_timestamp() WHERE organisation_id=p_org AND revoked_at IS NULL;
END $$;
REVOKE ALL ON FUNCTION extension_cutoff_step(uuid,timestamptz) FROM PUBLIC;
CREATE FUNCTION extension_automation_cutoff() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$
BEGIN
 PERFORM public.extension_cutoff_step(NEW.organisation_id,NEW.cutoff_at);
 RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION extension_automation_cutoff() FROM PUBLIC;
CREATE TRIGGER extension_automation_cutoff AFTER INSERT ON extensions_workspacecutoff
FOR EACH ROW EXECUTE FUNCTION extension_automation_cutoff();

CREATE OR REPLACE FUNCTION extension_erasure_step(p_erasure uuid,p_org uuid,p_cutoff timestamptz,p_inventory_sha256 text,p_limit integer)
RETURNS jsonb LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public
SET lock_timeout='2s' SET statement_timeout='5s' AS $$
DECLARE journal record; admission record; marked timestamptz; target_workspace uuid; current_receivers jsonb;
 computed_digest text; operation_now timestamptz:=statement_timestamp(); item record; n integer;
 payload_count integer:=0; metadata_count integer:=0; budget integer; receipts_complete boolean;
 payloads_complete boolean; metadata_complete boolean; native_documents_released boolean; step_counts jsonb:='{}'; table_name text;
BEGIN
 IF p_erasure IS NULL OR p_org IS NULL OR p_cutoff IS NULL OR p_inventory_sha256 IS NULL
 OR p_inventory_sha256 !~ '^[a-f0-9]{64}$' OR p_limit IS NULL OR p_limit<1 OR p_limit>1000 THEN
  RAISE EXCEPTION 'extension erasure arguments refused' USING ERRCODE='23514'; END IF;
 IF to_regclass('public.orgs_privacyerasure') IS NULL OR to_regclass('public.orgs_erasurereceipt') IS NULL
 OR to_regprocedure('public.retention_inventory_digest(jsonb)') IS NULL
 OR NOT EXISTS(SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid=to_regclass('public.orgs_privacyerasure')
   AND attname='inventory_sha256' AND NOT attisdropped) THEN
  RAISE EXCEPTION 'extension erasure authoritative Core intent unavailable' USING ERRCODE='23514'; END IF;
 SELECT * INTO journal FROM public.orgs_privacyerasure WHERE id=p_erasure FOR UPDATE;
 IF journal.id IS NULL OR journal.organisation_reference IS DISTINCT FROM p_org
 OR journal.cutoff_at IS DISTINCT FROM p_cutoff OR journal.inventory_sha256 IS DISTINCT FROM p_inventory_sha256
 OR journal.status NOT IN ('cutoff','core_purged','complete') OR journal.purge_not_before IS NULL
 OR journal.purge_not_before<journal.cutoff_at OR journal.cutoff_at>operation_now THEN
  RAISE EXCEPTION 'extension erasure Core scope binding refused' USING ERRCODE='23514'; END IF;
 SELECT public.retention_inventory_digest(journal.inventory) INTO computed_digest;
 IF computed_digest IS DISTINCT FROM p_inventory_sha256
 OR jsonb_typeof(journal.inventory->'required_domains') IS DISTINCT FROM 'array'
 OR jsonb_typeof(journal.inventory->'extension_receivers') IS DISTINCT FROM 'array' THEN
  RAISE EXCEPTION 'extension erasure Core inventory digest or shape refused' USING ERRCODE='23514'; END IF;
 IF (
  (NOT (journal.inventory ? 'proximity_inventory_version')
   AND jsonb_array_length(journal.inventory->'required_domains')=5
   AND (journal.inventory->'required_domains') @> '["matrix","objects","identity_provider","private_exports","external_extension_receivers"]'::jsonb)
  OR (journal.inventory->'proximity_inventory_version'='1'::jsonb
   AND jsonb_array_length(journal.inventory->'required_domains')=6
   AND (journal.inventory->'required_domains') @> '["matrix","objects","identity_provider","private_exports","external_extension_receivers","proximity_ephemeral"]'::jsonb)
 ) IS NOT TRUE
 OR (SELECT count(DISTINCT value) FROM jsonb_array_elements_text(journal.inventory->'required_domains'))
   <>jsonb_array_length(journal.inventory->'required_domains')
 OR (SELECT count(DISTINCT value) FROM jsonb_array_elements_text(journal.inventory->'extension_receivers'))
   <>jsonb_array_length(journal.inventory->'extension_receivers') THEN
  RAISE EXCEPTION 'extension erasure required provider inventory refused' USING ERRCODE='23514'; END IF;
 PERFORM 1 FROM public.orgs_organisation WHERE id=p_org AND state='closed' AND deleted_at=p_cutoff FOR UPDATE;
 IF NOT FOUND THEN RAISE EXCEPTION 'extension erasure durable Core cutoff missing' USING ERRCODE='23514'; END IF;
 SELECT id INTO target_workspace FROM public.workspaces_workspace WHERE organisation_id=p_org FOR UPDATE;
 SELECT coalesce(jsonb_agg(urn ORDER BY urn),'[]'::jsonb)
 INTO current_receivers
 FROM (
  SELECT 'urn:kodera:extension-installation:'||i.id||':endpoint-sha256:'||
    encode(sha256(convert_to(i.endpoint,'UTF8')),'hex') AS urn
  FROM public.extensions_installation i WHERE i.workspace_id=target_workspace
  UNION ALL
  SELECT 'urn:kodera:coexistence-bridge:'||b.id||':endpoint-sha256:'||
    encode(sha256(convert_to(b.outbound_endpoint,'UTF8')),'hex') AS urn
  FROM public.extensions_coexistencebridge b WHERE b.workspace_id=target_workspace
 ) r;
 SELECT * INTO admission FROM public.extensions_erasureadmission WHERE organisation_id=p_org FOR UPDATE;
 IF admission.erasure_id IS NULL THEN
  IF current_receivers IS DISTINCT FROM journal.inventory->'extension_receivers' THEN
   RAISE EXCEPTION 'extension erasure initial receiver inventory mismatch' USING ERRCODE='23514'; END IF;
  INSERT INTO public.extensions_erasureadmission(erasure_id,organisation_id,cutoff_at,inventory_sha256)
   VALUES(p_erasure,p_org,p_cutoff,p_inventory_sha256);
 ELSE
  IF admission.erasure_id IS DISTINCT FROM p_erasure OR admission.cutoff_at IS DISTINCT FROM p_cutoff
   OR admission.inventory_sha256 IS DISTINCT FROM p_inventory_sha256
   OR NOT current_receivers <@ (journal.inventory->'extension_receivers') THEN
   RAISE EXCEPTION 'extension erasure admitted progress binding refused' USING ERRCODE='23514'; END IF;
 END IF;
 SELECT cutoff_at INTO marked FROM public.extensions_workspacecutoff WHERE organisation_id=p_org;
 IF marked IS NULL THEN INSERT INTO public.extensions_workspacecutoff(organisation_id,cutoff_at) VALUES(p_org,p_cutoff);
 ELSIF marked IS DISTINCT FROM p_cutoff THEN
  RAISE EXCEPTION 'extension erasure local cutoff replay refused' USING ERRCODE='23514'; END IF;
 PERFORM public.extension_cutoff_step(p_org,p_cutoff);
 UPDATE public.extensions_installation SET revoked_at=p_cutoff,version=gen_random_uuid(),updated_at=clock_timestamp()
 WHERE workspace_id=target_workspace AND revoked_at IS NULL;
 UPDATE public.extensions_coexistencebridge SET revoked_at=p_cutoff,sealed_signing_secret=''::bytea,updated_at=clock_timestamp()
 WHERE workspace_id=target_workspace AND revoked_at IS NULL;
 UPDATE public.extensions_extensionmarketplacelisting SET revoked_at=p_cutoff,updated_at=clock_timestamp()
 WHERE workspace_id=target_workspace AND revoked_at IS NULL;
 UPDATE public.extensions_marketplaceentitlement
 SET state=CASE WHEN state='refunded' THEN 'refunded' ELSE 'revoked' END,
     revoked_at=COALESCE(revoked_at,p_cutoff),
     sealed_signing_secret=''::bytea,
     checkout_url=NULL,
     updated_at=clock_timestamp()
 WHERE workspace_id=target_workspace
   AND (state NOT IN ('revoked','refunded') OR revoked_at IS NULL OR octet_length(sealed_signing_secret)<>0 OR checkout_url IS NOT NULL);
 UPDATE public.extensions_widgetactionreceipt
 SET expires_at=LEAST(expires_at,journal.purge_not_before),
     state=CASE WHEN state='in_flight' THEN 'failed' ELSE state END,
     response_card=CASE WHEN state='in_flight' THEN NULL ELSE response_card END,
     updated_at=clock_timestamp()
 WHERE workspace_id=target_workspace
   AND (expires_at>journal.purge_not_before OR state='in_flight');
 UPDATE public.extensions_coexistencereplayguard g
 SET expires_at=LEAST(g.expires_at,journal.purge_not_before),
     state=CASE WHEN g.state='delivered' THEN 'delivered' ELSE 'obsolete' END,
     lease_id=NULL,lease_expires_at=NULL,updated_at=clock_timestamp()
 FROM public.extensions_coexistencebridge b
 WHERE g.bridge_id=b.id AND b.workspace_id=target_workspace
   AND (g.expires_at>journal.purge_not_before OR g.state NOT IN ('delivered','obsolete') OR g.lease_id IS NOT NULL);
 UPDATE public.extensions_digestconsent c SET enabled=false,revoked_at=p_cutoff,version=gen_random_uuid(),updated_at=clock_timestamp()
 FROM public.orgs_membership m WHERE c.membership_id=m.id AND m.organisation_id=p_org AND c.enabled;
 UPDATE public.extensions_digestjob j SET state='obsolete',updated_at=clock_timestamp()
 FROM public.extensions_digestconsent c,public.orgs_membership m WHERE j.consent_id=c.id AND c.membership_id=m.id
 AND m.organisation_id=p_org AND j.state<>'obsolete';
 UPDATE public.extensions_delivery d SET expires_at=journal.purge_not_before,updated_at=clock_timestamp()
 FROM public.extensions_installation i WHERE d.installation_id=i.id AND i.workspace_id=target_workspace
 AND d.purged_at IS NULL AND d.expires_at>journal.purge_not_before;
 SELECT NOT EXISTS(SELECT 1 FROM public.extensions_importedobject WHERE workspace_id=target_workspace AND document_id IS NOT NULL) INTO native_documents_released;
 IF journal.purge_not_before>operation_now THEN
  RETURN jsonb_build_object('held',true,'payloads_purged',0,'metadata_purged',0,
   'payloads_complete',false,'metadata_complete',false,'native_documents_released',native_documents_released,'external_receipts_complete',false);
 END IF;
 FOR item IN SELECT d.id FROM public.extensions_delivery d JOIN public.extensions_installation i ON i.id=d.installation_id
  WHERE i.workspace_id=target_workspace AND d.purged_at IS NULL AND d.expires_at<=operation_now
  ORDER BY d.expires_at,d.id LIMIT p_limit FOR UPDATE OF d SKIP LOCKED LOOP
  UPDATE public.extensions_deliveryattempt SET outcome='uncertain',updated_at=clock_timestamp()
   WHERE delivery_id=item.id AND outcome='started';
  UPDATE public.extensions_delivery SET event=''::bytea,purged_at=clock_timestamp(),
   state=CASE WHEN state IN ('delivered','dead_letter','obsolete') THEN state ELSE 'obsolete' END,
   lease_id=NULL,lease_expires_at=NULL,updated_at=clock_timestamp() WHERE id=item.id;
  payload_count:=payload_count+1;
 END LOOP;
 IF payload_count<p_limit THEN
  FOR item IN SELECT g.id FROM public.extensions_coexistencereplayguard g JOIN public.extensions_coexistencebridge b ON b.id=g.bridge_id
   WHERE b.workspace_id=target_workspace AND g.sanitized_payload IS NOT NULL
   ORDER BY g.expires_at,g.id LIMIT (p_limit-payload_count) FOR UPDATE OF g SKIP LOCKED LOOP
   UPDATE public.extensions_coexistencereplayguard SET sanitized_payload=NULL,
    state=CASE WHEN state='delivered' THEN 'delivered' ELSE 'obsolete' END,
    lease_id=NULL,lease_expires_at=NULL,updated_at=clock_timestamp() WHERE id=item.id;
   payload_count:=payload_count+1;
  END LOOP;
 END IF;
 IF payload_count<p_limit THEN
  FOR item IN SELECT o.id FROM public.extensions_importedobject o
   WHERE o.workspace_id=target_workspace AND o.replay_payload IS NOT NULL
   ORDER BY o.created_at,o.id LIMIT (p_limit-payload_count) FOR UPDATE OF o SKIP LOCKED LOOP
   UPDATE public.extensions_importedobject SET replay_payload=NULL,
    replay_state=CASE WHEN replay_state='queued_matrix' THEN 'obsolete' ELSE replay_state END,
    updated_at=clock_timestamp() WHERE id=item.id;
   payload_count:=payload_count+1;
  END LOOP;
 END IF;
 IF payload_count<p_limit THEN
  FOR item IN SELECT r.id FROM public.extensions_widgetactionreceipt r
   WHERE r.workspace_id=target_workspace AND r.response_card IS NOT NULL
   ORDER BY r.expires_at,r.id LIMIT (p_limit-payload_count) FOR UPDATE OF r SKIP LOCKED LOOP
   UPDATE public.extensions_widgetactionreceipt SET response_card=NULL,updated_at=clock_timestamp() WHERE id=item.id;
   payload_count:=payload_count+1;
  END LOOP;
 END IF;
 SELECT NOT EXISTS(SELECT 1 FROM public.extensions_delivery d JOIN public.extensions_installation i ON i.id=d.installation_id
  WHERE i.workspace_id=target_workspace AND (d.purged_at IS NULL OR octet_length(d.event)<>0))
  AND NOT EXISTS(SELECT 1 FROM public.extensions_coexistencebridge WHERE workspace_id=target_workspace AND octet_length(sealed_signing_secret)<>0)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_coexistencereplayguard g JOIN public.extensions_coexistencebridge b ON b.id=g.bridge_id
   WHERE b.workspace_id=target_workspace AND g.sanitized_payload IS NOT NULL)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_importedobject WHERE workspace_id=target_workspace AND replay_payload IS NOT NULL)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_marketplaceentitlement WHERE workspace_id=target_workspace AND octet_length(sealed_signing_secret)<>0)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_widgetactionreceipt WHERE workspace_id=target_workspace AND response_card IS NOT NULL)
 INTO payloads_complete;
 SELECT NOT EXISTS(SELECT 1 FROM jsonb_array_elements_text(journal.inventory->'required_domains') domain
  WHERE NOT EXISTS(SELECT 1 FROM public.orgs_erasurereceipt r
   WHERE r.erasure_id=p_erasure AND r.domain=domain.value AND r.cutoff_at=p_cutoff
   AND r.verified_at>=p_cutoff AND r.verified_at<=operation_now)) INTO receipts_complete;
 IF NOT payloads_complete OR NOT receipts_complete THEN
  RETURN jsonb_build_object('held',false,'payloads_purged',payload_count,'metadata_purged',0,
   'payloads_complete',payloads_complete,'metadata_complete',false,'native_documents_released',native_documents_released,'external_receipts_complete',receipts_complete);
 END IF;
 budget:=p_limit-payload_count;
 FOREACH table_name IN ARRAY ARRAY['extensions_communityautomationrule','extensions_agentprincipal','extensions_deliverydecision','extensions_deliveryattempt','extensions_delivery','extensions_widgetactionreceipt','extensions_marketplaceentitlement','extensions_extensionmarketplacelisting','extensions_coexistencereplayguard','extensions_coexistencebridge','extensions_importedobject','extensions_importbatch','extensions_digestjob','extensions_digestconsent','extensions_installation'] LOOP
  IF budget>0 THEN
   CASE table_name
   WHEN 'extensions_agentprincipal' THEN
    WITH doomed AS (SELECT id FROM public.extensions_agentprincipal WHERE workspace_id=target_workspace ORDER BY id LIMIT budget FOR UPDATE SKIP LOCKED)
    DELETE FROM public.extensions_agentprincipal t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_communityautomationrule' THEN
    WITH doomed AS (SELECT id FROM public.extensions_communityautomationrule WHERE workspace_id=target_workspace ORDER BY id LIMIT budget FOR UPDATE SKIP LOCKED)
    DELETE FROM public.extensions_communityautomationrule t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_deliverydecision' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_deliverydecision x JOIN public.extensions_delivery d ON d.id=x.delivery_id JOIN public.extensions_installation i ON i.id=d.installation_id WHERE i.workspace_id=target_workspace
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_deliverydecision t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_deliveryattempt' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_deliveryattempt x JOIN public.extensions_delivery d ON d.id=x.delivery_id JOIN public.extensions_installation i ON i.id=d.installation_id WHERE i.workspace_id=target_workspace AND NOT EXISTS(SELECT 1 FROM public.extensions_deliverydecision c WHERE c.attempt_id=x.id)
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_deliveryattempt t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_delivery' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_delivery x JOIN public.extensions_installation i ON i.id=x.installation_id WHERE i.workspace_id=target_workspace AND NOT EXISTS(SELECT 1 FROM public.extensions_deliveryattempt a WHERE a.delivery_id=x.id)
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_delivery t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_widgetactionreceipt' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_widgetactionreceipt x WHERE x.workspace_id=target_workspace
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_widgetactionreceipt t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_marketplaceentitlement' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_marketplaceentitlement x WHERE x.workspace_id=target_workspace
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_marketplaceentitlement t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_extensionmarketplacelisting' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_extensionmarketplacelisting x WHERE x.workspace_id=target_workspace AND NOT EXISTS(SELECT 1 FROM public.extensions_marketplaceentitlement e WHERE e.listing_id=x.id)
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_extensionmarketplacelisting t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_coexistencereplayguard' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_coexistencereplayguard x JOIN public.extensions_coexistencebridge b ON b.id=x.bridge_id WHERE b.workspace_id=target_workspace
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_coexistencereplayguard t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_coexistencebridge' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_coexistencebridge x WHERE x.workspace_id=target_workspace AND NOT EXISTS(SELECT 1 FROM public.extensions_coexistencereplayguard g WHERE g.bridge_id=x.id)
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_coexistencebridge t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_importedobject' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_importedobject x WHERE x.workspace_id=target_workspace
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_importedobject t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_importbatch' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_importbatch x WHERE x.workspace_id=target_workspace AND NOT EXISTS(SELECT 1 FROM public.extensions_importedobject o WHERE o.batch_id=x.id)
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_importbatch t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_digestjob' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_digestjob x JOIN public.extensions_digestconsent c ON c.id=x.consent_id JOIN public.orgs_membership m ON m.id=c.membership_id JOIN public.workspaces_workspace w ON w.organisation_id=m.organisation_id WHERE w.id=target_workspace
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_digestjob t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_digestconsent' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_digestconsent x JOIN public.orgs_membership m ON m.id=x.membership_id JOIN public.workspaces_workspace w ON w.organisation_id=m.organisation_id WHERE w.id=target_workspace AND NOT EXISTS(SELECT 1 FROM public.extensions_digestjob j WHERE j.consent_id=x.id)
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_digestconsent t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_installation' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_installation x WHERE x.workspace_id=target_workspace AND NOT EXISTS(SELECT 1 FROM public.extensions_delivery d WHERE d.installation_id=x.id) AND NOT EXISTS(SELECT 1 FROM public.extensions_widgetactionreceipt r WHERE r.installation_id=x.id) AND NOT EXISTS(SELECT 1 FROM public.extensions_marketplaceentitlement e WHERE e.installation_id=x.id)
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_installation t USING doomed WHERE t.id=doomed.id;
   ELSE RAISE EXCEPTION 'extension erasure metadata relation refused' USING ERRCODE='23514';
   END CASE;
   GET DIAGNOSTICS n=ROW_COUNT;
   budget:=budget-n; metadata_count:=metadata_count+n;
   step_counts:=step_counts||jsonb_build_object(table_name,n);
  END IF;
 END LOOP;
 SELECT NOT EXISTS(SELECT 1 FROM public.extensions_agentprincipal WHERE workspace_id=target_workspace)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_communityautomationrule WHERE workspace_id=target_workspace)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_installation WHERE workspace_id=target_workspace)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_coexistencebridge WHERE workspace_id=target_workspace)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_extensionmarketplacelisting WHERE workspace_id=target_workspace)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_marketplaceentitlement WHERE workspace_id=target_workspace)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_widgetactionreceipt WHERE workspace_id=target_workspace)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_importbatch WHERE workspace_id=target_workspace)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_importedobject WHERE workspace_id=target_workspace)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_digestconsent c JOIN public.orgs_membership m ON m.id=c.membership_id
   JOIN public.workspaces_workspace w ON w.organisation_id=m.organisation_id WHERE w.id=target_workspace)
 INTO metadata_complete;
 SELECT NOT EXISTS(SELECT 1 FROM public.extensions_importedobject WHERE workspace_id=target_workspace AND document_id IS NOT NULL) INTO native_documents_released;
 RETURN jsonb_build_object('held',false,'payloads_purged',payload_count,'metadata_purged',metadata_count,
  'payloads_complete',payloads_complete,'metadata_complete',metadata_complete,'native_documents_released',native_documents_released,
  'external_receipts_complete',receipts_complete,'counts',step_counts);
END $$;
REVOKE ALL ON FUNCTION extension_erasure_step(uuid,uuid,timestamptz,text,integer) FROM PUBLIC;

""",
            reverse_sql="""
SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';
DO $$ BEGIN
 IF EXISTS(SELECT 1 FROM extensions_agentprincipal) OR EXISTS(SELECT 1 FROM extensions_communityautomationrule) THEN
  RAISE EXCEPTION 'Remove retained automation rows through approved erasure before rollback' USING ERRCODE='23514'; END IF;
END $$;
ALTER TABLE extensions_agentprincipal DISABLE TRIGGER USER;
ALTER TABLE extensions_communityautomationrule DISABLE TRIGGER USER;
SET CONSTRAINTS ALL IMMEDIATE;
DROP TRIGGER extension_scope_guard ON extensions_agentprincipal;
DROP TRIGGER extension_scope_guard ON extensions_communityautomationrule;
ALTER TABLE extensions_agentprincipal ENABLE TRIGGER USER;
ALTER TABLE extensions_communityautomationrule ENABLE TRIGGER USER;
CREATE OR REPLACE FUNCTION extension_erasure_allowed(p_org uuid) RETURNS boolean LANGUAGE sql SET search_path=pg_catalog,public AS $$
 SELECT p_org IS NOT NULL AND current_user=pg_get_userbyid((SELECT relowner FROM pg_class WHERE oid='public.extensions_installation'::regclass))
 AND EXISTS(SELECT 1 FROM public.extensions_workspacecutoff WHERE organisation_id=p_org)
 AND NOT EXISTS(SELECT 1 FROM public.extensions_installation i JOIN public.workspaces_workspace w ON w.id=i.workspace_id WHERE w.organisation_id=p_org AND i.revoked_at IS NULL)
 AND NOT EXISTS(SELECT 1 FROM public.extensions_delivery d JOIN public.extensions_installation i ON i.id=d.installation_id JOIN public.workspaces_workspace w ON w.id=i.workspace_id WHERE w.organisation_id=p_org AND (d.purged_at IS NULL OR octet_length(d.event)<>0))
 AND NOT EXISTS(SELECT 1 FROM public.extensions_coexistencebridge b JOIN public.workspaces_workspace w ON w.id=b.workspace_id WHERE w.organisation_id=p_org AND (b.revoked_at IS NULL OR octet_length(b.sealed_signing_secret)<>0))
 AND NOT EXISTS(SELECT 1 FROM public.extensions_coexistencereplayguard g JOIN public.extensions_coexistencebridge b ON b.id=g.bridge_id JOIN public.workspaces_workspace w ON w.id=b.workspace_id WHERE w.organisation_id=p_org AND g.sanitized_payload IS NOT NULL)
 AND NOT EXISTS(SELECT 1 FROM public.extensions_importedobject o JOIN public.workspaces_workspace w ON w.id=o.workspace_id WHERE w.organisation_id=p_org AND o.replay_payload IS NOT NULL)
 AND NOT EXISTS(SELECT 1 FROM public.extensions_extensionmarketplacelisting l WHERE l.organisation_id=p_org AND l.revoked_at IS NULL)
 AND NOT EXISTS(SELECT 1 FROM public.extensions_marketplaceentitlement e WHERE e.organisation_id=p_org AND (e.state NOT IN ('revoked','refunded') OR e.revoked_at IS NULL OR octet_length(e.sealed_signing_secret)<>0))
 AND NOT EXISTS(SELECT 1 FROM public.extensions_widgetactionreceipt r WHERE r.organisation_id=p_org AND r.response_card IS NOT NULL);
$$;
REVOKE ALL ON FUNCTION extension_erasure_allowed(uuid) FROM PUBLIC;

CREATE OR REPLACE FUNCTION extension_scope_guard() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$
DECLARE org uuid; workspace uuid; old_json jsonb; actor_person uuid; has_cutoff boolean;
BEGIN
 IF TG_OP='DELETE' THEN
  old_json:=to_jsonb(OLD);
  IF TG_TABLE_NAME IN ('extensions_installation','extensions_importbatch','extensions_importedobject','extensions_coexistencebridge') THEN
   SELECT organisation_id INTO org FROM public.workspaces_workspace WHERE id=(old_json->>'workspace_id')::uuid;
  ELSIF TG_TABLE_NAME IN ('extensions_extensionmarketplacelisting','extensions_marketplaceentitlement') THEN
   org:=(old_json->>'organisation_id')::uuid;
  ELSIF TG_TABLE_NAME='extensions_widgetactionreceipt' THEN
   IF (old_json->>'expires_at')::timestamptz<=statement_timestamp() THEN
    RETURN OLD;
   END IF;
   org:=(old_json->>'organisation_id')::uuid;
  ELSIF TG_TABLE_NAME='extensions_coexistencereplayguard' THEN
   IF (old_json->>'expires_at')::timestamptz<=statement_timestamp() THEN
    RETURN OLD;
   END IF;
   SELECT w.organisation_id INTO org FROM public.extensions_coexistencebridge b JOIN public.workspaces_workspace w ON w.id=b.workspace_id WHERE b.id=(old_json->>'bridge_id')::uuid;
  ELSIF TG_TABLE_NAME='extensions_delivery' THEN
   SELECT w.organisation_id INTO org FROM public.extensions_installation i JOIN public.workspaces_workspace w ON w.id=i.workspace_id WHERE i.id=(old_json->>'installation_id')::uuid;
  ELSIF TG_TABLE_NAME='extensions_deliveryattempt' THEN
   SELECT w.organisation_id INTO org FROM public.extensions_delivery d JOIN public.extensions_installation i ON i.id=d.installation_id JOIN public.workspaces_workspace w ON w.id=i.workspace_id WHERE d.id=(old_json->>'delivery_id')::uuid;
  ELSIF TG_TABLE_NAME='extensions_digestconsent' THEN
   SELECT organisation_id INTO org FROM public.orgs_membership WHERE id=(old_json->>'membership_id')::uuid;
  ELSIF TG_TABLE_NAME='extensions_digestjob' THEN
   SELECT m.organisation_id INTO org FROM public.extensions_digestconsent c JOIN public.orgs_membership m ON m.id=c.membership_id WHERE c.id=(old_json->>'consent_id')::uuid;
  END IF;
  IF NOT public.extension_erasure_allowed(org) THEN
   RAISE EXCEPTION 'Extension evidence is retained before authorized cutoff and payload purge' USING ERRCODE='23514'; END IF;
  RETURN OLD;
 END IF;

 IF TG_TABLE_NAME='extensions_installation' THEN
  SELECT organisation_id INTO org FROM public.workspaces_workspace WHERE id=NEW.workspace_id;
  IF NOT EXISTS(SELECT 1 FROM public.orgs_membership WHERE id=NEW.creator_id AND organisation_id=org) THEN
   RAISE EXCEPTION 'Extension creator workspace binding invalid' USING ERRCODE='23514'; END IF;
  IF jsonb_typeof(NEW.events)<>'array' OR jsonb_array_length(NEW.events)>9 OR jsonb_array_length(NEW.events)=0
   OR EXISTS(SELECT 1 FROM jsonb_array_elements_text(NEW.events) AS e(value)
      WHERE value IS NULL OR value NOT IN ('command.invoked','message.created','message.deleted','release.published','ci.workflow_failed','incident.opened','incident.acknowledged','incident.resolved','widget.action')) THEN
   RAISE EXCEPTION 'Extension event grant invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' THEN
   IF NEW.workspace_id<>OLD.workspace_id OR NEW.creator_id<>OLD.creator_id OR NEW.endpoint<>OLD.endpoint OR NEW.events<>OLD.events
    OR (OLD.revoked_at IS NOT NULL AND to_jsonb(OLD) IS DISTINCT FROM to_jsonb(NEW)) THEN
    RAISE EXCEPTION 'Extension installation binding immutable' USING ERRCODE='23514'; END IF;
   IF NEW.generation<>OLD.generation AND (NEW.previous_generation IS DISTINCT FROM OLD.generation OR NEW.grace_expires_at<=statement_timestamp()
      OR NEW.grace_expires_at>statement_timestamp()+interval '1 day' OR OLD.grace_expires_at>statement_timestamp()) THEN
    RAISE EXCEPTION 'Extension rotation grace invalid' USING ERRCODE='23514'; END IF;
  END IF;
 ELSIF TG_TABLE_NAME='extensions_delivery' THEN
  IF NEW.event_key !~ '^[a-f0-9]{64}$' OR NEW.expires_at>NEW.created_at+interval '7 days' THEN
   RAISE EXCEPTION 'Extension payload expiry or key digest invalid' USING ERRCODE='23514'; END IF;
  IF NEW.purged_at IS NULL THEN
   IF octet_length(NEW.event)=0 OR octet_length(NEW.event)>131072 OR encode(sha256(NEW.event),'hex')<>NEW.event_sha256 THEN
    RAISE EXCEPTION 'Extension event digest invalid' USING ERRCODE='23514'; END IF;
  ELSE
   IF octet_length(NEW.event)<>0 OR NEW.purged_at<NEW.expires_at OR NEW.expires_at>statement_timestamp()
    OR NEW.state NOT IN ('delivered','dead_letter','obsolete') OR NEW.lease_id IS NOT NULL OR NEW.lease_expires_at IS NOT NULL THEN
    RAISE EXCEPTION 'Extension payload purge fence invalid' USING ERRCODE='23514'; END IF;
  END IF;
  IF TG_OP='UPDATE' AND (NEW.installation_id<>OLD.installation_id OR NEW.installation_version<>OLD.installation_version
    OR NEW.event_key<>OLD.event_key OR NEW.event_sha256<>OLD.event_sha256 OR NEW.created_at<>OLD.created_at OR NEW.expires_at>OLD.expires_at
    OR (OLD.purged_at IS NOT NULL AND (to_jsonb(OLD)-'updated_at') IS DISTINCT FROM (to_jsonb(NEW)-'updated_at'))
    OR (NEW.event<>OLD.event AND NOT (OLD.purged_at IS NULL AND NEW.purged_at IS NOT NULL AND octet_length(NEW.event)=0 AND OLD.expires_at<=statement_timestamp()))
    OR (OLD.state IN ('delivered','dead_letter','obsolete') AND
       (to_jsonb(OLD)-ARRAY['expires_at','event','purged_at','updated_at']) IS DISTINCT FROM
       (to_jsonb(NEW)-ARRAY['expires_at','event','purged_at','updated_at']))) THEN
   RAISE EXCEPTION 'Extension event evidence immutable' USING ERRCODE='23514'; END IF;
 ELSIF TG_TABLE_NAME='extensions_deliveryattempt' THEN
  IF TG_OP='UPDATE' AND ((to_jsonb(OLD)-ARRAY['outcome','response_status','updated_at']) IS DISTINCT FROM
     (to_jsonb(NEW)-ARRAY['outcome','response_status','updated_at']) OR OLD.outcome<>'started') THEN
   RAISE EXCEPTION 'Extension attempt evidence immutable' USING ERRCODE='23514'; END IF;
 ELSIF TG_TABLE_NAME='extensions_importbatch' THEN
  SELECT organisation_id INTO org FROM public.workspaces_workspace WHERE id=NEW.workspace_id;
  IF NEW.archive_sha256 !~ '^[a-f0-9]{64}$' OR octet_length(NEW.report::text)>1000000
    OR NOT EXISTS(SELECT 1 FROM public.orgs_membership WHERE id=NEW.creator_id AND organisation_id=org) THEN
   RAISE EXCEPTION 'Extension import batch binding invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' AND (to_jsonb(OLD)-ARRAY['report','state','updated_at']) IS DISTINCT FROM (to_jsonb(NEW)-ARRAY['report','state','updated_at']) THEN
   RAISE EXCEPTION 'Extension import source immutable' USING ERRCODE='23514'; END IF;
 ELSIF TG_TABLE_NAME='extensions_importedobject' THEN
  IF NEW.source_sha256 !~ '^[a-f0-9]{64}$'
   OR (NEW.document_id IS NULL AND NEW.channel_id IS NULL)
   OR (NEW.document_id IS NOT NULL AND NEW.channel_id IS NOT NULL)
   OR (NEW.document_id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM public.docs_document WHERE id=NEW.document_id AND workspace_id=NEW.workspace_id))
   OR (NEW.channel_id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM public.workspaces_channel WHERE id=NEW.channel_id AND workspace_id=NEW.workspace_id AND NOT is_confidential))
   OR (NEW.matrix_txn_id IS NOT NULL AND NEW.matrix_txn_id !~ '^kodera-imp-[0-9a-f]{32}$')
   OR (NEW.replay_payload IS NOT NULL AND octet_length(NEW.replay_payload::text)>262144)
   OR NOT EXISTS(SELECT 1 FROM public.extensions_importbatch WHERE id=NEW.batch_id AND workspace_id=NEW.workspace_id AND source=NEW.source)
   OR (NEW.collection_id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM public.docs_collection WHERE id=NEW.collection_id AND workspace_id=NEW.workspace_id)) THEN
   RAISE EXCEPTION 'Extension imported object workspace binding invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' THEN
   IF (to_jsonb(OLD)-'updated_at') IS NOT DISTINCT FROM (to_jsonb(NEW)-'updated_at') THEN
    RETURN NEW;
   END IF;
   IF OLD.document_id IS NOT NULL
    OR OLD.replay_state<>'queued_matrix'
    OR NEW.replay_state NOT IN ('replayed','obsolete')
    OR (to_jsonb(OLD)-ARRAY['replay_state','matrix_event_id','replay_payload','updated_at']) IS DISTINCT FROM
       (to_jsonb(NEW)-ARRAY['replay_state','matrix_event_id','replay_payload','updated_at']) THEN
    RAISE EXCEPTION 'Extension imported source evidence immutable' USING ERRCODE='23514';
   END IF;
  END IF;
 ELSIF TG_TABLE_NAME='extensions_coexistencebridge' THEN
  SELECT organisation_id INTO org FROM public.workspaces_workspace WHERE id=NEW.workspace_id;
  IF TG_OP='INSERT' AND (EXISTS(SELECT 1 FROM public.extensions_workspacecutoff WHERE organisation_id=org)
   OR (to_regclass('public.orgs_privacyerasure') IS NOT NULL AND EXISTS(SELECT 1 FROM public.orgs_privacyerasure WHERE organisation_reference=org))) THEN
   RAISE EXCEPTION 'durable erasure cutoff refuses write' USING ERRCODE='23514'; END IF;
  IF NOT EXISTS(SELECT 1 FROM public.orgs_membership WHERE id=NEW.creator_id AND organisation_id=org)
   OR NOT EXISTS(SELECT 1 FROM public.workspaces_channel WHERE id=NEW.channel_id AND workspace_id=NEW.workspace_id AND NOT is_confidential)
   OR (NEW.revoked_at IS NULL AND octet_length(NEW.sealed_signing_secret)<29)
   OR (NEW.revoked_at IS NOT NULL AND octet_length(NEW.sealed_signing_secret)<>0) THEN
   RAISE EXCEPTION 'Extension coexistence bridge binding invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' THEN
   IF NEW.workspace_id<>OLD.workspace_id OR NEW.channel_id<>OLD.channel_id OR NEW.creator_id<>OLD.creator_id
    OR NEW.source<>OLD.source OR NEW.external_workspace_id<>OLD.external_workspace_id
    OR NEW.external_channel_id<>OLD.external_channel_id OR NEW.outbound_endpoint<>OLD.outbound_endpoint THEN
    RAISE EXCEPTION 'resource authority binding immutable' USING ERRCODE='23514'; END IF;
   IF (OLD.revoked_at IS NOT NULL AND (to_jsonb(OLD)-'updated_at') IS DISTINCT FROM (to_jsonb(NEW)-'updated_at'))
    OR (NEW.revoked_at IS NULL AND NEW.sealed_signing_secret<>OLD.sealed_signing_secret) THEN
    RAISE EXCEPTION 'Extension coexistence bridge binding immutable' USING ERRCODE='23514'; END IF;
  END IF;
 ELSIF TG_TABLE_NAME='extensions_coexistencereplayguard' THEN
  SELECT w.organisation_id INTO org FROM public.extensions_coexistencebridge b JOIN public.workspaces_workspace w ON w.id=b.workspace_id WHERE b.id=NEW.bridge_id;
  IF org IS NULL THEN
   RAISE EXCEPTION 'Extension coexistence replay scope invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='INSERT' AND (EXISTS(SELECT 1 FROM public.extensions_workspacecutoff WHERE organisation_id=org)
   OR (to_regclass('public.orgs_privacyerasure') IS NOT NULL AND EXISTS(SELECT 1 FROM public.orgs_privacyerasure WHERE organisation_reference=org))) THEN
   RAISE EXCEPTION 'durable erasure cutoff refuses write' USING ERRCODE='23514'; END IF;
  IF NEW.expires_at>NEW.created_at+interval '7 days'
   OR (NEW.sanitized_payload IS NOT NULL AND octet_length(NEW.sanitized_payload::text)>262144) THEN
   RAISE EXCEPTION 'Extension coexistence replay TTL invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' AND (NEW.bridge_id<>OLD.bridge_id OR NEW.external_event_id<>OLD.external_event_id
   OR NEW.event_sha256<>OLD.event_sha256 OR NEW.direction<>OLD.direction OR NEW.created_at<>OLD.created_at
   OR NEW.expires_at>OLD.expires_at
   OR (OLD.state IN ('delivered','obsolete') AND
       (to_jsonb(OLD)-ARRAY['expires_at','sanitized_payload','updated_at']) IS DISTINCT FROM
       (to_jsonb(NEW)-ARRAY['expires_at','sanitized_payload','updated_at']))) THEN
   RAISE EXCEPTION 'resource authority binding immutable' USING ERRCODE='23514'; END IF;
 ELSIF TG_TABLE_NAME='extensions_extensionmarketplacelisting' THEN
  SELECT organisation_id INTO org FROM public.workspaces_workspace WHERE id=NEW.workspace_id;
  IF TG_OP='INSERT' AND (EXISTS(SELECT 1 FROM public.extensions_workspacecutoff WHERE organisation_id=org)
   OR (to_regclass('public.orgs_privacyerasure') IS NOT NULL AND EXISTS(SELECT 1 FROM public.orgs_privacyerasure WHERE organisation_reference=org))) THEN
   RAISE EXCEPTION 'durable erasure cutoff refuses write' USING ERRCODE='23514'; END IF;
  IF org IS NULL OR NEW.organisation_id<>org
   OR NOT EXISTS(SELECT 1 FROM public.orgs_membership WHERE id=NEW.creator_id AND organisation_id=org)
   OR octet_length(NEW.manifest::text)>65536 THEN
   RAISE EXCEPTION 'Extension marketplace listing binding invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' THEN
   IF NEW.organisation_id<>OLD.organisation_id OR NEW.workspace_id<>OLD.workspace_id
    OR NEW.creator_id<>OLD.creator_id OR NEW.slug<>OLD.slug THEN
    RAISE EXCEPTION 'resource authority binding immutable' USING ERRCODE='23514'; END IF;
   IF OLD.revoked_at IS NOT NULL AND (to_jsonb(OLD)-'updated_at') IS DISTINCT FROM (to_jsonb(NEW)-'updated_at') THEN
    RAISE EXCEPTION 'Extension marketplace listing binding immutable' USING ERRCODE='23514'; END IF;
  END IF;
 ELSIF TG_TABLE_NAME='extensions_marketplaceentitlement' THEN
  SELECT organisation_id INTO org FROM public.workspaces_workspace WHERE id=NEW.workspace_id;
  IF TG_OP='INSERT' AND (EXISTS(SELECT 1 FROM public.extensions_workspacecutoff WHERE organisation_id=org)
   OR (to_regclass('public.orgs_privacyerasure') IS NOT NULL AND EXISTS(SELECT 1 FROM public.orgs_privacyerasure WHERE organisation_reference=org))) THEN
   RAISE EXCEPTION 'durable erasure cutoff refuses write' USING ERRCODE='23514'; END IF;
  IF org IS NULL OR NEW.organisation_id<>org
   OR NOT EXISTS(SELECT 1 FROM public.orgs_membership WHERE id=NEW.buyer_membership_id AND organisation_id=org)
   OR NOT EXISTS(SELECT 1 FROM public.extensions_extensionmarketplacelisting WHERE id=NEW.listing_id AND workspace_id=NEW.workspace_id AND organisation_id=org)
   OR (NEW.installation_id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM public.extensions_installation WHERE id=NEW.installation_id AND workspace_id=NEW.workspace_id))
   OR (NEW.revoked_at IS NOT NULL AND octet_length(NEW.sealed_signing_secret)<>0) THEN
   RAISE EXCEPTION 'Extension marketplace entitlement binding invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' THEN
   IF NEW.organisation_id<>OLD.organisation_id OR NEW.workspace_id<>OLD.workspace_id
    OR NEW.listing_id<>OLD.listing_id THEN
    RAISE EXCEPTION 'resource authority binding immutable' USING ERRCODE='23514'; END IF;
   IF (OLD.state<>'pending' OR OLD.checkout_ref IS NOT NULL)
    AND (NEW.buyer_membership_id<>OLD.buyer_membership_id OR NEW.idempotency_key<>OLD.idempotency_key OR NEW.request_sha256<>OLD.request_sha256) THEN
    RAISE EXCEPTION 'resource authority binding immutable' USING ERRCODE='23514'; END IF;
   IF OLD.installation_id IS NOT NULL AND NEW.installation_id IS DISTINCT FROM OLD.installation_id THEN
    RAISE EXCEPTION 'Extension marketplace installation binding immutable' USING ERRCODE='23514'; END IF;
   IF OLD.payment_intent_id IS NOT NULL AND NEW.payment_intent_id IS DISTINCT FROM OLD.payment_intent_id THEN
    RAISE EXCEPTION 'Extension marketplace payment intent binding immutable' USING ERRCODE='23514'; END IF;
  END IF;
 ELSIF TG_TABLE_NAME='extensions_widgetactionreceipt' THEN
  SELECT organisation_id INTO org FROM public.workspaces_workspace WHERE id=NEW.workspace_id;
  SELECT user_id INTO actor_person FROM public.orgs_membership WHERE id=NEW.actor_membership_id;
  has_cutoff:=(
   EXISTS(SELECT 1 FROM public.extensions_workspacecutoff WHERE organisation_id=org)
   OR (to_regclass('public.orgs_privacyerasure') IS NOT NULL AND EXISTS(SELECT 1 FROM public.orgs_privacyerasure WHERE organisation_reference=org))
   OR (actor_person IS NOT NULL AND to_regclass('public.orgs_accounterasure') IS NOT NULL AND EXISTS(SELECT 1 FROM public.orgs_accounterasure WHERE user_reference=actor_person))
  );
  IF TG_OP='INSERT' AND has_cutoff THEN
   RAISE EXCEPTION 'durable erasure cutoff refuses write' USING ERRCODE='23514'; END IF;
  IF org IS NULL OR NEW.organisation_id<>org
   OR NOT EXISTS(SELECT 1 FROM public.orgs_membership WHERE id=NEW.actor_membership_id AND organisation_id=org)
   OR NOT EXISTS(SELECT 1 FROM public.workspaces_channel WHERE id=NEW.channel_id AND workspace_id=NEW.workspace_id AND NOT is_confidential)
   OR NOT EXISTS(SELECT 1 FROM public.extensions_installation WHERE id=NEW.installation_id AND workspace_id=NEW.workspace_id)
   OR ((TG_OP='INSERT' AND NEW.state='delivered') OR (TG_OP='UPDATE' AND NEW.state='delivered' AND OLD.state<>'delivered'))
      AND NOT EXISTS(SELECT 1 FROM public.extensions_installation WHERE id=NEW.installation_id AND workspace_id=NEW.workspace_id AND revoked_at IS NULL)
   OR NEW.expires_at>NEW.created_at+interval '7 days'
   OR (NEW.response_card IS NOT NULL AND octet_length(NEW.response_card::text)>16384) THEN
   RAISE EXCEPTION 'Extension widget action receipt binding invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' THEN
   IF NEW.organisation_id<>OLD.organisation_id OR NEW.workspace_id<>OLD.workspace_id
    OR NEW.channel_id<>OLD.channel_id OR NEW.installation_id<>OLD.installation_id
    OR NEW.actor_membership_id<>OLD.actor_membership_id OR NEW.widget_id<>OLD.widget_id
    OR NEW.action_id<>OLD.action_id OR NEW.idempotency_key<>OLD.idempotency_key
    OR NEW.request_sha256<>OLD.request_sha256 OR NEW.created_at<>OLD.created_at
    OR NEW.expires_at>OLD.expires_at THEN
    RAISE EXCEPTION 'resource authority binding immutable' USING ERRCODE='23514'; END IF;
   IF OLD.state<>'in_flight' AND (
    (to_jsonb(OLD)-ARRAY['expires_at','response_card','updated_at']) IS DISTINCT FROM
    (to_jsonb(NEW)-ARRAY['expires_at','response_card','updated_at'])
    OR (NEW.response_card IS NOT NULL AND NEW.response_card IS DISTINCT FROM OLD.response_card)
   ) THEN
    RAISE EXCEPTION 'Extension widget action receipt immutable' USING ERRCODE='23514'; END IF;
   IF has_cutoff AND (
    (NEW.state='delivered' AND OLD.state<>'delivered')
    OR (NEW.response_card IS NOT NULL AND NEW.response_card IS DISTINCT FROM OLD.response_card)
   ) THEN
    RAISE EXCEPTION 'durable erasure cutoff refuses write' USING ERRCODE='23514'; END IF;
  END IF;
 ELSIF TG_TABLE_NAME='extensions_digestconsent' THEN
  IF NOT EXISTS(SELECT 1 FROM public.orgs_membership m JOIN public.identity_identity i
    ON i.user_id=m.user_id AND i.organisation_id=m.organisation_id WHERE m.id=NEW.membership_id AND i.id=NEW.identity_id) THEN
   RAISE EXCEPTION 'Digest identity membership binding invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' AND NEW.membership_id<>OLD.membership_id THEN
   RAISE EXCEPTION 'Digest membership immutable' USING ERRCODE='23514'; END IF;
 ELSIF TG_TABLE_NAME='extensions_digestjob' THEN
  SELECT w.id,m.organisation_id INTO workspace,org FROM public.extensions_digestconsent c
   JOIN public.orgs_membership m ON m.id=c.membership_id JOIN public.workspaces_workspace w ON w.organisation_id=m.organisation_id
   WHERE c.id=NEW.consent_id;
  IF jsonb_typeof(NEW.document_ids)<>'array' OR jsonb_typeof(NEW.collection_ids)<>'array'
   OR jsonb_array_length(NEW.document_ids)>1000 OR jsonb_array_length(NEW.collection_ids)>1000
   OR (SELECT count(*) FROM public.docs_document d WHERE d.workspace_id=workspace AND d.id IN (SELECT value::uuid FROM jsonb_array_elements_text(NEW.document_ids)))<>jsonb_array_length(NEW.document_ids)
   OR (SELECT count(*) FROM public.docs_collection c WHERE c.workspace_id=workspace AND c.id IN (SELECT value::uuid FROM jsonb_array_elements_text(NEW.collection_ids)))<>jsonb_array_length(NEW.collection_ids)
   OR (NEW.delivery_id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM public.outbox_outboxdelivery d JOIN public.outbox_message m ON m.delivery_id=d.id WHERE d.id=NEW.delivery_id AND d.organisation_id=org AND m.template_id='workspace_digest')) THEN
   RAISE EXCEPTION 'Digest resources or delivery scope invalid' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' AND ((to_jsonb(OLD)-ARRAY['state','delivery_id','updated_at']) IS DISTINCT FROM
      (to_jsonb(NEW)-ARRAY['state','delivery_id','updated_at']) OR OLD.delivery_id IS NOT NULL AND NEW.delivery_id IS DISTINCT FROM OLD.delivery_id) THEN
   RAISE EXCEPTION 'Digest queued evidence immutable' USING ERRCODE='23514'; END IF;
 END IF;
 RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION extension_scope_guard() FROM PUBLIC;

CREATE OR REPLACE FUNCTION extension_erasure_step(p_erasure uuid,p_org uuid,p_cutoff timestamptz,p_inventory_sha256 text,p_limit integer)
RETURNS jsonb LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public
SET lock_timeout='2s' SET statement_timeout='5s' AS $$
DECLARE journal record; admission record; marked timestamptz; target_workspace uuid; current_receivers jsonb;
 computed_digest text; operation_now timestamptz:=statement_timestamp(); item record; n integer;
 payload_count integer:=0; metadata_count integer:=0; budget integer; receipts_complete boolean;
 payloads_complete boolean; metadata_complete boolean; native_documents_released boolean; step_counts jsonb:='{}'; table_name text;
BEGIN
 IF p_erasure IS NULL OR p_org IS NULL OR p_cutoff IS NULL OR p_inventory_sha256 IS NULL
 OR p_inventory_sha256 !~ '^[a-f0-9]{64}$' OR p_limit IS NULL OR p_limit<1 OR p_limit>1000 THEN
  RAISE EXCEPTION 'extension erasure arguments refused' USING ERRCODE='23514'; END IF;
 IF to_regclass('public.orgs_privacyerasure') IS NULL OR to_regclass('public.orgs_erasurereceipt') IS NULL
 OR to_regprocedure('public.retention_inventory_digest(jsonb)') IS NULL
 OR NOT EXISTS(SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid=to_regclass('public.orgs_privacyerasure')
   AND attname='inventory_sha256' AND NOT attisdropped) THEN
  RAISE EXCEPTION 'extension erasure authoritative Core intent unavailable' USING ERRCODE='23514'; END IF;
 SELECT * INTO journal FROM public.orgs_privacyerasure WHERE id=p_erasure FOR UPDATE;
 IF journal.id IS NULL OR journal.organisation_reference IS DISTINCT FROM p_org
 OR journal.cutoff_at IS DISTINCT FROM p_cutoff OR journal.inventory_sha256 IS DISTINCT FROM p_inventory_sha256
 OR journal.status NOT IN ('cutoff','core_purged','complete') OR journal.purge_not_before IS NULL
 OR journal.purge_not_before<journal.cutoff_at OR journal.cutoff_at>operation_now THEN
  RAISE EXCEPTION 'extension erasure Core scope binding refused' USING ERRCODE='23514'; END IF;
 SELECT public.retention_inventory_digest(journal.inventory) INTO computed_digest;
 IF computed_digest IS DISTINCT FROM p_inventory_sha256
 OR jsonb_typeof(journal.inventory->'required_domains') IS DISTINCT FROM 'array'
 OR jsonb_typeof(journal.inventory->'extension_receivers') IS DISTINCT FROM 'array' THEN
  RAISE EXCEPTION 'extension erasure Core inventory digest or shape refused' USING ERRCODE='23514'; END IF;
 IF (
  (NOT (journal.inventory ? 'proximity_inventory_version')
   AND jsonb_array_length(journal.inventory->'required_domains')=5
   AND (journal.inventory->'required_domains') @> '["matrix","objects","identity_provider","private_exports","external_extension_receivers"]'::jsonb)
  OR (journal.inventory->'proximity_inventory_version'='1'::jsonb
   AND jsonb_array_length(journal.inventory->'required_domains')=6
   AND (journal.inventory->'required_domains') @> '["matrix","objects","identity_provider","private_exports","external_extension_receivers","proximity_ephemeral"]'::jsonb)
 ) IS NOT TRUE
 OR (SELECT count(DISTINCT value) FROM jsonb_array_elements_text(journal.inventory->'required_domains'))
   <>jsonb_array_length(journal.inventory->'required_domains')
 OR (SELECT count(DISTINCT value) FROM jsonb_array_elements_text(journal.inventory->'extension_receivers'))
   <>jsonb_array_length(journal.inventory->'extension_receivers') THEN
  RAISE EXCEPTION 'extension erasure required provider inventory refused' USING ERRCODE='23514'; END IF;
 PERFORM 1 FROM public.orgs_organisation WHERE id=p_org AND state='closed' AND deleted_at=p_cutoff FOR UPDATE;
 IF NOT FOUND THEN RAISE EXCEPTION 'extension erasure durable Core cutoff missing' USING ERRCODE='23514'; END IF;
 SELECT id INTO target_workspace FROM public.workspaces_workspace WHERE organisation_id=p_org FOR UPDATE;
 SELECT coalesce(jsonb_agg(urn ORDER BY urn),'[]'::jsonb)
 INTO current_receivers
 FROM (
  SELECT 'urn:kodera:extension-installation:'||i.id||':endpoint-sha256:'||
    encode(sha256(convert_to(i.endpoint,'UTF8')),'hex') AS urn
  FROM public.extensions_installation i WHERE i.workspace_id=target_workspace
  UNION ALL
  SELECT 'urn:kodera:coexistence-bridge:'||b.id||':endpoint-sha256:'||
    encode(sha256(convert_to(b.outbound_endpoint,'UTF8')),'hex') AS urn
  FROM public.extensions_coexistencebridge b WHERE b.workspace_id=target_workspace
 ) r;
 SELECT * INTO admission FROM public.extensions_erasureadmission WHERE organisation_id=p_org FOR UPDATE;
 IF admission.erasure_id IS NULL THEN
  IF current_receivers IS DISTINCT FROM journal.inventory->'extension_receivers' THEN
   RAISE EXCEPTION 'extension erasure initial receiver inventory mismatch' USING ERRCODE='23514'; END IF;
  INSERT INTO public.extensions_erasureadmission(erasure_id,organisation_id,cutoff_at,inventory_sha256)
   VALUES(p_erasure,p_org,p_cutoff,p_inventory_sha256);
 ELSE
  IF admission.erasure_id IS DISTINCT FROM p_erasure OR admission.cutoff_at IS DISTINCT FROM p_cutoff
   OR admission.inventory_sha256 IS DISTINCT FROM p_inventory_sha256
   OR NOT current_receivers <@ (journal.inventory->'extension_receivers') THEN
   RAISE EXCEPTION 'extension erasure admitted progress binding refused' USING ERRCODE='23514'; END IF;
 END IF;
 SELECT cutoff_at INTO marked FROM public.extensions_workspacecutoff WHERE organisation_id=p_org;
 IF marked IS NULL THEN INSERT INTO public.extensions_workspacecutoff(organisation_id,cutoff_at) VALUES(p_org,p_cutoff);
 ELSIF marked IS DISTINCT FROM p_cutoff THEN
  RAISE EXCEPTION 'extension erasure local cutoff replay refused' USING ERRCODE='23514'; END IF;
 UPDATE public.extensions_installation SET revoked_at=p_cutoff,version=gen_random_uuid(),updated_at=clock_timestamp()
 WHERE workspace_id=target_workspace AND revoked_at IS NULL;
 UPDATE public.extensions_coexistencebridge SET revoked_at=p_cutoff,sealed_signing_secret=''::bytea,updated_at=clock_timestamp()
 WHERE workspace_id=target_workspace AND revoked_at IS NULL;
 UPDATE public.extensions_extensionmarketplacelisting SET revoked_at=p_cutoff,updated_at=clock_timestamp()
 WHERE workspace_id=target_workspace AND revoked_at IS NULL;
 UPDATE public.extensions_marketplaceentitlement
 SET state=CASE WHEN state='refunded' THEN 'refunded' ELSE 'revoked' END,
     revoked_at=COALESCE(revoked_at,p_cutoff),
     sealed_signing_secret=''::bytea,
     checkout_url=NULL,
     updated_at=clock_timestamp()
 WHERE workspace_id=target_workspace
   AND (state NOT IN ('revoked','refunded') OR revoked_at IS NULL OR octet_length(sealed_signing_secret)<>0 OR checkout_url IS NOT NULL);
 UPDATE public.extensions_widgetactionreceipt
 SET expires_at=LEAST(expires_at,journal.purge_not_before),
     state=CASE WHEN state='in_flight' THEN 'failed' ELSE state END,
     response_card=CASE WHEN state='in_flight' THEN NULL ELSE response_card END,
     updated_at=clock_timestamp()
 WHERE workspace_id=target_workspace
   AND (expires_at>journal.purge_not_before OR state='in_flight');
 UPDATE public.extensions_coexistencereplayguard g
 SET expires_at=LEAST(g.expires_at,journal.purge_not_before),
     state=CASE WHEN g.state='delivered' THEN 'delivered' ELSE 'obsolete' END,
     lease_id=NULL,lease_expires_at=NULL,updated_at=clock_timestamp()
 FROM public.extensions_coexistencebridge b
 WHERE g.bridge_id=b.id AND b.workspace_id=target_workspace
   AND (g.expires_at>journal.purge_not_before OR g.state NOT IN ('delivered','obsolete') OR g.lease_id IS NOT NULL);
 UPDATE public.extensions_digestconsent c SET enabled=false,revoked_at=p_cutoff,version=gen_random_uuid(),updated_at=clock_timestamp()
 FROM public.orgs_membership m WHERE c.membership_id=m.id AND m.organisation_id=p_org AND c.enabled;
 UPDATE public.extensions_digestjob j SET state='obsolete',updated_at=clock_timestamp()
 FROM public.extensions_digestconsent c,public.orgs_membership m WHERE j.consent_id=c.id AND c.membership_id=m.id
 AND m.organisation_id=p_org AND j.state<>'obsolete';
 UPDATE public.extensions_delivery d SET expires_at=journal.purge_not_before,updated_at=clock_timestamp()
 FROM public.extensions_installation i WHERE d.installation_id=i.id AND i.workspace_id=target_workspace
 AND d.purged_at IS NULL AND d.expires_at>journal.purge_not_before;
 SELECT NOT EXISTS(SELECT 1 FROM public.extensions_importedobject WHERE workspace_id=target_workspace AND document_id IS NOT NULL) INTO native_documents_released;
 IF journal.purge_not_before>operation_now THEN
  RETURN jsonb_build_object('held',true,'payloads_purged',0,'metadata_purged',0,
   'payloads_complete',false,'metadata_complete',false,'native_documents_released',native_documents_released,'external_receipts_complete',false);
 END IF;
 FOR item IN SELECT d.id FROM public.extensions_delivery d JOIN public.extensions_installation i ON i.id=d.installation_id
  WHERE i.workspace_id=target_workspace AND d.purged_at IS NULL AND d.expires_at<=operation_now
  ORDER BY d.expires_at,d.id LIMIT p_limit FOR UPDATE OF d SKIP LOCKED LOOP
  UPDATE public.extensions_deliveryattempt SET outcome='uncertain',updated_at=clock_timestamp()
   WHERE delivery_id=item.id AND outcome='started';
  UPDATE public.extensions_delivery SET event=''::bytea,purged_at=clock_timestamp(),
   state=CASE WHEN state IN ('delivered','dead_letter','obsolete') THEN state ELSE 'obsolete' END,
   lease_id=NULL,lease_expires_at=NULL,updated_at=clock_timestamp() WHERE id=item.id;
  payload_count:=payload_count+1;
 END LOOP;
 IF payload_count<p_limit THEN
  FOR item IN SELECT g.id FROM public.extensions_coexistencereplayguard g JOIN public.extensions_coexistencebridge b ON b.id=g.bridge_id
   WHERE b.workspace_id=target_workspace AND g.sanitized_payload IS NOT NULL
   ORDER BY g.expires_at,g.id LIMIT (p_limit-payload_count) FOR UPDATE OF g SKIP LOCKED LOOP
   UPDATE public.extensions_coexistencereplayguard SET sanitized_payload=NULL,
    state=CASE WHEN state='delivered' THEN 'delivered' ELSE 'obsolete' END,
    lease_id=NULL,lease_expires_at=NULL,updated_at=clock_timestamp() WHERE id=item.id;
   payload_count:=payload_count+1;
  END LOOP;
 END IF;
 IF payload_count<p_limit THEN
  FOR item IN SELECT o.id FROM public.extensions_importedobject o
   WHERE o.workspace_id=target_workspace AND o.replay_payload IS NOT NULL
   ORDER BY o.created_at,o.id LIMIT (p_limit-payload_count) FOR UPDATE OF o SKIP LOCKED LOOP
   UPDATE public.extensions_importedobject SET replay_payload=NULL,
    replay_state=CASE WHEN replay_state='queued_matrix' THEN 'obsolete' ELSE replay_state END,
    updated_at=clock_timestamp() WHERE id=item.id;
   payload_count:=payload_count+1;
  END LOOP;
 END IF;
 IF payload_count<p_limit THEN
  FOR item IN SELECT r.id FROM public.extensions_widgetactionreceipt r
   WHERE r.workspace_id=target_workspace AND r.response_card IS NOT NULL
   ORDER BY r.expires_at,r.id LIMIT (p_limit-payload_count) FOR UPDATE OF r SKIP LOCKED LOOP
   UPDATE public.extensions_widgetactionreceipt SET response_card=NULL,updated_at=clock_timestamp() WHERE id=item.id;
   payload_count:=payload_count+1;
  END LOOP;
 END IF;
 SELECT NOT EXISTS(SELECT 1 FROM public.extensions_delivery d JOIN public.extensions_installation i ON i.id=d.installation_id
  WHERE i.workspace_id=target_workspace AND (d.purged_at IS NULL OR octet_length(d.event)<>0))
  AND NOT EXISTS(SELECT 1 FROM public.extensions_coexistencebridge WHERE workspace_id=target_workspace AND octet_length(sealed_signing_secret)<>0)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_coexistencereplayguard g JOIN public.extensions_coexistencebridge b ON b.id=g.bridge_id
   WHERE b.workspace_id=target_workspace AND g.sanitized_payload IS NOT NULL)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_importedobject WHERE workspace_id=target_workspace AND replay_payload IS NOT NULL)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_marketplaceentitlement WHERE workspace_id=target_workspace AND octet_length(sealed_signing_secret)<>0)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_widgetactionreceipt WHERE workspace_id=target_workspace AND response_card IS NOT NULL)
 INTO payloads_complete;
 SELECT NOT EXISTS(SELECT 1 FROM jsonb_array_elements_text(journal.inventory->'required_domains') domain
  WHERE NOT EXISTS(SELECT 1 FROM public.orgs_erasurereceipt r
   WHERE r.erasure_id=p_erasure AND r.domain=domain.value AND r.cutoff_at=p_cutoff
   AND r.verified_at>=p_cutoff AND r.verified_at<=operation_now)) INTO receipts_complete;
 IF NOT payloads_complete OR NOT receipts_complete THEN
  RETURN jsonb_build_object('held',false,'payloads_purged',payload_count,'metadata_purged',0,
   'payloads_complete',payloads_complete,'metadata_complete',false,'native_documents_released',native_documents_released,'external_receipts_complete',receipts_complete);
 END IF;
 budget:=p_limit-payload_count;
 FOREACH table_name IN ARRAY ARRAY['extensions_deliverydecision','extensions_deliveryattempt','extensions_delivery','extensions_widgetactionreceipt','extensions_marketplaceentitlement','extensions_extensionmarketplacelisting','extensions_coexistencereplayguard','extensions_coexistencebridge','extensions_importedobject','extensions_importbatch','extensions_digestjob','extensions_digestconsent','extensions_installation'] LOOP
  IF budget>0 THEN
   CASE table_name
   WHEN 'extensions_deliverydecision' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_deliverydecision x JOIN public.extensions_delivery d ON d.id=x.delivery_id JOIN public.extensions_installation i ON i.id=d.installation_id WHERE i.workspace_id=target_workspace
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_deliverydecision t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_deliveryattempt' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_deliveryattempt x JOIN public.extensions_delivery d ON d.id=x.delivery_id JOIN public.extensions_installation i ON i.id=d.installation_id WHERE i.workspace_id=target_workspace AND NOT EXISTS(SELECT 1 FROM public.extensions_deliverydecision c WHERE c.attempt_id=x.id)
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_deliveryattempt t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_delivery' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_delivery x JOIN public.extensions_installation i ON i.id=x.installation_id WHERE i.workspace_id=target_workspace AND NOT EXISTS(SELECT 1 FROM public.extensions_deliveryattempt a WHERE a.delivery_id=x.id)
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_delivery t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_widgetactionreceipt' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_widgetactionreceipt x WHERE x.workspace_id=target_workspace
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_widgetactionreceipt t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_marketplaceentitlement' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_marketplaceentitlement x WHERE x.workspace_id=target_workspace
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_marketplaceentitlement t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_extensionmarketplacelisting' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_extensionmarketplacelisting x WHERE x.workspace_id=target_workspace AND NOT EXISTS(SELECT 1 FROM public.extensions_marketplaceentitlement e WHERE e.listing_id=x.id)
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_extensionmarketplacelisting t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_coexistencereplayguard' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_coexistencereplayguard x JOIN public.extensions_coexistencebridge b ON b.id=x.bridge_id WHERE b.workspace_id=target_workspace
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_coexistencereplayguard t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_coexistencebridge' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_coexistencebridge x WHERE x.workspace_id=target_workspace AND NOT EXISTS(SELECT 1 FROM public.extensions_coexistencereplayguard g WHERE g.bridge_id=x.id)
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_coexistencebridge t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_importedobject' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_importedobject x WHERE x.workspace_id=target_workspace
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_importedobject t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_importbatch' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_importbatch x WHERE x.workspace_id=target_workspace AND NOT EXISTS(SELECT 1 FROM public.extensions_importedobject o WHERE o.batch_id=x.id)
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_importbatch t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_digestjob' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_digestjob x JOIN public.extensions_digestconsent c ON c.id=x.consent_id JOIN public.orgs_membership m ON m.id=c.membership_id JOIN public.workspaces_workspace w ON w.organisation_id=m.organisation_id WHERE w.id=target_workspace
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_digestjob t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_digestconsent' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_digestconsent x JOIN public.orgs_membership m ON m.id=x.membership_id JOIN public.workspaces_workspace w ON w.organisation_id=m.organisation_id WHERE w.id=target_workspace AND NOT EXISTS(SELECT 1 FROM public.extensions_digestjob j WHERE j.consent_id=x.id)
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_digestconsent t USING doomed WHERE t.id=doomed.id;
   WHEN 'extensions_installation' THEN
    WITH doomed AS (SELECT x.id FROM public.extensions_installation x WHERE x.workspace_id=target_workspace AND NOT EXISTS(SELECT 1 FROM public.extensions_delivery d WHERE d.installation_id=x.id) AND NOT EXISTS(SELECT 1 FROM public.extensions_widgetactionreceipt r WHERE r.installation_id=x.id) AND NOT EXISTS(SELECT 1 FROM public.extensions_marketplaceentitlement e WHERE e.installation_id=x.id)
     ORDER BY x.id LIMIT budget FOR UPDATE OF x SKIP LOCKED)
    DELETE FROM public.extensions_installation t USING doomed WHERE t.id=doomed.id;
   ELSE RAISE EXCEPTION 'extension erasure metadata relation refused' USING ERRCODE='23514';
   END CASE;
   GET DIAGNOSTICS n=ROW_COUNT;
   budget:=budget-n; metadata_count:=metadata_count+n;
   step_counts:=step_counts||jsonb_build_object(table_name,n);
  END IF;
 END LOOP;
 SELECT NOT EXISTS(SELECT 1 FROM public.extensions_installation WHERE workspace_id=target_workspace)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_coexistencebridge WHERE workspace_id=target_workspace)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_extensionmarketplacelisting WHERE workspace_id=target_workspace)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_marketplaceentitlement WHERE workspace_id=target_workspace)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_widgetactionreceipt WHERE workspace_id=target_workspace)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_importbatch WHERE workspace_id=target_workspace)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_importedobject WHERE workspace_id=target_workspace)
  AND NOT EXISTS(SELECT 1 FROM public.extensions_digestconsent c JOIN public.orgs_membership m ON m.id=c.membership_id
   JOIN public.workspaces_workspace w ON w.organisation_id=m.organisation_id WHERE w.id=target_workspace)
 INTO metadata_complete;
 SELECT NOT EXISTS(SELECT 1 FROM public.extensions_importedobject WHERE workspace_id=target_workspace AND document_id IS NOT NULL) INTO native_documents_released;
 RETURN jsonb_build_object('held',false,'payloads_purged',payload_count,'metadata_purged',metadata_count,
  'payloads_complete',payloads_complete,'metadata_complete',metadata_complete,'native_documents_released',native_documents_released,
  'external_receipts_complete',receipts_complete,'counts',step_counts);
END $$;
REVOKE ALL ON FUNCTION extension_erasure_step(uuid,uuid,timestamptz,text,integer) FROM PUBLIC;


DROP TRIGGER extension_automation_cutoff ON extensions_workspacecutoff;
DROP FUNCTION extension_automation_cutoff();
DROP FUNCTION extension_cutoff_step(uuid,timestamptz);
""",
        ),
    ]
