"""Release erased shared freemium names while retaining every dedicated tenant name."""

from django.db import migrations

FORWARD = r"""
SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';
CREATE OR REPLACE FUNCTION public.tenancy_tenant_guard() RETURNS trigger LANGUAGE plpgsql
SECURITY DEFINER SET search_path=pg_catalog,public,pg_temp AS $$
BEGIN
 IF NEW.slug LIKE 'ret-%' AND (TG_OP='INSERT' OR NEW.slug IS DISTINCT FROM OLD.slug)
 AND (TG_OP='INSERT' OR NEW.status<>'deleted'
 OR NOT public.privacy_erasure_context(OLD.organisation_id)) THEN
 RAISE EXCEPTION 'reserved retirement name' USING ERRCODE='23514'; END IF;
 IF TG_OP='UPDATE' AND NEW.slug IS DISTINCT FROM OLD.slug
 AND public.privacy_erasure_context(OLD.organisation_id)
 AND EXISTS(SELECT 1 FROM public.orgs_organisation o WHERE o.id=OLD.organisation_id
 AND o.shared_realm AND NOT o.is_default_community AND o.plan_tier='freemium_pme' AND o.state='closed')
 AND NEW.slug='ret-'||substr(encode(sha256(convert_to(OLD.organisation_id::text,'UTF8')),'hex'),1,16)
 AND NEW.status='deleted' AND NEW.organisation_id=OLD.organisation_id
 AND (to_jsonb(NEW)-ARRAY['slug','status','status_changed_at','updated_at'])
 IS NOT DISTINCT FROM (to_jsonb(OLD)-ARRAY['slug','status','status_changed_at','updated_at']) THEN RETURN NEW; END IF;
 IF TG_OP='DELETE' OR (TG_OP='UPDATE' AND NEW.slug IS DISTINCT FROM OLD.slug) THEN
  RAISE EXCEPTION 'Tenant name remains reserved' USING ERRCODE='23514', CONSTRAINT='tenancy_tenant_slug_permanent'; END IF;
 RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION public.tenancy_tenant_guard() FROM PUBLIC;
CREATE TRIGGER a_tenant_retirement_name BEFORE INSERT ON public.tenancy_tenant
 FOR EACH ROW EXECUTE FUNCTION public.tenancy_tenant_guard();
"""

REVERSE = r"""
SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';
DROP TRIGGER a_tenant_retirement_name ON public.tenancy_tenant;
CREATE OR REPLACE FUNCTION public.tenancy_tenant_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP='DELETE' OR NEW.slug IS DISTINCT FROM OLD.slug THEN
  RAISE EXCEPTION 'Tenant name remains reserved' USING ERRCODE='23514', CONSTRAINT='tenancy_tenant_slug_permanent'; END IF;
 RETURN NEW;
END $$;
"""


class Migration(migrations.Migration):
    dependencies = [
        ("tenancy", "0006_remove_tenant_tenancy_tenant_slug_not_reserved_and_more"),
        ("orgs", "0038_workspace_lifecycle_and_finops_guard"),
    ]
    operations = [migrations.RunSQL(FORWARD, REVERSE)]
