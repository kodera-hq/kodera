use crate::{
    error::{ConfidentialFfiError, Result},
    secrets::*,
    types::*,
    ConfidentialRoomActor, HostVaultCallback,
};
use kodera_rs::{confidential_records::*, mobile_vault_envelope::*, *};
use std::{
    future::Future,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex, MutexGuard, TryLockError, Weak,
    },
    task::{Context, Poll, Waker},
};

pub(crate) struct DeviceState {
    pub(crate) scope: FfiVaultScope,
    pub(crate) seed32: Zeroizing<[u8; 32]>,
    pub(crate) device: OpenMlsDevice,
    pub(crate) checkpoint: Vec<u8>,
    pub(crate) http_record: Option<(u64, Vec<u8>)>,
    last_clock: u64,
}
redacted_debug!(DeviceState);
#[derive(uniffi::Object)]
pub struct ConfidentialDevice {
    pub(crate) state: Mutex<Option<DeviceState>>,
    pub(crate) closed: Arc<AtomicBool>,
    pub(crate) quarantined: Arc<AtomicBool>,
    rooms: Mutex<Vec<Weak<ConfidentialRoomActor>>>,
}
redacted_debug!(ConfidentialDevice);

fn entropy(out: &mut [u8]) -> Result<()> {
    // Failure is fail-stop, as it is for upstream provider construction.
    if kodera_rs::fill_os_random(out).is_err() {
        std::process::abort();
    }
    Ok(())
}
fn envelope_scope(scope: &FfiVaultScope, public_key: &[u8; 32]) -> MobileVaultEnvelopeScope {
    MobileVaultEnvelopeScope {
        vault_id: scope.vault_id.clone(),
        account_id: scope.account_id.clone(),
        org_id: scope.org_id.clone(),
        membership_id: scope.membership_id.clone(),
        device_key: encode_hex(public_key),
    }
}
fn device_scope(scope: &FfiVaultScope) -> Result<MlsDeviceScope> {
    Ok(MlsDeviceScope::new(
        OrganisationId::parse(&scope.org_id).map_err(|_| ConfidentialFfiError::InvalidInput)?,
        RelayId::parse(&scope.membership_id)?,
    ))
}
fn admitted(scope: &FfiVaultScope) -> Result<Option<RelayId>> {
    scope
        .device_id
        .as_deref()
        .map(RelayId::parse)
        .transpose()
        .map_err(Into::into)
}
/// Only used with the private, immediately-ready memory store below, never a host future.
fn local_ready<T>(
    future: impl Future<Output = std::result::Result<T, NativeCryptoError>>,
) -> Result<T> {
    match std::pin::pin!(future)
        .as_mut()
        .poll(&mut Context::from_waker(Waker::noop()))
    {
        Poll::Ready(value) => value.map_err(Into::into),
        Poll::Pending => Err(ConfidentialFfiError::Quarantined),
    }
}
struct CheckpointStore {
    generation: u64,
    checkpoint: Option<Vec<u8>>,
}
redacted_debug!(CheckpointStore);
impl MlsDeviceStore for CheckpointStore {
    fn compare_and_swap<'a>(
        &'a mut self,
        write: &'a MlsDeviceWrite<'_>,
    ) -> impl Future<Output = std::result::Result<(), MlsDeviceStoreError>> + 'a {
        std::future::ready(
            if self.generation != write.expected_generation || write.initial_room.is_some() {
                Err(MlsDeviceStoreError::Conflict)
            } else {
                self.checkpoint = Some(write.sealed.as_bytes().to_vec());
                self.generation = write.generation;
                Ok(())
            },
        )
    }
}
impl ConfidentialDevice {
    fn from_state(state: DeviceState) -> Arc<Self> {
        Arc::new(Self {
            state: Mutex::new(Some(state)),
            closed: Arc::new(AtomicBool::new(false)),
            quarantined: Arc::new(AtomicBool::new(false)),
            rooms: Mutex::new(Vec::new()),
        })
    }
    fn release<T>(&self, value: T) -> Result<T> {
        if self.closed.load(Ordering::Acquire) {
            Err(ConfidentialFfiError::Closed)
        } else {
            Ok(value)
        }
    }
    pub(crate) fn lock(&self) -> Result<MutexGuard<'_, Option<DeviceState>>> {
        if self.quarantined.load(Ordering::Acquire) {
            return Err(ConfidentialFfiError::Quarantined);
        }
        if self.closed.load(Ordering::Acquire) {
            return Err(ConfidentialFfiError::Closed);
        }
        let guard = self.state.try_lock().map_err(|e| match e {
            TryLockError::WouldBlock => ConfidentialFfiError::Busy,
            TryLockError::Poisoned(_) => ConfidentialFfiError::Quarantined,
        })?;
        if self.closed.load(Ordering::Acquire) {
            return Err(ConfidentialFfiError::Closed);
        }
        if self.quarantined.load(Ordering::Acquire) {
            return Err(ConfidentialFfiError::Quarantined);
        }
        if guard.is_none() {
            return Err(ConfidentialFfiError::Closed);
        }
        Ok(guard)
    }
    pub(crate) fn active<'a>(
        guard: &'a mut MutexGuard<'_, Option<DeviceState>>,
    ) -> Result<&'a mut DeviceState> {
        guard.as_mut().ok_or(ConfidentialFfiError::Closed)
    }
}
#[uniffi::export]
impl ConfidentialDevice {
    #[uniffi::constructor]
    pub fn unlock_vault(
        scope: FfiVaultScope,
        kmve1_envelope: Vec<u8>,
        host_secret: HostSecretInput,
        device_checkpoint: Vec<u8>,
        expected_device_key: Vec<u8>,
        expected_generation: u64,
    ) -> Result<Arc<Self>> {
        let host = HostSecret32::try_from(host_secret)?;
        scope.validate()?;
        cap(kmve1_envelope.len(), MAX_KMVE1_BYTES)?;
        cap(device_checkpoint.len(), MAX_SEALED_MLS_DEVICE_BYTES)?;
        let public = key(&expected_device_key)?;
        let opened = open_kmve1(&kmve1_envelope, &envelope_scope(&scope, &public), &host.0)?;
        let sealed = SealedMlsDeviceState::from_bytes(&device_checkpoint)?;
        let device = OpenMlsDevice::restore_device(
            device_scope(&scope)?,
            public,
            admitted(&scope)?,
            expected_generation,
            &sealed,
            &opened.seed32,
        )?;
        Ok(Self::from_state(DeviceState {
            scope,
            seed32: opened.seed32,
            device,
            checkpoint: device_checkpoint,
            http_record: None,
            last_clock: 0,
        }))
    }
    pub fn rotate_host_secret(
        &self,
        existing_kmve1: Vec<u8>,
        old_host_secret: HostSecretInput,
        new_host_secret: HostSecretInput,
    ) -> Result<FfiRotatedVaultEnvelope> {
        let old = HostSecret32::try_from(old_host_secret)?;
        let new = HostSecret32::try_from(new_host_secret)?;
        cap(existing_kmve1.len(), MAX_KMVE1_BYTES)?;
        let mut guard = self.lock()?;
        let state = Self::active(&mut guard)?;
        let scope = envelope_scope(&state.scope, &state.device.device_key());
        let opened = open_kmve1(&existing_kmve1, &scope, &old.0)?;
        let difference = opened
            .seed32
            .iter()
            .zip(state.seed32.iter())
            .fold(0u8, |diff, (a, b)| diff | (a ^ b));
        if difference != 0 {
            return Err(ConfidentialFfiError::ScopeMismatch);
        }
        let version = opened
            .key_version
            .checked_add(1)
            .ok_or(ConfidentialFfiError::Capacity)?;
        let output = FfiRotatedVaultEnvelope {
            kmve1_envelope: seal_kmve1(&scope, version, &new.0, &state.seed32)?,
            key_version: version,
        };
        if self.closed.load(Ordering::Acquire) {
            return Err(ConfidentialFfiError::Closed);
        }
        Ok(output)
    }
    pub fn device_public_key(&self) -> Result<Vec<u8>> {
        let mut guard = self.lock()?;
        self.release(Self::active(&mut guard)?.device.device_key().to_vec())
    }
    pub fn generation(&self) -> Result<u64> {
        let mut guard = self.lock()?;
        self.release(Self::active(&mut guard)?.device.generation())
    }
    pub fn is_closed(&self) -> bool {
        self.closed.load(Ordering::Acquire) || self.state.is_poisoned()
    }
    pub fn close(&self) {
        self.closed.store(true, Ordering::Release);
        match self.state.lock() {
            Ok(mut guard) => *guard = None,
            Err(poison) => *poison.into_inner() = None,
        }
        let rooms = match self.rooms.lock() {
            Ok(mut rooms) => std::mem::take(&mut *rooms),
            Err(poison) => std::mem::take(&mut *poison.into_inner()),
        };
        for room in rooms.into_iter().filter_map(|r| r.upgrade()) {
            room.close();
        }
    }
    /// Call only after Core has admitted this exact signature key. Persist the returned
    /// checkpoint and its bound HTTP record atomically before using the next generation.
    pub fn admit_device(
        &self,
        device_id: String,
        expected_generation: u64,
    ) -> Result<FfiDeviceCheckpoint> {
        id(&device_id)?;
        let mut guard = self.lock()?;
        let state = Self::active(&mut guard)?;
        if state.device.generation() != expected_generation {
            return Err(ConfidentialFfiError::HostStorageConflict);
        }
        if state.scope.device_id.is_some() {
            return Err(ConfidentialFfiError::Conflict);
        }
        let mut store = CheckpointStore {
            generation: expected_generation,
            checkpoint: None,
        };
        local_ready(state.device.admit_and_persist(
            RelayId::parse(&device_id)?,
            state.device.device_key(),
            &state.seed32,
            &mut store,
        ))?;
        state.checkpoint = store.checkpoint.ok_or(ConfidentialFfiError::Storage)?;
        state.scope.device_id = Some(device_id);
        state.http_record = None;
        self.release(FfiDeviceCheckpoint {
            device_checkpoint: state.checkpoint.clone(),
            native_generation: state.device.generation(),
        })
    }
    pub fn prepare_key_package(&self, expected_generation: u64) -> Result<FfiPreparedKeyPackage> {
        let mut guard = self.lock()?;
        let state = Self::active(&mut guard)?;
        if state.device.generation() != expected_generation {
            return Err(ConfidentialFfiError::HostStorageConflict);
        }
        let mut store = CheckpointStore {
            generation: expected_generation,
            checkpoint: None,
        };
        let package = local_ready(
            state
                .device
                .prepare_key_package_and_persist(&state.seed32, &mut store),
        )?;
        state.checkpoint = store.checkpoint.ok_or(ConfidentialFfiError::Storage)?;
        state.http_record = None;
        if self.closed.load(Ordering::Acquire) {
            return Err(ConfidentialFfiError::Closed);
        }
        self.release(FfiPreparedKeyPackage {
            key_package: package.as_bytes().to_vec(),
            package_id: package.id().as_bytes().to_vec(),
            device_checkpoint: state.checkpoint.clone(),
            native_generation: state.device.generation(),
        })
    }
    pub fn sign_register_device(&self) -> Result<Vec<u8>> {
        let mut guard = self.lock()?;
        let s = Self::active(&mut guard)?;
        self.release(s.device.registration_request()?.body().to_vec())
    }
    pub fn sign_publish_key_package(&self, package_id: Vec<u8>) -> Result<Vec<u8>> {
        let package = PendingMlsPackageId::from_bytes(key(&package_id)?);
        let mut guard = self.lock()?;
        let s = Self::active(&mut guard)?;
        self.release(
            s.device
                .sign_relay_request(RelayStatement::PublishKeyPackage { package })?
                .body()
                .to_vec(),
        )
    }
    pub fn sign_create_room(
        &self,
        channel_id: String,
        idempotency_key: String,
        clock_unix_ms: u64,
    ) -> Result<FfiSignedRequest> {
        id(&channel_id)?;
        id(&idempotency_key)?;
        if clock_unix_ms > MAX_SAFE_INTEGER {
            return Err(ConfidentialFfiError::InvalidInput);
        }
        let mut guard = self.lock()?;
        let s = Self::active(&mut guard)?;
        if clock_unix_ms < s.last_clock {
            return Err(ConfidentialFfiError::InvalidInput);
        }
        let channel = RelayId::parse(&channel_id)?;
        let body = s
            .device
            .sign_relay_request(RelayStatement::CreateRoom {
                channel: &channel,
                algorithm: RelayAlgorithm::OpenMls,
            })?
            .body()
            .to_vec();
        s.last_clock = clock_unix_ms;
        self.release(FfiSignedRequest {
            body,
            idempotency_key,
            clock_unix_ms,
        })
    }
    pub fn sign_claim_key_package(
        &self,
        room_id: String,
        target_device_id: String,
        epoch: u64,
    ) -> Result<Vec<u8>> {
        id(&room_id)?;
        id(&target_device_id)?;
        let room_uuid = mobile_ffi::parse_uuid_v7_str(&room_id)
            .map_err(|_| ConfidentialFfiError::InvalidInput)?;
        let mut guard = self.lock()?;
        let s = Self::active(&mut guard)?;
        let room = NativeRoomScope::new(s.device.scope().organisation().clone(), room_uuid);
        self.release(
            s.device
                .sign_relay_request(RelayStatement::ClaimKeyPackage {
                    room: &room,
                    target: &RelayId::parse(&target_device_id)?,
                    epoch,
                })?
                .body()
                .to_vec(),
        )
    }
    pub fn sign_retire_room_device(
        &self,
        room_id: String,
        target_device_id: String,
        epoch: u64,
    ) -> Result<Vec<u8>> {
        id(&room_id)?;
        id(&target_device_id)?;
        let room_uuid = mobile_ffi::parse_uuid_v7_str(&room_id)
            .map_err(|_| ConfidentialFfiError::InvalidInput)?;
        if epoch > MAX_SAFE_INTEGER {
            return Err(ConfidentialFfiError::InvalidInput);
        }
        let target = RelayId::parse(&target_device_id)?;
        let mut guard = self.lock()?;
        let s = Self::active(&mut guard)?;
        let room = NativeRoomScope::new(s.device.scope().organisation().clone(), room_uuid);
        self.release(
            s.device
                .sign_relay_request(RelayStatement::RetireRoomDevice {
                    room: &room,
                    target: &target,
                    epoch,
                })?
                .body()
                .to_vec(),
        )
    }
    pub fn sign_revoke_device(&self, target_device_id: String) -> Result<Vec<u8>> {
        id(&target_device_id)?;
        let target = RelayId::parse(&target_device_id)?;
        let mut guard = self.lock()?;
        let s = Self::active(&mut guard)?;
        self.release(
            s.device
                .sign_relay_request(RelayStatement::RevokeDevice { target: &target })?
                .body()
                .to_vec(),
        )
    }
    pub fn sign_publish_key_backup(&self, backup_epoch: u64, capsule: Vec<u8>) -> Result<Vec<u8>> {
        if !(1..=MAX_SAFE_INTEGER).contains(&backup_epoch) {
            return Err(ConfidentialFfiError::InvalidEpoch);
        }
        capsule_cap(&capsule)?;
        let mut guard = self.lock()?;
        let s = Self::active(&mut guard)?;
        inspect_kvkb1_capsule_header(&capsule, &s.scope.org_id, &s.scope.account_id, backup_epoch)?;
        self.release(
            s.device
                .sign_relay_request(RelayStatement::PublishKeyBackup {
                    backup_epoch,
                    capsule: &capsule,
                })?
                .body()
                .to_vec(),
        )
    }
    pub fn cross_signing_bundle(&self, revision: u64) -> Result<FfiVerificationBundle> {
        let mut guard = self.lock()?;
        let s = Self::active(&mut guard)?;
        let device_id = s
            .scope
            .device_id
            .as_deref()
            .ok_or(ConfidentialFfiError::UnauthorisedDevice)?;
        let salt = ["kodera", "cross", "signing", "seed", "salt", "v1"]
            .join("-")
            .into_bytes();
        let info = format!(
            "kodera-cross-signing-seeds-v1\0{}\0{}\0{}",
            s.scope.org_id, s.scope.membership_id, device_id
        );
        let seeds = Zeroizing::new(
            hkdf_sha256::<64>(&salt, s.seed32.as_ref(), info.as_bytes())
                .map_err(|_| ConfidentialFfiError::Crypto)?,
        );
        let mut master = Zeroizing::new([0; 32]);
        master.copy_from_slice(&seeds[..32]);
        let mut signing = Zeroizing::new([0; 32]);
        signing.copy_from_slice(&seeds[32..]);
        let (master_key, self_signing_key, request) = s
            .device
            .prepare_verification_bundle(revision, &master, &signing)?;
        self.release(FfiVerificationBundle {
            master_key: master_key.to_vec(),
            self_signing_key: self_signing_key.to_vec(),
            request_body: request.body().to_vec(),
        })
    }
    /// Attach the host's authoritative KDH1 record after its durable transaction.
    pub fn attach_device_record(&self, host_generation: u64, record: Vec<u8>) -> Result<()> {
        if !(2..MAX_SAFE_INTEGER).contains(&host_generation) {
            return Err(ConfidentialFfiError::InvalidInput);
        }
        cap(record.len(), MAX_DEVICE_HTTP_RECORD_BYTES)?;
        let parsed =
            DeviceHttpRecord::decode(&record).map_err(|_| ConfidentialFfiError::InvalidInput)?;
        let mut guard = self.lock()?;
        let s = Self::active(&mut guard)?;
        parsed
            .validate_binding(
                &[
                    s.scope.account_id.clone(),
                    s.scope.org_id.clone(),
                    s.scope.membership_id.clone(),
                    encode_hex(&s.device.device_key()),
                ],
                s.device.generation(),
                host_generation,
                &encode_hex(&sha256(&s.checkpoint)),
            )
            .map_err(|_| ConfidentialFfiError::InvalidInput)?;
        if parsed.admission.as_ref().map(|a| a.device_id.as_str()) != s.scope.device_id.as_deref() {
            return Err(ConfidentialFfiError::UnauthorisedDevice);
        }
        s.http_record = Some((host_generation, record));
        self.release(())
    }
    pub fn seal_mobile_backup(
        &self,
        device_checkpoint: Vec<u8>,
        backup_epoch: u64,
        kdf_kind: FfiBackupKdfKind,
        iterations: u32,
        salt: Option<Vec<u8>>,
        backup_secret: BackupSecretInput,
    ) -> Result<Vec<u8>> {
        let backup = BackupSecret32::try_from(backup_secret)?;
        cap(device_checkpoint.len(), MAX_SEALED_MLS_DEVICE_BYTES)?;
        let salt = salt
            .map(|v| v.try_into().map_err(|_| ConfidentialFfiError::InvalidInput))
            .transpose()?;
        if backup_epoch > MAX_MOBILE_KVKB1_EPOCH {
            return Err(ConfidentialFfiError::InvalidEpoch);
        }
        let mut guard = self.lock()?;
        let s = Self::active(&mut guard)?;
        if device_checkpoint != s.checkpoint {
            return Err(ConfidentialFfiError::Conflict);
        }
        let archive = encode_archive(s, &device_checkpoint)?;
        let capsule = seal_mobile_kvkb1_capsule_with_secret(
            &s.scope.org_id,
            &s.scope.account_id,
            backup_epoch,
            kdf_kind.into(),
            iterations,
            &backup.0,
            salt,
            &archive,
        )?;
        if self.closed.load(Ordering::Acquire) {
            return Err(ConfidentialFfiError::Closed);
        }
        Ok(capsule)
    }

