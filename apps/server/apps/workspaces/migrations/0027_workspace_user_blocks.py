"""Add member-to-member blocks, scoped to one organisation and purged with either person."""

import django.db.models.deletion
from django.db import migrations, models

import core.db.ids

TIMEOUTS = "SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';"

GUARDS_FORWARD = """
SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';

CREATE FUNCTION public.workspace_user_block_scope() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    tenant uuid;
BEGIN
    SELECT organisation_id INTO tenant
    FROM public.workspaces_workspace
    WHERE id = NEW.workspace_id;
    IF tenant IS NULL
       OR NOT EXISTS (
           SELECT 1 FROM public.orgs_membership
           WHERE id = NEW.blocker_id AND organisation_id = tenant
       )
       OR NOT EXISTS (
           SELECT 1 FROM public.orgs_membership
           WHERE id = NEW.blocked_id AND organisation_id = tenant
       ) THEN
        RAISE EXCEPTION 'User block membership is outside the workspace'
            USING ERRCODE = '23514', CONSTRAINT = 'workspace_user_block_same_org';
    END IF;
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION public.workspace_user_block_scope() FROM PUBLIC;

CREATE TRIGGER workspace_user_block_scope
  BEFORE INSERT OR UPDATE ON public.workspaces_workspaceuserblock
  FOR EACH ROW EXECUTE FUNCTION public.workspace_user_block_scope();

CREATE TRIGGER a_resource_binding
  BEFORE UPDATE ON public.workspaces_workspaceuserblock
  FOR EACH ROW EXECUTE FUNCTION public.privacy_resource_binding_guard(
      'id', 'created_at', 'workspace_id', 'blocker_id', 'blocked_id'
  );

-- A block names two people, so either person's cutoff refuses it. Deletion is never fenced: it
-- only removes personal data.
CREATE FUNCTION public.workspace_user_block_cutoff_guard() RETURNS trigger LANGUAGE plpgsql
SECURITY DEFINER SET search_path = pg_catalog, public, pg_temp AS $$
DECLARE
    org uuid;
    person uuid;
BEGIN
    SELECT organisation_id INTO org
    FROM public.workspaces_workspace
    WHERE id = NEW.workspace_id;
    PERFORM pg_advisory_xact_lock_shared(
        hashtextextended('privacy_erasure_cutoff:' || org::text, 0)
    );
    IF EXISTS (SELECT 1 FROM public.orgs_privacyerasure WHERE organisation_reference = org)
       AND NOT public.privacy_erasure_context(org) THEN
        RAISE EXCEPTION 'durable erasure cutoff refuses user block write'
            USING ERRCODE = '23514';
    END IF;

    FOR person IN
        SELECT DISTINCT user_id FROM public.orgs_membership
        WHERE id IN (NEW.blocker_id, NEW.blocked_id)
        ORDER BY user_id
    LOOP
        PERFORM pg_advisory_xact_lock_shared(
            hashtextextended('privacy_account_cutoff:' || person::text, 0)
        );
        IF EXISTS (SELECT 1 FROM public.orgs_accounterasure WHERE user_reference = person)
           AND NOT public.privacy_account_context(person)
           AND NOT public.privacy_erasure_context(org) THEN
            RAISE EXCEPTION 'durable account cutoff refuses user block write'
                USING ERRCODE = '23514';
        END IF;
    END LOOP;
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION public.workspace_user_block_cutoff_guard() FROM PUBLIC;

CREATE TRIGGER aa_privacy_cutoff
  BEFORE INSERT OR UPDATE ON public.workspaces_workspaceuserblock
  FOR EACH ROW EXECUTE FUNCTION public.workspace_user_block_cutoff_guard();

CREATE FUNCTION public.workspace_user_block_erasure_hook() RETURNS trigger LANGUAGE plpgsql
SECURITY DEFINER SET search_path = pg_catalog, public, pg_temp AS $$
DECLARE
    org uuid := NEW.organisation_reference;
    deleted bigint := 0;
BEGIN
    IF OLD.core_purged_at IS NULL AND NEW.core_purged_at IS NOT NULL THEN
        IF NOT public.privacy_erasure_context(org) THEN
            RAISE EXCEPTION 'user block erasure requires worker authority'
                USING ERRCODE = '23514';
        END IF;
        DELETE FROM public.workspaces_workspaceuserblock
        WHERE workspace_id IN (
            SELECT id FROM public.workspaces_workspace WHERE organisation_id = org
        );
        GET DIAGNOSTICS deleted = ROW_COUNT;
        NEW.counts := COALESCE(NEW.counts, '{}'::jsonb)
            || jsonb_build_object('user_blocks', deleted);
    END IF;
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION public.workspace_user_block_erasure_hook() FROM PUBLIC;

CREATE TRIGGER aa_07_workspace_user_block_erasure
  BEFORE UPDATE ON public.orgs_privacyerasure
  FOR EACH ROW EXECUTE FUNCTION public.workspace_user_block_erasure_hook();

CREATE FUNCTION public.account_user_block_erasure_hook() RETURNS trigger LANGUAGE plpgsql
SECURITY DEFINER SET search_path = pg_catalog, public, pg_temp AS $$
DECLARE
    person uuid := NEW.user_reference;
    deleted bigint := 0;
BEGIN
    IF OLD.core_purged_at IS NULL AND NEW.core_purged_at IS NOT NULL THEN
        IF NOT public.privacy_account_context(person) THEN
            RAISE EXCEPTION 'account user block erasure requires worker authority'
                USING ERRCODE = '23514';
        END IF;
        DELETE FROM public.workspaces_workspaceuserblock
        WHERE blocker_id IN (SELECT id FROM public.orgs_membership WHERE user_id = person)
           OR blocked_id IN (SELECT id FROM public.orgs_membership WHERE user_id = person);
        GET DIAGNOSTICS deleted = ROW_COUNT;
        NEW.counts := COALESCE(NEW.counts, '{}'::jsonb)
            || jsonb_build_object('user_blocks', deleted);
    END IF;
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION public.account_user_block_erasure_hook() FROM PUBLIC;

CREATE TRIGGER aa_07_account_user_block_erasure
  BEFORE UPDATE ON public.orgs_accounterasure
  FOR EACH ROW EXECUTE FUNCTION public.account_user_block_erasure_hook();
"""

