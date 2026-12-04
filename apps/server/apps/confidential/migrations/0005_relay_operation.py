"""Durable commit and KeyPackage claim outcomes by operation ID, with privacy erasure.

Core answers a relay operation's outcome from these rows after its idempotency replay window has
passed. Rows hold identifiers and digests only. Organisation erasure deletes them first; the
organisation and person purge and inventory functions are replaced only over the exact bodies
that `0003_key_backup_archive` installed, and the reverse restores those bodies byte for byte.
Person erasure deletes the rows whose device sent or was named by the operation: the erased
membership is refused before any late copy could be recorded. A row is pruned once its room is
two epochs past it, where Core answers from the commit envelopes and the room epoch alone.
"""

import django.db.models.deletion
from django.db import migrations, models

import core.db.ids

FORWARD = r"""
SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';
DO $$ BEGIN
 IF (SELECT encode(sha256(convert_to(prosrc,'UTF8')),'hex') FROM pg_proc WHERE oid='public.e2ee_organisation_inventory(uuid)'::regprocedure)<>'6787198a8696ba2d09bd04f28443bf7d581c6e5d84784597675813becd7f8ccc' THEN RAISE EXCEPTION 'privacy helper predecessor drift refused: e2ee_organisation_inventory'; END IF;
 IF (SELECT encode(sha256(convert_to(prosrc,'UTF8')),'hex') FROM pg_proc WHERE oid='public.e2ee_purge_organisation(uuid)'::regprocedure)<>'650bfbe6dcabe71f1257845d1c7b34be884f6fe8ee871b04d7b9ab7cc1315993' THEN RAISE EXCEPTION 'privacy helper predecessor drift refused: e2ee_purge_organisation'; END IF;
 IF (SELECT encode(sha256(convert_to(prosrc,'UTF8')),'hex') FROM pg_proc WHERE oid='public.e2ee_account_inventory(uuid)'::regprocedure)<>'161622edde8df476c33f4070b6b7a333b38c81bd0c03017046f86b21bb7e44db' THEN RAISE EXCEPTION 'privacy helper predecessor drift refused: e2ee_account_inventory'; END IF;
 IF (SELECT encode(sha256(convert_to(prosrc,'UTF8')),'hex') FROM pg_proc WHERE oid='public.e2ee_purge_account(uuid)'::regprocedure)<>'b473db8148a737a26c03df1c1603103b5bbf0ee15bee217dbac085a5bb0013cc' THEN RAISE EXCEPTION 'privacy helper predecessor drift refused: e2ee_purge_account'; END IF;
END $$;

CREATE FUNCTION public.confidential_relayoperation_guard() RETURNS trigger LANGUAGE plpgsql
SET search_path=pg_catalog,public,pg_temp AS $$
BEGIN
 IF TG_OP='DELETE' THEN
  -- Erasure of the organisation, or of the person whose device sent or was named by the
  -- operation; otherwise only a row whose room has moved two epochs past it is pruned.
  IF NOT public.privacy_erasure_context(OLD.organisation_id)
   AND NOT EXISTS(SELECT 1 FROM public.e2ee_device d JOIN public.orgs_membership m ON m.id=d.membership_id
                  WHERE d.id IN (OLD.device_id,OLD.target_device_id) AND public.privacy_account_context(m.user_id))
   AND NOT EXISTS(SELECT 1 FROM public.e2ee_room r WHERE r.id=OLD.room_id AND r.epoch>=OLD.base_epoch+2)
  THEN RAISE EXCEPTION 'relay operation deletion requires privacy erasure worker context or a superseded epoch' USING ERRCODE='23514'; END IF;
  RETURN OLD;
 END IF;
 IF TG_OP='UPDATE' THEN RAISE EXCEPTION 'relay operation outcome is immutable' USING ERRCODE='23514'; END IF;
 IF NOT EXISTS(SELECT 1 FROM public.e2ee_room r WHERE r.id=NEW.room_id AND r.organisation_id=NEW.organisation_id)
  OR NOT EXISTS(SELECT 1 FROM public.e2ee_device d WHERE d.id=NEW.device_id AND d.organisation_id=NEW.organisation_id)
  OR NEW.target_device_id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM public.e2ee_device d WHERE d.id=NEW.target_device_id AND d.organisation_id=NEW.organisation_id)
  OR NEW.key_package_id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM public.e2ee_keypackage p WHERE p.id=NEW.key_package_id AND p.organisation_id=NEW.organisation_id AND p.device_id=NEW.target_device_id AND p.claimed_for_id=NEW.room_id AND p.claimed_by_id=NEW.device_id AND p.claimed_epoch=NEW.result_epoch)
 THEN RAISE EXCEPTION 'relay operation scope refused' USING ERRCODE='23514'; END IF;
 IF EXISTS(SELECT 1 FROM public.orgs_privacyerasure WHERE organisation_reference=NEW.organisation_id)
  OR EXISTS(SELECT 1 FROM public.e2ee_device d JOIN public.orgs_membership m ON m.id=d.membership_id
            JOIN public.orgs_accounterasure a ON a.user_reference=m.user_id
            WHERE d.id IN (NEW.device_id,NEW.target_device_id))
 THEN RAISE EXCEPTION 'relay operation after erasure cutoff refused' USING ERRCODE='23514'; END IF;
 RETURN NEW;
END $$;

-- The API role holds no DELETE on the table: it prunes through this function, which removes
-- only the rows the guard would also let go, those two or more epochs behind their room.
CREATE FUNCTION public.confidential_prune_relay_operations(scope uuid) RETURNS bigint LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,public,pg_temp AS $$
DECLARE n bigint;
BEGIN
 DELETE FROM public.confidential_relayoperation o USING public.e2ee_room r
  WHERE o.room_id=scope AND r.id=scope AND r.epoch>=o.base_epoch+2;
 GET DIAGNOSTICS n=ROW_COUNT;
 RETURN n;
END $$;
REVOKE ALL ON FUNCTION public.confidential_prune_relay_operations(uuid) FROM PUBLIC;

CREATE TRIGGER confidential_relayoperation_scope BEFORE INSERT OR UPDATE OR DELETE ON public.confidential_relayoperation FOR EACH ROW EXECUTE FUNCTION public.confidential_relayoperation_guard();

CREATE OR REPLACE FUNCTION public.e2ee_purge_organisation(scope uuid) RETURNS jsonb LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,public,pg_temp AS $$
DECLARE result jsonb:='{}'; n bigint;
BEGIN
 IF NOT public.privacy_erasure_context(scope) THEN RAISE EXCEPTION 'e2ee organisation purge requires worker context' USING ERRCODE='23514'; END IF;
 DELETE FROM public.confidential_relayoperation WHERE organisation_id=scope; GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('relay_operations',n);
 DELETE FROM public.confidential_keybackuparchive WHERE organisation_id=scope; GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('key_backups',n);
 DELETE FROM public.confidential_deviceverificationbundle WHERE device_id IN (SELECT id FROM public.e2ee_device WHERE organisation_id=scope); GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('verification_bundles',n);
 DELETE FROM public.confidential_mlsroomepoch WHERE room_id IN (SELECT id FROM public.e2ee_room WHERE organisation_id=scope); GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('mls_epochs',n);
 DELETE FROM public.workspaces_sessioneviction WHERE organisation_id=scope OR agreement_id IN (SELECT id FROM public.workspaces_partnerchannelagreement WHERE organisation_id=scope OR partner_organisation_id=scope) OR guest_grant_id IN (SELECT g.id FROM public.workspaces_singlechannelguestgrant g JOIN public.identity_identity i ON i.id=g.guest_identity_id WHERE i.organisation_id=scope); GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('session_evictions',n);
 DELETE FROM public.workspaces_partnerchannelagreementrevision WHERE agreement_id IN (SELECT id FROM public.workspaces_partnerchannelagreement WHERE organisation_id=scope OR partner_organisation_id=scope); GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('partner_revisions',n);
 DELETE FROM public.workspaces_partnerchannelagreement WHERE organisation_id=scope OR partner_organisation_id=scope; GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('partner_agreements',n);
 DELETE FROM public.workspaces_singlechannelguestgrant WHERE organisation_id=scope OR guest_identity_id IN (SELECT id FROM public.identity_identity WHERE organisation_id=scope); GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('guest_grants',n);
 DELETE FROM public.e2ee_envelope WHERE organisation_id=scope; GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('e2ee_envelopes',n);
 DELETE FROM public.e2ee_keypackage WHERE organisation_id=scope; GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('e2ee_packages',n);
 DELETE FROM public.e2ee_participant WHERE organisation_id=scope; GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('e2ee_participants',n);
 DELETE FROM public.e2ee_room WHERE organisation_id=scope; GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('e2ee_rooms',n);
 DELETE FROM public.e2ee_device WHERE organisation_id=scope; GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('e2ee_devices',n);
 RETURN result;
END $$;
REVOKE ALL ON FUNCTION public.e2ee_purge_organisation(uuid) FROM PUBLIC;

CREATE OR REPLACE FUNCTION public.e2ee_organisation_inventory(scope uuid) RETURNS jsonb LANGUAGE sql SECURITY DEFINER
SET search_path=pg_catalog,public,pg_temp AS $$ SELECT jsonb_build_object('e2ee',jsonb_build_object(
 'relay_operations',(SELECT count(*) FROM public.confidential_relayoperation WHERE organisation_id=scope),
 'key_backups',(SELECT count(*) FROM public.confidential_keybackuparchive WHERE organisation_id=scope),
 'mls_epochs',(SELECT count(*) FROM public.confidential_mlsroomepoch e JOIN public.e2ee_room r ON r.id=e.room_id WHERE r.organisation_id=scope),
 'verification_bundles',(SELECT count(*) FROM public.confidential_deviceverificationbundle b JOIN public.e2ee_device d ON d.id=b.device_id WHERE d.organisation_id=scope),
 'partner_agreements',(SELECT count(*) FROM public.workspaces_partnerchannelagreement WHERE organisation_id=scope OR partner_organisation_id=scope),
 'guest_grants',(SELECT count(*) FROM public.workspaces_singlechannelguestgrant g JOIN public.identity_identity i ON i.id=g.guest_identity_id WHERE g.organisation_id=scope OR i.organisation_id=scope),
 'devices',(SELECT count(*) FROM public.e2ee_device WHERE organisation_id=scope),
 'rooms',(SELECT count(*) FROM public.e2ee_room WHERE organisation_id=scope),
 'packages',(SELECT count(*) FROM public.e2ee_keypackage WHERE organisation_id=scope),
 'participants',(SELECT count(*) FROM public.e2ee_participant WHERE organisation_id=scope),
 'envelopes',(SELECT count(*) FROM public.e2ee_envelope WHERE organisation_id=scope))) $$;
REVOKE ALL ON FUNCTION public.e2ee_organisation_inventory(uuid) FROM PUBLIC;
CREATE OR REPLACE FUNCTION public.e2ee_purge_account(person uuid) RETURNS jsonb LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,public,pg_temp AS $$
DECLARE result jsonb:='{}'; n bigint;
BEGIN
 IF NOT public.privacy_account_context(person) THEN RAISE EXCEPTION 'e2ee account purge requires worker context' USING ERRCODE='23514'; END IF;
 DELETE FROM public.confidential_relayoperation WHERE device_id IN (SELECT d.id FROM public.e2ee_device d JOIN public.orgs_membership m ON m.id=d.membership_id WHERE m.user_id=person) OR target_device_id IN (SELECT d.id FROM public.e2ee_device d JOIN public.orgs_membership m ON m.id=d.membership_id WHERE m.user_id=person); GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('relay_operations',n);
 DELETE FROM public.confidential_keybackuparchive WHERE membership_id IN (SELECT id FROM public.orgs_membership WHERE user_id=person); GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('key_backups',n);
 UPDATE public.workspaces_singlechannelguestgrant SET revoked_at=coalesce(revoked_at,clock_timestamp()),updated_at=clock_timestamp() WHERE revoked_at IS NULL AND guest_identity_id IN (SELECT id FROM public.identity_identity WHERE user_id=person); GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('guest_grants_revoked',n);
 DELETE FROM public.confidential_deviceverificationbundle WHERE device_id IN (SELECT d.id FROM public.e2ee_device d JOIN public.orgs_membership m ON m.id=d.membership_id WHERE m.user_id=person); GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('verification_bundles',n);
 UPDATE public.e2ee_device SET revoked_at=clock_timestamp(),updated_at=clock_timestamp() WHERE revoked_at IS NULL AND membership_id IN (SELECT id FROM public.orgs_membership WHERE user_id=person);
 GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('e2ee_devices_revoked',n);
 UPDATE public.e2ee_keypackage SET package=NULL,discarded_at=clock_timestamp(),updated_at=clock_timestamp() WHERE package IS NOT NULL AND device_id IN (SELECT d.id FROM public.e2ee_device d JOIN public.orgs_membership m ON m.id=d.membership_id WHERE m.user_id=person);
 GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('e2ee_directory_packages_discarded',n);
 RETURN result;
END $$;
REVOKE ALL ON FUNCTION public.e2ee_purge_account(uuid) FROM PUBLIC;

CREATE OR REPLACE FUNCTION public.e2ee_account_inventory(person uuid) RETURNS jsonb LANGUAGE sql SECURITY DEFINER
SET search_path=pg_catalog,public,pg_temp AS $$ SELECT jsonb_build_object('e2ee',jsonb_build_object(
 'relay_operations',(SELECT count(*) FROM public.confidential_relayoperation o WHERE o.device_id IN (SELECT d.id FROM public.e2ee_device d JOIN public.orgs_membership m ON m.id=d.membership_id WHERE m.user_id=person) OR o.target_device_id IN (SELECT d.id FROM public.e2ee_device d JOIN public.orgs_membership m ON m.id=d.membership_id WHERE m.user_id=person)),
 'key_backups',(SELECT count(*) FROM public.confidential_keybackuparchive b JOIN public.orgs_membership m ON m.id=b.membership_id WHERE m.user_id=person),
 'guest_grants',(SELECT count(*) FROM public.workspaces_singlechannelguestgrant g JOIN public.identity_identity i ON i.id=g.guest_identity_id WHERE i.user_id=person),
 'verification_bundles',(SELECT count(*) FROM public.confidential_deviceverificationbundle b JOIN public.e2ee_device d ON d.id=b.device_id JOIN public.orgs_membership m ON m.id=d.membership_id WHERE m.user_id=person),
 'device_ids',coalesce((SELECT jsonb_agg(d.id ORDER BY d.id) FROM public.e2ee_device d JOIN public.orgs_membership m ON m.id=d.membership_id WHERE m.user_id=person),'[]'),
 'directory_packages',(SELECT count(*) FROM public.e2ee_keypackage p JOIN public.e2ee_device d ON d.id=p.device_id JOIN public.orgs_membership m ON m.id=d.membership_id WHERE m.user_id=person),
 'retained_policy','controller-owned encrypted history and public signature-verification metadata')) $$;
REVOKE ALL ON FUNCTION public.e2ee_account_inventory(uuid) FROM PUBLIC;
"""

