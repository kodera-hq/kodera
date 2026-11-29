"""Resolve replay ownership without changing the replay wire/storage schema."""

from importlib import import_module

from django.db import migrations

# Only routed resource families belong here. Personal /me, notifications and push
# writes deliberately have no workspace binding on a shared issuer.
RESOURCE_TABLES = (
    ("orgs_organisation", "organisations", "id", "r.id"),
    ("orgs_organisation", "orgs", "slug", "r.id"),
    ("workspaces_workspace", "workspaces", "id", "r.organisation_id"),
    ("workspaces_channel", "channels", "id", "w.organisation_id"),
    ("docs_document", "documents", "id", "w.organisation_id"),
    ("docs_collection", "collections", "id", "w.organisation_id"),
    ("calendar_calendarevent", "events", "id", "r.organisation_id"),
    ("calendar_caldavsource", "sources", "id", "r.organisation_id"),
    ("calendar_bookingpage", "booking-pages", "id", "r.organisation_id"),
    ("calendar_bookingpage", "booking", "slug", "r.organisation_id"),
    ("calendar_bookingslotreservation", "reservations", "id", "r.organisation_id"),
    ("media_attachment", "attachments", "id", "r.organisation_id"),
    ("orgs_invitation", "invitations", "id", "r.organisation_id"),
    ("billing_order", "orders", "id", "r.organisation_id"),
    ("billing_subscription", "subscriptions", "id", "r.organisation_id"),
    ("billing_invoice", "invoices", "id", "r.organisation_id"),
    ("billing_creditnote", "credit-notes", "id", "r.organisation_id"),
    ("tenancy_tenant", "tenants", "id", "r.organisation_id"),
    ("support_supportticket", "tickets", "id", "r.organisation_id"),
    ("extensions_coexistencebridge", "bridges", "id", "w.organisation_id"),
)

# These statements are migration-owned identifiers, never caller input.
RESOURCE_QUERIES = []
for table, segment, key, org in RESOURCE_TABLES:
    join = (
        " JOIN public.workspaces_workspace w ON w.id=r.workspace_id" if org.startswith("w.") else ""
    )
    value = "$1::uuid" if key == "id" else "$1"
    query = f"SELECT {org}, '{segment}/'||r.{key}::text FROM public.{table} r{join} WHERE ($1 IS NULL OR r.{key}={value}) AND ($2 IS NULL OR {org}=$2)"
    RESOURCE_QUERIES.append((table, segment, key, query))

