//! Dedicated worker WASM actor for the admitted confidential device: signed
//! relay statements, key packages, signed `KVKB1` key backups and cross-signing
//! bundles. Outputs are released only after the device CAS and `checkCurrent`
//! fences pass; no `RefCell` borrow is held across a JS call or await.

use std::cell::{Cell, RefCell};
use std::rc::Rc;

use js_sys::{futures::future_to_promise, Object, Promise, Uint8Array};
use serde_json::json;
use sha2::{Digest, Sha256};
use wasm_bindgen::prelude::*;

use crate::browser_room_host::{
    bounded_ascii, capture_optional_salt16, capture_public_bytes, capture_secret_bytes,
    capture_secret_key32, cas_device, check_current, check_device_host, erase,
    extract_device_vault_and_seed, output_bytes, parse_org_id, parse_relay_id, parse_safe_u64,
    parse_uuid_str, set_prop, verify_ack, MemoryDeviceStore,
};
use crate::browser_room_state::{
    hex, parse_uuid_v7_or_canonical, RoomFailure, ZeroizingKey, ZeroizingVec,
};
use crate::{
    open_kvkb1_capsule_with_secret, seal_kvkb1_capsule_with_secret, validate_relay_kvkb1_capsule,
    Ed25519PublicKey, KeyBackupKdfKind, MlsDeviceScope, NativeRoomScope, OpenMlsDevice,
    RelayAlgorithm, RelayId, RelayStatement, MAX_RELAY_KEY_BACKUP_CAPSULE_BYTES,
    MIN_KVKB1_CAPSULE_BYTES,
};

// ---------------------------------------------------------------------------
// 1. Admitted Device Statement, KeyPackage & KVKB1 WASM Actor
// ---------------------------------------------------------------------------

struct DeviceBinding {
    owner: RelayId,
    scope: MlsDeviceScope,
    device_id: RelayId,
}

impl DeviceBinding {
    fn context_json(&self, key: Option<&Ed25519PublicKey>, generation: u64) -> String {
        json!({
            "version": 1,
            "ownerId": self.owner.as_str(),
            "organisationId": self.scope.organisation().as_str(),
            "membershipId": self.scope.membership().as_str(),
            "admittedDeviceId": self.device_id.as_str(),
            "devicePublicKey": key.map(|k| hex(k)),
            "generation": generation,
        })
        .to_string()
    }
}

struct LiveDevice {
    device: OpenMlsDevice,
    seed: ZeroizingKey,
}

struct DeviceActor {
    host: JsValue,
    binding: DeviceBinding,
    closed: Cell<bool>,
    busy: Cell<bool>,
    restore_required: Cell<bool>,
    operation: Cell<u64>,
    state: RefCell<Option<LiveDevice>>,
}

struct DeviceOp {
    actor: Rc<DeviceActor>,
    id: u64,
    state: Option<LiveDevice>,
    complete: bool,
}

impl DeviceActor {
    fn idle(&self) -> Result<(), RoomFailure> {
        if self.closed.get() {
            Err(RoomFailure::Closed)
        } else if self.busy.get() {
            Err(RoomFailure::Busy)
        } else if self.restore_required.get() {
            Err(RoomFailure::RestoreRequired)
        } else {
            Ok(())
        }
    }

    fn begin(self: &Rc<Self>, existing: bool) -> Result<DeviceOp, RoomFailure> {
        self.idle()?;
        let mut slot = self.state.try_borrow_mut().map_err(|_| RoomFailure::Busy)?;
        if slot.is_some() != existing {
            return Err(RoomFailure::InvalidInput);
        }
        let id = self
            .operation
            .get()
            .checked_add(1)
            .ok_or(RoomFailure::Capacity)?;
        let state = slot.take();
        drop(slot);
        self.operation.set(id);
        self.busy.set(true);
        self.restore_required.set(true);
        Ok(DeviceOp {
            actor: Rc::clone(self),
            id,
            state,
            complete: false,
        })
    }
}

impl DeviceOp {
    fn active(&self) -> Result<(), RoomFailure> {
        if self.actor.closed.get() {
            Err(RoomFailure::Closed)
        } else if !self.actor.busy.get() || self.actor.operation.get() != self.id {
            Err(RoomFailure::RestoreRequired)
        } else {
            Ok(())
        }
    }

