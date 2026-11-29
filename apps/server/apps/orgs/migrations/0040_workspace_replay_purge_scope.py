"""Purge only replay rows belonging to the erased workspace, including retired resources."""

from django.db import migrations

FORWARD = r"""
SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';
DO $guard$ BEGIN
 IF NOT EXISTS (
   SELECT 1 FROM pg_catalog.pg_proc p
   WHERE p.oid='public.core_erasure_completeness_hook()'::regprocedure
     AND btrim(p.prosrc, E' \t\n\r') IS NOT DISTINCT FROM btrim($expected$
DECLARE
    person uuid;
    org uuid;
    email_sha256s jsonb := '[]'::jsonb;
    principal_sha256s jsonb := '[]'::jsonb;
    non_accepted_inv_ids jsonb := '[]'::jsonb;
    inv_delivery_ids jsonb := '[]'::jsonb;
    personal_attachments jsonb := '[]'::jsonb;
    b2b_attachments jsonb := '[]'::jsonb;
    max_upload_exp timestamptz := NULL;
    c_idem bigint := 0;
    c_inv bigint := 0;
    c_b2b_att bigint := 0;
BEGIN
    IF TG_TABLE_NAME = 'orgs_accounterasure' THEN
        person := NEW.user_reference;

        IF TG_OP = 'INSERT' THEN
            SELECT COALESCE(jsonb_agg(sha ORDER BY sha), '[]'::jsonb)
            INTO email_sha256s
            FROM (
                SELECT DISTINCT encode(sha256(convert_to(em, 'UTF8')), 'hex') AS sha
                FROM (
                    SELECT lower(btrim(u.email)) AS em FROM public.identity_user u WHERE u.id = person
                    UNION
                    SELECT lower(btrim(i.email)) AS em FROM public.identity_identity i WHERE i.user_id = person
                ) raw
                WHERE em IS NOT NULL AND em <> '' AND em NOT LIKE 'erased:%'
            ) d;

            SELECT COALESCE(jsonb_agg(sha ORDER BY sha), '[]'::jsonb)
            INTO principal_sha256s
            FROM (
                SELECT DISTINCT encode(sha256(convert_to(i.issuer, 'UTF8') || decode('00', 'hex') || convert_to(i.subject, 'UTF8')), 'hex') AS sha
                FROM public.identity_identity i
                WHERE i.user_id = person AND i.subject NOT LIKE 'erased:%'
            ) p;

            SELECT COALESCE(jsonb_agg(inv.id::text ORDER BY inv.id), '[]'::jsonb)
            INTO non_accepted_inv_ids
            FROM public.orgs_invitation inv
            WHERE inv.state <> 'accepted'
              AND inv.email NOT LIKE 'erased+%@invalid.test'
              AND encode(sha256(convert_to(lower(btrim(inv.email)), 'UTF8')), 'hex') IN (
                  SELECT jsonb_array_elements_text(email_sha256s)
              );

            SELECT COALESCE(jsonb_agg(DISTINCT ib.delivery_id::text ORDER BY ib.delivery_id::text), '[]'::jsonb)
            INTO inv_delivery_ids
            FROM public.orgs_invitationoutboxbinding ib
            LEFT JOIN public.orgs_invitation inv ON inv.id = ib.invitation_id
            LEFT JOIN public.orgs_membership m ON m.id = inv.membership_id
            WHERE m.user_id = person
               OR ib.recipient_email_sha256 IN (SELECT jsonb_array_elements_text(email_sha256s))
               OR ib.invitation_id::text IN (SELECT jsonb_array_elements_text(non_accepted_inv_ids));

            IF to_regclass('public.outbox_outboxdelivery') IS NOT NULL THEN
                IF EXISTS (
                    SELECT 1 FROM public.outbox_outboxdelivery d
                    WHERE d.id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                      AND d.status = 'in_flight'
                ) THEN
                    RAISE EXCEPTION 'account erasure invitation delivery drain required'
                        USING ERRCODE = '23514';
                END IF;

                IF to_regclass('public.outbox_message') IS NOT NULL THEN
                    -- `outbox_message.sealed` holds the AES-GCM ciphertext of recipient PII and link secret;
                    -- setting `sealed = NULL` physically destroys the encrypted PII payload at rest.
                    UPDATE public.outbox_message m
                    SET sealed = NULL
                    FROM public.outbox_outboxdelivery d
                    WHERE d.id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                      AND m.delivery_id = d.id
                      AND m.sealed IS NOT NULL
                      AND NOT EXISTS (
                          SELECT 1 FROM public.orgs_privacyerasure pe
                          WHERE pe.organisation_reference = d.organisation_id
                      );

                    UPDATE public.outbox_outboxdelivery d
                    SET status = 'failed',
                        finished_at = COALESCE(d.finished_at, clock_timestamp()),
                        updated_at = clock_timestamp()
                    WHERE d.id IN (
                        SELECT d2.id FROM public.outbox_outboxdelivery d2
                        WHERE d2.id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                          AND d2.status = 'pending'
                          AND NOT EXISTS (
                              SELECT 1 FROM public.orgs_privacyerasure pe
                              WHERE pe.organisation_reference = d2.organisation_id
                          )
                        ORDER BY d2.id
                        FOR UPDATE
                    );
                END IF;
            END IF;

            UPDATE public.orgs_invitation
            SET state = 'revoked',
                revoked_at = COALESCE(revoked_at, clock_timestamp()),
                updated_at = clock_timestamp()
            WHERE id::text IN (SELECT jsonb_array_elements_text(non_accepted_inv_ids))
              AND state = 'pending';

            IF to_regclass('public.media_attachment') IS NOT NULL THEN
                SELECT COALESCE(
                    jsonb_agg(
                        jsonb_build_object(
                            'id', a.id::text,
                            'organisation_id', a.organisation_id::text,
                            'upload_expires_at', a.upload_expires_at
                        )
                        ORDER BY a.id
                    ),
                    '[]'::jsonb
                )
                INTO personal_attachments
                FROM public.media_attachment a
                JOIN public.orgs_membership m ON m.id = a.uploader_id
                JOIN public.orgs_organisation o ON o.id = a.organisation_id
                WHERE m.user_id = person
                  AND o.is_default_community;

                SELECT COALESCE(jsonb_agg(a.id::text ORDER BY a.id), '[]'::jsonb)
                INTO b2b_attachments
                FROM public.media_attachment a
                JOIN public.orgs_membership m ON m.id = a.uploader_id
                JOIN public.orgs_organisation o ON o.id = a.organisation_id
                WHERE m.user_id = person
                  AND NOT o.is_default_community;
            END IF;

            NEW.inventory := NEW.inventory || jsonb_build_object(
                'person_email_sha256s', email_sha256s,
                'identity_principal_sha256s', principal_sha256s,
                'non_accepted_invitation_ids', non_accepted_inv_ids,
                'invitation_delivery_ids', inv_delivery_ids,
                'account_personal_attachments', personal_attachments,
                'account_b2b_attachments', b2b_attachments
            );
            NEW.inventory_sha256 := public.retention_inventory_digest(NEW.inventory);
            RETURN NEW;

        ELSIF TG_OP = 'UPDATE' THEN
            email_sha256s := COALESCE(
                NEW.inventory->'person_email_sha256s',
                NEW.inventory->'passport_email_sha256s',
                '[]'::jsonb
            );
            principal_sha256s := COALESCE(NEW.inventory->'identity_principal_sha256s', '[]'::jsonb);
            non_accepted_inv_ids := COALESCE(NEW.inventory->'non_accepted_invitation_ids', '[]'::jsonb);
            inv_delivery_ids := COALESCE(NEW.inventory->'invitation_delivery_ids', '[]'::jsonb);
            b2b_attachments := COALESCE(NEW.inventory->'account_b2b_attachments', '[]'::jsonb);

            IF OLD.core_purged_at IS NULL AND NEW.core_purged_at IS NOT NULL THEN
                IF to_regclass('public.idempotency_record') IS NOT NULL THEN
                    DELETE FROM public.idempotency_record r
                    WHERE EXISTS (
                        SELECT 1 FROM public.identity_identity i
                        WHERE i.user_id = person AND r.issuer = i.issuer AND r.subject = i.subject
                    ) OR encode(sha256(convert_to(r.issuer, 'UTF8') || decode('00', 'hex') || convert_to(r.subject, 'UTF8')), 'hex') IN (
                        SELECT jsonb_array_elements_text(principal_sha256s)
                    );
                    GET DIAGNOSTICS c_idem = ROW_COUNT;
                END IF;

                UPDATE public.orgs_invitation
                SET email = 'erased+' || id || '@invalid.test',
                    display_name = NULL,
                    token_digest = decode('', 'hex'),
                    token_sealed = decode('', 'hex'),
                    state = CASE WHEN state = 'pending' THEN 'revoked' ELSE state END,
                    revoked_at = CASE
                        WHEN state = 'pending' THEN COALESCE(revoked_at, clock_timestamp())
                        ELSE revoked_at
                    END,
                    updated_at = clock_timestamp()
                WHERE state <> 'accepted'
                  AND email NOT LIKE 'erased+%@invalid.test'
                  AND (
                      id::text IN (SELECT jsonb_array_elements_text(non_accepted_inv_ids))
                      OR encode(sha256(convert_to(lower(btrim(email)), 'UTF8')), 'hex') IN (
                          SELECT jsonb_array_elements_text(email_sha256s)
                      )
                  );
                GET DIAGNOSTICS c_inv = ROW_COUNT;

                IF to_regclass('public.outbox_outboxdelivery') IS NOT NULL
                   AND to_regclass('public.outbox_message') IS NOT NULL THEN
                    UPDATE public.outbox_message m
                    SET sealed = NULL
                    FROM public.outbox_outboxdelivery d
                    WHERE m.delivery_id = d.id
                      AND m.sealed IS NOT NULL
                      AND (
                          d.id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                          OR EXISTS (
                              SELECT 1 FROM public.orgs_invitationoutboxbinding ib
                              WHERE ib.delivery_id = d.id
                                AND ib.recipient_email_sha256 IN (
                                    SELECT jsonb_array_elements_text(email_sha256s)
                                )
                          )
                      )
                      AND NOT EXISTS (
                          SELECT 1 FROM public.orgs_privacyerasure pe
                          WHERE pe.organisation_reference = d.organisation_id
                      );

                    UPDATE public.outbox_outboxdelivery d
                    SET status = 'failed',
                        finished_at = COALESCE(d.finished_at, clock_timestamp()),
                        updated_at = clock_timestamp()
                    WHERE d.id IN (
                        SELECT d2.id FROM public.outbox_outboxdelivery d2
                        WHERE d2.status = 'pending'
                          AND (
                              d2.id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                              OR EXISTS (
                                  SELECT 1 FROM public.orgs_invitationoutboxbinding ib
                                  WHERE ib.delivery_id = d2.id
                                    AND ib.recipient_email_sha256 IN (
                                        SELECT jsonb_array_elements_text(email_sha256s)
                                    )
                              )
                          )
                          AND NOT EXISTS (
                              SELECT 1 FROM public.orgs_privacyerasure pe
                              WHERE pe.organisation_reference = d2.organisation_id
                          )
                        ORDER BY d2.id
                        FOR UPDATE
                    );
                END IF;

                IF to_regclass('public.media_attachment') IS NOT NULL THEN
                    UPDATE public.media_attachment a
                    SET filename = 'erased-' || a.id || '.bin',
                        updated_at = clock_timestamp()
                    FROM public.orgs_membership m, public.orgs_organisation o
                    WHERE m.id = a.uploader_id
                      AND o.id = a.organisation_id
                      AND m.user_id = person
                      AND NOT o.is_default_community
                      AND a.filename <> 'erased-' || a.id || '.bin';
                    GET DIAGNOSTICS c_b2b_att = ROW_COUNT;
                END IF;

                NEW.counts := COALESCE(NEW.counts, '{}'::jsonb) || jsonb_build_object(
                    'idempotency_records', c_idem,
                    'invitation_contacts', c_inv,
                    'b2b_attachments_scrubbed', c_b2b_att
                );
            END IF;

            -- Account erasure completion: delete ONLY bindings belonging to this erased person.
            IF OLD.status <> 'complete' AND NEW.status = 'complete' THEN
                DELETE FROM public.orgs_invitationoutboxbinding
                WHERE delivery_id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                   OR recipient_email_sha256 IN (SELECT jsonb_array_elements_text(email_sha256s));
            END IF;

            RETURN NEW;
        END IF;

    ELSIF TG_TABLE_NAME = 'orgs_privacyerasure' THEN
        org := NEW.organisation_reference;

        IF TG_OP = 'INSERT' THEN
            SELECT COALESCE(jsonb_agg(sha ORDER BY sha), '[]'::jsonb)
            INTO principal_sha256s
            FROM (
                SELECT DISTINCT encode(sha256(convert_to(i.issuer, 'UTF8') || decode('00', 'hex') || convert_to(i.subject, 'UTF8')), 'hex') AS sha
                FROM public.identity_identity i
                WHERE i.organisation_id = org AND i.subject NOT LIKE 'erased:%'
            ) p;

            IF to_regclass('public.media_attachment') IS NOT NULL THEN
                SELECT max(a.upload_expires_at)
                INTO max_upload_exp
                FROM public.media_attachment a
                WHERE a.organisation_id = org;
            END IF;

            IF to_regclass('public.outbox_outboxdelivery') IS NOT NULL
               AND to_regclass('public.outbox_message') IS NOT NULL THEN
                -- Destroy AES-GCM sealed recipient PII / token ciphertext at rest for org invitations.
                UPDATE public.outbox_message m
                SET sealed = NULL
                FROM public.outbox_outboxdelivery d
                WHERE d.organisation_id = org
                  AND m.delivery_id = d.id
                  AND m.template_id IN ('invitation', 'invitation_account_ready')
                  AND m.sealed IS NOT NULL;

                UPDATE public.outbox_outboxdelivery d
                SET status = 'failed',
                    finished_at = COALESCE(d.finished_at, clock_timestamp()),
                    updated_at = clock_timestamp()
                WHERE d.id IN (
                    SELECT d2.id FROM public.outbox_outboxdelivery d2
                    JOIN public.outbox_message m2 ON m2.delivery_id = d2.id
                    WHERE d2.organisation_id = org
                      AND m2.template_id IN ('invitation', 'invitation_account_ready')
                      AND d2.status = 'pending'
                    ORDER BY d2.id
                    FOR UPDATE OF d2
                );
            END IF;

            NEW.inventory := NEW.inventory || jsonb_build_object(
                'org_principal_sha256s', principal_sha256s,
                'org_attachment_max_upload_expires_at', to_jsonb(max_upload_exp)
            );
            NEW.inventory_sha256 := public.retention_inventory_digest(NEW.inventory);
            RETURN NEW;

        ELSIF TG_OP = 'UPDATE' THEN
            principal_sha256s := COALESCE(NEW.inventory->'org_principal_sha256s', '[]'::jsonb);

            IF OLD.core_purged_at IS NULL AND NEW.core_purged_at IS NOT NULL THEN
                IF to_regclass('public.idempotency_record') IS NOT NULL THEN
                    DELETE FROM public.idempotency_record r
                    WHERE r.issuer = (SELECT o.issuer FROM public.orgs_organisation o WHERE o.id = org)
                       OR (r.issuer LIKE 'urn:kodera:webhook:%' AND r.subject = org::text)
                       OR EXISTS (
                           SELECT 1 FROM public.identity_identity i
                           WHERE i.organisation_id = org AND r.issuer = i.issuer AND r.subject = i.subject
                       )
                       OR encode(sha256(convert_to(r.issuer, 'UTF8') || decode('00', 'hex') || convert_to(r.subject, 'UTF8')), 'hex') IN (
                           SELECT jsonb_array_elements_text(principal_sha256s)
                       );
                    GET DIAGNOSTICS c_idem = ROW_COUNT;
                END IF;

                IF to_regclass('public.outbox_outboxdelivery') IS NOT NULL THEN
                    UPDATE public.outbox_outboxdelivery d
                    SET status = 'failed',
                        finished_at = COALESCE(d.finished_at, clock_timestamp()),
                        updated_at = clock_timestamp()
                    WHERE d.id IN (
                        SELECT d2.id FROM public.outbox_outboxdelivery d2
                        WHERE d2.organisation_id = org AND d2.status = 'pending'
                        ORDER BY d2.id
                        FOR UPDATE
                    );
                END IF;

                NEW.counts := COALESCE(NEW.counts, '{}'::jsonb) || jsonb_build_object(
                    'idempotency_records', c_idem
                );
            END IF;

            -- Organisation-wide erasure completion: delete all invitation bindings of this erased org.
            IF OLD.status <> 'complete' AND NEW.status = 'complete' THEN
                DELETE FROM public.orgs_invitationoutboxbinding WHERE organisation_id = org;
            END IF;

            RETURN NEW;
        END IF;
    END IF;

    RETURN NEW;
END $expected$, E' \t\n\r')
 ) OR NOT EXISTS (
   SELECT 1 FROM pg_catalog.pg_proc p
   WHERE p.oid='public.privacy_complete_erasure(uuid)'::regprocedure
     AND btrim(p.prosrc, E' \t\n\r') IS NOT DISTINCT FROM btrim($expected$
DECLARE request public.orgs_privacyerasure%ROWTYPE; org uuid; extension_pending boolean; ee_pending boolean;
BEGIN
 -- Lock `privacy_erasure_cutoff:<org>` and `orgs_organisation` BEFORE `orgs_privacyerasure` to prevent AB-BA lock inversion.
 SELECT organisation_reference INTO org FROM public.orgs_privacyerasure WHERE id=p_id;
 IF org IS NOT NULL THEN
  PERFORM pg_advisory_xact_lock(hashtextextended('privacy_erasure_cutoff:'||org::text,0));
  PERFORM 1 FROM public.orgs_organisation WHERE id=org FOR UPDATE;
 END IF;
 SELECT * INTO request FROM public.orgs_privacyerasure WHERE id=p_id FOR UPDATE;
 IF NOT FOUND OR request.core_purged_at IS NULL THEN RAISE EXCEPTION 'Core erasure incomplete' USING ERRCODE='23514'; END IF;
 IF request.inventory_sha256 IS DISTINCT FROM public.retention_inventory_digest(request.inventory)
 THEN RAISE EXCEPTION 'erasure inventory digest mismatch' USING ERRCODE='23514'; END IF;
 IF request.status='complete' THEN RETURN true; END IF;
 IF jsonb_typeof(request.inventory->'required_domains') IS DISTINCT FROM 'array'
 THEN RAISE EXCEPTION 'erasure required domains malformed' USING ERRCODE='23514'; END IF;
 IF NOT (request.inventory->'required_domains') @> '["matrix","objects","identity_provider","private_exports"]'::jsonb
 OR (
  (NOT (request.inventory ? 'proximity_inventory_version')
   AND jsonb_array_length(request.inventory->'required_domains') IN (4,5)
   AND NOT ((request.inventory->'required_domains') ? 'proximity_ephemeral'))
  OR (request.inventory->'proximity_inventory_version'='1'::jsonb
   AND jsonb_array_length(request.inventory->'required_domains')=6
   AND (request.inventory->'required_domains') ? 'proximity_ephemeral')
 ) IS NOT TRUE
 OR (SELECT count(DISTINCT value) FROM jsonb_array_elements_text(request.inventory->'required_domains'))
 <>jsonb_array_length(request.inventory->'required_domains')
 OR EXISTS(SELECT 1 FROM jsonb_array_elements_text(request.inventory->'required_domains') d
 WHERE d.value NOT IN ('matrix','objects','identity_provider','private_exports','external_extension_receivers','proximity_ephemeral'))
 OR (to_regclass('public.extensions_installation') IS NOT NULL AND NOT (request.inventory->'required_domains') @> '["external_extension_receivers"]'::jsonb)
 THEN RAISE EXCEPTION 'erasure required domains incomplete' USING ERRCODE='23514'; END IF;
 IF EXISTS(SELECT 1 FROM jsonb_array_elements_text(request.inventory->'required_domains') domain
 WHERE NOT EXISTS(SELECT 1 FROM public.orgs_erasurereceipt receipt WHERE receipt.erasure_id=p_id
 AND receipt.domain=domain.value AND receipt.cutoff_at=request.cutoff_at AND receipt.verified_at>=request.cutoff_at))
 THEN RETURN false; END IF;
 IF to_regclass('public.extensions_installation') IS NOT NULL THEN
  SELECT EXISTS(SELECT 1 FROM public.extensions_installation i JOIN public.workspaces_workspace w ON w.id=i.workspace_id WHERE w.organisation_id=request.organisation_reference) OR EXISTS(SELECT 1 FROM public.extensions_importbatch b JOIN public.workspaces_workspace w ON w.id=b.workspace_id WHERE w.organisation_id=request.organisation_reference) OR EXISTS(SELECT 1 FROM public.extensions_digestconsent c JOIN public.orgs_membership m ON m.id=c.membership_id WHERE m.organisation_id=request.organisation_reference) INTO extension_pending;
  IF extension_pending THEN RETURN false; END IF;
 END IF;
 IF to_regclass('public.ee_audit_ledger') IS NOT NULL THEN
  SELECT EXISTS(SELECT 1 FROM public.ee_saml_pending_request WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_saml_replay_assertion WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_saml_principal WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_saml_idp WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_session WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_group_member WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_group WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_deprovision WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_user WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_token WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_audit_signing_key WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_audit_ledger WHERE organisation_id=request.organisation_reference AND pii_scrubbed_at IS NULL)
   INTO ee_pending;
  IF ee_pending THEN RETURN false; END IF;
 END IF;
 org:=request.organisation_reference;
 PERFORM 1 FROM public.orgs_organisation WHERE id=org AND state='closed' AND deleted_at=request.cutoff_at FOR UPDATE;
 IF NOT FOUND THEN RAISE EXCEPTION 'erasure durable cutoff binding missing' USING ERRCODE='23514'; END IF;
 IF to_regclass('public.idempotency_record') IS NOT NULL THEN
  IF EXISTS(
   SELECT 1 FROM public.idempotency_record r
   WHERE r.issuer=(SELECT o.issuer FROM public.orgs_organisation o WHERE o.id=org)
      OR (r.issuer LIKE 'urn:kodera:webhook:%' AND r.subject=org::text)
      OR EXISTS(SELECT 1 FROM public.identity_identity i WHERE i.organisation_id=org AND r.issuer=i.issuer AND r.subject=i.subject)
      OR encode(sha256(convert_to(r.issuer, 'UTF8') || decode('00', 'hex') || convert_to(r.subject, 'UTF8')), 'hex') IN (
       SELECT jsonb_array_elements_text(COALESCE(request.inventory->'org_principal_sha256s', '[]'::jsonb))
      )
  ) THEN
   RAISE EXCEPTION 'organisation idempotency records still present' USING ERRCODE='23514';
  END IF;
 END IF;
 IF to_regclass('public.support_supportticket') IS NOT NULL THEN
  IF EXISTS(
   SELECT 1 FROM public.support_supportticket t
   WHERE t.organisation_id=org
     AND (t.subject<>'' OR t.body<>'' OR t.reply_to_email IS NOT NULL OR t.contact_email IS NOT NULL OR t.content_erased_at IS NULL)
  ) THEN RAISE EXCEPTION 'organisation support ticket personal data still present' USING ERRCODE='23514'; END IF;
 END IF;
 IF to_regclass('public.notifications_pushsubscription') IS NOT NULL THEN
  IF EXISTS(SELECT 1 FROM public.notifications_pushsubscription WHERE organisation_id=org)
     OR (to_regclass('public.notifications_pushoutbox') IS NOT NULL AND EXISTS(
      SELECT 1 FROM public.notifications_pushoutbox q
      JOIN public.notifications_pushsubscription s ON s.id=q.subscription_id
      WHERE s.organisation_id=org
     )) THEN
   RAISE EXCEPTION 'organisation push subscription personal data still present' USING ERRCODE='23514';
  END IF;
 END IF;
 INSERT INTO public.retention_worker_context VALUES(pg_backend_pid(),txid_current(),'erase','orgs_organisation',org,'{}');
 DELETE FROM public.engine_intents_command WHERE credential_id IN (SELECT id FROM public.engine_intents_credential WHERE organisation_id=org);
 DELETE FROM public.engine_intents_channel_set WHERE organisation_id=org;
 DELETE FROM public.engine_intents_member_set WHERE organisation_id=org;
 DELETE FROM public.engine_intents_known_subject WHERE organisation_id=org;
 DELETE FROM public.engine_intents_credential WHERE organisation_id=org;
 UPDATE public.outbox_realmaccount SET realm_user_id=NULL WHERE delivery_id IN (SELECT id FROM public.outbox_outboxdelivery WHERE organisation_id=org);
 UPDATE public.identity_identity SET subject='erased:'||id,updated_at=clock_timestamp() WHERE organisation_id=org;
 UPDATE public.orgs_privacyerasure SET status='complete',completed_at=clock_timestamp(),updated_at=clock_timestamp() WHERE id=p_id;
 INSERT INTO public.audit_auditevent(id,occurred_at,actor_type,actor_id,actor_label,organisation_id,action,target_urn,retention_class,metadata)
 VALUES(public.retention_new_uuid7(),clock_timestamp(),'system',p_id,'urn:kodera:erasure:'||p_id,org,'privacy.erasure_completed',
 'urn:kodera:organisation:'||org,'standard',jsonb_build_object('request_id',p_id,'domains',jsonb_array_length(request.inventory->'required_domains')));
 DELETE FROM public.retention_worker_context WHERE backend=pg_backend_pid() AND transaction=txid_current()
 AND purpose='erase' AND source_table='orgs_organisation' AND source_id=org;
 RETURN true;
END $expected$, E' \t\n\r')
 ) THEN RAISE EXCEPTION 'unexpected replay purge implementation'; END IF;
END $guard$;

CREATE OR REPLACE FUNCTION public.core_erasure_completeness_hook() RETURNS trigger LANGUAGE plpgsql
SECURITY DEFINER SET search_path = pg_catalog, public, pg_temp AS $$
DECLARE
    person uuid;
    org uuid;
    email_sha256s jsonb := '[]'::jsonb;
    principal_sha256s jsonb := '[]'::jsonb;
    non_accepted_inv_ids jsonb := '[]'::jsonb;
    inv_delivery_ids jsonb := '[]'::jsonb;
    personal_attachments jsonb := '[]'::jsonb;
    b2b_attachments jsonb := '[]'::jsonb;
    max_upload_exp timestamptz := NULL;
    c_idem bigint := 0;
    c_inv bigint := 0;
    c_b2b_att bigint := 0;
BEGIN
    IF TG_TABLE_NAME = 'orgs_accounterasure' THEN
        person := NEW.user_reference;

        IF TG_OP = 'INSERT' THEN
            SELECT COALESCE(jsonb_agg(sha ORDER BY sha), '[]'::jsonb)
            INTO email_sha256s
            FROM (
                SELECT DISTINCT encode(sha256(convert_to(em, 'UTF8')), 'hex') AS sha
                FROM (
                    SELECT lower(btrim(u.email)) AS em FROM public.identity_user u WHERE u.id = person
                    UNION
                    SELECT lower(btrim(i.email)) AS em FROM public.identity_identity i WHERE i.user_id = person
                ) raw
                WHERE em IS NOT NULL AND em <> '' AND em NOT LIKE 'erased:%'
            ) d;

            SELECT COALESCE(jsonb_agg(sha ORDER BY sha), '[]'::jsonb)
            INTO principal_sha256s
            FROM (
                SELECT DISTINCT encode(sha256(convert_to(i.issuer, 'UTF8') || decode('00', 'hex') || convert_to(i.subject, 'UTF8')), 'hex') AS sha
                FROM public.identity_identity i
                WHERE i.user_id = person AND i.subject NOT LIKE 'erased:%'
            ) p;

            SELECT COALESCE(jsonb_agg(inv.id::text ORDER BY inv.id), '[]'::jsonb)
            INTO non_accepted_inv_ids
            FROM public.orgs_invitation inv
            WHERE inv.state <> 'accepted'
              AND inv.email NOT LIKE 'erased+%@invalid.test'
              AND encode(sha256(convert_to(lower(btrim(inv.email)), 'UTF8')), 'hex') IN (
                  SELECT jsonb_array_elements_text(email_sha256s)
              );

            SELECT COALESCE(jsonb_agg(DISTINCT ib.delivery_id::text ORDER BY ib.delivery_id::text), '[]'::jsonb)
            INTO inv_delivery_ids
            FROM public.orgs_invitationoutboxbinding ib
            LEFT JOIN public.orgs_invitation inv ON inv.id = ib.invitation_id
            LEFT JOIN public.orgs_membership m ON m.id = inv.membership_id
            WHERE m.user_id = person
               OR ib.recipient_email_sha256 IN (SELECT jsonb_array_elements_text(email_sha256s))
               OR ib.invitation_id::text IN (SELECT jsonb_array_elements_text(non_accepted_inv_ids));

            IF to_regclass('public.outbox_outboxdelivery') IS NOT NULL THEN
                IF EXISTS (
                    SELECT 1 FROM public.outbox_outboxdelivery d
                    WHERE d.id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                      AND d.status = 'in_flight'
                ) THEN
                    RAISE EXCEPTION 'account erasure invitation delivery drain required'
                        USING ERRCODE = '23514';
                END IF;

                IF to_regclass('public.outbox_message') IS NOT NULL THEN
                    -- `outbox_message.sealed` holds the AES-GCM ciphertext of recipient PII and link secret;
                    -- setting `sealed = NULL` physically destroys the encrypted PII payload at rest.
                    UPDATE public.outbox_message m
                    SET sealed = NULL
                    FROM public.outbox_outboxdelivery d
                    WHERE d.id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                      AND m.delivery_id = d.id
                      AND m.sealed IS NOT NULL
                      AND NOT EXISTS (
                          SELECT 1 FROM public.orgs_privacyerasure pe
                          WHERE pe.organisation_reference = d.organisation_id
                      );

                    UPDATE public.outbox_outboxdelivery d
                    SET status = 'failed',
                        finished_at = COALESCE(d.finished_at, clock_timestamp()),
                        updated_at = clock_timestamp()
                    WHERE d.id IN (
                        SELECT d2.id FROM public.outbox_outboxdelivery d2
                        WHERE d2.id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                          AND d2.status = 'pending'
                          AND NOT EXISTS (
                              SELECT 1 FROM public.orgs_privacyerasure pe
                              WHERE pe.organisation_reference = d2.organisation_id
                          )
                        ORDER BY d2.id
                        FOR UPDATE
                    );
                END IF;
            END IF;

            UPDATE public.orgs_invitation
            SET state = 'revoked',
                revoked_at = COALESCE(revoked_at, clock_timestamp()),
                updated_at = clock_timestamp()
            WHERE id::text IN (SELECT jsonb_array_elements_text(non_accepted_inv_ids))
              AND state = 'pending';

            IF to_regclass('public.media_attachment') IS NOT NULL THEN
                SELECT COALESCE(
                    jsonb_agg(
                        jsonb_build_object(
                            'id', a.id::text,
                            'organisation_id', a.organisation_id::text,
                            'upload_expires_at', a.upload_expires_at
                        )
                        ORDER BY a.id
                    ),
                    '[]'::jsonb
                )
                INTO personal_attachments
                FROM public.media_attachment a
                JOIN public.orgs_membership m ON m.id = a.uploader_id
                JOIN public.orgs_organisation o ON o.id = a.organisation_id
                WHERE m.user_id = person
                  AND o.is_default_community;

                SELECT COALESCE(jsonb_agg(a.id::text ORDER BY a.id), '[]'::jsonb)
                INTO b2b_attachments
                FROM public.media_attachment a
                JOIN public.orgs_membership m ON m.id = a.uploader_id
                JOIN public.orgs_organisation o ON o.id = a.organisation_id
                WHERE m.user_id = person
                  AND NOT o.is_default_community;
            END IF;

            NEW.inventory := NEW.inventory || jsonb_build_object(
                'person_email_sha256s', email_sha256s,
                'identity_principal_sha256s', principal_sha256s,
                'non_accepted_invitation_ids', non_accepted_inv_ids,
                'invitation_delivery_ids', inv_delivery_ids,
                'account_personal_attachments', personal_attachments,
                'account_b2b_attachments', b2b_attachments
            );
            NEW.inventory_sha256 := public.retention_inventory_digest(NEW.inventory);
            RETURN NEW;

        ELSIF TG_OP = 'UPDATE' THEN
            email_sha256s := COALESCE(
                NEW.inventory->'person_email_sha256s',
                NEW.inventory->'passport_email_sha256s',
                '[]'::jsonb
            );
            principal_sha256s := COALESCE(NEW.inventory->'identity_principal_sha256s', '[]'::jsonb);
            non_accepted_inv_ids := COALESCE(NEW.inventory->'non_accepted_invitation_ids', '[]'::jsonb);
            inv_delivery_ids := COALESCE(NEW.inventory->'invitation_delivery_ids', '[]'::jsonb);
            b2b_attachments := COALESCE(NEW.inventory->'account_b2b_attachments', '[]'::jsonb);

            IF OLD.core_purged_at IS NULL AND NEW.core_purged_at IS NOT NULL THEN
                IF to_regclass('public.idempotency_record') IS NOT NULL THEN
                    DELETE FROM public.idempotency_record r
                    WHERE EXISTS (
                        SELECT 1 FROM public.identity_identity i
                        WHERE i.user_id = person AND r.issuer = i.issuer AND r.subject = i.subject
                    ) OR encode(sha256(convert_to(r.issuer, 'UTF8') || decode('00', 'hex') || convert_to(r.subject, 'UTF8')), 'hex') IN (
                        SELECT jsonb_array_elements_text(principal_sha256s)
                    );
                    GET DIAGNOSTICS c_idem = ROW_COUNT;
                END IF;

                UPDATE public.orgs_invitation
                SET email = 'erased+' || id || '@invalid.test',
                    display_name = NULL,
                    token_digest = decode('', 'hex'),
                    token_sealed = decode('', 'hex'),
                    state = CASE WHEN state = 'pending' THEN 'revoked' ELSE state END,
                    revoked_at = CASE
                        WHEN state = 'pending' THEN COALESCE(revoked_at, clock_timestamp())
                        ELSE revoked_at
                    END,
                    updated_at = clock_timestamp()
                WHERE state <> 'accepted'
                  AND email NOT LIKE 'erased+%@invalid.test'
                  AND (
                      id::text IN (SELECT jsonb_array_elements_text(non_accepted_inv_ids))
                      OR encode(sha256(convert_to(lower(btrim(email)), 'UTF8')), 'hex') IN (
                          SELECT jsonb_array_elements_text(email_sha256s)
                      )
                  );
                GET DIAGNOSTICS c_inv = ROW_COUNT;

                IF to_regclass('public.outbox_outboxdelivery') IS NOT NULL
                   AND to_regclass('public.outbox_message') IS NOT NULL THEN
                    UPDATE public.outbox_message m
                    SET sealed = NULL
                    FROM public.outbox_outboxdelivery d
                    WHERE m.delivery_id = d.id
                      AND m.sealed IS NOT NULL
                      AND (
                          d.id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                          OR EXISTS (
                              SELECT 1 FROM public.orgs_invitationoutboxbinding ib
                              WHERE ib.delivery_id = d.id
                                AND ib.recipient_email_sha256 IN (
                                    SELECT jsonb_array_elements_text(email_sha256s)
                                )
                          )
                      )
                      AND NOT EXISTS (
                          SELECT 1 FROM public.orgs_privacyerasure pe
                          WHERE pe.organisation_reference = d.organisation_id
                      );

                    UPDATE public.outbox_outboxdelivery d
                    SET status = 'failed',
                        finished_at = COALESCE(d.finished_at, clock_timestamp()),
                        updated_at = clock_timestamp()
                    WHERE d.id IN (
                        SELECT d2.id FROM public.outbox_outboxdelivery d2
                        WHERE d2.status = 'pending'
                          AND (
                              d2.id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                              OR EXISTS (
                                  SELECT 1 FROM public.orgs_invitationoutboxbinding ib
                                  WHERE ib.delivery_id = d2.id
                                    AND ib.recipient_email_sha256 IN (
                                        SELECT jsonb_array_elements_text(email_sha256s)
                                    )
                              )
                          )
                          AND NOT EXISTS (
                              SELECT 1 FROM public.orgs_privacyerasure pe
                              WHERE pe.organisation_reference = d2.organisation_id
                          )
                        ORDER BY d2.id
                        FOR UPDATE
                    );
                END IF;

                IF to_regclass('public.media_attachment') IS NOT NULL THEN
                    UPDATE public.media_attachment a
                    SET filename = 'erased-' || a.id || '.bin',
                        updated_at = clock_timestamp()
                    FROM public.orgs_membership m, public.orgs_organisation o
                    WHERE m.id = a.uploader_id
                      AND o.id = a.organisation_id
                      AND m.user_id = person
                      AND NOT o.is_default_community
                      AND a.filename <> 'erased-' || a.id || '.bin';
                    GET DIAGNOSTICS c_b2b_att = ROW_COUNT;
                END IF;

                NEW.counts := COALESCE(NEW.counts, '{}'::jsonb) || jsonb_build_object(
                    'idempotency_records', c_idem,
                    'invitation_contacts', c_inv,
                    'b2b_attachments_scrubbed', c_b2b_att
                );
            END IF;

            -- Account erasure completion: delete ONLY bindings belonging to this erased person.
            IF OLD.status <> 'complete' AND NEW.status = 'complete' THEN
                DELETE FROM public.orgs_invitationoutboxbinding
                WHERE delivery_id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                   OR recipient_email_sha256 IN (SELECT jsonb_array_elements_text(email_sha256s));
            END IF;

            RETURN NEW;
        END IF;

    ELSIF TG_TABLE_NAME = 'orgs_privacyerasure' THEN
        org := NEW.organisation_reference;

        IF TG_OP = 'INSERT' THEN
            SELECT COALESCE(jsonb_agg(sha ORDER BY sha), '[]'::jsonb)
            INTO principal_sha256s
            FROM (
                SELECT DISTINCT encode(sha256(convert_to(i.issuer, 'UTF8') || decode('00', 'hex') || convert_to(i.subject, 'UTF8')), 'hex') AS sha
                FROM public.identity_identity i
                WHERE i.organisation_id = org AND i.subject NOT LIKE 'erased:%'
            ) p;

            IF to_regclass('public.media_attachment') IS NOT NULL THEN
                SELECT max(a.upload_expires_at)
                INTO max_upload_exp
                FROM public.media_attachment a
                WHERE a.organisation_id = org;
            END IF;

            IF to_regclass('public.outbox_outboxdelivery') IS NOT NULL
               AND to_regclass('public.outbox_message') IS NOT NULL THEN
                -- Destroy AES-GCM sealed recipient PII / token ciphertext at rest for org invitations.
                UPDATE public.outbox_message m
                SET sealed = NULL
                FROM public.outbox_outboxdelivery d
                WHERE d.organisation_id = org
                  AND m.delivery_id = d.id
                  AND m.template_id IN ('invitation', 'invitation_account_ready')
                  AND m.sealed IS NOT NULL;

                UPDATE public.outbox_outboxdelivery d
                SET status = 'failed',
                    finished_at = COALESCE(d.finished_at, clock_timestamp()),
                    updated_at = clock_timestamp()
                WHERE d.id IN (
                    SELECT d2.id FROM public.outbox_outboxdelivery d2
                    JOIN public.outbox_message m2 ON m2.delivery_id = d2.id
                    WHERE d2.organisation_id = org
                      AND m2.template_id IN ('invitation', 'invitation_account_ready')
                      AND d2.status = 'pending'
                    ORDER BY d2.id
                    FOR UPDATE OF d2
                );
            END IF;

            NEW.inventory := NEW.inventory || jsonb_build_object(
                'org_principal_sha256s', principal_sha256s,
                'org_attachment_max_upload_expires_at', to_jsonb(max_upload_exp)
            );
            NEW.inventory_sha256 := public.retention_inventory_digest(NEW.inventory);
            RETURN NEW;

        ELSIF TG_OP = 'UPDATE' THEN
            principal_sha256s := COALESCE(NEW.inventory->'org_principal_sha256s', '[]'::jsonb);

            IF OLD.core_purged_at IS NULL AND NEW.core_purged_at IS NOT NULL THEN
                IF to_regclass('public.idempotency_record') IS NOT NULL THEN
                    DELETE FROM public.idempotency_record r
                    WHERE org IN (SELECT public.idempotency_target_orgs(r.issuer,r.subject,r.path,r.location,r.body));
                    GET DIAGNOSTICS c_idem = ROW_COUNT;
                END IF;

                IF to_regclass('public.outbox_outboxdelivery') IS NOT NULL THEN
                    UPDATE public.outbox_outboxdelivery d
                    SET status = 'failed',
                        finished_at = COALESCE(d.finished_at, clock_timestamp()),
                        updated_at = clock_timestamp()
                    WHERE d.id IN (
                        SELECT d2.id FROM public.outbox_outboxdelivery d2
                        WHERE d2.organisation_id = org AND d2.status = 'pending'
                        ORDER BY d2.id
                        FOR UPDATE
                    );
                END IF;

                NEW.counts := COALESCE(NEW.counts, '{}'::jsonb) || jsonb_build_object(
                    'idempotency_records', c_idem
                );
            END IF;

            -- Organisation-wide erasure completion: delete all invitation bindings of this erased org.
            IF OLD.status <> 'complete' AND NEW.status = 'complete' THEN
                DELETE FROM public.orgs_invitationoutboxbinding WHERE organisation_id = org;
            END IF;

            RETURN NEW;
        END IF;
    END IF;

    RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION public.core_erasure_completeness_hook() FROM PUBLIC;

CREATE OR REPLACE FUNCTION privacy_complete_erasure(p_id uuid) RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,public,pg_temp SET lock_timeout='3s' SET statement_timeout='30s' AS $$
DECLARE request public.orgs_privacyerasure%ROWTYPE; org uuid; extension_pending boolean; ee_pending boolean;
BEGIN
 -- Lock `privacy_erasure_cutoff:<org>` and `orgs_organisation` BEFORE `orgs_privacyerasure` to prevent AB-BA lock inversion.
 SELECT organisation_reference INTO org FROM public.orgs_privacyerasure WHERE id=p_id;
 IF org IS NOT NULL THEN
  PERFORM pg_advisory_xact_lock(hashtextextended('privacy_erasure_cutoff:'||org::text,0));
  PERFORM 1 FROM public.orgs_organisation WHERE id=org FOR UPDATE;
 END IF;
 SELECT * INTO request FROM public.orgs_privacyerasure WHERE id=p_id FOR UPDATE;
 IF NOT FOUND OR request.core_purged_at IS NULL THEN RAISE EXCEPTION 'Core erasure incomplete' USING ERRCODE='23514'; END IF;
 IF request.inventory_sha256 IS DISTINCT FROM public.retention_inventory_digest(request.inventory)
 THEN RAISE EXCEPTION 'erasure inventory digest mismatch' USING ERRCODE='23514'; END IF;
 IF request.status='complete' THEN RETURN true; END IF;
 IF jsonb_typeof(request.inventory->'required_domains') IS DISTINCT FROM 'array'
 THEN RAISE EXCEPTION 'erasure required domains malformed' USING ERRCODE='23514'; END IF;
 IF NOT (request.inventory->'required_domains') @> '["matrix","objects","identity_provider","private_exports"]'::jsonb
 OR (
  (NOT (request.inventory ? 'proximity_inventory_version')
   AND jsonb_array_length(request.inventory->'required_domains') IN (4,5)
   AND NOT ((request.inventory->'required_domains') ? 'proximity_ephemeral'))
  OR (request.inventory->'proximity_inventory_version'='1'::jsonb
   AND jsonb_array_length(request.inventory->'required_domains')=6
   AND (request.inventory->'required_domains') ? 'proximity_ephemeral')
 ) IS NOT TRUE
 OR (SELECT count(DISTINCT value) FROM jsonb_array_elements_text(request.inventory->'required_domains'))
 <>jsonb_array_length(request.inventory->'required_domains')
 OR EXISTS(SELECT 1 FROM jsonb_array_elements_text(request.inventory->'required_domains') d
 WHERE d.value NOT IN ('matrix','objects','identity_provider','private_exports','external_extension_receivers','proximity_ephemeral'))
 OR (to_regclass('public.extensions_installation') IS NOT NULL AND NOT (request.inventory->'required_domains') @> '["external_extension_receivers"]'::jsonb)
 THEN RAISE EXCEPTION 'erasure required domains incomplete' USING ERRCODE='23514'; END IF;
 IF EXISTS(SELECT 1 FROM jsonb_array_elements_text(request.inventory->'required_domains') domain
 WHERE NOT EXISTS(SELECT 1 FROM public.orgs_erasurereceipt receipt WHERE receipt.erasure_id=p_id
 AND receipt.domain=domain.value AND receipt.cutoff_at=request.cutoff_at AND receipt.verified_at>=request.cutoff_at))
 THEN RETURN false; END IF;
 IF to_regclass('public.extensions_installation') IS NOT NULL THEN
  SELECT EXISTS(SELECT 1 FROM public.extensions_installation i JOIN public.workspaces_workspace w ON w.id=i.workspace_id WHERE w.organisation_id=request.organisation_reference) OR EXISTS(SELECT 1 FROM public.extensions_importbatch b JOIN public.workspaces_workspace w ON w.id=b.workspace_id WHERE w.organisation_id=request.organisation_reference) OR EXISTS(SELECT 1 FROM public.extensions_digestconsent c JOIN public.orgs_membership m ON m.id=c.membership_id WHERE m.organisation_id=request.organisation_reference) INTO extension_pending;
  IF extension_pending THEN RETURN false; END IF;
 END IF;
 IF to_regclass('public.ee_audit_ledger') IS NOT NULL THEN
  SELECT EXISTS(SELECT 1 FROM public.ee_saml_pending_request WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_saml_replay_assertion WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_saml_principal WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_saml_idp WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_session WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_group_member WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_group WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_deprovision WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_user WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_token WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_audit_signing_key WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_audit_ledger WHERE organisation_id=request.organisation_reference AND pii_scrubbed_at IS NULL)
   INTO ee_pending;
  IF ee_pending THEN RETURN false; END IF;
 END IF;
 org:=request.organisation_reference;
 PERFORM 1 FROM public.orgs_organisation WHERE id=org AND state='closed' AND deleted_at=request.cutoff_at FOR UPDATE;
 IF NOT FOUND THEN RAISE EXCEPTION 'erasure durable cutoff binding missing' USING ERRCODE='23514'; END IF;
 IF to_regclass('public.idempotency_record') IS NOT NULL THEN
  IF EXISTS(
   SELECT 1 FROM public.idempotency_record r
   WHERE org IN (SELECT public.idempotency_target_orgs(r.issuer,r.subject,r.path,r.location,r.body))
  ) THEN
   RAISE EXCEPTION 'organisation idempotency records still present' USING ERRCODE='23514';
  END IF;
 END IF;
 IF to_regclass('public.support_supportticket') IS NOT NULL THEN
  IF EXISTS(
   SELECT 1 FROM public.support_supportticket t
   WHERE t.organisation_id=org
     AND (t.subject<>'' OR t.body<>'' OR t.reply_to_email IS NOT NULL OR t.contact_email IS NOT NULL OR t.content_erased_at IS NULL)
  ) THEN RAISE EXCEPTION 'organisation support ticket personal data still present' USING ERRCODE='23514'; END IF;
 END IF;
 IF to_regclass('public.notifications_pushsubscription') IS NOT NULL THEN
  IF EXISTS(SELECT 1 FROM public.notifications_pushsubscription WHERE organisation_id=org)
     OR (to_regclass('public.notifications_pushoutbox') IS NOT NULL AND EXISTS(
      SELECT 1 FROM public.notifications_pushoutbox q
      JOIN public.notifications_pushsubscription s ON s.id=q.subscription_id
      WHERE s.organisation_id=org
     )) THEN
   RAISE EXCEPTION 'organisation push subscription personal data still present' USING ERRCODE='23514';
  END IF;
 END IF;
 INSERT INTO public.retention_worker_context VALUES(pg_backend_pid(),txid_current(),'erase','orgs_organisation',org,'{}');
 DELETE FROM public.engine_intents_command WHERE credential_id IN (SELECT id FROM public.engine_intents_credential WHERE organisation_id=org);
 DELETE FROM public.engine_intents_channel_set WHERE organisation_id=org;
 DELETE FROM public.engine_intents_member_set WHERE organisation_id=org;
 DELETE FROM public.engine_intents_known_subject WHERE organisation_id=org;
 DELETE FROM public.engine_intents_credential WHERE organisation_id=org;
 UPDATE public.outbox_realmaccount SET realm_user_id=NULL WHERE delivery_id IN (SELECT id FROM public.outbox_outboxdelivery WHERE organisation_id=org);
 UPDATE public.identity_identity SET subject='erased:'||id,updated_at=clock_timestamp() WHERE organisation_id=org;
 UPDATE public.orgs_privacyerasure SET status='complete',completed_at=clock_timestamp(),updated_at=clock_timestamp() WHERE id=p_id;
 INSERT INTO public.audit_auditevent(id,occurred_at,actor_type,actor_id,actor_label,organisation_id,action,target_urn,retention_class,metadata)
 VALUES(public.retention_new_uuid7(),clock_timestamp(),'system',p_id,'urn:kodera:erasure:'||p_id,org,'privacy.erasure_completed',
 'urn:kodera:organisation:'||org,'standard',jsonb_build_object('request_id',p_id,'domains',jsonb_array_length(request.inventory->'required_domains')));
 DELETE FROM public.retention_worker_context WHERE backend=pg_backend_pid() AND transaction=txid_current()
 AND purpose='erase' AND source_table='orgs_organisation' AND source_id=org;
 RETURN true;
END $$;
REVOKE ALL ON FUNCTION privacy_complete_erasure(uuid) FROM PUBLIC;
"""