    pub fn open_room_actor(
        self: Arc<Self>,
        room_id: String,
        host: Box<dyn HostVaultCallback>,
    ) -> Result<Arc<ConfidentialRoomActor>> {
        id(&room_id)?;
        let actor = {
            let mut guard = self.lock()?;
            let s = Self::active(&mut guard)?;
            let scope = RoomRecordScope {
                owner_id: s.scope.account_id.clone(),
                org_id: s.scope.org_id.clone(),
                membership_id: s.scope.membership_id.clone(),
                device_public_key: encode_hex(&s.device.device_key()),
                device_id: s
                    .scope
                    .device_id
                    .clone()
                    .ok_or(ConfidentialFfiError::UnauthorisedDevice)?,
                room_id,
            };
            ConfidentialRoomActor::new(Arc::clone(&self), scope, s.seed32.clone(), Arc::from(host))?
        };
        let mut rooms = self
            .rooms
            .lock()
            .map_err(|_| ConfidentialFfiError::Quarantined)?;
        rooms.retain(|r| r.strong_count() != 0);
        cap(rooms.len() + 1, 128)?;
        rooms.push(Arc::downgrade(&actor));
        if self.closed.load(Ordering::Acquire) {
            actor.close();
            return Err(ConfidentialFfiError::Closed);
        }
        Ok(actor)
    }
}
impl Drop for ConfidentialDevice {
    fn drop(&mut self) {
        self.close();
    }
}
fn capsule_cap(capsule: &[u8]) -> Result<()> {
    if !(MIN_KVKB1_CAPSULE_BYTES..=MAX_RELAY_KEY_BACKUP_CAPSULE_BYTES).contains(&capsule.len()) {
        return Err(ConfidentialFfiError::CapsuleBounds);
    }
    Ok(())
}
#[uniffi::export]
pub fn inspect_kvkb1_header(
    capsule: Vec<u8>,
    expected_org_id: String,
    expected_account_id: String,
    expected_epoch: u64,
) -> Result<FfiKvkb1Header> {
    capsule_cap(&capsule)?;
    cap(expected_org_id.len(), 256)?;
    cap(expected_account_id.len(), 256)?;
    let h = inspect_kvkb1_capsule_header(
        &capsule,
        &expected_org_id,
        &expected_account_id,
        expected_epoch,
    )?;
    Ok(FfiKvkb1Header {
        kdf_kind: h.kdf_kind.into(),
        iterations: h.iterations,
        salt: h.salt.to_vec(),
        backup_epoch: h.backup_epoch,
    })
}

