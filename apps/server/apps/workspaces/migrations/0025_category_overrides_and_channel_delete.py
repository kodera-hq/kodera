"""Category role scope and privacy fences; deleted channels release deferred position slots.

A partial UNIQUE index cannot be DEFERRABLE in PostgreSQL. The generated tombstone
key keeps NULLS NOT DISTINCT and deferred sibling reorders while isolating deleted rows.
"""

import django.db.models.constraints
import django.db.models.deletion
from django.db import migrations, models

import core.db.ids

TIMEOUTS = "SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';"
REVERSE_DELETED_POSITIONS = """
UPDATE public.workspaces_channel AS c
SET position = s.base_pos + s.rn
FROM (
    SELECT d.id,
           COALESCE((
               SELECT MAX(p.position)
               FROM public.workspaces_channel AS p
               WHERE p.workspace_id = d.workspace_id
                 AND p.category_id IS NOT DISTINCT FROM d.category_id
                 AND p.lifecycle <> 'deleted'
           ), -1) AS base_pos,
           ROW_NUMBER() OVER (
               PARTITION BY d.workspace_id, d.category_id
               ORDER BY d.id
           ) AS rn
    FROM public.workspaces_channel AS d
    WHERE d.lifecycle = 'deleted'
) AS s
WHERE c.id = s.id;
"""
GUARDS = r"""
ALTER TABLE public.workspaces_workspacecategoryroleoverride
 ADD CONSTRAINT workspace_category_override_permissions_valid CHECK (
  public.workspace_iam_permissions(allow) AND public.workspace_iam_permissions(deny)
  AND allow <@ '["channel.view","message.post","media.connect","media.speak"]'::jsonb
  AND deny <@ '["channel.view","message.post","media.connect","media.speak"]'::jsonb);
CREATE FUNCTION public.workspace_category_override_scope() RETURNS trigger LANGUAGE plpgsql
SET search_path=pg_catalog,public,pg_temp AS $$ BEGIN
 IF TG_OP='UPDATE' AND (NEW.id<>OLD.id OR NEW.workspace_id<>OLD.workspace_id) THEN
  RAISE EXCEPTION 'Override scope is immutable' USING ERRCODE='23514'; END IF;
 IF NOT EXISTS(SELECT 1 FROM public.workspaces_category WHERE id=NEW.category_id AND workspace_id=NEW.workspace_id)
  OR NOT EXISTS(SELECT 1 FROM public.workspaces_workspacerole WHERE id=NEW.role_id AND workspace_id=NEW.workspace_id) THEN
  RAISE EXCEPTION 'Category override belongs to another workspace' USING ERRCODE='23514'; END IF;
 IF NEW.allow ?| ARRAY(SELECT jsonb_array_elements_text(NEW.deny)) THEN
  RAISE EXCEPTION 'Override conflicts' USING ERRCODE='23514'; END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER workspace_category_override_scope BEFORE INSERT OR UPDATE ON public.workspaces_workspacecategoryroleoverride
 FOR EACH ROW EXECUTE FUNCTION public.workspace_category_override_scope();
CREATE TRIGGER aa_privacy_cutoff BEFORE INSERT OR UPDATE OR DELETE ON public.workspaces_workspacecategoryroleoverride
 FOR EACH ROW EXECUTE FUNCTION public.workspace_iam_cutoff_guard();
CREATE FUNCTION public.workspace_category_override_erasure() RETURNS trigger LANGUAGE plpgsql
SECURITY DEFINER SET search_path=pg_catalog,public,pg_temp AS $$ BEGIN
 IF OLD.core_purged_at IS NULL AND NEW.core_purged_at IS NOT NULL THEN
  IF NOT public.privacy_erasure_context(NEW.organisation_reference) THEN
   RAISE EXCEPTION 'workspace category erasure requires worker authority' USING ERRCODE='23514'; END IF;
  DELETE FROM public.workspaces_workspacecategoryroleoverride WHERE workspace_id IN (
   SELECT id FROM public.workspaces_workspace WHERE organisation_id=NEW.organisation_reference);
 END IF;
 RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION public.workspace_category_override_erasure() FROM PUBLIC;
CREATE TRIGGER aa_02_workspace_category_erasure BEFORE UPDATE ON public.orgs_privacyerasure
 FOR EACH ROW EXECUTE FUNCTION public.workspace_category_override_erasure();
"""
GUARDS += r"""

-- SQL document/realtime admission uses the same per-role, per-capability precedence as Core.
CREATE VIEW public.workspaces_effectivechannelroleoverride AS
WITH decisions AS (
 SELECT c.workspace_id, c.id AS channel_id, o.role_id, cap.value AS capability, effect.allowed, 0 AS priority
 FROM public.workspaces_channel c
 JOIN public.workspaces_workspacecategoryroleoverride o ON o.category_id=c.category_id AND o.workspace_id=c.workspace_id
 CROSS JOIN LATERAL (VALUES (o.allow, true), (o.deny, false)) effect(capabilities, allowed)
 CROSS JOIN LATERAL jsonb_array_elements_text(effect.capabilities) cap(value)
 WHERE c.lifecycle<>'deleted' AND c.policy_mode='inherit'
   AND (cap.value IN ('channel.view','message.post') OR c.kind='audio')
 UNION ALL
 SELECT c.workspace_id, c.id, o.role_id, cap.value, effect.allowed, 1
 FROM public.workspaces_channel c
 JOIN public.workspaces_workspacechannelroleoverride o ON o.channel_id=c.id AND o.workspace_id=c.workspace_id
 CROSS JOIN LATERAL (VALUES (o.allow, true), (o.deny, false)) effect(capabilities, allowed)
 CROSS JOIN LATERAL jsonb_array_elements_text(effect.capabilities) cap(value)
 WHERE c.lifecycle<>'deleted'
), chosen AS (
 SELECT DISTINCT ON (workspace_id,channel_id,role_id,capability) * FROM decisions
 ORDER BY workspace_id,channel_id,role_id,capability,priority DESC
)
SELECT workspace_id,channel_id,role_id,
 coalesce(jsonb_agg(capability ORDER BY capability) FILTER(WHERE allowed),'[]'::jsonb) AS allow,
 coalesce(jsonb_agg(capability ORDER BY capability) FILTER(WHERE NOT allowed),'[]'::jsonb) AS deny
FROM chosen GROUP BY workspace_id,channel_id,role_id;
REVOKE ALL ON public.workspaces_effectivechannelroleoverride FROM PUBLIC;
"""