GUARDS_REVERSE = """
DROP TRIGGER IF EXISTS aa_07_account_user_block_erasure ON public.orgs_accounterasure;
DROP FUNCTION IF EXISTS public.account_user_block_erasure_hook();
DROP TRIGGER IF EXISTS aa_07_workspace_user_block_erasure ON public.orgs_privacyerasure;
DROP FUNCTION IF EXISTS public.workspace_user_block_erasure_hook();
DROP TRIGGER IF EXISTS aa_privacy_cutoff ON public.workspaces_workspaceuserblock;
DROP FUNCTION IF EXISTS public.workspace_user_block_cutoff_guard();
DROP TRIGGER IF EXISTS a_resource_binding ON public.workspaces_workspaceuserblock;
DROP TRIGGER IF EXISTS workspace_user_block_scope ON public.workspaces_workspaceuserblock;
DROP FUNCTION IF EXISTS public.workspace_user_block_scope();
"""


class Migration(migrations.Migration):
    dependencies = [
        ("workspaces", "0026_scheduled_message_retry_backoff"),
    ]

    operations = [
        migrations.RunSQL(TIMEOUTS, reverse_sql=migrations.RunSQL.noop),
        migrations.CreateModel(
            name="WorkspaceUserBlock",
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
                (
                    "blocked",
                    models.ForeignKey(
                        on_delete=django.db.models.deletion.CASCADE,
                        related_name="workspace_blocks_received",
                        to="orgs.membership",
                    ),
                ),
                (
                    "blocker",
                    models.ForeignKey(
                        on_delete=django.db.models.deletion.CASCADE,
                        related_name="workspace_blocks_initiated",
                        to="orgs.membership",
                    ),
                ),
                (
                    "workspace",
                    models.ForeignKey(
                        on_delete=django.db.models.deletion.CASCADE,
                        related_name="user_blocks",
                        to="workspaces.workspace",
                    ),
                ),
            ],
            options={
                "indexes": [
                    models.Index(
                        fields=["workspace", "blocker", "created_at"],
                        name="workspace_user_block_list",
                    )
                ],
                "constraints": [
                    models.UniqueConstraint(
                        fields=("workspace", "blocker", "blocked"),
                        name="workspace_user_block_unique",
                    ),
                    models.CheckConstraint(
                        condition=models.Q(("blocker", models.F("blocked")), _negated=True),
                        name="workspace_user_block_no_self",
                    ),
                ],
            },
        ),
        migrations.RunSQL(GUARDS_FORWARD, reverse_sql=GUARDS_REVERSE),
        migrations.RunSQL(migrations.RunSQL.noop, reverse_sql=TIMEOUTS),
    ]