fn vault_bytes(scope: &FfiVaultScope) -> Result<[u8; 16]> {
    let compact = scope.vault_id.replace('-', "");
    let bytes = decode_hex(&compact).map_err(|_| ConfidentialFfiError::InvalidInput)?;
    bytes
        .try_into()
        .map_err(|_| ConfidentialFfiError::InvalidInput)
}
fn archive_header(
    scope: &FfiVaultScope,
    public: &[u8; 32],
    host_generation: u64,
    pending: Option<&str>,
) -> String {
    // All strings were validated as UUIDs or canonical public hex; no escaping ambiguity.
    let pending = pending
        .map(|s| format!("\"{s}\""))
        .unwrap_or_else(|| "null".to_owned());
    format!(
        "[\"kodera-backup-vault\",1,\"{}\",\"{}\",\"{}\",\"{}\",{},{}]",
        scope.account_id,
        scope.org_id,
        scope.membership_id,
        encode_hex(public),
        host_generation,
        pending
    )
}
fn encode_archive(state: &DeviceState, checkpoint: &[u8]) -> Result<Zeroizing<Vec<u8>>> {
    let (generation, pending, record) = match &state.http_record {
        Some((host_generation, record)) => {
            let parsed = DeviceHttpRecord::decode(record)
                .map_err(|_| ConfidentialFfiError::InvalidHeader)?;
            (*host_generation, Some(parsed.record_id), record.as_slice())
        }
        None if state.device.generation() == 1 => (1, None, &[][..]),
        None => return Err(ConfidentialFfiError::RestoreRequired),
    };
    let header = archive_header(
        &state.scope,
        &state.device.device_key(),
        generation,
        pending.as_deref(),
    );
    let kwe_len = 56usize
        .checked_add(checkpoint.len())
        .ok_or(ConfidentialFfiError::Capacity)?;
    let total = 8usize
        .checked_add(header.len())
        .and_then(|n| n.checked_add(kwe_len))
        .and_then(|n| n.checked_add(record.len()))
        .ok_or(ConfidentialFfiError::Capacity)?;
    cap(total, MAX_RELAY_KEY_BACKUP_CAPSULE_BYTES)?;
    let mut archive = Zeroizing::new(Vec::with_capacity(total));
    archive.extend_from_slice(&(header.len() as u32).to_be_bytes());
    archive.extend_from_slice(&(kwe_len as u32).to_be_bytes());
    archive.extend_from_slice(header.as_bytes());
    archive.extend_from_slice(b"KWE1");
    archive.extend_from_slice(&vault_bytes(&state.scope)?);
    archive.extend_from_slice(state.seed32.as_ref());
    archive.extend_from_slice(&(checkpoint.len() as u32).to_be_bytes());
    archive.extend_from_slice(checkpoint);
    archive.extend_from_slice(record);
    Ok(archive)
}
type OpenedArchive = (Zeroizing<[u8; 32]>, Vec<u8>, Option<(u64, Vec<u8>)>);
fn decode_archive(
    scope: &FfiVaultScope,
    archive: &[u8],
    public: &[u8; 32],
    native_generation: u64,
) -> Result<OpenedArchive> {
    cap(archive.len(), MAX_RELAY_KEY_BACKUP_CAPSULE_BYTES)?;
    let header_len = read_u32(archive, 0)? as usize;
    let kwe_len = read_u32(archive, 4)? as usize;
    if !(1..=2048).contains(&header_len) || !(92..=MAX_SEALED_MLS_DEVICE_BYTES).contains(&kwe_len) {
        return Err(ConfidentialFfiError::InvalidHeader);
    }
    let start = 8usize
        .checked_add(header_len)
        .ok_or(ConfidentialFfiError::InvalidHeader)?;
    let end = start
        .checked_add(kwe_len)
        .ok_or(ConfidentialFfiError::InvalidHeader)?;
    let kwe = archive
        .get(start..end)
        .ok_or(ConfidentialFfiError::InvalidHeader)?;
    if &kwe[..4] != b"KWE1"
        || kwe[4..20] != vault_bytes(scope)?
        || read_u32(kwe, 52)? as usize != kwe.len() - 56
        || &kwe[56..60] != b"KDV1"
    {
        return Err(ConfidentialFfiError::InvalidHeader);
    }
    let header = std::str::from_utf8(
        archive
            .get(8..start)
            .ok_or(ConfidentialFfiError::InvalidHeader)?,
    )
    .map_err(|_| ConfidentialFfiError::InvalidHeader)?;
    let record = archive
        .get(end..)
        .ok_or(ConfidentialFfiError::InvalidHeader)?;
    let http_record = if record.is_empty() {
        if native_generation != 1 || header != archive_header(scope, public, 1, None) {
            return Err(ConfidentialFfiError::InvalidHeader);
        }
        None
    } else {
        cap(record.len(), MAX_DEVICE_HTTP_RECORD_BYTES)?;
        let parsed =
            DeviceHttpRecord::decode(record).map_err(|_| ConfidentialFfiError::InvalidHeader)?;
        let prefix = archive_header(scope, public, 1, Some(&parsed.record_id));
        // Parse just the canonical decimal generation between the known principal and UUID.
        let prefix_end = prefix
            .rfind(",1,")
            .ok_or(ConfidentialFfiError::InvalidHeader)?;
        let fixed = &prefix[..prefix_end + 1];
        let suffix = format!(",\"{}\"]", parsed.record_id);
        let generation = header
            .strip_prefix(fixed)
            .and_then(|s| s.strip_suffix(&suffix))
            .ok_or(ConfidentialFfiError::InvalidHeader)?
            .parse::<u64>()
            .map_err(|_| ConfidentialFfiError::InvalidHeader)?;
        if !(2..MAX_SAFE_INTEGER).contains(&generation)
            || header != archive_header(scope, public, generation, Some(&parsed.record_id))
        {
            return Err(ConfidentialFfiError::InvalidHeader);
        }
        parsed
            .validate_binding(
                &[
                    scope.account_id.clone(),
                    scope.org_id.clone(),
                    scope.membership_id.clone(),
                    encode_hex(public),
                ],
                native_generation,
                generation,
                &encode_hex(&sha256(&kwe[56..])),
            )
            .map_err(|_| ConfidentialFfiError::InvalidHeader)?;
        if parsed.admission.as_ref().map(|a| a.device_id.as_str()) != scope.device_id.as_deref() {
            return Err(ConfidentialFfiError::UnauthorisedDevice);
        }
        Some((generation, record.to_vec()))
    };
    let mut seed32 = Zeroizing::new([0; 32]);
    seed32.copy_from_slice(&kwe[20..52]);
    Ok((seed32, kwe[56..].to_vec(), http_record))
}
fn read_u32(bytes: &[u8], at: usize) -> Result<u32> {
    let end = at
        .checked_add(4)
        .ok_or(ConfidentialFfiError::InvalidHeader)?;
    Ok(u32::from_be_bytes(
        bytes
            .get(at..end)
            .ok_or(ConfidentialFfiError::InvalidHeader)?
            .try_into()
            .map_err(|_| ConfidentialFfiError::InvalidHeader)?,
    ))
}