FORWARD = (
    r"""
SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';
-- Old read-only preview caches lack an immutable workspace binding. Expire them
-- at upgrade rather than retain a workspace name on a shared issuer.
DO $preview$ DECLARE cached record; response jsonb; BEGIN
 FOR cached IN SELECT id,body FROM public.idempotency_record
 WHERE path='/api/v1/workspace-invites/preview' LOOP
  BEGIN response:=convert_from(cached.body,'UTF8')::jsonb;
  EXCEPTION WHEN data_exception THEN response:='{}'::jsonb; END;
  IF response->>'organisationId' IS NULL THEN
   DELETE FROM public.idempotency_record WHERE id=cached.id;
  END IF;
 END LOOP;
END $preview$;
-- Keep only opaque lookup digests, never retired customer-chosen slugs.
CREATE TABLE public.idempotency_erasure_resource (
 organisation_id uuid NOT NULL, token_sha256 text NOT NULL CHECK (token_sha256 ~ '^[0-9a-f]{64}$'),
 PRIMARY KEY (organisation_id, token_sha256)
);
REVOKE ALL ON public.idempotency_erasure_resource FROM PUBLIC;
CREATE INDEX idempotency_erasure_token ON public.idempotency_erasure_resource(token_sha256);
CREATE FUNCTION public.idempotency_live_resources(p_segment text DEFAULT NULL,p_value text DEFAULT NULL,p_org uuid DEFAULT NULL)
RETURNS TABLE(organisation_id uuid, token text) LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,public,pg_temp AS $body$
BEGIN
"""
    + "\n".join(
        f"IF (p_segment IS NULL OR p_segment='{segment}') AND (p_value IS NULL OR '{key}'='slug' OR p_value ~* '^[0-9a-f]{{8}}-[0-9a-f]{{4}}-[0-9a-f]{{4}}-[0-9a-f]{{4}}-[0-9a-f]{{12}}$') AND to_regclass('public.{table}') IS NOT NULL THEN RETURN QUERY EXECUTE '{query.replace(chr(39), chr(39) * 2)}' USING p_value,p_org; END IF;"
        for table, segment, key, query in RESOURCE_QUERIES
    )
    + r"""
END $body$;
REVOKE ALL ON FUNCTION public.idempotency_live_resources(text,text,uuid) FROM PUBLIC;
CREATE FUNCTION public.idempotency_capture_erasure_resources() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public,pg_temp AS $$
BEGIN
 INSERT INTO public.idempotency_erasure_resource
 SELECT organisation_id,encode(sha256(convert_to(token,'UTF8')),'hex') FROM public.idempotency_live_resources(NULL,NULL,NEW.organisation_reference)
 WHERE organisation_id=NEW.organisation_reference ON CONFLICT DO NOTHING;
 RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION public.idempotency_capture_erasure_resources() FROM PUBLIC;
CREATE TRIGGER aa_01_idempotency_resources BEFORE INSERT ON public.orgs_privacyerasure
FOR EACH ROW EXECUTE FUNCTION public.idempotency_capture_erasure_resources();
INSERT INTO public.idempotency_erasure_resource
SELECT r.organisation_id,encode(sha256(convert_to(r.token,'UTF8')),'hex') FROM public.orgs_privacyerasure p
CROSS JOIN LATERAL public.idempotency_live_resources(NULL,NULL,p.organisation_reference) r
ON CONFLICT DO NOTHING;

CREATE FUNCTION public.idempotency_target_orgs(p_issuer text,p_subject text,p_path text,p_location text,p_body bytea)
RETURNS SETOF uuid LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,public,pg_temp AS $$
DECLARE parts text[]; response jsonb; response_org text; response_workspace text; response_slug text; resolved uuid[];
BEGIN
 -- A realm is authority for an entire workspace only when it is dedicated.
 RETURN QUERY SELECT o.id FROM public.orgs_organisation o
 WHERE o.issuer=p_issuer AND NOT o.shared_realm AND NOT o.is_default_community;
 IF p_issuer LIKE 'urn:kodera:webhook:%' AND p_subject ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$' THEN
  RETURN NEXT p_subject::uuid;
  RETURN;
 END IF;
 FOR parts IN SELECT regexp_matches(coalesce(p_path,'')||'/'||coalesce(p_location,''),
 '/(organisations|orgs|workspaces|channels|documents|collections|events|sources|booking-pages|booking|reservations|attachments|invitations|orders|subscriptions|invoices|credit-notes|tenants|tickets|bridges)/([^/?#]+)', 'g') LOOP
  IF parts[1]='organisations' AND parts[2] ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$' THEN
   RETURN NEXT parts[2]::uuid;
   RETURN;
  END IF;
  IF parts[2] ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$' THEN
   parts[2]:=lower(parts[2]);
  END IF;
  SELECT array_agg(DISTINCT live.organisation_id) INTO resolved
  FROM public.idempotency_live_resources(parts[1],parts[2],NULL) live
  WHERE live.organisation_id IS NOT NULL;
  -- Slugs can be released after Core purge. Their current live owner takes
  -- precedence over a tombstone; UUID resources use the saved binding once gone.
  IF resolved IS NULL THEN
   SELECT array_agg(DISTINCT saved.organisation_id) INTO resolved
   FROM public.idempotency_erasure_resource saved
   WHERE saved.token_sha256=encode(sha256(convert_to(parts[1]||'/'||parts[2],'UTF8')),'hex');
  END IF;
  -- The outer request resource owns the operation. A foreign nested ID in an
  -- invalid request, or an incidental response link, cannot erase sibling replays.
  IF resolved IS NOT NULL THEN
   RETURN QUERY SELECT unnest(resolved);
   RETURN;
  END IF;
 END LOOP;
 -- Global creation/claim/acceptance responses carry this server-resolved binding.
 IF p_path IN ('/api/v1/workspaces','/api/v1/workspaces/self-serve','/api/v1/workspaces/instant-claim',
 '/api/v1/organisations','/api/v1/owner-claims/actions/consume','/api/v1/invitations/accept',
 '/api/v1/workspace-invites/preview','/api/v1/workspace-invites/redeem') THEN
  BEGIN response:=convert_from(p_body,'UTF8')::jsonb;
  EXCEPTION WHEN data_exception THEN response:='{}'::jsonb; END;
  response_org:=coalesce(response->>'organisation_id',response->>'organisationId',response#>>'{organisation,id}',response#>>'{membership,organisation_id}');
  IF response_org ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$' THEN
   RETURN NEXT response_org::uuid;
   RETURN;
  END IF;
  -- The pre-existing instant-claim representation uses a workspace UUID and
  -- public frontend links rather than an organisation link.
  response_workspace:=coalesce(response->>'workspaceId',response->>'workspace_id',response#>>'{workspace,id}');
  IF response_workspace ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$' THEN
   RETURN QUERY SELECT r.organisation_id FROM public.idempotency_live_resources('workspaces',lower(response_workspace),NULL) r;
   RETURN QUERY SELECT r.organisation_id FROM public.idempotency_erasure_resource r
   WHERE r.token_sha256=encode(sha256(convert_to('workspaces/'||lower(response_workspace),'UTF8')),'hex');
   RETURN;
  END IF;
  response_slug:=coalesce(response->>'organisationSlug',response->>'organisation_slug',response->>'workspaceSlug',response#>>'{workspace,slug}');
  IF response_slug IS NOT NULL THEN
   SELECT array_agg(DISTINCT r.organisation_id) INTO resolved
   FROM public.idempotency_live_resources('orgs',response_slug,NULL) r;
   IF resolved IS NULL THEN
    SELECT array_agg(DISTINCT r.organisation_id) INTO resolved FROM public.idempotency_erasure_resource r
    WHERE r.token_sha256=encode(sha256(convert_to('orgs/'||response_slug,'UTF8')),'hex');
   END IF;
   RETURN QUERY SELECT unnest(resolved);
  END IF;
 END IF;
END $$;
REVOKE ALL ON FUNCTION public.idempotency_target_orgs(text,text,text,text,bytea) FROM PUBLIC;
"""
)