REVERSE = r"""
SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';
DO $$ BEGIN
 IF EXISTS(SELECT 1 FROM public.confidential_relayoperation)
 THEN RAISE EXCEPTION 'relay operation rollback refuses retained outcomes'; END IF;
END $$;
DROP FUNCTION public.confidential_prune_relay_operations(uuid);
DROP TRIGGER confidential_relayoperation_scope ON public.confidential_relayoperation;
DROP FUNCTION public.confidential_relayoperation_guard();
CREATE OR REPLACE FUNCTION public.e2ee_purge_organisation(scope uuid) RETURNS jsonb LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,public,pg_temp AS $$
DECLARE result jsonb:='{}'; n bigint;
BEGIN
 IF NOT public.privacy_erasure_context(scope) THEN RAISE EXCEPTION 'e2ee organisation purge requires worker context' USING ERRCODE='23514'; END IF;
 DELETE FROM public.confidential_keybackuparchive WHERE organisation_id=scope; GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('key_backups',n);
 DELETE FROM public.confidential_deviceverificationbundle WHERE device_id IN (SELECT id FROM public.e2ee_device WHERE organisation_id=scope); GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('verification_bundles',n);
 DELETE FROM public.confidential_mlsroomepoch WHERE room_id IN (SELECT id FROM public.e2ee_room WHERE organisation_id=scope); GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('mls_epochs',n);
 DELETE FROM public.workspaces_sessioneviction WHERE organisation_id=scope OR agreement_id IN (SELECT id FROM public.workspaces_partnerchannelagreement WHERE organisation_id=scope OR partner_organisation_id=scope) OR guest_grant_id IN (SELECT g.id FROM public.workspaces_singlechannelguestgrant g JOIN public.identity_identity i ON i.id=g.guest_identity_id WHERE i.organisation_id=scope); GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('session_evictions',n);
 DELETE FROM public.workspaces_partnerchannelagreementrevision WHERE agreement_id IN (SELECT id FROM public.workspaces_partnerchannelagreement WHERE organisation_id=scope OR partner_organisation_id=scope); GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('partner_revisions',n);
 DELETE FROM public.workspaces_partnerchannelagreement WHERE organisation_id=scope OR partner_organisation_id=scope; GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('partner_agreements',n);
 DELETE FROM public.workspaces_singlechannelguestgrant WHERE organisation_id=scope OR guest_identity_id IN (SELECT id FROM public.identity_identity WHERE organisation_id=scope); GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('guest_grants',n);
 DELETE FROM public.e2ee_envelope WHERE organisation_id=scope; GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('e2ee_envelopes',n);
 DELETE FROM public.e2ee_keypackage WHERE organisation_id=scope; GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('e2ee_packages',n);
 DELETE FROM public.e2ee_participant WHERE organisation_id=scope; GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('e2ee_participants',n);
 DELETE FROM public.e2ee_room WHERE organisation_id=scope; GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('e2ee_rooms',n);
 DELETE FROM public.e2ee_device WHERE organisation_id=scope; GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('e2ee_devices',n);
 RETURN result;
END $$;
REVOKE ALL ON FUNCTION public.e2ee_purge_organisation(uuid) FROM PUBLIC;

CREATE OR REPLACE FUNCTION public.e2ee_organisation_inventory(scope uuid) RETURNS jsonb LANGUAGE sql SECURITY DEFINER
SET search_path=pg_catalog,public,pg_temp AS $$ SELECT jsonb_build_object('e2ee',jsonb_build_object(
 'key_backups',(SELECT count(*) FROM public.confidential_keybackuparchive WHERE organisation_id=scope),
 'mls_epochs',(SELECT count(*) FROM public.confidential_mlsroomepoch e JOIN public.e2ee_room r ON r.id=e.room_id WHERE r.organisation_id=scope),
 'verification_bundles',(SELECT count(*) FROM public.confidential_deviceverificationbundle b JOIN public.e2ee_device d ON d.id=b.device_id WHERE d.organisation_id=scope),
 'partner_agreements',(SELECT count(*) FROM public.workspaces_partnerchannelagreement WHERE organisation_id=scope OR partner_organisation_id=scope),
 'guest_grants',(SELECT count(*) FROM public.workspaces_singlechannelguestgrant g JOIN public.identity_identity i ON i.id=g.guest_identity_id WHERE g.organisation_id=scope OR i.organisation_id=scope),
 'devices',(SELECT count(*) FROM public.e2ee_device WHERE organisation_id=scope),
 'rooms',(SELECT count(*) FROM public.e2ee_room WHERE organisation_id=scope),
 'packages',(SELECT count(*) FROM public.e2ee_keypackage WHERE organisation_id=scope),
 'participants',(SELECT count(*) FROM public.e2ee_participant WHERE organisation_id=scope),
 'envelopes',(SELECT count(*) FROM public.e2ee_envelope WHERE organisation_id=scope))) $$;
REVOKE ALL ON FUNCTION public.e2ee_organisation_inventory(uuid) FROM PUBLIC;
CREATE OR REPLACE FUNCTION public.e2ee_purge_account(person uuid) RETURNS jsonb LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,public,pg_temp AS $$
DECLARE result jsonb:='{}'; n bigint;
BEGIN
 IF NOT public.privacy_account_context(person) THEN RAISE EXCEPTION 'e2ee account purge requires worker context' USING ERRCODE='23514'; END IF;
 DELETE FROM public.confidential_keybackuparchive WHERE membership_id IN (SELECT id FROM public.orgs_membership WHERE user_id=person); GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('key_backups',n);
 UPDATE public.workspaces_singlechannelguestgrant SET revoked_at=coalesce(revoked_at,clock_timestamp()),updated_at=clock_timestamp() WHERE revoked_at IS NULL AND guest_identity_id IN (SELECT id FROM public.identity_identity WHERE user_id=person); GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('guest_grants_revoked',n);
 DELETE FROM public.confidential_deviceverificationbundle WHERE device_id IN (SELECT d.id FROM public.e2ee_device d JOIN public.orgs_membership m ON m.id=d.membership_id WHERE m.user_id=person); GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('verification_bundles',n);
 UPDATE public.e2ee_device SET revoked_at=clock_timestamp(),updated_at=clock_timestamp() WHERE revoked_at IS NULL AND membership_id IN (SELECT id FROM public.orgs_membership WHERE user_id=person);
 GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('e2ee_devices_revoked',n);
 UPDATE public.e2ee_keypackage SET package=NULL,discarded_at=clock_timestamp(),updated_at=clock_timestamp() WHERE package IS NOT NULL AND device_id IN (SELECT d.id FROM public.e2ee_device d JOIN public.orgs_membership m ON m.id=d.membership_id WHERE m.user_id=person);
 GET DIAGNOSTICS n=ROW_COUNT; result:=result||jsonb_build_object('e2ee_directory_packages_discarded',n);
 RETURN result;
END $$;
REVOKE ALL ON FUNCTION public.e2ee_purge_account(uuid) FROM PUBLIC;

CREATE OR REPLACE FUNCTION public.e2ee_account_inventory(person uuid) RETURNS jsonb LANGUAGE sql SECURITY DEFINER
SET search_path=pg_catalog,public,pg_temp AS $$ SELECT jsonb_build_object('e2ee',jsonb_build_object(
 'key_backups',(SELECT count(*) FROM public.confidential_keybackuparchive b JOIN public.orgs_membership m ON m.id=b.membership_id WHERE m.user_id=person),
 'guest_grants',(SELECT count(*) FROM public.workspaces_singlechannelguestgrant g JOIN public.identity_identity i ON i.id=g.guest_identity_id WHERE i.user_id=person),
 'verification_bundles',(SELECT count(*) FROM public.confidential_deviceverificationbundle b JOIN public.e2ee_device d ON d.id=b.device_id JOIN public.orgs_membership m ON m.id=d.membership_id WHERE m.user_id=person),
 'device_ids',coalesce((SELECT jsonb_agg(d.id ORDER BY d.id) FROM public.e2ee_device d JOIN public.orgs_membership m ON m.id=d.membership_id WHERE m.user_id=person),'[]'),
 'directory_packages',(SELECT count(*) FROM public.e2ee_keypackage p JOIN public.e2ee_device d ON d.id=p.device_id JOIN public.orgs_membership m ON m.id=d.membership_id WHERE m.user_id=person),
 'retained_policy','controller-owned encrypted history and public signature-verification metadata')) $$;
REVOKE ALL ON FUNCTION public.e2ee_account_inventory(uuid) FROM PUBLIC;
"""


