"""Upgrade already-applied legacy guards and track unprovisioned deleted aliases."""

from django.db import migrations, models

TIMEOUTS = "SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';"
ROOM_PATTERN = r"^!(?:[A-Za-z0-9_-]{1,254}|[^[:space:][:cntrl:]:]+:[a-z0-9.-]{1,253})$"

LEGACY_GOVERNANCE = r"""
SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';
CREATE OR REPLACE FUNCTION public.channel_governance_guard() RETURNS trigger LANGUAGE plpgsql
SET search_path=pg_catalog,public,pg_temp AS $$
BEGIN
 IF TG_TABLE_NAME='workspaces_partnerchannelagreement' THEN
  IF NOT EXISTS(SELECT 1 FROM public.workspaces_channel c JOIN public.workspaces_workspace w ON w.id=c.workspace_id WHERE c.id=NEW.channel_id AND w.organisation_id=NEW.organisation_id)
   OR NOT EXISTS(SELECT 1 FROM public.workspaces_channel c JOIN public.workspaces_workspace w ON w.id=c.workspace_id WHERE c.id=NEW.partner_channel_id AND w.organisation_id=NEW.partner_organisation_id)
  THEN RAISE EXCEPTION 'partner channel organisation scope refused' USING ERRCODE='23514'; END IF;
  IF TG_OP='INSERT' AND EXISTS(SELECT 1 FROM public.workspaces_partnerchannelagreement a WHERE a.id<>NEW.id AND (a.channel_id IN (NEW.channel_id,NEW.partner_channel_id) OR a.partner_channel_id IN (NEW.channel_id,NEW.partner_channel_id)))
  THEN RAISE EXCEPTION 'a channel already has an agreement' USING ERRCODE='23514'; END IF;
  IF NEW.state IN ('proposed','active') AND EXISTS(SELECT 1 FROM public.orgs_privacyerasure WHERE organisation_reference IN (NEW.organisation_id,NEW.partner_organisation_id))
  THEN RAISE EXCEPTION 'partner authority after privacy cutoff refused' USING ERRCODE='23514'; END IF;
  IF TG_OP='INSERT' AND (NEW.state<>'proposed' OR NEW.revision<>1)
   OR TG_OP='UPDATE' AND (
    (to_jsonb(NEW)-ARRAY['state','revision','updated_at']) IS DISTINCT FROM (to_jsonb(OLD)-ARRAY['state','revision','updated_at'])
    OR NEW.revision<>OLD.revision+1 OR OLD.state='revoked'
    OR NOT (OLD.state='proposed' AND NEW.state IN ('active','revoked')
      OR OLD.state='active' AND NEW.state IN ('suspended','revoked')
      OR OLD.state='suspended' AND NEW.state IN ('proposed','revoked')))
  THEN RAISE EXCEPTION 'partner transition or immutable scope refused' USING ERRCODE='23514'; END IF;
 ELSIF TG_TABLE_NAME='workspaces_singlechannelguestgrant' THEN
  IF NOT EXISTS(SELECT 1 FROM public.workspaces_channel c JOIN public.workspaces_workspace w ON w.id=c.workspace_id WHERE c.id=NEW.single_channel_id AND w.organisation_id=NEW.organisation_id AND (NOT NEW.allow_calls OR c.kind='audio'))
  THEN RAISE EXCEPTION 'guest channel organisation scope refused' USING ERRCODE='23514'; END IF;
  IF TG_OP='INSERT' AND (
      NEW.expires_at>NEW.created_at+interval '30 days'
      OR NEW.matrix_user_id !~ '^@[^[:space:]:]+:[a-z0-9.-]+$'
      OR NEW.matrix_room_id !~ '^![^[:space:]:]+:[a-z0-9.-]+$'
      OR EXISTS(SELECT 1 FROM public.identity_identity i JOIN public.orgs_membership m ON m.user_id=i.user_id WHERE i.id=NEW.guest_identity_id AND m.state<>'removed')
      OR EXISTS(SELECT 1 FROM public.orgs_privacyerasure WHERE organisation_reference=NEW.organisation_id)
      OR EXISTS(SELECT 1 FROM public.orgs_accounterasure a JOIN public.identity_identity i ON i.user_id=a.user_reference WHERE i.id=NEW.guest_identity_id))
  THEN RAISE EXCEPTION 'guest principal, expiry or cutoff refused' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' AND ((to_jsonb(NEW)-ARRAY['revoked_at','updated_at']) IS DISTINCT FROM (to_jsonb(OLD)-ARRAY['revoked_at','updated_at'])
    OR OLD.revoked_at IS NOT NULL AND NEW.revoked_at IS DISTINCT FROM OLD.revoked_at)
  THEN RAISE EXCEPTION 'guest scope and revocation are immutable' USING ERRCODE='23514'; END IF;
 ELSIF TG_TABLE_NAME='workspaces_partnerchannelagreementrevision' THEN
  IF TG_OP='UPDATE' OR NOT EXISTS(SELECT 1 FROM public.workspaces_partnerchannelagreement a WHERE a.id=NEW.agreement_id AND a.state=NEW.state AND a.revision=NEW.revision
    AND NEW.acting_organisation_id IN (a.organisation_id,a.partner_organisation_id)
    AND (NEW.state<>'active' OR NEW.acting_organisation_id=a.partner_organisation_id)
    AND (NEW.state<>'proposed' OR NEW.acting_organisation_id=a.organisation_id))
  THEN RAISE EXCEPTION 'bilateral revision evidence refused' USING ERRCODE='23514'; END IF;
 ELSE
  IF TG_OP='UPDATE' THEN RAISE EXCEPTION 'governance evidence is append only' USING ERRCODE='23514'; END IF;
 END IF;
 RETURN NEW;
END $$;
"""