REVERSE = """
DROP VIEW public.workspaces_effectivechannelroleoverride;
DROP TRIGGER aa_02_workspace_category_erasure ON public.orgs_privacyerasure;
DROP FUNCTION public.workspace_category_override_erasure();
DROP TRIGGER aa_privacy_cutoff ON public.workspaces_workspacecategoryroleoverride;
DROP TRIGGER workspace_category_override_scope ON public.workspaces_workspacecategoryroleoverride;
DROP FUNCTION public.workspace_category_override_scope();
ALTER TABLE public.workspaces_workspacecategoryroleoverride DROP CONSTRAINT workspace_category_override_permissions_valid;
"""


class Migration(migrations.Migration):
    dependencies = [
        ("workspaces", "0024_matrix_v12_room_id_guards"),
    ]

    operations = [
        migrations.RunSQL(TIMEOUTS, reverse_sql=TIMEOUTS),
        migrations.CreateModel(
            name="WorkspaceCategoryRoleOverride",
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
                ("allow", models.JSONField(default=list)),
                ("deny", models.JSONField(default=list)),
            ],
        ),
        migrations.RemoveConstraint(
            model_name="channel",
            name="channel_position_unique",
        ),
        migrations.RunSQL(
            migrations.RunSQL.noop,
            reverse_sql=TIMEOUTS + REVERSE_DELETED_POSITIONS,
        ),
        migrations.AddField(
            model_name="channel",
            name="position_tombstone",
            field=models.GeneratedField(
                db_persist=True,
                expression=models.Case(
                    models.When(lifecycle="deleted", then=models.F("id")),
                    default=models.Value(None),
                    output_field=models.UUIDField(),
                ),
                null=True,
                output_field=models.UUIDField(),
            ),
        ),
        migrations.AddConstraint(
            model_name="channel",
            constraint=models.UniqueConstraint(
                deferrable=django.db.models.constraints.Deferrable["DEFERRED"],
                fields=("workspace", "category", "position", "position_tombstone"),
                name="channel_position_unique",
                nulls_distinct=False,
            ),
        ),
        migrations.AddField(
            model_name="workspacecategoryroleoverride",
            name="category",
            field=models.ForeignKey(
                on_delete=django.db.models.deletion.CASCADE, to="workspaces.category"
            ),
        ),
        migrations.AddField(
            model_name="workspacecategoryroleoverride",
            name="role",
            field=models.ForeignKey(
                on_delete=django.db.models.deletion.CASCADE, to="workspaces.workspacerole"
            ),
        ),
        migrations.AddField(
            model_name="workspacecategoryroleoverride",
            name="workspace",
            field=models.ForeignKey(
                on_delete=django.db.models.deletion.RESTRICT, to="workspaces.workspace"
            ),
        ),
        migrations.AddConstraint(
            model_name="workspacecategoryroleoverride",
            constraint=models.UniqueConstraint(
                fields=("category", "role"), name="workspace_category_role_unique"
            ),
        ),
        migrations.RunSQL(TIMEOUTS + GUARDS, reverse_sql=TIMEOUTS + REVERSE),
        migrations.RunSQL(migrations.RunSQL.noop, reverse_sql=TIMEOUTS),
    ]