    fn fence(&self, key: Option<&Ed25519PublicKey>, generation: u64) -> Result<(), RoomFailure> {
        self.active()?;
        let ctx = self.actor.binding.context_json(key, generation);
        let ok = check_current(&self.actor.host, &ctx).map_err(|_| RoomFailure::Context)?;
        self.active()?;
        if !ok {
            return Err(RoomFailure::Context);
        }
        Ok(())
    }

    async fn cas_device_vault(
        &self,
        device_key: &Ed25519PublicKey,
        expected_generation: u64,
        next_generation: u64,
        sealed_device: &[u8],
    ) -> Result<(), RoomFailure> {
        self.active()?;
        let digest = hex(Sha256::digest(sealed_device).as_ref());
        let metadata = json!({
            "version": 1,
            "ownerId": self.actor.binding.owner.as_str(),
            "organisationId": self.actor.binding.scope.organisation().as_str(),
            "membershipId": self.actor.binding.scope.membership().as_str(),
            "admittedDeviceId": self.actor.binding.device_id.as_str(),
            "devicePublicKey": hex(device_key),
            "expectedDeviceGeneration": expected_generation,
            "deviceGeneration": next_generation,
            "sealedDeviceSha256": digest,
        })
        .to_string();
        let expected_ack = json!({
            "deviceGeneration": next_generation,
            "sealedDeviceSha256": digest,
        })
        .to_string();
        let view = Uint8Array::from(sealed_device);
        let pending =
            cas_device(&self.actor.host, &metadata, &view).map_err(|_| RoomFailure::Storage)?;
        let _ = erase(&view);
        self.active()?;
        let ack = pending.await.map_err(|_| RoomFailure::Storage)?;
        self.active()?;
        verify_ack(&ack, &expected_ack).map_err(|_| RoomFailure::Storage)?;
        self.fence(Some(device_key), next_generation)
    }

    fn finish(mut self, live: LiveDevice) -> Result<(), RoomFailure> {
        self.active()?;
        if live.device.requires_restore()
            || live.device.admitted_id() != Some(&self.actor.binding.device_id)
        {
            return Err(RoomFailure::RestoreRequired);
        }
        let mut slot = self
            .actor
            .state
            .try_borrow_mut()
            .map_err(|_| RoomFailure::Busy)?;
        if slot.is_some() {
            return Err(RoomFailure::RestoreRequired);
        }
        *slot = Some(live);
        drop(slot);
        self.actor.restore_required.set(false);
        self.actor.busy.set(false);
        self.complete = true;
        Ok(())
    }
}

impl Drop for DeviceOp {
    fn drop(&mut self) {
        if !self.complete && self.actor.operation.get() == self.id {
            self.actor.restore_required.set(true);
            self.actor.busy.set(false);
        }
    }
}

/// Worker-local admitted device handle for KeyPackage replenishment, room-relay
/// statement signing, `KVKB1` key-backup signing/capsule operations, and
/// cross-signing verification bundle publication.
#[wasm_bindgen]
pub struct BrowserConfidentialDevice {
    actor: Rc<DeviceActor>,
}

#[wasm_bindgen]
impl BrowserConfidentialDevice {
    #[wasm_bindgen(constructor)]
    pub fn new(
        host: JsValue,
        owner: JsValue,
        organisation: JsValue,
        membership: JsValue,
        device_id: JsValue,
    ) -> Result<BrowserConfidentialDevice, JsValue> {
        check_device_host(&host).map_err(|_| RoomFailure::InvalidInput.js())?;
        let owner = parse_relay_id(&owner).map_err(RoomFailure::js)?;
        let organisation = parse_org_id(&organisation).map_err(RoomFailure::js)?;
        let membership = parse_relay_id(&membership).map_err(RoomFailure::js)?;
        let device_id = parse_relay_id(&device_id).map_err(RoomFailure::js)?;
        Ok(Self {
            actor: Rc::new(DeviceActor {
                host,
                binding: DeviceBinding {
                    owner,
                    scope: MlsDeviceScope::new(organisation, membership),
                    device_id,
                },
                closed: Cell::new(false),
                busy: Cell::new(false),
                restore_required: Cell::new(false),
                operation: Cell::new(0),
                state: RefCell::new(None),
            }),
        })
    }