_previous = import_module("core.idempotency.migrations.0002_privacy_cutoff_guard").FORWARD
_start = _previous.index("    FOR org IN")
_end = _previous.index("    LOOP", _start)
_guard = (
    _previous[:_start]
    + """    FOR org IN
        SELECT DISTINCT target FROM public.idempotency_target_orgs(
            NEW.issuer,NEW.subject,NEW.path,NEW.location,NEW.body) target WHERE target IS NOT NULL ORDER BY target
"""
    + _previous[_end:]
)
# Organisation principal tombstones apply only to dedicated realms. Shared realm
# identities remain usable in sibling workspaces and for personal account writes.
_guard = _guard.replace(
    "WHERE COALESCE(pe.inventory",
    "JOIN public.orgs_organisation o ON o.id=pe.organisation_reference\n        WHERE NOT o.shared_realm AND NOT o.is_default_community AND COALESCE(pe.inventory",
)
FORWARD += _guard
REVERSE = (
    _previous
    + r"""
DROP TRIGGER aa_01_idempotency_resources ON public.orgs_privacyerasure;
DROP FUNCTION public.idempotency_capture_erasure_resources();
DROP FUNCTION public.idempotency_target_orgs(text,text,text,text,bytea);
DROP FUNCTION public.idempotency_live_resources(text,text,uuid);
DROP TABLE public.idempotency_erasure_resource;
"""
)


class Migration(migrations.Migration):
    dependencies = [
        ("idempotency", "0002_privacy_cutoff_guard"),
        ("orgs", "0039_matrix_erasure_recovery_bindings"),
    ]
    operations = [migrations.RunSQL(FORWARD, REVERSE)]