GOVERNANCE = r"""
SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';
CREATE OR REPLACE FUNCTION public.channel_governance_guard() RETURNS trigger LANGUAGE plpgsql
SET search_path=pg_catalog,public,pg_temp AS $$
BEGIN
 IF TG_TABLE_NAME='workspaces_partnerchannelagreement' THEN
  IF NOT EXISTS(SELECT 1 FROM public.workspaces_channel c JOIN public.workspaces_workspace w ON w.id=c.workspace_id WHERE c.id=NEW.channel_id AND w.organisation_id=NEW.organisation_id)
   OR NOT EXISTS(SELECT 1 FROM public.workspaces_channel c JOIN public.workspaces_workspace w ON w.id=c.workspace_id WHERE c.id=NEW.partner_channel_id AND w.organisation_id=NEW.partner_organisation_id)
  THEN RAISE EXCEPTION 'partner channel organisation scope refused' USING ERRCODE='23514'; END IF;
  IF TG_OP='INSERT' AND EXISTS(SELECT 1 FROM public.workspaces_partnerchannelagreement a WHERE a.id<>NEW.id AND (a.channel_id IN (NEW.channel_id,NEW.partner_channel_id) OR a.partner_channel_id IN (NEW.channel_id,NEW.partner_channel_id)))
  THEN RAISE EXCEPTION 'a channel already has an agreement' USING ERRCODE='23514'; END IF;
  IF NEW.state IN ('proposed','active') AND EXISTS(SELECT 1 FROM public.orgs_privacyerasure WHERE organisation_reference IN (NEW.organisation_id,NEW.partner_organisation_id))
  THEN RAISE EXCEPTION 'partner authority after privacy cutoff refused' USING ERRCODE='23514'; END IF;
  IF TG_OP='INSERT' AND (NEW.state<>'proposed' OR NEW.revision<>1)
   OR TG_OP='UPDATE' AND (
    (to_jsonb(NEW)-ARRAY['state','revision','updated_at']) IS DISTINCT FROM (to_jsonb(OLD)-ARRAY['state','revision','updated_at'])
    OR NEW.revision<>OLD.revision+1 OR OLD.state='revoked'
    OR NOT (OLD.state='proposed' AND NEW.state IN ('active','revoked')
      OR OLD.state='active' AND NEW.state IN ('suspended','revoked')
      OR OLD.state='suspended' AND NEW.state IN ('proposed','revoked')))
  THEN RAISE EXCEPTION 'partner transition or immutable scope refused' USING ERRCODE='23514'; END IF;
 ELSIF TG_TABLE_NAME='workspaces_singlechannelguestgrant' THEN
  IF NOT EXISTS(SELECT 1 FROM public.workspaces_channel c JOIN public.workspaces_workspace w ON w.id=c.workspace_id WHERE c.id=NEW.single_channel_id AND w.organisation_id=NEW.organisation_id AND (NOT NEW.allow_calls OR c.kind='audio'))
  THEN RAISE EXCEPTION 'guest channel organisation scope refused' USING ERRCODE='23514'; END IF;
  IF TG_OP='INSERT' AND (
      NEW.expires_at>NEW.created_at+interval '30 days'
      OR NEW.matrix_user_id !~ '^@[^[:space:]:]+:[a-z0-9.-]+$'
      OR length(NEW.matrix_room_id)>255 OR NEW.matrix_room_id !~ '^!(?:[A-Za-z0-9_-]{1,254}|[^[:space:][:cntrl:]:]+:[a-z0-9.-]{1,253})$'
      OR EXISTS(SELECT 1 FROM public.identity_identity i JOIN public.orgs_membership m ON m.user_id=i.user_id WHERE i.id=NEW.guest_identity_id AND m.state<>'removed')
      OR EXISTS(SELECT 1 FROM public.orgs_privacyerasure WHERE organisation_reference=NEW.organisation_id)
      OR EXISTS(SELECT 1 FROM public.orgs_accounterasure a JOIN public.identity_identity i ON i.user_id=a.user_reference WHERE i.id=NEW.guest_identity_id))
  THEN RAISE EXCEPTION 'guest principal, expiry or cutoff refused' USING ERRCODE='23514'; END IF;
  IF TG_OP='UPDATE' AND ((to_jsonb(NEW)-ARRAY['revoked_at','updated_at']) IS DISTINCT FROM (to_jsonb(OLD)-ARRAY['revoked_at','updated_at'])
    OR OLD.revoked_at IS NOT NULL AND NEW.revoked_at IS DISTINCT FROM OLD.revoked_at)
  THEN RAISE EXCEPTION 'guest scope and revocation are immutable' USING ERRCODE='23514'; END IF;
 ELSIF TG_TABLE_NAME='workspaces_partnerchannelagreementrevision' THEN
  IF TG_OP='UPDATE' OR NOT EXISTS(SELECT 1 FROM public.workspaces_partnerchannelagreement a WHERE a.id=NEW.agreement_id AND a.state=NEW.state AND a.revision=NEW.revision
    AND NEW.acting_organisation_id IN (a.organisation_id,a.partner_organisation_id)
    AND (NEW.state<>'active' OR NEW.acting_organisation_id=a.partner_organisation_id)
    AND (NEW.state<>'proposed' OR NEW.acting_organisation_id=a.organisation_id))
  THEN RAISE EXCEPTION 'bilateral revision evidence refused' USING ERRCODE='23514'; END IF;
 ELSE
  IF TG_OP='UPDATE' THEN RAISE EXCEPTION 'governance evidence is append only' USING ERRCODE='23514'; END IF;
 END IF;
 RETURN NEW;
END $$;
"""

CHANNEL_GUARD = f"""
ALTER TABLE public.workspaces_channel DROP CONSTRAINT channel_matrix_room_id_valid;
ALTER TABLE public.workspaces_channel ADD CONSTRAINT channel_matrix_room_id_valid
 CHECK (matrix_room_id='' OR matrix_room_id ~ '{ROOM_PATTERN}');
"""


class Migration(migrations.Migration):
    dependencies = [("workspaces", "0023_channel_matrix_room_binding")]
    operations = [
        migrations.RunSQL(TIMEOUTS, reverse_sql=migrations.RunSQL.noop),
        migrations.AddField(
            model_name="channel",
            name="legacy_room_checked_at",
            field=models.DateTimeField(null=True, blank=True, editable=False),
        ),
        migrations.RunSQL(
            TIMEOUTS + CHANNEL_GUARD + GOVERNANCE,
            reverse_sql=TIMEOUTS + CHANNEL_GUARD + LEGACY_GOVERNANCE,
        ),
        migrations.RunSQL(migrations.RunSQL.noop, reverse_sql=TIMEOUTS),
    ]