    #[wasm_bindgen(js_name = openDevice)]
    pub fn open_device(
        &self,
        public_key: JsValue,
        expected_generation: JsValue,
        sealed_or_kwe1: JsValue,
        wrapping_seed: JsValue,
    ) -> Result<Promise, JsValue> {
        self.actor.idle().map_err(RoomFailure::js)?;
        let key: Ed25519PublicKey = capture_public_bytes(&public_key, 32, 32)
            .map_err(RoomFailure::js)?
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput.js())?;
        let generation = parse_safe_u64(&expected_generation, 1).map_err(RoomFailure::js)?;
        let (sealed, seed) = extract_device_vault_and_seed(&sealed_or_kwe1, &wrapping_seed)
            .map_err(RoomFailure::js)?;
        let op = self.actor.begin(false).map_err(RoomFailure::js)?;
        Ok(future_to_promise(async move {
            let outcome = (|| {
                op.fence(Some(&key), generation)?;
                let device = OpenMlsDevice::restore_device(
                    op.actor.binding.scope.clone(),
                    key,
                    Some(op.actor.binding.device_id.clone()),
                    generation,
                    &sealed,
                    &seed.0,
                )
                .map_err(RoomFailure::from)?;
                op.fence(Some(&device.device_key()), device.generation())?;
                op.finish(LiveDevice { device, seed })?;
                Ok(JsValue::UNDEFINED)
            })();
            outcome.map_err(RoomFailure::js)
        }))
    }

    #[wasm_bindgen(js_name = admitDevice)]
    pub fn admit_device(
        &self,
        public_key: JsValue,
        expected_generation: JsValue,
        sealed_or_kwe1: JsValue,
        wrapping_seed: JsValue,
    ) -> Result<Promise, JsValue> {
        self.actor.idle().map_err(RoomFailure::js)?;
        let key: Ed25519PublicKey = capture_public_bytes(&public_key, 32, 32)
            .map_err(RoomFailure::js)?
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput.js())?;
        let generation = parse_safe_u64(&expected_generation, 1).map_err(RoomFailure::js)?;
        let (sealed, seed) = extract_device_vault_and_seed(&sealed_or_kwe1, &wrapping_seed)
            .map_err(RoomFailure::js)?;
        let op = self.actor.begin(false).map_err(RoomFailure::js)?;
        Ok(future_to_promise(async move {
            async {
                op.fence(Some(&key), generation)?;
                let mut device = OpenMlsDevice::restore_device(
                    op.actor.binding.scope.clone(),
                    key,
                    None,
                    generation,
                    &sealed,
                    &seed.0,
                )
                .map_err(RoomFailure::from)?;
                let mut mem_store = MemoryDeviceStore { staged: None };
                device
                    .admit_and_persist(
                        op.actor.binding.device_id.clone(),
                        key,
                        &seed.0,
                        &mut mem_store,
                    )
                    .await
                    .map_err(RoomFailure::from)?;
                let staged = mem_store
                    .staged
                    .take()
                    .ok_or(RoomFailure::RestoreRequired)?;
                op.cas_device_vault(
                    &device.device_key(),
                    staged.expected_device_gen,
                    staged.next_device_gen,
                    &staged.sealed_device,
                )
                .await?;
                let next_gen = device.generation();
                op.finish(LiveDevice { device, seed })?;
                let out = Object::new();
                set_prop(&out, "generation", JsValue::from_f64(next_gen as f64))?;
                set_prop(
                    &out,
                    "sealedDevice",
                    output_bytes(&staged.sealed_device)?.into(),
                )?;
                Ok(out.into())
            }
            .await
            .map_err(RoomFailure::js)
        }))
    }

    #[wasm_bindgen(js_name = publicKey)]
    pub fn public_key(&self) -> Result<Uint8Array, JsValue> {
        self.with_live(|live, _| output_bytes(&live.device.device_key()))
            .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = deviceId)]
    pub fn device_id(&self) -> Result<String, JsValue> {
        self.with_live(|_, op| Ok(op.actor.binding.device_id.as_str().to_owned()))
            .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = generation)]
    pub fn generation(&self) -> Result<f64, JsValue> {
        self.with_live(|live, _| Ok(live.device.generation() as f64))
            .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = prepareKeyPackage)]
    pub fn prepare_key_package(&self) -> Result<Promise, JsValue> {
        let mut op = self.actor.begin(true).map_err(RoomFailure::js)?;
        Ok(future_to_promise(async move {
            async {
                let mut live = op.state.take().ok_or(RoomFailure::RestoreRequired)?;
                let prev_gen = live.device.generation();
                op.fence(Some(&live.device.device_key()), prev_gen)?;
                let mut mem_store = MemoryDeviceStore { staged: None };
                let prepared = match live
                    .device
                    .prepare_key_package_and_persist(&live.seed.0, &mut mem_store)
                    .await
                    .map_err(RoomFailure::from)
                {
                    Ok(p) => p,
                    Err(err) => {
                        if !live.device.requires_restore() {
                            op.fence(Some(&live.device.device_key()), prev_gen)?;
                            op.finish(live)?;
                        }
                        return Err(err);
                    }
                };
                let staged = mem_store
                    .staged
                    .take()
                    .ok_or(RoomFailure::RestoreRequired)?;
                let request = live
                    .device
                    .sign_relay_request(RelayStatement::PublishKeyPackage {
                        package: prepared.id(),
                    })
                    .map_err(RoomFailure::from)?;
                op.cas_device_vault(
                    &live.device.device_key(),
                    staged.expected_device_gen,
                    staged.next_device_gen,
                    &staged.sealed_device,
                )
                .await?;
                let out = Object::new();
                set_prop(
                    &out,
                    "generation",
                    JsValue::from_f64(live.device.generation() as f64),
                )?;
                set_prop(
                    &out,
                    "packageIdHex",
                    JsValue::from_str(&hex(prepared.id().as_bytes())),
                )?;
                set_prop(
                    &out,
                    "keyPackage",
                    output_bytes(prepared.as_bytes())?.into(),
                )?;
                set_prop(&out, "requestBody", output_bytes(request.body())?.into())?;
                set_prop(
                    &out,
                    "sealedDevice",
                    output_bytes(&staged.sealed_device)?.into(),
                )?;
                op.finish(live)?;
                Ok(out.into())
            }
            .await
            .map_err(RoomFailure::js)
        }))
    }

    #[wasm_bindgen(js_name = signCreateRoom)]
    pub fn sign_create_room(
        &self,
        channel_id: JsValue,
        algorithm: JsValue,
    ) -> Result<Uint8Array, JsValue> {
        let channel = parse_relay_id(&channel_id).map_err(RoomFailure::js)?;
        let alg_raw =
            bounded_ascii(&algorithm, 1, 64).map_err(|_| RoomFailure::InvalidInput.js())?;
        let alg = match alg_raw.as_str() {
            "io.kodera.mls.v1" => RelayAlgorithm::OpenMls,
            "m.megolm.v1.aes-sha2" => RelayAlgorithm::Megolm,
            _ => return Err(RoomFailure::InvalidInput.js()),
        };
        self.with_live(|live, _| {
            let signed = live
                .device
                .sign_relay_request(RelayStatement::CreateRoom {
                    channel: &channel,
                    algorithm: alg,
                })
                .map_err(RoomFailure::from)?;
            output_bytes(signed.body())
        })
        .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = signClaimKeyPackage)]
    pub fn sign_claim_key_package(
        &self,
        room_id: JsValue,
        target_device_id: JsValue,
        epoch: JsValue,
    ) -> Result<Uint8Array, JsValue> {
        let room_str = parse_uuid_str(&room_id).map_err(RoomFailure::js)?;
        let room_uuid = parse_uuid_v7_or_canonical(&room_str).map_err(RoomFailure::js)?;
        let target = parse_relay_id(&target_device_id).map_err(RoomFailure::js)?;
        let epoch_val = parse_safe_u64(&epoch, 0).map_err(RoomFailure::js)?;
        self.with_live(|live, op| {
            let room_scope =
                NativeRoomScope::new(op.actor.binding.scope.organisation().clone(), room_uuid);
            let signed = live
                .device
                .sign_relay_request(RelayStatement::ClaimKeyPackage {
                    room: &room_scope,
                    target: &target,
                    epoch: epoch_val,
                })
                .map_err(RoomFailure::from)?;
            output_bytes(signed.body())
        })
        .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = signRetireRoomDevice)]
    pub fn sign_retire_room_device(
        &self,
        room_id: JsValue,
        target_device_id: JsValue,
        epoch: JsValue,
    ) -> Result<Uint8Array, JsValue> {
        let room_str = parse_uuid_str(&room_id).map_err(RoomFailure::js)?;
        let room_uuid = parse_uuid_v7_or_canonical(&room_str).map_err(RoomFailure::js)?;
        let target = parse_relay_id(&target_device_id).map_err(RoomFailure::js)?;
        let epoch_val = parse_safe_u64(&epoch, 0).map_err(RoomFailure::js)?;
        self.with_live(|live, op| {
            let room_scope =
                NativeRoomScope::new(op.actor.binding.scope.organisation().clone(), room_uuid);
            let signed = live
                .device
                .sign_relay_request(RelayStatement::RetireRoomDevice {
                    room: &room_scope,
                    target: &target,
                    epoch: epoch_val,
                })
                .map_err(RoomFailure::from)?;
            output_bytes(signed.body())
        })
        .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = signRevokeDevice)]
    pub fn sign_revoke_device(&self, target_device_id: JsValue) -> Result<Uint8Array, JsValue> {
        let target = parse_relay_id(&target_device_id).map_err(RoomFailure::js)?;
        self.with_live(|live, _| {
            let signed = live
                .device
                .sign_relay_request(RelayStatement::RevokeDevice { target: &target })
                .map_err(RoomFailure::from)?;
            output_bytes(signed.body())
        })
        .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = signPublishKeyBackup)]
    pub fn sign_publish_key_backup(
        &self,
        backup_epoch: JsValue,
        capsule: JsValue,
        expected_account_id: JsValue,
    ) -> Result<Uint8Array, JsValue> {
        let epoch_val = parse_safe_u64(&backup_epoch, 1).map_err(RoomFailure::js)?;
        let capsule_bytes = capture_public_bytes(
            &capsule,
            MIN_KVKB1_CAPSULE_BYTES as u32,
            MAX_RELAY_KEY_BACKUP_CAPSULE_BYTES as u32,
        )
        .map_err(RoomFailure::js)?;
        let account_id = parse_uuid_str(&expected_account_id).map_err(RoomFailure::js)?;
        self.with_live(|live, op| {
            validate_relay_kvkb1_capsule(
                &capsule_bytes,
                op.actor.binding.scope.organisation().as_str(),
                &account_id,
                epoch_val,
            )
            .map_err(|_| RoomFailure::InvalidInput)?;
            let signed = live
                .device
                .sign_relay_request(RelayStatement::PublishKeyBackup {
                    backup_epoch: epoch_val,
                    capsule: &capsule_bytes,
                })
                .map_err(RoomFailure::from)?;
            output_bytes(signed.body())
        })
        .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = prepareDiscardKeyBackup)]
    pub fn prepare_discard_key_backup(&self) -> Result<JsValue, JsValue> {
        self.with_live(|_, op| {
            let out = Object::new();
            set_prop(&out, "method", JsValue::from_str("DELETE"))?;
            set_prop(
                &out,
                "organisationId",
                JsValue::from_str(op.actor.binding.scope.organisation().as_str()),
            )?;
            set_prop(
                &out,
                "deviceId",
                JsValue::from_str(op.actor.binding.device_id.as_str()),
            )?;
            set_prop(&out, "hasBody", JsValue::FALSE)?;
            Ok(out.into())
        })
        .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = prepareVerificationBundle)]
    pub fn prepare_verification_bundle(
        &self,
        revision: JsValue,
        master_seed: JsValue,
        self_signing_seed: JsValue,
    ) -> Result<JsValue, JsValue> {
        let rev = parse_safe_u64(&revision, 1).map_err(RoomFailure::js)?;
        let m_seed = capture_secret_key32(&master_seed).map_err(RoomFailure::js)?;
        let s_seed = capture_secret_key32(&self_signing_seed).map_err(RoomFailure::js)?;
        self.with_live(|live, _| {
            let (master_pk, self_signing_pk, signed) = live
                .device
                .prepare_verification_bundle(rev, &m_seed.0, &s_seed.0)
                .map_err(RoomFailure::from)?;
            let out = Object::new();
            set_prop(&out, "revision", JsValue::from_f64(rev as f64))?;
            set_prop(&out, "masterKey", output_bytes(&master_pk)?.into())?;
            set_prop(
                &out,
                "selfSigningKey",
                output_bytes(&self_signing_pk)?.into(),
            )?;
            set_prop(&out, "requestBody", output_bytes(signed.body())?.into())?;
            Ok(out.into())
        })
        .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = signVerificationBundle)]
    pub fn sign_verification_bundle(
        &self,
        revision: JsValue,
        master_key: JsValue,
        self_signing_key: JsValue,
        cross_signing_signature: JsValue,
        device_signature: JsValue,
    ) -> Result<Uint8Array, JsValue> {
        let rev = parse_safe_u64(&revision, 1).map_err(RoomFailure::js)?;
        let m_pk: Ed25519PublicKey = capture_public_bytes(&master_key, 32, 32)
            .map_err(RoomFailure::js)?
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput.js())?;
        let s_pk: Ed25519PublicKey = capture_public_bytes(&self_signing_key, 32, 32)
            .map_err(RoomFailure::js)?
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput.js())?;
        let c_sig: [u8; 64] = capture_public_bytes(&cross_signing_signature, 64, 64)
            .map_err(RoomFailure::js)?
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput.js())?;
        let d_sig: [u8; 64] = capture_public_bytes(&device_signature, 64, 64)
            .map_err(RoomFailure::js)?
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput.js())?;
        self.with_live(|live, _| {
            let signed = live
                .device
                .sign_relay_request(RelayStatement::PublishVerificationBundle {
                    revision: rev,
                    master_key: &m_pk,
                    self_signing_key: &s_pk,
                    cross_signing_signature: &c_sig,
                    device_signature: &d_sig,
                })
                .map_err(RoomFailure::from)?;
            output_bytes(signed.body())
        })
        .map_err(RoomFailure::js)
    }

    #[allow(clippy::too_many_arguments)]
    #[wasm_bindgen(js_name = sealKvkb1Capsule)]
    pub fn seal_kvkb1_capsule(
        &self,
        account_id: JsValue,
        backup_epoch: JsValue,
        kdf_kind: JsValue,
        iterations: JsValue,
        secret_material: JsValue,
        salt: JsValue,
        plaintext: JsValue,
    ) -> Result<Uint8Array, JsValue> {
        let account = parse_uuid_str(&account_id).map_err(RoomFailure::js)?;
        let epoch_val = parse_safe_u64(&backup_epoch, 1).map_err(RoomFailure::js)?;
        let kdf_raw =
            bounded_ascii(&kdf_kind, 1, 32).map_err(|_| RoomFailure::InvalidInput.js())?;
        let kdf = KeyBackupKdfKind::parse(&kdf_raw).map_err(|_| RoomFailure::InvalidInput.js())?;
        let iter_u64 = parse_safe_u64(&iterations, 0).map_err(RoomFailure::js)?;
        let iter_u32 = u32::try_from(iter_u64).map_err(|_| RoomFailure::InvalidInput.js())?;
        let secret = capture_secret_key32(&secret_material).map_err(RoomFailure::js)?;
        let explicit_salt = capture_optional_salt16(&salt).map_err(RoomFailure::js)?;
        let plain = capture_secret_bytes(
            &plaintext,
            1,
            (MAX_RELAY_KEY_BACKUP_CAPSULE_BYTES - MIN_KVKB1_CAPSULE_BYTES) as u32,
        )
        .map_err(RoomFailure::js)?;
        self.with_live(|_, op| {
            let capsule = seal_kvkb1_capsule_with_secret(
                op.actor.binding.scope.organisation().as_str(),
                &account,
                epoch_val,
                kdf,
                iter_u32,
                &secret.0,
                explicit_salt.as_ref().map(|s| s.0),
                &plain.0,
            )
            .map_err(|_| RoomFailure::InvalidInput)?;
            output_bytes(&capsule)
        })
        .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = openKvkb1Capsule)]
    pub fn open_kvkb1_capsule(
        &self,
        account_id: JsValue,
        expected_epoch: JsValue,
        secret_material: JsValue,
        capsule: JsValue,
    ) -> Result<Uint8Array, JsValue> {
        let account = parse_uuid_str(&account_id).map_err(RoomFailure::js)?;
        let epoch_val = parse_safe_u64(&expected_epoch, 1).map_err(RoomFailure::js)?;
        let secret = capture_secret_key32(&secret_material).map_err(RoomFailure::js)?;
        let capsule_bytes = capture_public_bytes(
            &capsule,
            MIN_KVKB1_CAPSULE_BYTES as u32,
            MAX_RELAY_KEY_BACKUP_CAPSULE_BYTES as u32,
        )
        .map_err(RoomFailure::js)?;
        self.with_live(|_, op| {
            let plain = ZeroizingVec(
                open_kvkb1_capsule_with_secret(
                    &capsule_bytes,
                    op.actor.binding.scope.organisation().as_str(),
                    &account,
                    epoch_val,
                    &secret.0,
                )
                .map_err(|_| RoomFailure::Crypto)?,
            );
            output_bytes(&plain.0)
        })
        .map_err(RoomFailure::js)
    }

    #[wasm_bindgen(js_name = validateKvkb1Capsule)]
    pub fn validate_kvkb1_capsule(
        &self,
        account_id: JsValue,
        expected_epoch: JsValue,
        capsule: JsValue,
    ) -> Result<JsValue, JsValue> {
        let account = parse_uuid_str(&account_id).map_err(RoomFailure::js)?;
        let epoch_val = parse_safe_u64(&expected_epoch, 1).map_err(RoomFailure::js)?;
        let capsule_bytes = capture_public_bytes(
            &capsule,
            MIN_KVKB1_CAPSULE_BYTES as u32,
            MAX_RELAY_KEY_BACKUP_CAPSULE_BYTES as u32,
        )
        .map_err(RoomFailure::js)?;
        self.with_live(|_, op| {
            let parsed = validate_relay_kvkb1_capsule(
                &capsule_bytes,
                op.actor.binding.scope.organisation().as_str(),
                &account,
                epoch_val,
            )
            .map_err(|_| RoomFailure::InvalidInput)?;
            let digest = Sha256::digest(&capsule_bytes);
            let out = Object::new();
            set_prop(
                &out,
                "backupEpoch",
                JsValue::from_f64(parsed.backup_epoch as f64),
            )?;
            set_prop(&out, "kdfKind", JsValue::from_str(parsed.kdf_kind.as_str()))?;
            set_prop(
                &out,
                "iterations",
                JsValue::from_f64(parsed.iterations as f64),
            )?;
            set_prop(&out, "salt", output_bytes(&parsed.salt)?.into())?;
            set_prop(
                &out,
                "capsuleSha256",
                JsValue::from_str(&hex(digest.as_ref())),
            )?;
            Ok(out.into())
        })
        .map_err(RoomFailure::js)
    }

    pub fn close(&self) {
        self.actor.closed.set(true);
        self.actor.restore_required.set(true);
        if let Ok(mut slot) = self.actor.state.try_borrow_mut() {
            slot.take();
        }
    }
}

impl BrowserConfidentialDevice {
    fn with_live<T>(
        &self,
        f: impl FnOnce(&mut LiveDevice, &DeviceOp) -> Result<T, RoomFailure>,
    ) -> Result<T, RoomFailure> {
        let mut op = self.actor.begin(true)?;
        let mut live = op.state.take().ok_or(RoomFailure::RestoreRequired)?;
        op.fence(Some(&live.device.device_key()), live.device.generation())?;
        match f(&mut live, &op) {
            Ok(out) => {
                op.fence(Some(&live.device.device_key()), live.device.generation())?;
                op.finish(live)?;
                Ok(out)
            }
            Err(err) => {
                op.fence(Some(&live.device.device_key()), live.device.generation())?;
                op.finish(live)?;
                Err(err)
            }
        }
    }
}

impl Drop for BrowserConfidentialDevice {
    fn drop(&mut self) {
        self.close();
    }
}