class Migration(migrations.Migration):
    dependencies = [
        ("confidential", "0004_mlsroomepoch_accepted"),
        ("e2ee", "0002_scope_and_privacy"),
    ]

    operations = [
        migrations.RunSQL(
            "SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';",
            reverse_sql="SET LOCAL lock_timeout='5s'; SET LOCAL statement_timeout='30s';",
        ),
        migrations.CreateModel(
            name='RelayOperation',
            fields=[
                ('id', models.UUIDField(default=core.db.ids.new_uuid7, editable=False, primary_key=True, serialize=False)),
                ('created_at', models.DateTimeField(auto_now_add=True)),
                ('updated_at', models.DateTimeField(auto_now=True)),
                ('operation_id', models.UUIDField()),
                ('kind', models.TextField()),
                ('base_epoch', models.BigIntegerField()),
                ('outcome', models.TextField()),
                ('refusal_status', models.SmallIntegerField(null=True)),
                ('refusal_kind', models.TextField(default='')),
                ('result_epoch', models.BigIntegerField(null=True)),
                ('commit_sequence', models.BigIntegerField(null=True)),
                ('commit_sha256', models.TextField(default='')),
                ('device_ids', models.JSONField(null=True)),
                ('device', models.ForeignKey(on_delete=django.db.models.deletion.RESTRICT, related_name='relay_operations', to='e2ee.device')),
                ('key_package', models.ForeignKey(null=True, on_delete=django.db.models.deletion.RESTRICT, related_name='+', to='e2ee.keypackage')),
                ('organisation', models.ForeignKey(on_delete=django.db.models.deletion.RESTRICT, to='orgs.organisation')),
                ('room', models.ForeignKey(on_delete=django.db.models.deletion.RESTRICT, to='e2ee.room')),
                ('target_device', models.ForeignKey(null=True, on_delete=django.db.models.deletion.RESTRICT, related_name='+', to='e2ee.device')),
            ],
            options={
                'constraints': [models.UniqueConstraint(fields=('device', 'operation_id'), name='relay_operation_unique'), models.CheckConstraint(condition=models.Q(('base_epoch__gte', 0), ('kind__in', ['commit', 'claim'])), name='relay_operation_kind'), models.CheckConstraint(condition=models.Q(models.Q(('commit_sequence__isnull', True), ('commit_sha256', ''), ('device_ids__isnull', True), ('key_package__isnull', True), ('outcome', 'refused'), ('refusal_status__gte', 400), ('refusal_status__lte', 499), ('result_epoch__isnull', True), ('target_device__isnull', True)), models.Q(('commit_sequence__gte', 1), ('commit_sha256__regex', '^[0-9a-f]{64}$'), ('device_ids__isnull', False), ('key_package__isnull', True), ('kind', 'commit'), ('outcome', 'accepted'), ('refusal_kind', ''), ('refusal_status__isnull', True), ('result_epoch__gte', 1), ('target_device__isnull', True)), models.Q(('commit_sequence__isnull', True), ('commit_sha256', ''), ('device_ids__isnull', True), ('key_package__isnull', False), ('kind', 'claim'), ('outcome', 'accepted'), ('refusal_kind', ''), ('refusal_status__isnull', True), ('result_epoch__gte', 0), ('target_device__isnull', False)), _connector='OR'), name='relay_operation_outcome')],
            },
        ),

        migrations.RunSQL(FORWARD, REVERSE),
    ]