REVERSE = r"""
SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';
DO $guard$ BEGIN
 IF NOT EXISTS (
   SELECT 1 FROM pg_catalog.pg_proc p
   WHERE p.oid='public.core_erasure_completeness_hook()'::regprocedure
     AND btrim(p.prosrc, E' \t\n\r') IS NOT DISTINCT FROM btrim($expected$
DECLARE
    person uuid;
    org uuid;
    email_sha256s jsonb := '[]'::jsonb;
    principal_sha256s jsonb := '[]'::jsonb;
    non_accepted_inv_ids jsonb := '[]'::jsonb;
    inv_delivery_ids jsonb := '[]'::jsonb;
    personal_attachments jsonb := '[]'::jsonb;
    b2b_attachments jsonb := '[]'::jsonb;
    max_upload_exp timestamptz := NULL;
    c_idem bigint := 0;
    c_inv bigint := 0;
    c_b2b_att bigint := 0;
BEGIN
    IF TG_TABLE_NAME = 'orgs_accounterasure' THEN
        person := NEW.user_reference;

        IF TG_OP = 'INSERT' THEN
            SELECT COALESCE(jsonb_agg(sha ORDER BY sha), '[]'::jsonb)
            INTO email_sha256s
            FROM (
                SELECT DISTINCT encode(sha256(convert_to(em, 'UTF8')), 'hex') AS sha
                FROM (
                    SELECT lower(btrim(u.email)) AS em FROM public.identity_user u WHERE u.id = person
                    UNION
                    SELECT lower(btrim(i.email)) AS em FROM public.identity_identity i WHERE i.user_id = person
                ) raw
                WHERE em IS NOT NULL AND em <> '' AND em NOT LIKE 'erased:%'
            ) d;

            SELECT COALESCE(jsonb_agg(sha ORDER BY sha), '[]'::jsonb)
            INTO principal_sha256s
            FROM (
                SELECT DISTINCT encode(sha256(convert_to(i.issuer, 'UTF8') || decode('00', 'hex') || convert_to(i.subject, 'UTF8')), 'hex') AS sha
                FROM public.identity_identity i
                WHERE i.user_id = person AND i.subject NOT LIKE 'erased:%'
            ) p;

            SELECT COALESCE(jsonb_agg(inv.id::text ORDER BY inv.id), '[]'::jsonb)
            INTO non_accepted_inv_ids
            FROM public.orgs_invitation inv
            WHERE inv.state <> 'accepted'
              AND inv.email NOT LIKE 'erased+%@invalid.test'
              AND encode(sha256(convert_to(lower(btrim(inv.email)), 'UTF8')), 'hex') IN (
                  SELECT jsonb_array_elements_text(email_sha256s)
              );

            SELECT COALESCE(jsonb_agg(DISTINCT ib.delivery_id::text ORDER BY ib.delivery_id::text), '[]'::jsonb)
            INTO inv_delivery_ids
            FROM public.orgs_invitationoutboxbinding ib
            LEFT JOIN public.orgs_invitation inv ON inv.id = ib.invitation_id
            LEFT JOIN public.orgs_membership m ON m.id = inv.membership_id
            WHERE m.user_id = person
               OR ib.recipient_email_sha256 IN (SELECT jsonb_array_elements_text(email_sha256s))
               OR ib.invitation_id::text IN (SELECT jsonb_array_elements_text(non_accepted_inv_ids));

            IF to_regclass('public.outbox_outboxdelivery') IS NOT NULL THEN
                IF EXISTS (
                    SELECT 1 FROM public.outbox_outboxdelivery d
                    WHERE d.id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                      AND d.status = 'in_flight'
                ) THEN
                    RAISE EXCEPTION 'account erasure invitation delivery drain required'
                        USING ERRCODE = '23514';
                END IF;

                IF to_regclass('public.outbox_message') IS NOT NULL THEN
                    -- `outbox_message.sealed` holds the AES-GCM ciphertext of recipient PII and link secret;
                    -- setting `sealed = NULL` physically destroys the encrypted PII payload at rest.
                    UPDATE public.outbox_message m
                    SET sealed = NULL
                    FROM public.outbox_outboxdelivery d
                    WHERE d.id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                      AND m.delivery_id = d.id
                      AND m.sealed IS NOT NULL
                      AND NOT EXISTS (
                          SELECT 1 FROM public.orgs_privacyerasure pe
                          WHERE pe.organisation_reference = d.organisation_id
                      );

                    UPDATE public.outbox_outboxdelivery d
                    SET status = 'failed',
                        finished_at = COALESCE(d.finished_at, clock_timestamp()),
                        updated_at = clock_timestamp()
                    WHERE d.id IN (
                        SELECT d2.id FROM public.outbox_outboxdelivery d2
                        WHERE d2.id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                          AND d2.status = 'pending'
                          AND NOT EXISTS (
                              SELECT 1 FROM public.orgs_privacyerasure pe
                              WHERE pe.organisation_reference = d2.organisation_id
                          )
                        ORDER BY d2.id
                        FOR UPDATE
                    );
                END IF;
            END IF;

            UPDATE public.orgs_invitation
            SET state = 'revoked',
                revoked_at = COALESCE(revoked_at, clock_timestamp()),
                updated_at = clock_timestamp()
            WHERE id::text IN (SELECT jsonb_array_elements_text(non_accepted_inv_ids))
              AND state = 'pending';

            IF to_regclass('public.media_attachment') IS NOT NULL THEN
                SELECT COALESCE(
                    jsonb_agg(
                        jsonb_build_object(
                            'id', a.id::text,
                            'organisation_id', a.organisation_id::text,
                            'upload_expires_at', a.upload_expires_at
                        )
                        ORDER BY a.id
                    ),
                    '[]'::jsonb
                )
                INTO personal_attachments
                FROM public.media_attachment a
                JOIN public.orgs_membership m ON m.id = a.uploader_id
                JOIN public.orgs_organisation o ON o.id = a.organisation_id
                WHERE m.user_id = person
                  AND o.is_default_community;

                SELECT COALESCE(jsonb_agg(a.id::text ORDER BY a.id), '[]'::jsonb)
                INTO b2b_attachments
                FROM public.media_attachment a
                JOIN public.orgs_membership m ON m.id = a.uploader_id
                JOIN public.orgs_organisation o ON o.id = a.organisation_id
                WHERE m.user_id = person
                  AND NOT o.is_default_community;
            END IF;

            NEW.inventory := NEW.inventory || jsonb_build_object(
                'person_email_sha256s', email_sha256s,
                'identity_principal_sha256s', principal_sha256s,
                'non_accepted_invitation_ids', non_accepted_inv_ids,
                'invitation_delivery_ids', inv_delivery_ids,
                'account_personal_attachments', personal_attachments,
                'account_b2b_attachments', b2b_attachments
            );
            NEW.inventory_sha256 := public.retention_inventory_digest(NEW.inventory);
            RETURN NEW;

        ELSIF TG_OP = 'UPDATE' THEN
            email_sha256s := COALESCE(
                NEW.inventory->'person_email_sha256s',
                NEW.inventory->'passport_email_sha256s',
                '[]'::jsonb
            );
            principal_sha256s := COALESCE(NEW.inventory->'identity_principal_sha256s', '[]'::jsonb);
            non_accepted_inv_ids := COALESCE(NEW.inventory->'non_accepted_invitation_ids', '[]'::jsonb);
            inv_delivery_ids := COALESCE(NEW.inventory->'invitation_delivery_ids', '[]'::jsonb);
            b2b_attachments := COALESCE(NEW.inventory->'account_b2b_attachments', '[]'::jsonb);

            IF OLD.core_purged_at IS NULL AND NEW.core_purged_at IS NOT NULL THEN
                IF to_regclass('public.idempotency_record') IS NOT NULL THEN
                    DELETE FROM public.idempotency_record r
                    WHERE EXISTS (
                        SELECT 1 FROM public.identity_identity i
                        WHERE i.user_id = person AND r.issuer = i.issuer AND r.subject = i.subject
                    ) OR encode(sha256(convert_to(r.issuer, 'UTF8') || decode('00', 'hex') || convert_to(r.subject, 'UTF8')), 'hex') IN (
                        SELECT jsonb_array_elements_text(principal_sha256s)
                    );
                    GET DIAGNOSTICS c_idem = ROW_COUNT;
                END IF;

                UPDATE public.orgs_invitation
                SET email = 'erased+' || id || '@invalid.test',
                    display_name = NULL,
                    token_digest = decode('', 'hex'),
                    token_sealed = decode('', 'hex'),
                    state = CASE WHEN state = 'pending' THEN 'revoked' ELSE state END,
                    revoked_at = CASE
                        WHEN state = 'pending' THEN COALESCE(revoked_at, clock_timestamp())
                        ELSE revoked_at
                    END,
                    updated_at = clock_timestamp()
                WHERE state <> 'accepted'
                  AND email NOT LIKE 'erased+%@invalid.test'
                  AND (
                      id::text IN (SELECT jsonb_array_elements_text(non_accepted_inv_ids))
                      OR encode(sha256(convert_to(lower(btrim(email)), 'UTF8')), 'hex') IN (
                          SELECT jsonb_array_elements_text(email_sha256s)
                      )
                  );
                GET DIAGNOSTICS c_inv = ROW_COUNT;

                IF to_regclass('public.outbox_outboxdelivery') IS NOT NULL
                   AND to_regclass('public.outbox_message') IS NOT NULL THEN
                    UPDATE public.outbox_message m
                    SET sealed = NULL
                    FROM public.outbox_outboxdelivery d
                    WHERE m.delivery_id = d.id
                      AND m.sealed IS NOT NULL
                      AND (
                          d.id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                          OR EXISTS (
                              SELECT 1 FROM public.orgs_invitationoutboxbinding ib
                              WHERE ib.delivery_id = d.id
                                AND ib.recipient_email_sha256 IN (
                                    SELECT jsonb_array_elements_text(email_sha256s)
                                )
                          )
                      )
                      AND NOT EXISTS (
                          SELECT 1 FROM public.orgs_privacyerasure pe
                          WHERE pe.organisation_reference = d.organisation_id
                      );

                    UPDATE public.outbox_outboxdelivery d
                    SET status = 'failed',
                        finished_at = COALESCE(d.finished_at, clock_timestamp()),
                        updated_at = clock_timestamp()
                    WHERE d.id IN (
                        SELECT d2.id FROM public.outbox_outboxdelivery d2
                        WHERE d2.status = 'pending'
                          AND (
                              d2.id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                              OR EXISTS (
                                  SELECT 1 FROM public.orgs_invitationoutboxbinding ib
                                  WHERE ib.delivery_id = d2.id
                                    AND ib.recipient_email_sha256 IN (
                                        SELECT jsonb_array_elements_text(email_sha256s)
                                    )
                              )
                          )
                          AND NOT EXISTS (
                              SELECT 1 FROM public.orgs_privacyerasure pe
                              WHERE pe.organisation_reference = d2.organisation_id
                          )
                        ORDER BY d2.id
                        FOR UPDATE
                    );
                END IF;

                IF to_regclass('public.media_attachment') IS NOT NULL THEN
                    UPDATE public.media_attachment a
                    SET filename = 'erased-' || a.id || '.bin',
                        updated_at = clock_timestamp()
                    FROM public.orgs_membership m, public.orgs_organisation o
                    WHERE m.id = a.uploader_id
                      AND o.id = a.organisation_id
                      AND m.user_id = person
                      AND NOT o.is_default_community
                      AND a.filename <> 'erased-' || a.id || '.bin';
                    GET DIAGNOSTICS c_b2b_att = ROW_COUNT;
                END IF;

                NEW.counts := COALESCE(NEW.counts, '{}'::jsonb) || jsonb_build_object(
                    'idempotency_records', c_idem,
                    'invitation_contacts', c_inv,
                    'b2b_attachments_scrubbed', c_b2b_att
                );
            END IF;

            -- Account erasure completion: delete ONLY bindings belonging to this erased person.
            IF OLD.status <> 'complete' AND NEW.status = 'complete' THEN
                DELETE FROM public.orgs_invitationoutboxbinding
                WHERE delivery_id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                   OR recipient_email_sha256 IN (SELECT jsonb_array_elements_text(email_sha256s));
            END IF;

            RETURN NEW;
        END IF;

    ELSIF TG_TABLE_NAME = 'orgs_privacyerasure' THEN
        org := NEW.organisation_reference;

        IF TG_OP = 'INSERT' THEN
            SELECT COALESCE(jsonb_agg(sha ORDER BY sha), '[]'::jsonb)
            INTO principal_sha256s
            FROM (
                SELECT DISTINCT encode(sha256(convert_to(i.issuer, 'UTF8') || decode('00', 'hex') || convert_to(i.subject, 'UTF8')), 'hex') AS sha
                FROM public.identity_identity i
                WHERE i.organisation_id = org AND i.subject NOT LIKE 'erased:%'
            ) p;

            IF to_regclass('public.media_attachment') IS NOT NULL THEN
                SELECT max(a.upload_expires_at)
                INTO max_upload_exp
                FROM public.media_attachment a
                WHERE a.organisation_id = org;
            END IF;

            IF to_regclass('public.outbox_outboxdelivery') IS NOT NULL
               AND to_regclass('public.outbox_message') IS NOT NULL THEN
                -- Destroy AES-GCM sealed recipient PII / token ciphertext at rest for org invitations.
                UPDATE public.outbox_message m
                SET sealed = NULL
                FROM public.outbox_outboxdelivery d
                WHERE d.organisation_id = org
                  AND m.delivery_id = d.id
                  AND m.template_id IN ('invitation', 'invitation_account_ready')
                  AND m.sealed IS NOT NULL;

                UPDATE public.outbox_outboxdelivery d
                SET status = 'failed',
                    finished_at = COALESCE(d.finished_at, clock_timestamp()),
                    updated_at = clock_timestamp()
                WHERE d.id IN (
                    SELECT d2.id FROM public.outbox_outboxdelivery d2
                    JOIN public.outbox_message m2 ON m2.delivery_id = d2.id
                    WHERE d2.organisation_id = org
                      AND m2.template_id IN ('invitation', 'invitation_account_ready')
                      AND d2.status = 'pending'
                    ORDER BY d2.id
                    FOR UPDATE OF d2
                );
            END IF;

            NEW.inventory := NEW.inventory || jsonb_build_object(
                'org_principal_sha256s', principal_sha256s,
                'org_attachment_max_upload_expires_at', to_jsonb(max_upload_exp)
            );
            NEW.inventory_sha256 := public.retention_inventory_digest(NEW.inventory);
            RETURN NEW;

        ELSIF TG_OP = 'UPDATE' THEN
            principal_sha256s := COALESCE(NEW.inventory->'org_principal_sha256s', '[]'::jsonb);

            IF OLD.core_purged_at IS NULL AND NEW.core_purged_at IS NOT NULL THEN
                IF to_regclass('public.idempotency_record') IS NOT NULL THEN
                    DELETE FROM public.idempotency_record r
                    WHERE org IN (SELECT public.idempotency_target_orgs(r.issuer,r.subject,r.path,r.location,r.body));
                    GET DIAGNOSTICS c_idem = ROW_COUNT;
                END IF;

                IF to_regclass('public.outbox_outboxdelivery') IS NOT NULL THEN
                    UPDATE public.outbox_outboxdelivery d
                    SET status = 'failed',
                        finished_at = COALESCE(d.finished_at, clock_timestamp()),
                        updated_at = clock_timestamp()
                    WHERE d.id IN (
                        SELECT d2.id FROM public.outbox_outboxdelivery d2
                        WHERE d2.organisation_id = org AND d2.status = 'pending'
                        ORDER BY d2.id
                        FOR UPDATE
                    );
                END IF;

                NEW.counts := COALESCE(NEW.counts, '{}'::jsonb) || jsonb_build_object(
                    'idempotency_records', c_idem
                );
            END IF;

            -- Organisation-wide erasure completion: delete all invitation bindings of this erased org.
            IF OLD.status <> 'complete' AND NEW.status = 'complete' THEN
                DELETE FROM public.orgs_invitationoutboxbinding WHERE organisation_id = org;
            END IF;

            RETURN NEW;
        END IF;
    END IF;

    RETURN NEW;
END $expected$, E' \t\n\r')
 ) OR NOT EXISTS (
   SELECT 1 FROM pg_catalog.pg_proc p
   WHERE p.oid='public.privacy_complete_erasure(uuid)'::regprocedure
     AND btrim(p.prosrc, E' \t\n\r') IS NOT DISTINCT FROM btrim($expected$
DECLARE request public.orgs_privacyerasure%ROWTYPE; org uuid; extension_pending boolean; ee_pending boolean;
BEGIN
 -- Lock `privacy_erasure_cutoff:<org>` and `orgs_organisation` BEFORE `orgs_privacyerasure` to prevent AB-BA lock inversion.
 SELECT organisation_reference INTO org FROM public.orgs_privacyerasure WHERE id=p_id;
 IF org IS NOT NULL THEN
  PERFORM pg_advisory_xact_lock(hashtextextended('privacy_erasure_cutoff:'||org::text,0));
  PERFORM 1 FROM public.orgs_organisation WHERE id=org FOR UPDATE;
 END IF;
 SELECT * INTO request FROM public.orgs_privacyerasure WHERE id=p_id FOR UPDATE;
 IF NOT FOUND OR request.core_purged_at IS NULL THEN RAISE EXCEPTION 'Core erasure incomplete' USING ERRCODE='23514'; END IF;
 IF request.inventory_sha256 IS DISTINCT FROM public.retention_inventory_digest(request.inventory)
 THEN RAISE EXCEPTION 'erasure inventory digest mismatch' USING ERRCODE='23514'; END IF;
 IF request.status='complete' THEN RETURN true; END IF;
 IF jsonb_typeof(request.inventory->'required_domains') IS DISTINCT FROM 'array'
 THEN RAISE EXCEPTION 'erasure required domains malformed' USING ERRCODE='23514'; END IF;
 IF NOT (request.inventory->'required_domains') @> '["matrix","objects","identity_provider","private_exports"]'::jsonb
 OR (
  (NOT (request.inventory ? 'proximity_inventory_version')
   AND jsonb_array_length(request.inventory->'required_domains') IN (4,5)
   AND NOT ((request.inventory->'required_domains') ? 'proximity_ephemeral'))
  OR (request.inventory->'proximity_inventory_version'='1'::jsonb
   AND jsonb_array_length(request.inventory->'required_domains')=6
   AND (request.inventory->'required_domains') ? 'proximity_ephemeral')
 ) IS NOT TRUE
 OR (SELECT count(DISTINCT value) FROM jsonb_array_elements_text(request.inventory->'required_domains'))
 <>jsonb_array_length(request.inventory->'required_domains')
 OR EXISTS(SELECT 1 FROM jsonb_array_elements_text(request.inventory->'required_domains') d
 WHERE d.value NOT IN ('matrix','objects','identity_provider','private_exports','external_extension_receivers','proximity_ephemeral'))
 OR (to_regclass('public.extensions_installation') IS NOT NULL AND NOT (request.inventory->'required_domains') @> '["external_extension_receivers"]'::jsonb)
 THEN RAISE EXCEPTION 'erasure required domains incomplete' USING ERRCODE='23514'; END IF;
 IF EXISTS(SELECT 1 FROM jsonb_array_elements_text(request.inventory->'required_domains') domain
 WHERE NOT EXISTS(SELECT 1 FROM public.orgs_erasurereceipt receipt WHERE receipt.erasure_id=p_id
 AND receipt.domain=domain.value AND receipt.cutoff_at=request.cutoff_at AND receipt.verified_at>=request.cutoff_at))
 THEN RETURN false; END IF;
 IF to_regclass('public.extensions_installation') IS NOT NULL THEN
  SELECT EXISTS(SELECT 1 FROM public.extensions_installation i JOIN public.workspaces_workspace w ON w.id=i.workspace_id WHERE w.organisation_id=request.organisation_reference) OR EXISTS(SELECT 1 FROM public.extensions_importbatch b JOIN public.workspaces_workspace w ON w.id=b.workspace_id WHERE w.organisation_id=request.organisation_reference) OR EXISTS(SELECT 1 FROM public.extensions_digestconsent c JOIN public.orgs_membership m ON m.id=c.membership_id WHERE m.organisation_id=request.organisation_reference) INTO extension_pending;
  IF extension_pending THEN RETURN false; END IF;
 END IF;
 IF to_regclass('public.ee_audit_ledger') IS NOT NULL THEN
  SELECT EXISTS(SELECT 1 FROM public.ee_saml_pending_request WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_saml_replay_assertion WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_saml_principal WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_saml_idp WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_session WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_group_member WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_group WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_deprovision WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_user WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_token WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_audit_signing_key WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_audit_ledger WHERE organisation_id=request.organisation_reference AND pii_scrubbed_at IS NULL)
   INTO ee_pending;
  IF ee_pending THEN RETURN false; END IF;
 END IF;
 org:=request.organisation_reference;
 PERFORM 1 FROM public.orgs_organisation WHERE id=org AND state='closed' AND deleted_at=request.cutoff_at FOR UPDATE;
 IF NOT FOUND THEN RAISE EXCEPTION 'erasure durable cutoff binding missing' USING ERRCODE='23514'; END IF;
 IF to_regclass('public.idempotency_record') IS NOT NULL THEN
  IF EXISTS(
   SELECT 1 FROM public.idempotency_record r
   WHERE org IN (SELECT public.idempotency_target_orgs(r.issuer,r.subject,r.path,r.location,r.body))
  ) THEN
   RAISE EXCEPTION 'organisation idempotency records still present' USING ERRCODE='23514';
  END IF;
 END IF;
 IF to_regclass('public.support_supportticket') IS NOT NULL THEN
  IF EXISTS(
   SELECT 1 FROM public.support_supportticket t
   WHERE t.organisation_id=org
     AND (t.subject<>'' OR t.body<>'' OR t.reply_to_email IS NOT NULL OR t.contact_email IS NOT NULL OR t.content_erased_at IS NULL)
  ) THEN RAISE EXCEPTION 'organisation support ticket personal data still present' USING ERRCODE='23514'; END IF;
 END IF;
 IF to_regclass('public.notifications_pushsubscription') IS NOT NULL THEN
  IF EXISTS(SELECT 1 FROM public.notifications_pushsubscription WHERE organisation_id=org)
     OR (to_regclass('public.notifications_pushoutbox') IS NOT NULL AND EXISTS(
      SELECT 1 FROM public.notifications_pushoutbox q
      JOIN public.notifications_pushsubscription s ON s.id=q.subscription_id
      WHERE s.organisation_id=org
     )) THEN
   RAISE EXCEPTION 'organisation push subscription personal data still present' USING ERRCODE='23514';
  END IF;
 END IF;
 INSERT INTO public.retention_worker_context VALUES(pg_backend_pid(),txid_current(),'erase','orgs_organisation',org,'{}');
 DELETE FROM public.engine_intents_command WHERE credential_id IN (SELECT id FROM public.engine_intents_credential WHERE organisation_id=org);
 DELETE FROM public.engine_intents_channel_set WHERE organisation_id=org;
 DELETE FROM public.engine_intents_member_set WHERE organisation_id=org;
 DELETE FROM public.engine_intents_known_subject WHERE organisation_id=org;
 DELETE FROM public.engine_intents_credential WHERE organisation_id=org;
 UPDATE public.outbox_realmaccount SET realm_user_id=NULL WHERE delivery_id IN (SELECT id FROM public.outbox_outboxdelivery WHERE organisation_id=org);
 UPDATE public.identity_identity SET subject='erased:'||id,updated_at=clock_timestamp() WHERE organisation_id=org;
 UPDATE public.orgs_privacyerasure SET status='complete',completed_at=clock_timestamp(),updated_at=clock_timestamp() WHERE id=p_id;
 INSERT INTO public.audit_auditevent(id,occurred_at,actor_type,actor_id,actor_label,organisation_id,action,target_urn,retention_class,metadata)
 VALUES(public.retention_new_uuid7(),clock_timestamp(),'system',p_id,'urn:kodera:erasure:'||p_id,org,'privacy.erasure_completed',
 'urn:kodera:organisation:'||org,'standard',jsonb_build_object('request_id',p_id,'domains',jsonb_array_length(request.inventory->'required_domains')));
 DELETE FROM public.retention_worker_context WHERE backend=pg_backend_pid() AND transaction=txid_current()
 AND purpose='erase' AND source_table='orgs_organisation' AND source_id=org;
 RETURN true;
END $expected$, E' \t\n\r')
 ) THEN RAISE EXCEPTION 'unexpected replay purge implementation'; END IF;
END $guard$;

CREATE OR REPLACE FUNCTION privacy_complete_erasure(p_id uuid) RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,public,pg_temp SET lock_timeout='3s' SET statement_timeout='30s' AS $$
DECLARE request public.orgs_privacyerasure%ROWTYPE; org uuid; extension_pending boolean; ee_pending boolean;
BEGIN
 -- Lock `privacy_erasure_cutoff:<org>` and `orgs_organisation` BEFORE `orgs_privacyerasure` to prevent AB-BA lock inversion.
 SELECT organisation_reference INTO org FROM public.orgs_privacyerasure WHERE id=p_id;
 IF org IS NOT NULL THEN
  PERFORM pg_advisory_xact_lock(hashtextextended('privacy_erasure_cutoff:'||org::text,0));
  PERFORM 1 FROM public.orgs_organisation WHERE id=org FOR UPDATE;
 END IF;
 SELECT * INTO request FROM public.orgs_privacyerasure WHERE id=p_id FOR UPDATE;
 IF NOT FOUND OR request.core_purged_at IS NULL THEN RAISE EXCEPTION 'Core erasure incomplete' USING ERRCODE='23514'; END IF;
 IF request.inventory_sha256 IS DISTINCT FROM public.retention_inventory_digest(request.inventory)
 THEN RAISE EXCEPTION 'erasure inventory digest mismatch' USING ERRCODE='23514'; END IF;
 IF request.status='complete' THEN RETURN true; END IF;
 IF jsonb_typeof(request.inventory->'required_domains') IS DISTINCT FROM 'array'
 THEN RAISE EXCEPTION 'erasure required domains malformed' USING ERRCODE='23514'; END IF;
 IF NOT (request.inventory->'required_domains') @> '["matrix","objects","identity_provider","private_exports"]'::jsonb
 OR (
  (NOT (request.inventory ? 'proximity_inventory_version')
   AND jsonb_array_length(request.inventory->'required_domains') IN (4,5)
   AND NOT ((request.inventory->'required_domains') ? 'proximity_ephemeral'))
  OR (request.inventory->'proximity_inventory_version'='1'::jsonb
   AND jsonb_array_length(request.inventory->'required_domains')=6
   AND (request.inventory->'required_domains') ? 'proximity_ephemeral')
 ) IS NOT TRUE
 OR (SELECT count(DISTINCT value) FROM jsonb_array_elements_text(request.inventory->'required_domains'))
 <>jsonb_array_length(request.inventory->'required_domains')
 OR EXISTS(SELECT 1 FROM jsonb_array_elements_text(request.inventory->'required_domains') d
 WHERE d.value NOT IN ('matrix','objects','identity_provider','private_exports','external_extension_receivers','proximity_ephemeral'))
 OR (to_regclass('public.extensions_installation') IS NOT NULL AND NOT (request.inventory->'required_domains') @> '["external_extension_receivers"]'::jsonb)
 THEN RAISE EXCEPTION 'erasure required domains incomplete' USING ERRCODE='23514'; END IF;
 IF EXISTS(SELECT 1 FROM jsonb_array_elements_text(request.inventory->'required_domains') domain
 WHERE NOT EXISTS(SELECT 1 FROM public.orgs_erasurereceipt receipt WHERE receipt.erasure_id=p_id
 AND receipt.domain=domain.value AND receipt.cutoff_at=request.cutoff_at AND receipt.verified_at>=request.cutoff_at))
 THEN RETURN false; END IF;
 IF to_regclass('public.extensions_installation') IS NOT NULL THEN
  SELECT EXISTS(SELECT 1 FROM public.extensions_installation i JOIN public.workspaces_workspace w ON w.id=i.workspace_id WHERE w.organisation_id=request.organisation_reference) OR EXISTS(SELECT 1 FROM public.extensions_importbatch b JOIN public.workspaces_workspace w ON w.id=b.workspace_id WHERE w.organisation_id=request.organisation_reference) OR EXISTS(SELECT 1 FROM public.extensions_digestconsent c JOIN public.orgs_membership m ON m.id=c.membership_id WHERE m.organisation_id=request.organisation_reference) INTO extension_pending;
  IF extension_pending THEN RETURN false; END IF;
 END IF;
 IF to_regclass('public.ee_audit_ledger') IS NOT NULL THEN
  SELECT EXISTS(SELECT 1 FROM public.ee_saml_pending_request WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_saml_replay_assertion WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_saml_principal WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_saml_idp WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_session WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_group_member WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_group WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_deprovision WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_user WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_scim_token WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_audit_signing_key WHERE organisation_id=request.organisation_reference)
   OR EXISTS(SELECT 1 FROM public.ee_audit_ledger WHERE organisation_id=request.organisation_reference AND pii_scrubbed_at IS NULL)
   INTO ee_pending;
  IF ee_pending THEN RETURN false; END IF;
 END IF;
 org:=request.organisation_reference;
 PERFORM 1 FROM public.orgs_organisation WHERE id=org AND state='closed' AND deleted_at=request.cutoff_at FOR UPDATE;
 IF NOT FOUND THEN RAISE EXCEPTION 'erasure durable cutoff binding missing' USING ERRCODE='23514'; END IF;
 IF to_regclass('public.idempotency_record') IS NOT NULL THEN
  IF EXISTS(
   SELECT 1 FROM public.idempotency_record r
   WHERE r.issuer=(SELECT o.issuer FROM public.orgs_organisation o WHERE o.id=org)
      OR (r.issuer LIKE 'urn:kodera:webhook:%' AND r.subject=org::text)
      OR EXISTS(SELECT 1 FROM public.identity_identity i WHERE i.organisation_id=org AND r.issuer=i.issuer AND r.subject=i.subject)
      OR encode(sha256(convert_to(r.issuer, 'UTF8') || decode('00', 'hex') || convert_to(r.subject, 'UTF8')), 'hex') IN (
       SELECT jsonb_array_elements_text(COALESCE(request.inventory->'org_principal_sha256s', '[]'::jsonb))
      )
  ) THEN
   RAISE EXCEPTION 'organisation idempotency records still present' USING ERRCODE='23514';
  END IF;
 END IF;
 IF to_regclass('public.support_supportticket') IS NOT NULL THEN
  IF EXISTS(
   SELECT 1 FROM public.support_supportticket t
   WHERE t.organisation_id=org
     AND (t.subject<>'' OR t.body<>'' OR t.reply_to_email IS NOT NULL OR t.contact_email IS NOT NULL OR t.content_erased_at IS NULL)
  ) THEN RAISE EXCEPTION 'organisation support ticket personal data still present' USING ERRCODE='23514'; END IF;
 END IF;
 IF to_regclass('public.notifications_pushsubscription') IS NOT NULL THEN
  IF EXISTS(SELECT 1 FROM public.notifications_pushsubscription WHERE organisation_id=org)
     OR (to_regclass('public.notifications_pushoutbox') IS NOT NULL AND EXISTS(
      SELECT 1 FROM public.notifications_pushoutbox q
      JOIN public.notifications_pushsubscription s ON s.id=q.subscription_id
      WHERE s.organisation_id=org
     )) THEN
   RAISE EXCEPTION 'organisation push subscription personal data still present' USING ERRCODE='23514';
  END IF;
 END IF;
 INSERT INTO public.retention_worker_context VALUES(pg_backend_pid(),txid_current(),'erase','orgs_organisation',org,'{}');
 DELETE FROM public.engine_intents_command WHERE credential_id IN (SELECT id FROM public.engine_intents_credential WHERE organisation_id=org);
 DELETE FROM public.engine_intents_channel_set WHERE organisation_id=org;
 DELETE FROM public.engine_intents_member_set WHERE organisation_id=org;
 DELETE FROM public.engine_intents_known_subject WHERE organisation_id=org;
 DELETE FROM public.engine_intents_credential WHERE organisation_id=org;
 UPDATE public.outbox_realmaccount SET realm_user_id=NULL WHERE delivery_id IN (SELECT id FROM public.outbox_outboxdelivery WHERE organisation_id=org);
 UPDATE public.identity_identity SET subject='erased:'||id,updated_at=clock_timestamp() WHERE organisation_id=org;
 UPDATE public.orgs_privacyerasure SET status='complete',completed_at=clock_timestamp(),updated_at=clock_timestamp() WHERE id=p_id;
 INSERT INTO public.audit_auditevent(id,occurred_at,actor_type,actor_id,actor_label,organisation_id,action,target_urn,retention_class,metadata)
 VALUES(public.retention_new_uuid7(),clock_timestamp(),'system',p_id,'urn:kodera:erasure:'||p_id,org,'privacy.erasure_completed',
 'urn:kodera:organisation:'||org,'standard',jsonb_build_object('request_id',p_id,'domains',jsonb_array_length(request.inventory->'required_domains')));
 DELETE FROM public.retention_worker_context WHERE backend=pg_backend_pid() AND transaction=txid_current()
 AND purpose='erase' AND source_table='orgs_organisation' AND source_id=org;
 RETURN true;
END $$;
REVOKE ALL ON FUNCTION privacy_complete_erasure(uuid) FROM PUBLIC;

CREATE OR REPLACE FUNCTION public.core_erasure_completeness_hook() RETURNS trigger LANGUAGE plpgsql
SECURITY DEFINER SET search_path = pg_catalog, public, pg_temp AS $$
DECLARE
    person uuid;
    org uuid;
    email_sha256s jsonb := '[]'::jsonb;
    principal_sha256s jsonb := '[]'::jsonb;
    non_accepted_inv_ids jsonb := '[]'::jsonb;
    inv_delivery_ids jsonb := '[]'::jsonb;
    personal_attachments jsonb := '[]'::jsonb;
    b2b_attachments jsonb := '[]'::jsonb;
    max_upload_exp timestamptz := NULL;
    c_idem bigint := 0;
    c_inv bigint := 0;
    c_b2b_att bigint := 0;
BEGIN
    IF TG_TABLE_NAME = 'orgs_accounterasure' THEN
        person := NEW.user_reference;

        IF TG_OP = 'INSERT' THEN
            SELECT COALESCE(jsonb_agg(sha ORDER BY sha), '[]'::jsonb)
            INTO email_sha256s
            FROM (
                SELECT DISTINCT encode(sha256(convert_to(em, 'UTF8')), 'hex') AS sha
                FROM (
                    SELECT lower(btrim(u.email)) AS em FROM public.identity_user u WHERE u.id = person
                    UNION
                    SELECT lower(btrim(i.email)) AS em FROM public.identity_identity i WHERE i.user_id = person
                ) raw
                WHERE em IS NOT NULL AND em <> '' AND em NOT LIKE 'erased:%'
            ) d;

            SELECT COALESCE(jsonb_agg(sha ORDER BY sha), '[]'::jsonb)
            INTO principal_sha256s
            FROM (
                SELECT DISTINCT encode(sha256(convert_to(i.issuer, 'UTF8') || decode('00', 'hex') || convert_to(i.subject, 'UTF8')), 'hex') AS sha
                FROM public.identity_identity i
                WHERE i.user_id = person AND i.subject NOT LIKE 'erased:%'
            ) p;

            SELECT COALESCE(jsonb_agg(inv.id::text ORDER BY inv.id), '[]'::jsonb)
            INTO non_accepted_inv_ids
            FROM public.orgs_invitation inv
            WHERE inv.state <> 'accepted'
              AND inv.email NOT LIKE 'erased+%@invalid.test'
              AND encode(sha256(convert_to(lower(btrim(inv.email)), 'UTF8')), 'hex') IN (
                  SELECT jsonb_array_elements_text(email_sha256s)
              );

            SELECT COALESCE(jsonb_agg(DISTINCT ib.delivery_id::text ORDER BY ib.delivery_id::text), '[]'::jsonb)
            INTO inv_delivery_ids
            FROM public.orgs_invitationoutboxbinding ib
            LEFT JOIN public.orgs_invitation inv ON inv.id = ib.invitation_id
            LEFT JOIN public.orgs_membership m ON m.id = inv.membership_id
            WHERE m.user_id = person
               OR ib.recipient_email_sha256 IN (SELECT jsonb_array_elements_text(email_sha256s))
               OR ib.invitation_id::text IN (SELECT jsonb_array_elements_text(non_accepted_inv_ids));

            IF to_regclass('public.outbox_outboxdelivery') IS NOT NULL THEN
                IF EXISTS (
                    SELECT 1 FROM public.outbox_outboxdelivery d
                    WHERE d.id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                      AND d.status = 'in_flight'
                ) THEN
                    RAISE EXCEPTION 'account erasure invitation delivery drain required'
                        USING ERRCODE = '23514';
                END IF;

                IF to_regclass('public.outbox_message') IS NOT NULL THEN
                    -- `outbox_message.sealed` holds the AES-GCM ciphertext of recipient PII and link secret;
                    -- setting `sealed = NULL` physically destroys the encrypted PII payload at rest.
                    UPDATE public.outbox_message m
                    SET sealed = NULL
                    FROM public.outbox_outboxdelivery d
                    WHERE d.id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                      AND m.delivery_id = d.id
                      AND m.sealed IS NOT NULL
                      AND NOT EXISTS (
                          SELECT 1 FROM public.orgs_privacyerasure pe
                          WHERE pe.organisation_reference = d.organisation_id
                      );

                    UPDATE public.outbox_outboxdelivery d
                    SET status = 'failed',
                        finished_at = COALESCE(d.finished_at, clock_timestamp()),
                        updated_at = clock_timestamp()
                    WHERE d.id IN (
                        SELECT d2.id FROM public.outbox_outboxdelivery d2
                        WHERE d2.id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                          AND d2.status = 'pending'
                          AND NOT EXISTS (
                              SELECT 1 FROM public.orgs_privacyerasure pe
                              WHERE pe.organisation_reference = d2.organisation_id
                          )
                        ORDER BY d2.id
                        FOR UPDATE
                    );
                END IF;
            END IF;

            UPDATE public.orgs_invitation
            SET state = 'revoked',
                revoked_at = COALESCE(revoked_at, clock_timestamp()),
                updated_at = clock_timestamp()
            WHERE id::text IN (SELECT jsonb_array_elements_text(non_accepted_inv_ids))
              AND state = 'pending';

            IF to_regclass('public.media_attachment') IS NOT NULL THEN
                SELECT COALESCE(
                    jsonb_agg(
                        jsonb_build_object(
                            'id', a.id::text,
                            'organisation_id', a.organisation_id::text,
                            'upload_expires_at', a.upload_expires_at
                        )
                        ORDER BY a.id
                    ),
                    '[]'::jsonb
                )
                INTO personal_attachments
                FROM public.media_attachment a
                JOIN public.orgs_membership m ON m.id = a.uploader_id
                JOIN public.orgs_organisation o ON o.id = a.organisation_id
                WHERE m.user_id = person
                  AND o.is_default_community;

                SELECT COALESCE(jsonb_agg(a.id::text ORDER BY a.id), '[]'::jsonb)
                INTO b2b_attachments
                FROM public.media_attachment a
                JOIN public.orgs_membership m ON m.id = a.uploader_id
                JOIN public.orgs_organisation o ON o.id = a.organisation_id
                WHERE m.user_id = person
                  AND NOT o.is_default_community;
            END IF;

            NEW.inventory := NEW.inventory || jsonb_build_object(
                'person_email_sha256s', email_sha256s,
                'identity_principal_sha256s', principal_sha256s,
                'non_accepted_invitation_ids', non_accepted_inv_ids,
                'invitation_delivery_ids', inv_delivery_ids,
                'account_personal_attachments', personal_attachments,
                'account_b2b_attachments', b2b_attachments
            );
            NEW.inventory_sha256 := public.retention_inventory_digest(NEW.inventory);
            RETURN NEW;

        ELSIF TG_OP = 'UPDATE' THEN
            email_sha256s := COALESCE(
                NEW.inventory->'person_email_sha256s',
                NEW.inventory->'passport_email_sha256s',
                '[]'::jsonb
            );
            principal_sha256s := COALESCE(NEW.inventory->'identity_principal_sha256s', '[]'::jsonb);
            non_accepted_inv_ids := COALESCE(NEW.inventory->'non_accepted_invitation_ids', '[]'::jsonb);
            inv_delivery_ids := COALESCE(NEW.inventory->'invitation_delivery_ids', '[]'::jsonb);
            b2b_attachments := COALESCE(NEW.inventory->'account_b2b_attachments', '[]'::jsonb);

            IF OLD.core_purged_at IS NULL AND NEW.core_purged_at IS NOT NULL THEN
                IF to_regclass('public.idempotency_record') IS NOT NULL THEN
                    DELETE FROM public.idempotency_record r
                    WHERE EXISTS (
                        SELECT 1 FROM public.identity_identity i
                        WHERE i.user_id = person AND r.issuer = i.issuer AND r.subject = i.subject
                    ) OR encode(sha256(convert_to(r.issuer, 'UTF8') || decode('00', 'hex') || convert_to(r.subject, 'UTF8')), 'hex') IN (
                        SELECT jsonb_array_elements_text(principal_sha256s)
                    );
                    GET DIAGNOSTICS c_idem = ROW_COUNT;
                END IF;

                UPDATE public.orgs_invitation
                SET email = 'erased+' || id || '@invalid.test',
                    display_name = NULL,
                    token_digest = decode('', 'hex'),
                    token_sealed = decode('', 'hex'),
                    state = CASE WHEN state = 'pending' THEN 'revoked' ELSE state END,
                    revoked_at = CASE
                        WHEN state = 'pending' THEN COALESCE(revoked_at, clock_timestamp())
                        ELSE revoked_at
                    END,
                    updated_at = clock_timestamp()
                WHERE state <> 'accepted'
                  AND email NOT LIKE 'erased+%@invalid.test'
                  AND (
                      id::text IN (SELECT jsonb_array_elements_text(non_accepted_inv_ids))
                      OR encode(sha256(convert_to(lower(btrim(email)), 'UTF8')), 'hex') IN (
                          SELECT jsonb_array_elements_text(email_sha256s)
                      )
                  );
                GET DIAGNOSTICS c_inv = ROW_COUNT;

                IF to_regclass('public.outbox_outboxdelivery') IS NOT NULL
                   AND to_regclass('public.outbox_message') IS NOT NULL THEN
                    UPDATE public.outbox_message m
                    SET sealed = NULL
                    FROM public.outbox_outboxdelivery d
                    WHERE m.delivery_id = d.id
                      AND m.sealed IS NOT NULL
                      AND (
                          d.id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                          OR EXISTS (
                              SELECT 1 FROM public.orgs_invitationoutboxbinding ib
                              WHERE ib.delivery_id = d.id
                                AND ib.recipient_email_sha256 IN (
                                    SELECT jsonb_array_elements_text(email_sha256s)
                                )
                          )
                      )
                      AND NOT EXISTS (
                          SELECT 1 FROM public.orgs_privacyerasure pe
                          WHERE pe.organisation_reference = d.organisation_id
                      );

                    UPDATE public.outbox_outboxdelivery d
                    SET status = 'failed',
                        finished_at = COALESCE(d.finished_at, clock_timestamp()),
                        updated_at = clock_timestamp()
                    WHERE d.id IN (
                        SELECT d2.id FROM public.outbox_outboxdelivery d2
                        WHERE d2.status = 'pending'
                          AND (
                              d2.id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                              OR EXISTS (
                                  SELECT 1 FROM public.orgs_invitationoutboxbinding ib
                                  WHERE ib.delivery_id = d2.id
                                    AND ib.recipient_email_sha256 IN (
                                        SELECT jsonb_array_elements_text(email_sha256s)
                                    )
                              )
                          )
                          AND NOT EXISTS (
                              SELECT 1 FROM public.orgs_privacyerasure pe
                              WHERE pe.organisation_reference = d2.organisation_id
                          )
                        ORDER BY d2.id
                        FOR UPDATE
                    );
                END IF;

                IF to_regclass('public.media_attachment') IS NOT NULL THEN
                    UPDATE public.media_attachment a
                    SET filename = 'erased-' || a.id || '.bin',
                        updated_at = clock_timestamp()
                    FROM public.orgs_membership m, public.orgs_organisation o
                    WHERE m.id = a.uploader_id
                      AND o.id = a.organisation_id
                      AND m.user_id = person
                      AND NOT o.is_default_community
                      AND a.filename <> 'erased-' || a.id || '.bin';
                    GET DIAGNOSTICS c_b2b_att = ROW_COUNT;
                END IF;

                NEW.counts := COALESCE(NEW.counts, '{}'::jsonb) || jsonb_build_object(
                    'idempotency_records', c_idem,
                    'invitation_contacts', c_inv,
                    'b2b_attachments_scrubbed', c_b2b_att
                );
            END IF;

            -- Account erasure completion: delete ONLY bindings belonging to this erased person.
            IF OLD.status <> 'complete' AND NEW.status = 'complete' THEN
                DELETE FROM public.orgs_invitationoutboxbinding
                WHERE delivery_id::text IN (SELECT jsonb_array_elements_text(inv_delivery_ids))
                   OR recipient_email_sha256 IN (SELECT jsonb_array_elements_text(email_sha256s));
            END IF;

            RETURN NEW;
        END IF;

    ELSIF TG_TABLE_NAME = 'orgs_privacyerasure' THEN
        org := NEW.organisation_reference;

        IF TG_OP = 'INSERT' THEN
            SELECT COALESCE(jsonb_agg(sha ORDER BY sha), '[]'::jsonb)
            INTO principal_sha256s
            FROM (
                SELECT DISTINCT encode(sha256(convert_to(i.issuer, 'UTF8') || decode('00', 'hex') || convert_to(i.subject, 'UTF8')), 'hex') AS sha
                FROM public.identity_identity i
                WHERE i.organisation_id = org AND i.subject NOT LIKE 'erased:%'
            ) p;

            IF to_regclass('public.media_attachment') IS NOT NULL THEN
                SELECT max(a.upload_expires_at)
                INTO max_upload_exp
                FROM public.media_attachment a
                WHERE a.organisation_id = org;
            END IF;

            IF to_regclass('public.outbox_outboxdelivery') IS NOT NULL
               AND to_regclass('public.outbox_message') IS NOT NULL THEN
                -- Destroy AES-GCM sealed recipient PII / token ciphertext at rest for org invitations.
                UPDATE public.outbox_message m
                SET sealed = NULL
                FROM public.outbox_outboxdelivery d
                WHERE d.organisation_id = org
                  AND m.delivery_id = d.id
                  AND m.template_id IN ('invitation', 'invitation_account_ready')
                  AND m.sealed IS NOT NULL;

                UPDATE public.outbox_outboxdelivery d
                SET status = 'failed',
                    finished_at = COALESCE(d.finished_at, clock_timestamp()),
                    updated_at = clock_timestamp()
                WHERE d.id IN (
                    SELECT d2.id FROM public.outbox_outboxdelivery d2
                    JOIN public.outbox_message m2 ON m2.delivery_id = d2.id
                    WHERE d2.organisation_id = org
                      AND m2.template_id IN ('invitation', 'invitation_account_ready')
                      AND d2.status = 'pending'
                    ORDER BY d2.id
                    FOR UPDATE OF d2
                );
            END IF;

            NEW.inventory := NEW.inventory || jsonb_build_object(
                'org_principal_sha256s', principal_sha256s,
                'org_attachment_max_upload_expires_at', to_jsonb(max_upload_exp)
            );
            NEW.inventory_sha256 := public.retention_inventory_digest(NEW.inventory);
            RETURN NEW;

        ELSIF TG_OP = 'UPDATE' THEN
            principal_sha256s := COALESCE(NEW.inventory->'org_principal_sha256s', '[]'::jsonb);

            IF OLD.core_purged_at IS NULL AND NEW.core_purged_at IS NOT NULL THEN
                IF to_regclass('public.idempotency_record') IS NOT NULL THEN
                    DELETE FROM public.idempotency_record r
                    WHERE r.issuer = (SELECT o.issuer FROM public.orgs_organisation o WHERE o.id = org)
                       OR (r.issuer LIKE 'urn:kodera:webhook:%' AND r.subject = org::text)
                       OR EXISTS (
                           SELECT 1 FROM public.identity_identity i
                           WHERE i.organisation_id = org AND r.issuer = i.issuer AND r.subject = i.subject
                       )
                       OR encode(sha256(convert_to(r.issuer, 'UTF8') || decode('00', 'hex') || convert_to(r.subject, 'UTF8')), 'hex') IN (
                           SELECT jsonb_array_elements_text(principal_sha256s)
                       );
                    GET DIAGNOSTICS c_idem = ROW_COUNT;
                END IF;

                IF to_regclass('public.outbox_outboxdelivery') IS NOT NULL THEN
                    UPDATE public.outbox_outboxdelivery d
                    SET status = 'failed',
                        finished_at = COALESCE(d.finished_at, clock_timestamp()),
                        updated_at = clock_timestamp()
                    WHERE d.id IN (
                        SELECT d2.id FROM public.outbox_outboxdelivery d2
                        WHERE d2.organisation_id = org AND d2.status = 'pending'
                        ORDER BY d2.id
                        FOR UPDATE
                    );
                END IF;

                NEW.counts := COALESCE(NEW.counts, '{}'::jsonb) || jsonb_build_object(
                    'idempotency_records', c_idem
                );
            END IF;

            -- Organisation-wide erasure completion: delete all invitation bindings of this erased org.
            IF OLD.status <> 'complete' AND NEW.status = 'complete' THEN
                DELETE FROM public.orgs_invitationoutboxbinding WHERE organisation_id = org;
            END IF;

            RETURN NEW;
        END IF;
    END IF;

    RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION public.core_erasure_completeness_hook() FROM PUBLIC;
"""


class Migration(migrations.Migration):
    dependencies = [
        ("orgs", "0039_matrix_erasure_recovery_bindings"),
        ("idempotency", "0003_workspace_privacy_scope"),
    ]
    operations = [migrations.RunSQL(FORWARD, REVERSE)]