impl ConfidentialDevice {
    pub fn create_vault(
        scope: FfiVaultScope,
        host_secret: HostSecretInput,
        public_identity: Vec<u8>,
    ) -> Result<FfiCreatedVault> {
        let host = HostSecret32::try_from(host_secret)?;
        scope.validate()?;
        if scope.device_id.is_some() {
            return Err(ConfidentialFfiError::InvalidInput);
        }
        cap(public_identity.len(), 128)?;
        let mut seed32 = Zeroizing::new([0; 32]);
        entropy(seed32.as_mut_slice())?;
        let mut store = CheckpointStore {
            generation: 0,
            checkpoint: None,
        };
        let device = local_ready(OpenMlsDevice::create_and_persist(
            device_scope(&scope)?,
            &public_identity,
            &seed32,
            &mut store,
        ))?;
        let public = device.device_key();
        let envelope = seal_kmve1(&envelope_scope(&scope, &public), 1, &host.0, &seed32)?;
        let checkpoint = store.checkpoint.ok_or(ConfidentialFfiError::Storage)?;
        Ok(FfiCreatedVault {
            device: Self::from_state(DeviceState {
                scope,
                seed32,
                device,
                checkpoint: checkpoint.clone(),
                http_record: None,
                last_clock: 0,
            }),
            kmve1_envelope: envelope,
            device_checkpoint: checkpoint,
            device_public_key: public.to_vec(),
            native_generation: 1,
        })
    }
    #[allow(clippy::too_many_arguments)]
    pub fn restore_mobile_backup(
        scope: FfiVaultScope,
        capsule: Vec<u8>,
        expected_epoch: u64,
        backup_secret: BackupSecretInput,
        new_host_secret: HostSecretInput,
        prior_incarnation_fenced: bool,
        expected_device_key: Vec<u8>,
        expected_generation: u64,
    ) -> Result<FfiRestoredVault> {
        let backup = BackupSecret32::try_from(backup_secret)?;
        let host = HostSecret32::try_from(new_host_secret)?;
        if !prior_incarnation_fenced {
            return Err(ConfidentialFfiError::RestoreRequired);
        }
        scope.validate()?;
        capsule_cap(&capsule)?;
        let public = key(&expected_device_key)?;
        let archive = open_kvkb1_capsule_with_secret(
            &capsule,
            &scope.org_id,
            &scope.account_id,
            expected_epoch,
            &backup.0,
        )?;
        let (seed32, checkpoint, http_record) =
            decode_archive(&scope, &archive, &public, expected_generation)?;
        let sealed = SealedMlsDeviceState::from_bytes(&checkpoint)?;
        let device = OpenMlsDevice::restore_device(
            device_scope(&scope)?,
            public,
            admitted(&scope)?,
            expected_generation,
            &sealed,
            &seed32,
        )?;
        let envelope = seal_kmve1(&envelope_scope(&scope, &public), 1, &host.0, &seed32)?;
        Ok(FfiRestoredVault {
            device_http_record: http_record.as_ref().map(|(_, record)| record.clone()),
            host_generation: http_record.as_ref().map(|(generation, _)| *generation),
            device: Self::from_state(DeviceState {
                scope,
                seed32,
                device,
                checkpoint: checkpoint.clone(),
                http_record,
                last_clock: 0,
            }),
            kmve1_envelope: envelope,
            device_checkpoint: checkpoint,
            device_public_key: public.to_vec(),
            native_generation: expected_generation,
        })
    }
}

// UniFFI constructors can return only the object itself. Factories returning sealed
// records are exported as functions, retaining the associated Rust factory API.
#[uniffi::export]
pub fn create_vault(
    scope: FfiVaultScope,
    host_secret: HostSecretInput,
    public_identity: Vec<u8>,
) -> Result<FfiCreatedVault> {
    ConfidentialDevice::create_vault(scope, host_secret, public_identity)
}
#[uniffi::export]
#[allow(clippy::too_many_arguments)]
pub fn restore_mobile_backup(
    scope: FfiVaultScope,
    capsule: Vec<u8>,
    expected_epoch: u64,
    backup_secret: BackupSecretInput,
    new_host_secret: HostSecretInput,
    prior_incarnation_fenced: bool,
    expected_device_key: Vec<u8>,
    expected_generation: u64,
) -> Result<FfiRestoredVault> {
    ConfidentialDevice::restore_mobile_backup(
        scope,
        capsule,
        expected_epoch,
        backup_secret,
        new_host_secret,
        prior_incarnation_fenced,
        expected_device_key,
        expected_generation,
    )
}
