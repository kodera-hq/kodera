use crate::{
    callback::{validate_envelope, validate_peers, validate_sends, CallbackHostBridge},
    device::ConfidentialDevice,
    error::{ConfidentialFfiError, Result},
    types::*,
    HostVaultCallback, MessageBytes,
};
use kodera_rs::{
    confidential_records::*, confidential_room::*, OpenMlsDevice, SealedMlsDeviceState, Zeroizing,
};
use std::{
    collections::BTreeSet,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex, TryLockError,
    },
};

struct RoomState {
    core: ConfidentialRoomCore<CallbackHostBridge>,
    host: CallbackHostBridge,
    scope: RoomRecordScope,
    seed32: Zeroizing<[u8; 32]>,
    deliveries: BTreeSet<u64>,
    quarantined: bool,
    restored: bool,
    terminal_stop: Option<RoomStop>,
}
redacted_debug!(RoomState);
#[derive(uniffi::Object)]
pub struct ConfidentialRoomActor {
    state: Mutex<Option<RoomState>>,
    device: Arc<ConfidentialDevice>,
    closed: Arc<AtomicBool>,
}
redacted_debug!(ConfidentialRoomActor);
impl ConfidentialRoomActor {
    #[cfg(test)]
    pub(crate) fn test_bridge(&self) -> CallbackHostBridge {
        self.state.lock().unwrap().as_ref().unwrap().host.clone()
    }

    pub(crate) fn new(
        device: Arc<ConfidentialDevice>,
        scope: RoomRecordScope,
        seed32: Zeroizing<[u8; 32]>,
        callback: Arc<dyn HostVaultCallback>,
    ) -> Result<Arc<Self>> {
        let closed = Arc::new(AtomicBool::new(false));
        let host = CallbackHostBridge::new(callback, closed.clone(), device.closed.clone());
        let core = ConfidentialRoomCore::new(host.clone(), scope.clone())?;
        Ok(Arc::new(Self {
            state: Mutex::new(Some(RoomState {
                core,
                host,
                scope,
                seed32,
                deliveries: BTreeSet::new(),
                quarantined: false,
                restored: false,
                terminal_stop: None,
            })),
            device,
            closed,
        }))
    }
    fn with<T>(&self, restore: bool, f: impl FnOnce(&mut RoomState) -> Result<T>) -> Result<T> {
        if self.closed.load(Ordering::Acquire) || self.device.closed.load(Ordering::Acquire) {
            return Err(ConfidentialFfiError::Closed);
        }
        if self.device.quarantined.load(Ordering::Acquire) {
            return Err(ConfidentialFfiError::Quarantined);
        }
        let mut guard = self.state.try_lock().map_err(|e| match e {
            TryLockError::WouldBlock => ConfidentialFfiError::Busy,
            TryLockError::Poisoned(_) => ConfidentialFfiError::Quarantined,
        })?;
        let state = guard.as_mut().ok_or(ConfidentialFfiError::Closed)?;
        if state.quarantined && !restore {
            return Err(ConfidentialFfiError::Quarantined);
        }
        let result = f(state);
        if matches!(result, Err(ConfidentialFfiError::Quarantined)) {
            state.quarantined = true;
        }
        if self.closed.load(Ordering::Acquire) || self.device.is_closed() {
            return Err(ConfidentialFfiError::Closed);
        }
        result
    }
    fn initial<T>(
        &self,
        snapshot: FfiRoomDeviceSnapshot,
        f: impl FnOnce(&mut RoomState, &RoomDeviceSnapshot<'_>, &[u8; 32]) -> Result<T>,
    ) -> Result<T> {
        cap(
            snapshot.device_checkpoint.len(),
            kodera_rs::MAX_SEALED_MLS_DEVICE_BYTES,
        )?;
        cap(
            snapshot.device_http_record.len(),
            MAX_DEVICE_HTTP_RECORD_BYTES,
        )?;
        self.with(false, |state| {
            let mut guard = self.device.lock()?;
            let device = ConfidentialDevice::active(&mut guard)?;
            if device.device.generation() != snapshot.native_generation
                || device.checkpoint != snapshot.device_checkpoint
            {
                return Err(ConfidentialFfiError::HostStorageConflict);
            }
            let snapshot = RoomDeviceSnapshot {
                public_key: device.device.device_key(),
                native_generation: snapshot.native_generation,
                host_generation: snapshot.host_generation,
                sealed_device: &snapshot.device_checkpoint,
                http_record: &snapshot.device_http_record,
                marks_generation: snapshot.marks_generation,
            };
            // Clone only into protected Rust-owned memory; seed never enters any ABI record.
            let seed = state.seed32.clone();
            let result = f(state, &snapshot, &seed);
            if matches!(result, Err(ConfidentialFfiError::Quarantined)) {
                self.device.quarantined.store(true, Ordering::Release);
            }
            let reconcile = (|| -> Result<()> {
                let initial = state
                    .host
                    .last_initial
                    .lock()
                    .map_err(|_| ConfidentialFfiError::Quarantined)?
                    .take();
                if let Some(req) = initial {
                    if result.is_err() {
                        return Err(ConfidentialFfiError::Quarantined);
                    }
                    let sealed = SealedMlsDeviceState::from_bytes(&req.sealed_device)?;
                    let restored = OpenMlsDevice::restore_device(
                        device.device.scope().clone(),
                        device.device.device_key(),
                        device.device.admitted_id().cloned(),
                        req.device_native_generation,
                        &sealed,
                        &device.seed32,
                    )?;
                    device.device = restored;
                    device.checkpoint = req.sealed_device;
                    device.http_record = Some((req.device_host_generation, req.device_http_record));
                }
                Ok(())
            })();
            if reconcile.is_err() {
                self.device.quarantined.store(true, Ordering::Release);
                return Err(ConfidentialFfiError::Quarantined);
            }
            result
        })
    }
}
#[uniffi::export]
impl ConfidentialRoomActor {
    pub fn create_room(
        &self,
        snapshot: FfiRoomDeviceSnapshot,
        peers: Vec<FfiPeerPackage>,
    ) -> Result<Option<FfiPendingCommit>> {
        validate_peers(&peers)?;
        let peers = peers
            .into_iter()
            .map(TryInto::try_into)
            .collect::<Result<Vec<RoomPeerPackage>>>()?;
        self.initial(snapshot, |s, snapshot, seed| {
            Ok(s.core
                .create_room(snapshot, seed, &peers)?
                .as_ref()
                .map(Into::into))
        })
    }
    pub fn join_room(
        &self,
        snapshot: FfiRoomDeviceSnapshot,
        welcome: FfiFeedEnvelope,
    ) -> Result<()> {
        validate_envelope(&welcome)?;
        let welcome: RoomFeedEnvelope = welcome.try_into()?;
        self.initial(snapshot, |s, snapshot, seed| {
            s.core
                .join_room(snapshot, seed, &welcome)
                .map_err(Into::into)
        })
    }
    #[allow(clippy::too_many_arguments)]
    pub fn restore_room(
        &self,
        checkpoint: Vec<u8>,
        marks: Vec<u8>,
        expected_epoch: u64,
        expected_generation: u64,
        marks_generation: u64,
        sealed_history: Option<Vec<u8>>,
        pending_sends: Vec<FfiPendingSend>,
    ) -> Result<()> {
        cap(checkpoint.len(), MAX_KRH1_KDR1_BYTES)?;
        cap(marks.len(), MAX_KRM1_TOTAL_BYTES)?;
        if let Some(history) = &sealed_history {
            cap(history.len(), MAX_KRY1_TOTAL_BYTES)?;
        }
        validate_sends(&pending_sends)?;
        self.with(true, |s| {
            if let Some(stop) = s.terminal_stop {
                if decode_krs1(&checkpoint).ok() != Some(stop) {
                    return Err(match stop {
                        RoomStop::ReAdmissionRequired => ConfidentialFfiError::ReAdmissionRequired,
                        RoomStop::CatchUpRequired => ConfidentialFfiError::CatchUpRequired,
                    });
                }
            }
            let sends = pending_sends
                .clone()
                .into_iter()
                .map(TryInto::try_into)
                .collect::<Result<Vec<RoomPendingSend>>>()?;
            let result = s
                .core
                .restore_room(
                    &checkpoint,
                    &marks,
                    expected_epoch,
                    expected_generation,
                    marks_generation,
                    &s.seed32,
                    sealed_history.as_deref(),
                    &sends,
                )
                .map_err(Into::into);
            if result.is_ok()
                || matches!(
                    result,
                    Err(ConfidentialFfiError::ReAdmissionRequired
                        | ConfidentialFfiError::CatchUpRequired)
                )
            {
                let history_key = derive_room_history_key(&s.seed32, &s.scope)?;
                let decoded = open_krm1(&marks, &s.scope, expected_generation, &history_key)?;
                s.host.remember_room(FfiRoomCasRequest {
                    scope: (&s.scope).into(),
                    expected_room_generation: expected_generation.saturating_sub(1),
                    room_generation: expected_generation,
                    expected_marks_generation: marks_generation.saturating_sub(1),
                    marks_generation,
                    epoch: expected_epoch,
                    cursor: decoded.confirmed,
                    checkpoint,
                    marks,
                    pending_sends,
                    history_pin: None,
                })?;
                s.terminal_stop = decoded.stop;
                s.quarantined = false;
                s.restored = true;
                s.deliveries.clear();
                *s.host
                    .last_pin
                    .lock()
                    .map_err(|_| ConfidentialFfiError::Quarantined)? = None;
            }
            result
        })
    }
    pub fn seal_application_message(&self, payload: MessageBytes) -> Result<FfiSealedMessage> {
        cap(payload.0.len(), MAX_USER_PLAINTEXT_BYTES)?;
        // The shared decoder checks JSON, UTF-16 text length and attachment limits.
        self.with(false, |s| {
            Ok((&s.core.seal_application_message(&payload.0)?).into())
        })
    }
    pub fn open_application_message(&self) -> Result<FfiOpenedMessage> {
        self.with(false, |s| {
            let message = s.core.open_application_message()?;
            s.deliveries.insert(message.sequence);
            Ok(FfiOpenedMessage {
                sequence: message.sequence,
                sender_device_id: message.sender_device_id,
                message: MessageBytes(message.plaintext),
            })
        })
    }
    pub fn replay_delivery(&self, sequence: u64) -> Result<FfiOpenedMessage> {
        self.with(false, |s| {
            let message = s.core.replay_delivery(sequence)?;
            s.deliveries.insert(sequence);
            Ok(FfiOpenedMessage {
                sequence: message.sequence,
                sender_device_id: message.sender_device_id,
                message: MessageBytes(message.plaintext),
            })
        })
    }
    pub fn acknowledge_delivery(&self, sequence: u64) -> Result<bool> {
        self.with(false, |s| {
            let done = s.core.acknowledge_delivery(sequence)?;
            s.deliveries.remove(&sequence);
            if done
                && s.host
                    .last_pin
                    .lock()
                    .map_err(|_| ConfidentialFfiError::Quarantined)?
                    .as_ref()
                    .is_some_and(|p| p.receipts.is_empty())
            {
                s.restored = false;
            }
            Ok(done)
        })
    }
    pub fn stage_add_members(&self, peers: Vec<FfiPeerPackage>) -> Result<FfiPendingCommit> {
        validate_peers(&peers)?;
        let peers = peers
            .into_iter()
            .map(TryInto::try_into)
            .collect::<Result<Vec<RoomPeerPackage>>>()?;
        self.with(false, |s| Ok((&s.core.stage_add_members(&peers)?).into()))
    }
    pub fn stage_remove_members(&self, device_ids: Vec<String>) -> Result<FfiPendingCommit> {
        cap(device_ids.len(), ROOM_ROSTER_MAX_MEMBERS)?;
        for value in &device_ids {
            id(value)?;
        }
        self.with(false, |s| {
            Ok((&s.core.stage_remove_members(&device_ids)?).into())
        })
    }
    pub fn stage_rotate_epoch(&self) -> Result<FfiPendingCommit> {
        self.with(false, |s| Ok((&s.core.stage_rotate_epoch()?).into()))
    }
    pub fn pending_commit(&self) -> Result<Option<FfiPendingCommit>> {
        self.with(false, |s| {
            Ok(s.core.pending_commit()?.as_ref().map(Into::into))
        })
    }
    pub fn confirm_staged_commit(&self, commit_id: String) -> Result<()> {
        cap(commit_id.len(), 128)?;
        self.with(false, |s| {
            s.core.confirm_staged_commit(&commit_id).map_err(Into::into)
        })
    }
    pub fn abort_staged_commit(&self, commit_id: String) -> Result<()> {
        cap(commit_id.len(), 128)?;
        self.with(false, |s| {
            s.core.abort_staged_commit(&commit_id).map_err(Into::into)
        })
    }
    /// Consume the next live commit envelope, preserving the Core-owned feed-order fence.
    pub fn apply_commit(&self) -> Result<u64> {
        self.with(false, |s| s.core.apply_commit().map_err(Into::into))
    }
    pub fn read_history(&self) -> Result<Vec<FfiHistoryItem>> {
        self.with(false, |s| {
            Ok(s.core
                .history()?
                .iter()
                .map(|item| FfiHistoryItem {
                    sequence: item.sequence,
                    sender_device_id: item.sender_device_id.clone(),
                    own: item.own,
                    text: MessageBytes(Zeroizing::new(item.message.text.as_bytes().to_vec())),
                    attachments: item
                        .message
                        .attachments
                        .iter()
                        .map(|a| FfiAttachment {
                            attachment_id: a.attachment_id.clone(),
                            attachment_ref: a.attachment_ref.clone(),
                            name: MessageBytes(Zeroizing::new(a.name.as_bytes().to_vec())),
                            mime: MessageBytes(Zeroizing::new(a.mime.as_bytes().to_vec())),
                            size: a.size,
                        })
                        .collect(),
                })
                .collect())
        })
    }
    /// Atomically replace a quiescent live checkpoint with its authenticated terminal mark.
    /// Restored actors first require a fresh live transition so outstanding receipt obligations
    /// cannot be discarded by replacing an opaque restored checkpoint with KRS1.
    pub fn stop_room(&self, reason: FfiRoomStop) -> Result<()> {
        self.with(false, |s| {
            if s.terminal_stop == Some(reason.into()) {
                return Ok(());
            }
            if !s.deliveries.is_empty() || s.restored {
                return Err(ConfidentialFfiError::Conflict);
            }
            let mut req = s
                .host
                .last_room
                .lock()
                .map_err(|_| ConfidentialFfiError::Quarantined)?
                .clone()
                .ok_or(ConfidentialFfiError::RestoreRequired)?;
            let key = derive_room_history_key(&s.seed32, &s.scope)?;
            let mut marks = open_krm1(&req.marks, &s.scope, req.room_generation, &key)?;
            if marks.stop == Some(reason.into()) {
                return Ok(());
            }
            if marks.parked.is_some() || !req.pending_sends.is_empty() {
                return Err(ConfidentialFfiError::Busy);
            }
            if s.core.pending_commit()?.is_some() {
                return Err(ConfidentialFfiError::Busy);
            }
            req.expected_room_generation = req.room_generation;
            req.room_generation = req
                .room_generation
                .checked_add(1)
                .filter(|v| *v <= MAX_SAFE_INTEGER)
                .ok_or(ConfidentialFfiError::Capacity)?;
            req.expected_marks_generation = req.marks_generation;
            req.marks_generation = req
                .marks_generation
                .checked_add(1)
                .filter(|v| *v <= MAX_SAFE_INTEGER)
                .ok_or(ConfidentialFfiError::Capacity)?;
            marks.room = req.room_generation;
            marks.stop = Some(reason.into());
            req.checkpoint = encode_krs1(reason.into()).to_vec();
            req.marks = seal_krm1(&marks, &s.scope, &key)?;
            let sealed_history = seal_kry1(s.core.history()?, &s.scope, &key)?;
            let pin = FfiHistoryPin {
                scope: (&s.scope).into(),
                expected_generation: req.expected_room_generation,
                generation: req.room_generation,
                checkpoint_sha256: kodera_rs::sha256(&req.checkpoint).to_vec(),
                cursor: req.cursor,
                receipts: Vec::new(),
                sealed_history: sealed_history.clone(),
            };
            if !s.host.check_current()? {
                return Err(ConfidentialFfiError::Context);
            }
            s.host.callback.pin_history(pin.clone())?;
            req.history_pin = Some(pin.clone());
            if !s.host.check_current()? {
                return Err(ConfidentialFfiError::Context);
            }
            let outcome = s.host.callback.compare_and_swap_room(req.clone())?;
            let expected = VaultCommitAck {
                room_generation: req.room_generation,
                marks_generation: req.marks_generation,
                checkpoint_sha256: kodera_rs::sha256(&req.checkpoint),
                marks_sha256: kodera_rs::sha256(&req.marks),
                pending_sends: Vec::new(),
                device: None,
            };
            match CasOutcome::try_from(outcome).map_err(|_| ConfidentialFfiError::Quarantined)? {
                CasOutcome::Conflict => return Err(ConfidentialFfiError::HostStorageConflict),
                CasOutcome::Committed(ref ack) if *ack == expected => {}
                CasOutcome::Committed(_) => return Err(ConfidentialFfiError::Quarantined),
            }
            s.host.remember_room(req.clone())?;
            if !s.host.check_current()? {
                return Err(ConfidentialFfiError::Quarantined);
            }
            if !s
                .host
                .callback
                .verify_history_pin(pin, (&expected).into())
                .map_err(|_| ConfidentialFfiError::Quarantined)?
            {
                return Err(ConfidentialFfiError::Quarantined);
            }
            // Drop all live MLS state by restoring the terminal record; preserve encrypted history.
            let result = s.core.restore_room(
                &req.checkpoint,
                &req.marks,
                req.epoch,
                req.room_generation,
                req.marks_generation,
                &s.seed32,
                Some(&sealed_history),
                &[],
            );
            match result {
                Err(
                    ConfidentialRoomError::ReAdmissionRequired
                    | ConfidentialRoomError::CatchUpRequired,
                ) => {
                    s.terminal_stop = Some(reason.into());
                    Ok(())
                }
                _ => Err(ConfidentialFfiError::Quarantined),
            }
        })
    }
    pub fn is_closed(&self) -> bool {
        self.closed.load(Ordering::Acquire) || self.device.is_closed() || self.state.is_poisoned()
    }
    pub fn close(&self) {
        self.closed.store(true, Ordering::Release);
        match self.state.lock() {
            Ok(mut s) => *s = None,
            Err(poison) => *poison.into_inner() = None,
        }
    }
}
impl Drop for ConfidentialRoomActor {
    fn drop(&mut self) {
        self.close();
    }
}
