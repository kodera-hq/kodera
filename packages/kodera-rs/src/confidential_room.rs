//! Synchronous native driver for the Web `LiveRoom` lineage (`KRI1`, `KDR1` v5).
//!
//! Host callbacks are durable transactions, never futures. Cryptographic operations run
//! on a separately restored candidate; only a verified CAS installs it. In particular a
//! clean cancellation cannot advance a ratchet in the live handle.
use crate::browser_room_state::{
    self as state, check_bindings, decode_kri1, derive_room_keys, deterministic_pending_id,
    encode_kri1, hex, verify_own_roster_entry, DeliveryReceipt, InitialAnchor, LiveRoom,
    PendingOutboundCommit, ReceiptKind, RoomBinding, RoomFailure, ZeroizingKey, ZeroizingVec,
    MAX_SEEN_DIGESTS, MAX_UNACKNOWLEDGED_RECEIPTS, MLS_APP_MSG_PREFIX,
};
use crate::confidential_records::*;
use crate::mls_engine::{sign_room_relay_request, PreparedInitialRoomWrite, RoomRelayStatement};
use crate::{
    CryptoAlgorithm, DurableMlsError, Ed25519PublicKey, MlsCiphertextEnvelope, MlsDeviceScope,
    MlsDeviceWrappingKeys, NativeCryptoError, NativeRoomScope, OpenMlsDevice, OpenMlsSession,
    PendingMlsWelcome, RelayId, SealedDurableMlsRoom, SealedMlsDeviceState, SealedMlsState,
};
use aes_gcm::{aead::AeadInOut, Aes256Gcm, KeyInit, Nonce, Tag};
use std::{
    collections::{BTreeMap, BTreeSet, HashSet},
    fmt,
};
use zeroize::Zeroizing;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum HostVaultError {
    CipherUnavailable,
    StorageConflict,
    StorageUnavailable,
    CallbackFailed,
    Cancelled,
    CommittedDuringAbort,
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ConfidentialRoomError {
    InvalidInput,
    Busy,
    Closed,
    RestoreRequired,
    Context,
    Storage,
    Conflict,
    Crypto,
    Capacity,
    Replay,
    EpochMismatch,
    UnauthorisedDevice,
    ScopeMismatch,
    AuthenticationFailed,
    HostCipherUnavailable,
    HostStorageConflict,
    HostStorageUnavailable,
    HostCallbackFailed,
    Cancelled,
    Quarantined,
    ReAdmissionRequired,
    CatchUpRequired,
}
impl fmt::Display for ConfidentialRoomError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(match self {
            Self::InvalidInput => "invalid room input",
            Self::Busy => "room busy",
            Self::Closed => "room closed",
            Self::RestoreRequired => "room restore required",
            Self::Context => "room authority unavailable",
            Self::Storage => "room storage failure",
            Self::Conflict => "room conflict",
            Self::Crypto => "room cryptographic failure",
            Self::Capacity => "room capacity exceeded",
            Self::Replay => "room replay refused",
            Self::EpochMismatch => "room epoch mismatch",
            Self::UnauthorisedDevice => "unauthorised room device",
            Self::ScopeMismatch => "room scope mismatch",
            Self::AuthenticationFailed => "room authentication failed",
            Self::HostCipherUnavailable => "host cipher unavailable",
            Self::HostStorageConflict => "host storage conflict",
            Self::HostStorageUnavailable => "host storage unavailable",
            Self::HostCallbackFailed => "host callback failed",
            Self::Cancelled => "room operation cancelled",
            Self::Quarantined => "room handle quarantined",
            Self::ReAdmissionRequired => "re-admission-required",
            Self::CatchUpRequired => "catch-up-required",
        })
    }
}
impl std::error::Error for ConfidentialRoomError {}
impl From<RoomFailure> for ConfidentialRoomError {
    fn from(e: RoomFailure) -> Self {
        match e {
            RoomFailure::InvalidInput => Self::InvalidInput,
            RoomFailure::Busy => Self::Busy,
            RoomFailure::Closed => Self::Closed,
            RoomFailure::RestoreRequired => Self::RestoreRequired,
            RoomFailure::Context => Self::Context,
            RoomFailure::Storage => Self::Storage,
            RoomFailure::Conflict => Self::Conflict,
            RoomFailure::Crypto => Self::Crypto,
            RoomFailure::Capacity => Self::Capacity,
            RoomFailure::Replay => Self::Replay,
            RoomFailure::EpochMismatch => Self::EpochMismatch,
            RoomFailure::UnauthorisedDevice => Self::UnauthorisedDevice,
            RoomFailure::ScopeMismatch => Self::ScopeMismatch,
        }
    }
}
impl From<NativeCryptoError> for ConfidentialRoomError {
    fn from(e: NativeCryptoError) -> Self {
        match e {
            NativeCryptoError::InvalidInput => Self::InvalidInput,
            NativeCryptoError::Capacity => Self::Capacity,
            NativeCryptoError::Storage => Self::Storage,
            NativeCryptoError::Replay => Self::Replay,
            NativeCryptoError::EpochMismatch => Self::EpochMismatch,
            NativeCryptoError::UnauthorisedDevice => Self::UnauthorisedDevice,
            NativeCryptoError::ScopeMismatch => Self::ScopeMismatch,
            NativeCryptoError::AuthenticationFailed => Self::AuthenticationFailed,
        }
    }
}
impl From<DurableMlsError> for ConfidentialRoomError {
    fn from(error: DurableMlsError) -> Self {
        match error {
            DurableMlsError::Crypto(error) => error.into(),
            DurableMlsError::InvalidInput => Self::InvalidInput,
            DurableMlsError::Capacity => Self::Capacity,
            DurableMlsError::ContextChanged => Self::Context,
            DurableMlsError::RequiresRestore => Self::RestoreRequired,
            DurableMlsError::Conflict => Self::Conflict,
            DurableMlsError::Storage => Self::Storage,
            DurableMlsError::ReusedOperationId => Self::Replay,
            DurableMlsError::PendingRequest => Self::Busy,
            DurableMlsError::RecoveryRequired => Self::Quarantined,
        }
    }
}
impl From<ConfidentialRecordError> for ConfidentialRoomError {
    fn from(e: ConfidentialRecordError) -> Self {
        match e {
            ConfidentialRecordError::InvalidInput
            | ConfidentialRecordError::InvalidMagic
            | ConfidentialRecordError::InvalidHeader => Self::InvalidInput,
            ConfidentialRecordError::Capacity => Self::Capacity,
            ConfidentialRecordError::ScopeMismatch => Self::ScopeMismatch,
            ConfidentialRecordError::AuthenticationFailed => Self::AuthenticationFailed,
            ConfidentialRecordError::Crypto => Self::Crypto,
        }
    }
}
type Result<T> = std::result::Result<T, ConfidentialRoomError>;
type Roster = BTreeMap<RelayId, Ed25519PublicKey>;

#[derive(Clone, PartialEq, Eq)]
pub struct VaultCommitAck {
    pub room_generation: u64,
    pub marks_generation: u64,
    pub checkpoint_sha256: [u8; 32],
    pub marks_sha256: [u8; 32],
    pub pending_sends: Vec<(String, [u8; 32])>,
    pub device: Option<DeviceCommitAck>,
}
#[derive(Clone, PartialEq, Eq)]
pub struct DeviceCommitAck {
    pub host_generation: u64,
    pub native_generation: u64,
    pub checkpoint_sha256: [u8; 32],
    pub http_record_sha256: [u8; 32],
}
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum CasOutcome {
    Committed(VaultCommitAck),
    Conflict,
}
pub struct InitialRoomCasRequest {
    pub scope: RoomRecordScope,
    pub expected_device_host_generation: u64,
    pub device_host_generation: u64,
    pub expected_device_native_generation: u64,
    pub device_native_generation: u64,
    pub sealed_device: Vec<u8>,
    pub device_http_record: Vec<u8>,
    pub room: RoomCasRequest,
    pub welcome: Option<WelcomeBinding>,
}
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct WelcomeBinding {
    pub epoch: u64,
    pub sequence: u64,
    pub envelope_id: String,
    pub digest: [u8; 32],
}
pub struct RoomCasRequest {
    pub scope: RoomRecordScope,
    pub expected_room_generation: u64,
    pub room_generation: u64,
    pub expected_marks_generation: u64,
    pub marks_generation: u64,
    pub epoch: u64,
    pub cursor: u64,
    pub checkpoint: Vec<u8>,
    pub marks: Vec<u8>,
    pub pending_sends: Vec<RoomPendingSend>,
    /// A durable pin verified before CAS; it remains an obligation after restart.
    pub history_pin: Option<HistoryPin>,
}
impl RoomCasRequest {
    pub fn acknowledgement(&self) -> VaultCommitAck {
        VaultCommitAck {
            room_generation: self.room_generation,
            marks_generation: self.marks_generation,
            checkpoint_sha256: crate::sha256(&self.checkpoint),
            marks_sha256: crate::sha256(&self.marks),
            pending_sends: self
                .pending_sends
                .iter()
                .map(|p| (p.id.clone(), crate::sha256(&p.ciphertext)))
                .collect(),
            device: None,
        }
    }
}
impl InitialRoomCasRequest {
    pub fn acknowledgement(&self) -> VaultCommitAck {
        let mut ack = self.room.acknowledgement();
        ack.device = Some(DeviceCommitAck {
            host_generation: self.device_host_generation,
            native_generation: self.device_native_generation,
            checkpoint_sha256: crate::sha256(&self.sealed_device),
            http_record_sha256: crate::sha256(&self.device_http_record),
        });
        ack
    }
}

/// The host bounds callback-returned buffers before copying them. The driver repeats caps.
/// Callbacks must not re-enter a room handle; networking runs outside its serialized executor.
pub trait ConfidentialHostVault {
    fn check_current(&self) -> std::result::Result<bool, HostVaultError>;
    fn compare_and_swap_initial_room(
        &self,
        req: &InitialRoomCasRequest,
    ) -> std::result::Result<CasOutcome, HostVaultError>;
    fn compare_and_swap_room(
        &self,
        req: &RoomCasRequest,
    ) -> std::result::Result<CasOutcome, HostVaultError>;
    /// A live authorised roster, not the roster saved beside a pending send.
    fn current_roster(&self) -> std::result::Result<Vec<RoomRosterTarget>, HostVaultError> {
        Err(HostVaultError::CallbackFailed)
    }
    /// The durable Core answer for exactly this operation ID and signed body.
    fn staged_commit_outcome(
        &self,
        _id: &str,
        _body: &[u8],
    ) -> std::result::Result<StagedCommitOutcome, HostVaultError> {
        Ok(StagedCommitOutcome::Unknown)
    }
    /// A page obtained from Core outside the room executor; the driver consumes it in order.
    fn current_feed_page(&self, _after: u64) -> std::result::Result<RoomFeedPage, HostVaultError> {
        Err(HostVaultError::CallbackFailed)
    }
    /// Persist encrypted history AND a receipt/scope/checkpoint-bound obligation before CAS.
    fn pin_history(&self, _pin: &HistoryPin) -> std::result::Result<bool, HostVaultError> {
        Err(HostVaultError::StorageUnavailable)
    }
    /// Verify the pin and resulting checkpoint again after CAS, including visible page delivery.
    fn verify_history_pin(
        &self,
        _pin: &HistoryPin,
        _ack: &VaultCommitAck,
    ) -> std::result::Result<bool, HostVaultError> {
        Err(HostVaultError::StorageUnavailable)
    }
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RoomEnvelopeKind {
    Application,
    Commit,
    Welcome,
}
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RoomFeedEnvelope {
    pub id: String,
    pub kind: RoomEnvelopeKind,
    pub epoch: u64,
    pub sequence: u64,
    pub sender_device_id: String,
    pub ciphertext: Vec<u8>,
}
#[derive(Clone, Debug)]
pub struct RoomFeedPage {
    pub page_id: String,
    pub after: u64,
    pub head: u64,
    pub at_head: bool,
    pub envelopes: Vec<RoomFeedEnvelope>,
}
#[derive(Clone, PartialEq, Eq)]
pub struct HistoryPin {
    pub scope: RoomRecordScope,
    pub expected_generation: u64,
    pub generation: u64,
    pub checkpoint_sha256: [u8; 32],
    pub cursor: u64,
    pub receipts: Vec<HistoryReceiptBinding>,
    pub sealed_history: Vec<u8>,
}
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct HistoryReceiptBinding {
    pub sequence: u64,
    pub receipt_id: String,
    pub digest: [u8; 32],
}

/// Device snapshot is sealed and bounded; no identity key is returned by this driver.
pub struct RoomDeviceSnapshot<'a> {
    pub public_key: [u8; 32],
    pub native_generation: u64,
    pub host_generation: u64,
    pub sealed_device: &'a [u8],
    pub http_record: &'a [u8],
    pub marks_generation: u64,
}
impl fmt::Debug for RoomDeviceSnapshot<'_> {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("RoomDeviceSnapshot([redacted])")
    }
}
#[derive(Clone, Debug)]
pub struct RoomPeerPackage {
    pub device_id: String,
    pub public_key: [u8; 32],
    pub key_package: Vec<u8>,
}
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PendingRoomCommit {
    pub id: String,
    pub previous_epoch: u64,
    pub epoch: u64,
    pub commit: Vec<u8>,
    pub welcome: Option<Vec<u8>>,
    pub commit_request_body: Vec<u8>,
}
#[derive(Debug)]
pub struct SealedApplicationMessage {
    pub epoch: u64,
    pub ciphertext: Vec<u8>,
    pub send_request_body: Vec<u8>,
}
pub struct OpenedApplicationMessage {
    pub sequence: u64,
    pub sender_device_id: String,
    pub plaintext: Zeroizing<Vec<u8>>,
}
impl fmt::Debug for OpenedApplicationMessage {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("OpenedApplicationMessage([redacted])")
    }
}

pub struct ConfidentialRoomCore<H: ConfidentialHostVault> {
    host: H,
    scope: RoomRecordScope,
    binding: RoomBinding,
    own_key: [u8; 32],
    live: Option<LiveRoom>,
    marks: RoomMarks,
    marks_generation: u64,
    history: Vec<RoomHistoryItem>,
    feed: Option<RoomFeedPage>,
    durable_ack: Option<VaultCommitAck>,
    sent: BTreeMap<[u8; 32], Zeroizing<Vec<u8>>>,
    closed: bool,
    quarantined: bool,
}
impl<H: ConfidentialHostVault> fmt::Debug for ConfidentialRoomCore<H> {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ConfidentialRoomCore([redacted])")
    }
}
macro_rules! redacted_debug {
    ($($name:ty),+ $(,)?) => { $(impl fmt::Debug for $name {
        fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
            f.write_str(concat!(stringify!($name), "([redacted])"))
        }
    })+ };
}
redacted_debug!(
    VaultCommitAck,
    DeviceCommitAck,
    InitialRoomCasRequest,
    RoomCasRequest,
    HistoryPin,
    state::ZeroizingKey,
    state::ZeroizingSalt,
    state::ZeroizingVec,
    state::DerivedRoomKeys,
    state::InboundPickleSnapshot,
    state::DeliveryReceipt,
    state::PendingOutboundCommit,
    state::LiveRoom
);

fn next(value: u64) -> Result<u64> {
    value
        .checked_add(1)
        .filter(|v| *v <= MAX_SAFE_INTEGER)
        .ok_or(ConfidentialRoomError::Capacity)
}
fn roster_map(roster: &[RoomRosterTarget]) -> Result<Roster> {
    validate_ingress_length(roster.len(), ROOM_ROSTER_MAX_MEMBERS)?;
    if roster.is_empty() {
        return Err(ConfidentialRoomError::UnauthorisedDevice);
    }
    let mut keys = HashSet::new();
    let mut out = BTreeMap::new();
    for t in roster {
        let id = RelayId::parse(&t.device_id)?;
        if !keys.insert(t.public_key) || out.insert(id, t.public_key).is_some() {
            return Err(ConfidentialRoomError::InvalidInput);
        }
    }
    Ok(out)
}
fn fresh_live(
    session: OpenMlsSession,
    seed: &[u8; 32],
    anchor: InitialAnchor,
    roster: Roster,
    sequence: u64,
) -> LiveRoom {
    LiveRoom {
        session,
        wrapping_seed: ZeroizingKey(*seed),
        anchor,
        generation: 1,
        last_sequence: sequence,
        leaf_directory: roster.clone(),
        roster,
        seen_mls_digests: Vec::new(),
        next_megolm_sender_epoch: 1,
        min_megolm_epoch_by_sender: BTreeMap::new(),
        known_megolm_session_ids: BTreeSet::new(),
        outbound_megolm: None,
        inbound_megolm: BTreeMap::new(),
        pending_commit: None,
        unacknowledged_receipts: Vec::new(),
    }
}

type DeviceStage = PreparedInitialRoomWrite;

impl<H: ConfidentialHostVault> ConfidentialRoomCore<H> {
    pub fn new(host: H, scope: RoomRecordScope) -> Result<Self> {
        scope.validate()?;
        let room = NativeRoomScope::new(
            crate::OrganisationId::parse(&scope.org_id)
                .map_err(|_| ConfidentialRoomError::InvalidInput)?,
            state::parse_uuid_v7_or_canonical(&scope.room_id)?,
        );
        let binding = RoomBinding {
            owner: RelayId::parse(&scope.owner_id)?,
            room,
            membership: RelayId::parse(&scope.membership_id)?,
            device_id: RelayId::parse(&scope.device_id)?,
        };
        let own_key = crate::decode_hex(&scope.device_public_key)
            .map_err(|_| ConfidentialRoomError::InvalidInput)?
            .try_into()
            .map_err(|_| ConfidentialRoomError::InvalidInput)?;
        Ok(Self {
            host,
            scope,
            binding,
            own_key,
            live: None,
            marks: RoomMarks {
                room: 0,
                confirmed: 0,
                stop: None,
                parked: None,
            },
            marks_generation: 0,
            history: Vec::new(),
            feed: None,
            durable_ack: None,
            sent: BTreeMap::new(),
            closed: false,
            quarantined: false,
        })
    }
    fn host_result<T>(&mut self, value: std::result::Result<T, HostVaultError>) -> Result<T> {
        value.map_err(|e| match e {
            HostVaultError::CipherUnavailable => ConfidentialRoomError::HostCipherUnavailable,
            HostVaultError::StorageConflict => ConfidentialRoomError::HostStorageConflict,
            HostVaultError::StorageUnavailable => ConfidentialRoomError::HostStorageUnavailable,
            HostVaultError::CallbackFailed => ConfidentialRoomError::HostCallbackFailed,
            HostVaultError::Cancelled => ConfidentialRoomError::Cancelled,
            HostVaultError::CommittedDuringAbort => {
                self.live = None;
                self.quarantined = true;
                ConfidentialRoomError::Quarantined
            }
        })
    }
    fn after_commit<T>(&mut self, result: Result<T>) -> Result<T> {
        if matches!(result, Err(ConfidentialRoomError::Cancelled)) {
            // Once durability is acknowledged, cancellation cannot claim a clean abort.
            self.live = None;
            self.quarantined = true;
            return Err(ConfidentialRoomError::Quarantined);
        }
        result
    }
    fn current(&mut self) -> Result<()> {
        if self.closed {
            return Err(ConfidentialRoomError::Closed);
        }
        if self.quarantined {
            return Err(ConfidentialRoomError::Quarantined);
        }
        let result = self.host.check_current();
        if !self.host_result(result)? {
            return Err(ConfidentialRoomError::Context);
        }
        Ok(())
    }
    fn usable(&mut self) -> Result<()> {
        self.current()?;
        if let Some(stop) = self.marks.stop {
            return Err(stop_error(stop));
        }
        if self.live.is_none() {
            return Err(ConfidentialRoomError::RestoreRequired);
        }
        Ok(())
    }
    fn fresh_roster(&mut self) -> Result<Roster> {
        self.current()?;
        let result = self.host.current_roster();
        let rows = self.host_result(result)?;
        let roster = roster_map(&rows)?;
        verify_own_roster_entry(&roster, &self.binding.device_id, &self.own_key)?;
        Ok(roster)
    }
    fn validate_device(
        &self,
        snapshot: &RoomDeviceSnapshot<'_>,
        seed: &[u8; 32],
    ) -> Result<(OpenMlsDevice, DeviceHttpRecord)> {
        integer(snapshot.native_generation, true)?;
        integer(snapshot.host_generation, true)?;
        integer(snapshot.marks_generation, false)?;
        validate_ingress_length(
            snapshot.sealed_device.len(),
            crate::MAX_SEALED_MLS_DEVICE_BYTES,
        )?;
        validate_ingress_length(snapshot.http_record.len(), MAX_DEVICE_HTTP_RECORD_BYTES)?;
        if snapshot.public_key != self.own_key
            || snapshot.host_generation < snapshot.native_generation
        {
            return Err(ConfidentialRoomError::InvalidInput);
        }
        let record = DeviceHttpRecord::decode(snapshot.http_record)
            .map_err(|_| ConfidentialRoomError::InvalidInput)?;
        let scope = [
            self.scope.owner_id.clone(),
            self.scope.org_id.clone(),
            self.scope.membership_id.clone(),
            self.scope.device_public_key.clone(),
        ];
        record
            .validate_binding(
                &scope,
                snapshot.native_generation,
                snapshot.host_generation,
                &hex(&crate::sha256(snapshot.sealed_device)),
            )
            .map_err(|_| ConfidentialRoomError::InvalidInput)?;
        if record.pending.is_some()
            || record.admission.as_ref().map(|a| a.device_id.as_str())
                != Some(self.scope.device_id.as_str())
        {
            return Err(ConfidentialRoomError::UnauthorisedDevice);
        }
        let sealed = SealedMlsDeviceState::from_bytes(snapshot.sealed_device)?;
        let device = OpenMlsDevice::restore_device(
            MlsDeviceScope::new(
                self.binding.room.organisation().clone(),
                self.binding.membership.clone(),
            ),
            self.own_key,
            Some(self.binding.device_id.clone()),
            snapshot.native_generation,
            &sealed,
            seed,
        )?;
        Ok((device, record))
    }
    fn install_initial(
        &mut self,
        snapshot: &RoomDeviceSnapshot<'_>,
        mut record: DeviceHttpRecord,
        staged: DeviceStage,
        live: LiveRoom,
    ) -> Result<()> {
        let sealed = encode_kri1(&live.anchor, &staged.initial)?;
        let epoch = live.session.epoch();
        let checkpoint = wrap_krh1(epoch, &sealed)?;
        let marks = RoomMarks {
            room: 1,
            confirmed: 0,
            stop: None,
            parked: None,
        };
        let history_key = derive_room_history_key(&live.wrapping_seed.0, &self.scope)?;
        let sealed_marks = seal_krm1(&marks, &self.scope, &history_key)?;
        record.native_generation = staged.generation;
        record.sealed_sha256 = hex(&crate::sha256(&staged.device));
        let welcome = match &live.anchor {
            InitialAnchor::Creator => None,
            InitialAnchor::Welcome {
                epoch,
                sequence,
                envelope,
                digest,
            } => Some(WelcomeBinding {
                epoch: *epoch,
                sequence: *sequence,
                envelope_id: envelope.as_str().to_owned(),
                digest: *digest,
            }),
        };
        let req = InitialRoomCasRequest {
            scope: self.scope.clone(),
            expected_device_host_generation: snapshot.host_generation,
            device_host_generation: next(snapshot.host_generation)?,
            expected_device_native_generation: staged.expected,
            device_native_generation: staged.generation,
            sealed_device: staged.device,
            device_http_record: record
                .encode()
                .map_err(|_| ConfidentialRoomError::InvalidInput)?,
            room: RoomCasRequest {
                scope: self.scope.clone(),
                expected_room_generation: 0,
                room_generation: 1,
                expected_marks_generation: snapshot.marks_generation,
                marks_generation: next(snapshot.marks_generation)?,
                epoch,
                cursor: live.last_sequence,
                checkpoint,
                marks: sealed_marks,
                pending_sends: Vec::new(),
                history_pin: None,
            },
            welcome,
        };
        self.current()?;
        let outcome = self.host.compare_and_swap_initial_room(&req);
        let ack = self.host_result(outcome)?;
        self.verify_ack(ack, &req.acknowledgement())?;
        self.durable_ack = Some(req.acknowledgement());
        self.live = Some(live);
        self.marks = marks;
        self.marks_generation = req.room.marks_generation;
        // CAS durability does not grant authority to release output.
        let released = self.current();
        self.after_commit(released)
    }
    fn verify_ack(&mut self, outcome: CasOutcome, expected: &VaultCommitAck) -> Result<()> {
        match outcome {
            CasOutcome::Conflict => Err(ConfidentialRoomError::HostStorageConflict),
            CasOutcome::Committed(ack) if &ack == expected => Ok(()),
            CasOutcome::Committed(_) => {
                self.live = None;
                self.quarantined = true;
                Err(ConfidentialRoomError::Quarantined)
            }
        }
    }
    /// A creator anchor is generation one. Initial peers are a subsequent staged epoch,
    /// persisted with its marks/outbox before any Welcome or signed request is released.
    pub fn create_room(
        &mut self,
        snapshot: &RoomDeviceSnapshot<'_>,
        seed: &[u8; 32],
        peers: &[RoomPeerPackage],
    ) -> Result<Option<PendingRoomCommit>> {
        self.current()?;
        if self.live.is_some() || self.marks.stop.is_some() {
            return Err(ConfidentialRoomError::Conflict);
        }
        validate_peers(peers, &self.scope.device_id, &self.own_key)?;
        let roster = self.fresh_roster()?;
        for p in peers {
            if roster.get(&RelayId::parse(&p.device_id)?) != Some(&p.public_key) {
                return Err(ConfidentialRoomError::UnauthorisedDevice);
            }
        }
        let (device, record) = self.validate_device(snapshot, seed)?;
        let keys = derive_room_keys(&self.binding.room, seed)?;
        let (session, staged) = device.prepare_create_room(
            self.binding.room.clone(),
            MlsDeviceWrappingKeys {
                device: seed,
                room: &keys.kms1_key.0,
            },
        )?;
        let own = BTreeMap::from([(self.binding.device_id.clone(), self.own_key)]);
        self.install_initial(
            snapshot,
            record,
            staged,
            fresh_live(session, seed, InitialAnchor::Creator, own, 0),
        )?;
        if peers.is_empty() {
            Ok(None)
        } else {
            let result = self.stage_change(Change::Add(peers), false).map(Some);
            self.after_commit(result)
        }
    }
    pub fn join_room(
        &mut self,
        snapshot: &RoomDeviceSnapshot<'_>,
        seed: &[u8; 32],
        welcome: &RoomFeedEnvelope,
    ) -> Result<()> {
        self.current()?;
        if self.live.is_some() || self.marks.stop.is_some() {
            return Err(ConfidentialRoomError::Conflict);
        }
        validate_envelope(welcome)?;
        if welcome.kind != RoomEnvelopeKind::Welcome || welcome.epoch == 0 {
            return Err(ConfidentialRoomError::InvalidInput);
        }
        let roster = self.fresh_roster()?;
        let (device, record) = self.validate_device(snapshot, seed)?;
        let package = device.matching_welcome_package(&welcome.ciphertext)?;
        let keys = derive_room_keys(&self.binding.room, seed)?;
        let (session, staged) = device.prepare_join_room(
            PendingMlsWelcome {
                package,
                scope: self.binding.room.clone(),
                expected_epoch: welcome.epoch,
                welcome: &welcome.ciphertext,
                authorised: roster.values().copied().collect(),
            },
            MlsDeviceWrappingKeys {
                device: seed,
                room: &keys.kms1_key.0,
            },
        )?;
        if session
            .group_member_keys()?
            .into_iter()
            .collect::<HashSet<_>>()
            != roster.values().copied().collect()
        {
            return Err(ConfidentialRoomError::UnauthorisedDevice);
        }
        let anchor = InitialAnchor::Welcome {
            epoch: welcome.epoch,
            sequence: welcome.sequence,
            envelope: RelayId::parse(&welcome.id)?,
            digest: crate::sha256(&welcome.ciphertext),
        };
        self.install_initial(
            snapshot,
            record,
            staged,
            fresh_live(session, seed, anchor, roster, welcome.sequence),
        )
    }
    /// Restore is the sole recovery from quarantine; a closed handle remains closed.
    #[allow(clippy::too_many_arguments)]
    pub fn restore_room(
        &mut self,
        checkpoint: &[u8],
        sealed_marks: &[u8],
        expected_epoch: u64,
        expected_generation: u64,
        marks_generation: u64,
        seed: &[u8; 32],
        sealed_history: Option<&[u8]>,
        pending_sends: &[RoomPendingSend],
    ) -> Result<()> {
        if self.closed {
            return Err(ConfidentialRoomError::Closed);
        }
        integer(expected_epoch, false)?;
        integer(expected_generation, true)?;
        integer(marks_generation, true)?;
        validate_ingress_length(checkpoint.len(), MAX_KRH1_KDR1_BYTES)?;
        validate_ingress_length(sealed_marks.len(), MAX_KRM1_TOTAL_BYTES)?;
        validate_pending_sends(pending_sends)?;
        if let Some(history) = sealed_history {
            validate_ingress_length(history.len(), MAX_KRY1_TOTAL_BYTES)?;
        }
        // Quarantine is lifted only after EVERY record and live authority check succeeds.
        let authority = self.host.check_current();
        if !self.host_result(authority)? {
            return Err(ConfidentialRoomError::Context);
        }
        let key = derive_room_history_key(seed, &self.scope)?;
        let marks = open_krm1(sealed_marks, &self.scope, expected_generation, &key)?;
        let history = sealed_history
            .map(|h| open_kry1(h, &self.scope, &key))
            .transpose()?
            .unwrap_or_default();
        if let Some(stop) = marks.stop {
            if decode_krs1(checkpoint)? != stop
                || !pending_sends.is_empty()
                || marks.parked.is_some()
            {
                return Err(ConfidentialRoomError::InvalidInput);
            }
            self.live = None;
            self.marks = marks;
            self.marks_generation = marks_generation;
            self.history = history;
            self.sent.clear();
            self.feed = None;
            self.durable_ack = None;
            self.quarantined = false;
            return Err(stop_error(stop));
        }
        let (epoch, sealed) = unwrap_krh1(checkpoint)?;
        if epoch != expected_epoch {
            return Err(ConfidentialRoomError::EpochMismatch);
        }
        let result = self.host.current_roster();
        let roster = roster_map(&self.host_result(result)?)?;
        verify_own_roster_entry(&roster, &self.binding.device_id, &self.own_key)?;
        let live = self.decode_live(sealed, epoch, expected_generation, seed, roster)?;
        reject_native_incompatible_state(&live)?;
        match (&live.pending_commit, &marks.parked) {
            (Some(p), Some(parked)) if p.confirmed_sequence.is_none() => {
                if p.id.as_str() != parked.id || p.request_body != parked.commit_request_body {
                    return Err(ConfidentialRoomError::Storage);
                }
            }
            (Some(p), _) if p.confirmed_sequence.is_none() => {
                return Err(ConfidentialRoomError::Storage)
            }
            (_, Some(_)) => return Err(ConfidentialRoomError::Storage),
            _ => {}
        }
        let active = live
            .active_pending_send()
            .map(|(id, body)| RoomPendingSend {
                id: id.as_str().to_owned(),
                ciphertext: body.to_vec(),
            });
        if pending_sends != active.as_slice() {
            return Err(ConfidentialRoomError::Storage);
        }
        let authority = self.host.check_current();
        if !self.host_result(authority)? {
            return Err(ConfidentialRoomError::Context);
        }
        self.durable_ack = Some(VaultCommitAck {
            room_generation: expected_generation,
            marks_generation,
            checkpoint_sha256: crate::sha256(checkpoint),
            marks_sha256: crate::sha256(sealed_marks),
            pending_sends: pending_sends
                .iter()
                .map(|p| (p.id.clone(), crate::sha256(&p.ciphertext)))
                .collect(),
            device: None,
        });
        self.live = Some(live);
        self.marks = marks;
        self.marks_generation = marks_generation;
        self.history = history;
        self.sent.clear();
        self.feed = None;
        self.quarantined = false;
        Ok(())
    }
    fn decode_live(
        &self,
        sealed: &[u8],
        epoch: u64,
        generation: u64,
        seed: &[u8; 32],
        roster: Roster,
    ) -> Result<LiveRoom> {
        if generation == 1 {
            let (anchor, kms1) = decode_kri1(sealed)?;
            let sequence = match &anchor {
                InitialAnchor::Creator if epoch == 0 => 0,
                InitialAnchor::Welcome {
                    epoch: e, sequence, ..
                } if *e == epoch => *sequence,
                _ => return Err(ConfidentialRoomError::EpochMismatch),
            };
            let keys = derive_room_keys(&self.binding.room, seed)?;
            let session = OpenMlsSession::restore_checkpoint(
                self.binding.room.clone(),
                self.own_key,
                epoch,
                1,
                roster.values().copied().collect(),
                &kms1,
                &keys.kms1_key.0,
            )?;
            Ok(fresh_live(session, seed, anchor, roster, sequence))
        } else {
            preauthenticate_kdr1(
                &self.binding,
                &self.own_key,
                epoch,
                generation,
                sealed,
                seed,
                &roster,
            )?;
            let sealed = SealedDurableMlsRoom::from_bytes(sealed)?;
            Ok(LiveRoom::restore_kdr1(
                &self.binding,
                self.own_key,
                epoch,
                generation,
                &sealed,
                ZeroizingKey(*seed),
                roster,
            )?)
        }
    }
    fn candidate(&mut self) -> Result<LiveRoom> {
        self.usable()?;
        let live = self
            .live
            .as_ref()
            .ok_or(ConfidentialRoomError::RestoreRequired)?;
        let sealed = if live.generation == 1 {
            let keys = derive_room_keys(&self.binding.room, &live.wrapping_seed.0)?;
            let kms1 = live
                .session
                .seal_eviction_pending_checkpoint(1, &keys.kms1_key.0)?;
            encode_kri1(&live.anchor, kms1.as_bytes())?
        } else {
            live.seal_kdr1(&self.binding, live.generation)?
                .as_bytes()
                .to_vec()
        };
        self.decode_live(
            &sealed,
            live.session.epoch(),
            live.generation,
            &live.wrapping_seed.0,
            live.roster.clone(),
        )
    }
    fn revalidate(&mut self, live: &mut LiveRoom, publish: bool) -> Result<()> {
        let fresh = self.fresh_roster()?;
        let retained =
            live.check_roster_and_retain(&self.binding.device_id, &self.own_key, &fresh)?;
        live.apply_retained_revocations(retained);
        if publish {
            let leaves = live.session.group_member_keys()?;
            if leaves
                .iter()
                .any(|pk| !live.roster.values().any(|key| key == pk))
            {
                return Err(ConfidentialRoomError::UnauthorisedDevice);
            }
        }
        Ok(())
    }
    fn persist(
        &mut self,
        mut live: LiveRoom,
        mut marks: RoomMarks,
        history: Option<Vec<RoomHistoryItem>>,
        publish: bool,
    ) -> Result<VaultCommitAck> {
        let previous = self
            .live
            .as_ref()
            .ok_or(ConfidentialRoomError::RestoreRequired)?
            .generation;
        let generation = next(previous)?;
        self.revalidate(&mut live, publish)?;
        live.generation = generation;
        marks.room = generation;
        let checkpoint = wrap_krh1(
            live.session.epoch(),
            live.seal_kdr1(&self.binding, generation)?.as_bytes(),
        )?;
        let key = derive_room_history_key(&live.wrapping_seed.0, &self.scope)?;
        let sealed_marks = seal_krm1(&marks, &self.scope, &key)?;
        let pending_sends = live
            .active_pending_send()
            .map(|(id, body)| RoomPendingSend {
                id: id.as_str().to_owned(),
                ciphertext: body.to_vec(),
            })
            .into_iter()
            .collect::<Vec<_>>();
        validate_pending_sends(&pending_sends)?;
        let history_pin = if let Some(items) = &history {
            Some(HistoryPin {
                scope: self.scope.clone(),
                expected_generation: previous,
                generation,
                checkpoint_sha256: crate::sha256(&checkpoint),
                cursor: live.last_sequence,
                receipts: live
                    .unacknowledged_receipts
                    .iter()
                    .map(|r| HistoryReceiptBinding {
                        sequence: r.sequence,
                        receipt_id: receipt_id(r),
                        digest: r.digest,
                    })
                    .collect(),
                sealed_history: seal_kry1(items, &self.scope, &key)?,
            })
        } else {
            None
        };
        if let Some(pin) = &history_pin {
            let result = self.host.pin_history(pin);
            if !self.host_result(result)? {
                return Err(ConfidentialRoomError::HostStorageUnavailable);
            }
        }
        let req = RoomCasRequest {
            scope: self.scope.clone(),
            expected_room_generation: previous,
            room_generation: generation,
            expected_marks_generation: self.marks_generation,
            marks_generation: next(self.marks_generation)?,
            epoch: live.session.epoch(),
            cursor: live.last_sequence,
            checkpoint,
            marks: sealed_marks,
            pending_sends,
            history_pin,
        };
        self.current()?;
        let outcome = self.host.compare_and_swap_room(&req);
        let outcome = self.host_result(outcome)?;
        let expected = req.acknowledgement();
        self.verify_ack(outcome, &expected)?;
        // Retire committed own echoes before any post-CAS callback can fail.
        self.sent
            .retain(|digest, _| !live.seen_mls_digests.contains(digest));
        self.durable_ack = Some(expected.clone());
        self.live = Some(live);
        self.marks = marks;
        self.marks_generation = req.marks_generation;
        if let Some(items) = history {
            self.history = items;
        }
        let released = (|| {
            self.current()?;
            if let Some(pin) = &req.history_pin {
                let result = self.host.verify_history_pin(pin, &expected);
                if !self.host_result(result)? {
                    return Err(ConfidentialRoomError::HostStorageUnavailable);
                }
            }
            self.release_gate(publish)
        })();
        self.after_commit(released)?;
        Ok(expected)
    }
    fn release_gate(&mut self, publish: bool) -> Result<()> {
        self.current()?;
        let fresh = self.fresh_roster()?;
        let live = self
            .live
            .as_mut()
            .ok_or(ConfidentialRoomError::RestoreRequired)?;
        let retained =
            live.check_roster_and_retain(&self.binding.device_id, &self.own_key, &fresh)?;
        live.apply_retained_revocations(retained);
        if publish
            && live
                .session
                .group_member_keys()?
                .iter()
                .any(|pk| !live.roster.values().any(|key| key == pk))
        {
            return Err(ConfidentialRoomError::UnauthorisedDevice);
        }
        self.current()
    }
    fn feed_page(&mut self, after: u64) -> Result<RoomFeedPage> {
        integer(after, false)?;
        let result = self.host.current_feed_page(after);
        let page = self.host_result(result)?;
        validate_page(&page, after)?;
        self.current()?;
        Ok(page)
    }
    fn require_drained(&mut self, live: &LiveRoom) -> Result<()> {
        let page = self.feed_page(live.last_sequence)?;
        if !page.at_head
            || !page.envelopes.is_empty()
            || page.head > live.last_sequence
            || live.last_sequence < self.marks.confirmed
        {
            return Err(ConfidentialRoomError::Conflict);
        }
        self.feed = Some(page);
        Ok(())
    }
    pub fn pending_commit(&mut self) -> Result<Option<PendingRoomCommit>> {
        self.usable()?;
        self.release_gate(true)?;
        let pending = self
            .live
            .as_ref()
            .and_then(|l| l.pending_commit.as_ref())
            .filter(|p| p.confirmed_sequence.is_none())
            .map(pending_view);
        self.current()?;
        Ok(pending)
    }
    pub fn stage_add_members(&mut self, peers: &[RoomPeerPackage]) -> Result<PendingRoomCommit> {
        validate_peers(peers, &self.scope.device_id, &self.own_key)?;
        if peers.is_empty() {
            return Err(ConfidentialRoomError::InvalidInput);
        }
        self.stage_change(Change::Add(peers), true)
    }
    pub fn stage_remove_members(&mut self, device_ids: &[String]) -> Result<PendingRoomCommit> {
        validate_ingress_length(device_ids.len(), ROOM_ROSTER_MAX_MEMBERS)?;
        if device_ids.is_empty() {
            return Err(ConfidentialRoomError::InvalidInput);
        }
        let mut ids = HashSet::new();
        for id in device_ids {
            uuid(id)?;
            if id == &self.scope.device_id || !ids.insert(id) {
                return Err(ConfidentialRoomError::InvalidInput);
            }
        }
        self.stage_change(Change::Remove(device_ids), true)
    }
    pub fn stage_rotate_epoch(&mut self) -> Result<PendingRoomCommit> {
        self.stage_change(Change::Rotate, true)
    }
    fn stage_change(&mut self, change: Change<'_>, drain: bool) -> Result<PendingRoomCommit> {
        let mut live = self.candidate()?;
        if live.has_unconfirmed_pending_commit() {
            return Err(ConfidentialRoomError::Conflict);
        }
        if drain {
            self.require_drained(&live)?;
        }
        let roster = self.fresh_roster()?;
        check_bindings(&roster, live.known_bindings())?;
        let keys: HashSet<_> = roster.values().copied().collect();
        let before: HashSet<_> = live.session.group_member_keys()?.into_iter().collect();
        let generation = next(live.generation)?;
        // Web creation with peers keeps its generation-one creator anchor as rollback.
        let rollback_generation = if drain { generation } else { live.generation };
        let (rollback_kms1, rb_out, rb_in) =
            live.capture_commit_rollback(&self.binding, rollback_generation)?;
        live.session.replace_authorised_roster(keys.clone())?;
        let epoch = live.session.epoch();
        let bundle = match change {
            Change::Add(peers) => {
                let mut added = HashSet::new();
                for peer in peers {
                    if roster.get(&RelayId::parse(&peer.device_id)?) != Some(&peer.public_key) {
                        return Err(ConfidentialRoomError::UnauthorisedDevice);
                    }
                    added.insert(peer.public_key);
                }
                if keys
                    .iter()
                    .any(|k| !before.contains(k) && !added.contains(k))
                {
                    return Err(ConfidentialRoomError::InvalidInput);
                }
                let additions = peers
                    .iter()
                    .map(|p| (p.key_package.as_slice(), p.public_key))
                    .collect::<Vec<_>>();
                live.session.add_members(&additions)?
            }
            Change::Remove(ids) => {
                if keys.iter().any(|k| !before.contains(k)) {
                    return Err(ConfidentialRoomError::InvalidInput);
                }
                let mut removed_keys = Vec::new();
                let mut unmapped = 0;
                for id in ids {
                    let id = RelayId::parse(id)?;
                    if roster.contains_key(&id) {
                        return Err(ConfidentialRoomError::InvalidInput);
                    }
                    if let Some(pk) = live.leaf_directory.get(&id) {
                        if !before.contains(pk) {
                            return Err(ConfidentialRoomError::InvalidInput);
                        }
                        removed_keys.push(*pk);
                    } else {
                        unmapped += 1;
                    }
                }
                if unmapped > 0 {
                    let directory_keys: HashSet<_> =
                        live.leaf_directory.values().copied().collect();
                    let mut orphan_keys = before
                        .iter()
                        .copied()
                        .filter(|k| !keys.contains(k) && !directory_keys.contains(k))
                        .collect::<Vec<_>>();
                    orphan_keys.sort_unstable();
                    if orphan_keys.len() != unmapped {
                        return Err(ConfidentialRoomError::InvalidInput);
                    }
                    removed_keys.extend(orphan_keys);
                }
                live.session.remove_members(&removed_keys)?
            }
            Change::Rotate => {
                if before != keys {
                    return Err(ConfidentialRoomError::UnauthorisedDevice);
                }
                live.session.rotate()?
            }
        };
        validate_ingress_length(bundle.commit.len(), ROOM_WIRE_MAX_BYTES)?;
        if let Some(w) = &bundle.welcome {
            validate_ingress_length(w.len(), ROOM_WIRE_MAX_BYTES)?;
        }
        if live
            .session
            .group_member_keys()?
            .into_iter()
            .collect::<HashSet<_>>()
            != keys
        {
            return Err(ConfidentialRoomError::UnauthorisedDevice);
        }
        let devices = roster.keys().cloned().collect::<Vec<_>>();
        let signed = sign_room_relay_request(
            &live.session,
            &self.binding.membership,
            &self.binding.device_id,
            RoomRelayStatement::CommitEpoch {
                epoch,
                devices: &devices,
                ciphertext: &bundle.commit,
                welcome: bundle.welcome.as_deref(),
            },
        )?;
        validate_ingress_length(signed.body().len(), ROOM_COMMIT_BODY_MAX_BYTES)?;
        // KDR1 v5's frozen outbox bound is also checked; never emit an unrestorable record.
        validate_ingress_length(signed.body().len(), state::MAX_OUTBOX_ITEM_BYTES)?;
        let id = deterministic_pending_id(signed.body())?;
        let superseded_parked = live.supersede_parked_commit();
        let rollback_roster = std::mem::replace(&mut live.roster, roster.clone());
        let rollback_leaf_directory = std::mem::replace(&mut live.leaf_directory, roster);
        let rollback_seen_digests = std::mem::take(&mut live.seen_mls_digests);
        let is_removal = matches!(change, Change::Remove(_));
        live.pending_commit = Some(PendingOutboundCommit {
            id: id.clone(),
            is_removal,
            confirmed_sequence: None,
            previous_epoch: epoch,
            epoch: bundle.epoch,
            commit_bytes: bundle.commit,
            welcome_bytes: bundle.welcome,
            request_body: signed.body().to_vec(),
            rollback_generation,
            rollback_kms1,
            rollback_roster,
            rollback_leaf_directory,
            rollback_seen_digests,
            rollback_next_megolm_epoch: live.next_megolm_sender_epoch,
            rollback_min_megolm_epochs: live.min_megolm_epoch_by_sender.clone(),
            rollback_known_megolm_sids: live.known_megolm_session_ids.clone(),
            rollback_outbound_megolm: rb_out,
            rollback_inbound_megolm: rb_in,
            superseded_parked,
        });
        if is_removal {
            live.purge_megolm_after_member_removal(&keys);
        } else {
            live.outbound_megolm = None;
        }
        let pending = live
            .pending_commit
            .as_ref()
            .ok_or(ConfidentialRoomError::RestoreRequired)?;
        let targets = match change {
            Change::Add(peers) => peers
                .iter()
                .map(|p| RoomRosterTarget {
                    device_id: p.device_id.clone(),
                    public_key: p.public_key,
                })
                .collect(),
            _ => Vec::new(),
        };
        let mut marks = self.marks.clone();
        marks.parked = Some(RoomParkedCommit {
            id: id.as_str().to_owned(),
            commit_request_body: pending.request_body.clone(),
            targets,
        });
        self.persist(live, marks, None, true)?;
        let result = self
            .pending_commit()
            .and_then(|pending| pending.ok_or(ConfidentialRoomError::RestoreRequired));
        self.after_commit(result)
    }
    fn resolution(&mut self, id: &str) -> Result<StagedCommitDecision> {
        uuid(id)?;
        self.usable()?;
        let pending = self
            .live
            .as_ref()
            .and_then(|l| l.pending_commit.as_ref())
            .ok_or(ConfidentialRoomError::InvalidInput)?;
        if pending.id.as_str() != id || pending.confirmed_sequence.is_some() {
            return Err(ConfidentialRoomError::Conflict);
        }
        let result = self.host.staged_commit_outcome(id, &pending.request_body);
        let epoch = pending.previous_epoch;
        let commit = pending.commit_bytes.clone();
        let outcome = self.host_result(result)?;
        Ok(decide_staged_commit_outcome(epoch, &commit, &outcome))
    }
    pub fn confirm_staged_commit(&mut self, id: &str) -> Result<()> {
        let StagedCommitDecision::Confirm { sequence } = self.resolution(id)? else {
            return Err(ConfidentialRoomError::Conflict);
        };
        let mut live = self.candidate()?;
        let pending = live
            .pending_commit
            .as_ref()
            .ok_or(ConfidentialRoomError::InvalidInput)?;
        if sequence <= live.last_sequence
            || pending
                .superseded_parked
                .as_ref()
                .and_then(|p| p.confirmed_sequence)
                .is_some_and(|s| sequence <= s)
        {
            return Err(ConfidentialRoomError::Replay);
        }
        live.confirm_pending_at(sequence);
        let mut marks = self.marks.clone();
        marks.confirmed = marks.confirmed.max(sequence);
        marks.parked = None;
        self.persist(live, marks, None, false)?;
        Ok(())
    }
    pub fn abort_staged_commit(&mut self, id: &str) -> Result<()> {
        if self.resolution(id)? != StagedCommitDecision::Abort {
            return Err(ConfidentialRoomError::Conflict);
        }
        let mut live = self.candidate()?;
        let roster = self.fresh_roster()?;
        check_bindings(&roster, live.known_bindings())?;
        let mut pending = live
            .pending_commit
            .take()
            .ok_or(ConfidentialRoomError::InvalidInput)?;
        let keys = derive_room_keys(&self.binding.room, &live.wrapping_seed.0)?;
        let kms1 = SealedMlsState::from_bytes(&pending.rollback_kms1)?;
        let retained = pending
            .rollback_roster
            .iter()
            .filter(|(id, pk)| roster.get(*id) == Some(*pk))
            .map(|(id, pk)| (id.clone(), *pk))
            .collect::<Roster>();
        live.session = OpenMlsSession::restore_checkpoint(
            self.binding.room.clone(),
            self.own_key,
            pending.previous_epoch,
            pending.rollback_generation,
            retained.values().copied().collect(),
            &kms1,
            &keys.kms1_key.0,
        )?;
        let _ = ZeroizingVec(std::mem::take(&mut pending.rollback_kms1));
        live.roster = retained;
        live.leaf_directory = pending.rollback_leaf_directory;
        live.seen_mls_digests = pending.rollback_seen_digests;
        live.next_megolm_sender_epoch = pending.rollback_next_megolm_epoch;
        live.min_megolm_epoch_by_sender = pending.rollback_min_megolm_epochs;
        live.known_megolm_session_ids = pending.rollback_known_megolm_sids;
        // Native v1 never admits Megolm state, including in rollback snapshots.
        live.outbound_megolm = None;
        live.inbound_megolm.clear();
        live.pending_commit = pending.superseded_parked.map(|p| *p);
        if let Some(cs) = live
            .pending_commit
            .as_ref()
            .and_then(|p| p.confirmed_sequence)
        {
            if cs <= live.last_sequence {
                live.finalize_confirmed_commit(cs);
            }
        }
        let mut marks = self.marks.clone();
        marks.parked = None;
        self.persist(live, marks, None, false)?;
        Ok(())
    }
    pub fn seal_application_message(&mut self, payload: &[u8]) -> Result<SealedApplicationMessage> {
        // Validation precedes provider cloning and ratchet mutation.
        let _ = parse_application_payload(payload)?;
        if self.sent.len() >= 16 {
            return Err(ConfidentialRoomError::Capacity);
        }
        let mut live = self.candidate()?;
        self.revalidate(&mut live, true)?;
        if live.has_unconfirmed_pending_commit() {
            return Err(ConfidentialRoomError::Conflict);
        }
        let mut framed =
            Zeroizing::new(Vec::with_capacity(MLS_APP_MSG_PREFIX.len() + payload.len()));
        framed.extend_from_slice(MLS_APP_MSG_PREFIX);
        framed.extend_from_slice(payload);
        let envelope = live.session.seal(&framed)?;
        validate_ingress_length(envelope.ciphertext.len(), ROOM_WIRE_MAX_BYTES)?;
        let signed = sign_room_relay_request(
            &live.session,
            &self.binding.membership,
            &self.binding.device_id,
            RoomRelayStatement::SendApplication {
                epoch: envelope.epoch,
                ciphertext: &envelope.ciphertext,
            },
        )?;
        validate_ingress_length(signed.body().len(), ROOM_SEND_BODY_MAX_BYTES)?;
        let result = SealedApplicationMessage {
            epoch: envelope.epoch,
            ciphertext: envelope.ciphertext,
            send_request_body: signed.body().to_vec(),
        };
        self.persist(live, self.marks.clone(), None, true)?;
        let released = self.current();
        self.after_commit(released)?;
        self.sent.insert(
            crate::sha256(&result.ciphertext),
            Zeroizing::new(payload.to_vec()),
        );
        Ok(result)
    }
    /// Reads only the next envelope from the host's live page. No caller-supplied predecessor,
    /// sequence or stale terminal-page flag can authorise a ratchet transition.
    pub fn open_application_message(&mut self) -> Result<OpenedApplicationMessage> {
        let mut live = self.candidate()?;
        self.revalidate(&mut live, false)?;
        live.refuse_read_while_superseded()?;
        let page = self.feed_page(live.last_sequence)?;
        let envelope = page
            .envelopes
            .first()
            .ok_or(ConfidentialRoomError::Conflict)?;
        if envelope.kind != RoomEnvelopeKind::Application {
            return Err(ConfidentialRoomError::Conflict);
        }
        let sender_key = *live
            .roster
            .get(&RelayId::parse(&envelope.sender_device_id)?)
            .ok_or(ConfidentialRoomError::UnauthorisedDevice)?;
        let own_digest = crate::sha256(&envelope.ciphertext);
        let own_send = sender_key == self.own_key;
        let plain = if own_send {
            if live
                .pending_commit
                .as_ref()
                .and_then(|p| p.confirmed_sequence)
                .is_some_and(|cs| envelope.sequence <= cs)
            {
                return Err(ConfidentialRoomError::Conflict);
            }
            if live.seen_mls_digests.contains(&own_digest) {
                return Err(ConfidentialRoomError::Replay);
            }
            if live.seen_mls_digests.len() >= MAX_SEEN_DIGESTS {
                return Err(ConfidentialRoomError::Capacity);
            }
            if envelope.epoch != live.session.epoch() {
                return Err(ConfidentialRoomError::EpochMismatch);
            }
            let body = self
                .sent
                .get(&own_digest)
                .ok_or(ConfidentialRoomError::Replay)?;
            if live.has_unconfirmed_pending_commit() {
                return Err(ConfidentialRoomError::Conflict);
            }
            let plain = Zeroizing::new(body.to_vec());
            live.seen_mls_digests.push(own_digest);
            live.advance_cursor_on_read(
                envelope.sequence,
                live.pending_commit
                    .as_ref()
                    .and_then(|p| p.confirmed_sequence),
            );
            plain
        } else {
            open_live_application(&self.binding, &mut live, sender_key, envelope)?
        };
        let message = parse_application_payload(&plain)?;
        let mut history = self.history.clone();
        append_history(
            &mut history,
            RoomHistoryItem {
                sequence: envelope.sequence,
                sender_device_id: envelope.sender_device_id.clone(),
                own: sender_key == self.own_key,
                message,
            },
        )?;
        let result = OpenedApplicationMessage {
            sequence: envelope.sequence,
            sender_device_id: envelope.sender_device_id.clone(),
            plaintext: plain,
        };
        self.persist(live, self.marks.clone(), Some(history), false)?;
        self.feed = Some(page);
        let released = self.current();
        self.after_commit(released)?;
        Ok(result)
    }
    /// Replays an unretired receipt after restart; its digest and original plaintext stay
    /// bound to the checkpoint. Replaying does not claim that a newer feed item was read.
    pub fn replay_delivery(&mut self, sequence: u64) -> Result<OpenedApplicationMessage> {
        integer(sequence, true)?;
        let mut live = self.candidate()?;
        self.revalidate(&mut live, false)?;
        let receipt = live
            .unacknowledged_receipts
            .iter()
            .find(|r| r.sequence == sequence && r.kind == ReceiptKind::MlsMessage)
            .ok_or(ConfidentialRoomError::Replay)?;
        let sender = live
            .roster
            .iter()
            .find(|(_, key)| **key == receipt.sender_key)
            .map(|(id, _)| id.as_str().to_owned())
            .ok_or(ConfidentialRoomError::UnauthorisedDevice)?;
        let plain = Zeroizing::new(receipt.plaintext.0.clone());
        let mut history = self.history.clone();
        append_history(
            &mut history,
            RoomHistoryItem {
                sequence,
                sender_device_id: sender.clone(),
                own: receipt.sender_key == self.own_key,
                message: parse_application_payload(&plain)?,
            },
        )?;
        self.persist(live, self.marks.clone(), Some(history), false)?;
        Ok(OpenedApplicationMessage {
            sequence,
            sender_device_id: sender,
            plaintext: plain,
        })
    }
    /// Two-phase handoff: the pin is durably verified with the current checkpoint before a
    /// candidate retires the receipt. The host verifies again with the resulting checkpoint.
    pub fn acknowledge_delivery(&mut self, sequence: u64) -> Result<bool> {
        integer(sequence, true)?;
        let mut live = self.candidate()?;
        let Some(position) = live
            .unacknowledged_receipts
            .iter()
            .position(|r| r.sequence == sequence)
        else {
            return Ok(false);
        };
        let receipt = &live.unacknowledged_receipts[position];
        let item = self
            .history
            .iter()
            .find(|i| i.sequence == sequence)
            .ok_or(ConfidentialRoomError::Storage)?;
        let message = parse_application_payload(&receipt.plaintext.0)
            .map_err(|_| ConfidentialRoomError::Storage)?;
        let sender =
            RelayId::parse(&item.sender_device_id).map_err(|_| ConfidentialRoomError::Storage)?;
        if item.message != message
            || !live
                .known_bindings()
                .iter()
                .any(|directory| directory.get(&sender) == Some(&receipt.sender_key))
        {
            return Err(ConfidentialRoomError::Storage);
        }
        let key = derive_room_history_key(&live.wrapping_seed.0, &self.scope)?;
        let ack = self
            .durable_ack
            .clone()
            .ok_or(ConfidentialRoomError::Storage)?;
        let pin = HistoryPin {
            scope: self.scope.clone(),
            expected_generation: live.generation,
            generation: live.generation,
            checkpoint_sha256: ack.checkpoint_sha256,
            cursor: live.last_sequence,
            receipts: live
                .unacknowledged_receipts
                .iter()
                .map(|r| HistoryReceiptBinding {
                    sequence: r.sequence,
                    receipt_id: receipt_id(r),
                    digest: r.digest,
                })
                .collect(),
            sealed_history: seal_kry1(&self.history, &self.scope, &key)?,
        };
        let result = self.host.pin_history(&pin);
        if !self.host_result(result)? {
            return Err(ConfidentialRoomError::HostStorageUnavailable);
        }
        let result = self.host.verify_history_pin(&pin, &ack);
        if !self.host_result(result)? {
            return Err(ConfidentialRoomError::HostStorageUnavailable);
        }
        live.unacknowledged_receipts.remove(position);
        self.persist(live, self.marks.clone(), Some(self.history.clone()), false)?;
        Ok(true)
    }
    /// Ingest the next commit from the same live read order used for application messages.
    pub fn apply_commit(&mut self) -> Result<u64> {
        let mut live = self.candidate()?;
        live.refuse_read_while_superseded()?;
        let page = self.feed_page(live.last_sequence)?;
        let envelope = page
            .envelopes
            .first()
            .ok_or(ConfidentialRoomError::Conflict)?;
        if envelope.kind != RoomEnvelopeKind::Commit {
            return Err(ConfidentialRoomError::InvalidInput);
        }
        let roster = self.fresh_roster()?;
        check_bindings(&roster, live.known_bindings())?;
        if let Some(p) = &live.pending_commit {
            if p.commit_bytes == envelope.ciphertext {
                // An own echo alone is not a durable outcome for the signed request.
                return Err(ConfidentialRoomError::Conflict);
            }
            if p.confirmed_sequence
                .map_or(true, |s| envelope.sequence <= s)
            {
                return Err(ConfidentialRoomError::Conflict);
            }
        }
        let keys: HashSet<_> = roster.values().copied().collect();
        let before: HashSet<_> = live.session.group_member_keys()?.into_iter().collect();
        live.session.replace_authorised_roster(keys.clone())?;
        if envelope.epoch != next(live.session.epoch())? {
            return Err(ConfidentialRoomError::EpochMismatch);
        }
        live.session.apply_commit(&envelope.ciphertext)?;
        let after: HashSet<_> = live.session.group_member_keys()?.into_iter().collect();
        if after != keys {
            return Err(ConfidentialRoomError::UnauthorisedDevice);
        }
        if let Some(cs) = live
            .pending_commit
            .as_ref()
            .and_then(|p| p.confirmed_sequence)
        {
            live.finalize_confirmed_commit(cs);
        }
        if !before.is_subset(&after) {
            live.purge_megolm_after_member_removal(&after);
        }
        live.last_sequence = envelope.sequence;
        live.leaf_directory = roster.clone();
        live.roster = roster;
        live.seen_mls_digests.clear();
        let epoch = live.session.epoch();
        self.persist(live, self.marks.clone(), None, false)?;
        self.feed = Some(page);
        Ok(epoch)
    }
    pub fn epoch(&mut self) -> Result<u64> {
        self.usable()?;
        Ok(self
            .live
            .as_ref()
            .ok_or(ConfidentialRoomError::RestoreRequired)?
            .session
            .epoch())
    }
    pub fn generation(&mut self) -> Result<u64> {
        self.usable()?;
        Ok(self
            .live
            .as_ref()
            .ok_or(ConfidentialRoomError::RestoreRequired)?
            .generation)
    }
    pub fn history(&mut self) -> Result<&[RoomHistoryItem]> {
        self.current()?;
        Ok(&self.history)
    }
    pub fn close(&mut self) {
        self.closed = true;
        self.live = None;
        self.history.clear();
        self.sent.clear();
        self.feed = None;
    }
    pub fn is_closed(&self) -> bool {
        self.closed
    }
}
impl<H: ConfidentialHostVault> Drop for ConfidentialRoomCore<H> {
    fn drop(&mut self) {
        self.close();
    }
}
#[derive(Clone, Copy)]
enum Change<'a> {
    Add(&'a [RoomPeerPackage]),
    Remove(&'a [String]),
    Rotate,
}
fn pending_view(p: &PendingOutboundCommit) -> PendingRoomCommit {
    PendingRoomCommit {
        id: p.id.as_str().to_owned(),
        previous_epoch: p.previous_epoch,
        epoch: p.epoch,
        commit: p.commit_bytes.clone(),
        welcome: p.welcome_bytes.clone(),
        commit_request_body: p.request_body.clone(),
    }
}
fn stop_error(stop: RoomStop) -> ConfidentialRoomError {
    match stop {
        RoomStop::ReAdmissionRequired => ConfidentialRoomError::ReAdmissionRequired,
        RoomStop::CatchUpRequired => ConfidentialRoomError::CatchUpRequired,
    }
}
fn validate_peers(peers: &[RoomPeerPackage], own: &str, own_key: &[u8; 32]) -> Result<()> {
    validate_ingress_length(peers.len(), ROOM_ROSTER_MAX_MEMBERS - 1)?;
    let mut ids = HashSet::new();
    let mut keys = HashSet::new();
    for peer in peers {
        uuid(&peer.device_id)?;
        validate_ingress_length(peer.key_package.len(), ROOM_KEY_PACKAGE_MAX_BYTES)?;
        if peer.key_package.is_empty()
            || peer.device_id == own
            || &peer.public_key == own_key
            || !ids.insert(&peer.device_id)
            || !keys.insert(peer.public_key)
        {
            return Err(ConfidentialRoomError::InvalidInput);
        }
    }
    Ok(())
}
fn validate_envelope(envelope: &RoomFeedEnvelope) -> Result<()> {
    uuid(&envelope.id)?;
    uuid(&envelope.sender_device_id)?;
    integer(envelope.epoch, false)?;
    integer(envelope.sequence, true)?;
    validate_ingress_length(envelope.ciphertext.len(), ROOM_WIRE_MAX_BYTES)?;
    if envelope.ciphertext.len() < 16 {
        return Err(ConfidentialRoomError::InvalidInput);
    }
    Ok(())
}
fn validate_page(page: &RoomFeedPage, after: u64) -> Result<()> {
    integer(page.after, false)?;
    integer(page.head, false)?;
    if page.after != after
        || page.head < after
        || page.page_id.is_empty()
        || page.page_id.len() > 256
        || !page.page_id.is_ascii()
    {
        return Err(ConfidentialRoomError::InvalidInput);
    }
    validate_ingress_length(page.envelopes.len(), DISCOVERY_CONTAINER_MAX_BYTES / 16)?;
    let mut total = page.page_id.len() + 64;
    let mut previous = after;
    let mut ids = HashSet::new();
    for envelope in &page.envelopes {
        validate_envelope(envelope)?;
        total = total
            .checked_add(envelope.ciphertext.len())
            .and_then(|n| n.checked_add(160))
            .ok_or(ConfidentialRoomError::Capacity)?;
        validate_ingress_length(total, DISCOVERY_CONTAINER_MAX_BYTES)?;
        if envelope.sequence <= previous
            || envelope.sequence > page.head
            || !ids.insert(&envelope.id)
        {
            return Err(ConfidentialRoomError::Replay);
        }
        previous = envelope.sequence;
    }
    if page.at_head && previous != page.head {
        return Err(ConfidentialRoomError::Conflict);
    }
    Ok(())
}
fn receipt_id(receipt: &DeliveryReceipt) -> String {
    format!("mls:{}:{}", receipt.sequence, hex(&receipt.digest))
}
fn append_history(history: &mut Vec<RoomHistoryItem>, item: RoomHistoryItem) -> Result<()> {
    if let Some(existing) = history.iter().find(|i| i.sequence == item.sequence) {
        if existing != &item {
            return Err(ConfidentialRoomError::Replay);
        }
        return Ok(());
    }
    history.sort_by_key(|i| i.sequence);
    while history.len() >= ROOM_HISTORY_MAX_ITEMS {
        history.remove(0);
    }
    let protected_sequence = item.sequence;
    history.push(item);
    history.sort_by_key(|i| i.sequence);
    // Web retains the handed-off item even when it is older than the other history.
    // Trim oldest OTHER items by encoded byte length as well as by retained count.
    loop {
        let fits = {
            let plain = Zeroizing::new(
                serde_json::to_vec(&*history).map_err(|_| ConfidentialRoomError::Storage)?,
            );
            plain.len() <= HISTORY_MAX_BYTES - 64
        };
        if fits {
            break;
        }
        let position = history
            .iter()
            .position(|entry| entry.sequence != protected_sequence)
            .ok_or(ConfidentialRoomError::Storage)?;
        history.remove(position);
    }
    validate_room_history(history)?;
    Ok(())
}
fn preauthenticate_kdr1(
    binding: &RoomBinding,
    own: &[u8; 32],
    epoch: u64,
    generation: u64,
    sealed: &[u8],
    seed: &[u8; 32],
    roster: &Roster,
) -> Result<()> {
    validate_ingress_length(sealed.len(), state::MAX_KDR1_TOTAL_BYTES)?;
    if sealed.len() < 33 || &sealed[..4] != b"KDR1" {
        return Err(ConfidentialRoomError::InvalidInput);
    }
    let keys = derive_room_keys(&binding.room, seed)?;
    let cipher =
        Aes256Gcm::new_from_slice(&keys.kdr1_key.0).map_err(|_| ConfidentialRoomError::Crypto)?;
    let nonce: [u8; 12] = sealed[4..16]
        .try_into()
        .map_err(|_| ConfidentialRoomError::InvalidInput)?;
    let tag_start = sealed.len() - 16;
    let tag: [u8; 16] = sealed[tag_start..]
        .try_into()
        .map_err(|_| ConfidentialRoomError::InvalidInput)?;
    let mut plain = Zeroizing::new(sealed[16..tag_start].to_vec());
    cipher
        .decrypt_inout_detached(
            &Nonce::from(nonce),
            &binding.kdr1_aad(own, epoch, generation),
            plain.as_mut_slice().into(),
            &Tag::from(tag),
        )
        .map_err(|_| ConfidentialRoomError::AuthenticationFailed)?;
    // Preserve native authentication provenance before the frozen browser decoder maps
    // inner checkpoint failures to its historical RoomFailure::Crypto code.
    if plain.len() < 26 || plain[0] != state::KDR1_BROWSER_VERSION {
        return Err(ConfidentialRoomError::InvalidInput);
    }
    let inner_epoch = u64::from_be_bytes(
        plain[1..9]
            .try_into()
            .map_err(|_| ConfidentialRoomError::InvalidInput)?,
    );
    let inner_generation = u64::from_be_bytes(
        plain[9..17]
            .try_into()
            .map_err(|_| ConfidentialRoomError::InvalidInput)?,
    );
    if inner_epoch != epoch || inner_generation != generation {
        return Err(ConfidentialRoomError::InvalidInput);
    }
    let offset: usize = match plain[25] {
        0 => 26,
        1 => 26 + 8 + 8 + 16 + 32,
        _ => return Err(ConfidentialRoomError::InvalidInput),
    };
    let length_end = offset
        .checked_add(4)
        .ok_or(ConfidentialRoomError::Capacity)?;
    let length: [u8; 4] = plain
        .get(offset..length_end)
        .ok_or(ConfidentialRoomError::InvalidInput)?
        .try_into()
        .map_err(|_| ConfidentialRoomError::InvalidInput)?;
    let length = u32::from_be_bytes(length) as usize;
    validate_ingress_length(length, state::MAX_KRI1_KMS1_BYTES)?;
    let end = length_end
        .checked_add(length)
        .ok_or(ConfidentialRoomError::Capacity)?;
    let kms1 = SealedMlsState::from_bytes(
        plain
            .get(length_end..end)
            .ok_or(ConfidentialRoomError::InvalidInput)?,
    )?;
    let _verified = OpenMlsSession::restore_checkpoint(
        binding.room.clone(),
        *own,
        epoch,
        generation,
        roster.values().copied().collect(),
        &kms1,
        &keys.kms1_key.0,
    )?;
    Ok(())
}
fn reject_native_incompatible_state(live: &LiveRoom) -> Result<()> {
    if live.outbound_megolm.is_some()
        || !live.inbound_megolm.is_empty()
        || !live.min_megolm_epoch_by_sender.is_empty()
        || !live.known_megolm_session_ids.is_empty()
        || live
            .unacknowledged_receipts
            .iter()
            .any(|r| r.kind != ReceiptKind::MlsMessage)
    {
        return Err(ConfidentialRoomError::InvalidInput);
    }
    if let Some(p) = &live.pending_commit {
        for p in std::iter::once(p).chain(p.superseded_parked.as_deref()) {
            if p.rollback_outbound_megolm.is_some()
                || !p.rollback_inbound_megolm.is_empty()
                || !p.rollback_min_megolm_epochs.is_empty()
                || !p.rollback_known_megolm_sids.is_empty()
            {
                return Err(ConfidentialRoomError::InvalidInput);
            }
        }
    }
    Ok(())
}

fn open_live_application(
    binding: &RoomBinding,
    live: &mut LiveRoom,
    sender: [u8; 32],
    envelope: &RoomFeedEnvelope,
) -> Result<Zeroizing<Vec<u8>>> {
    let sequence = envelope.sequence;
    if sequence <= live.last_sequence {
        return Err(ConfidentialRoomError::Replay);
    }
    if live.unacknowledged_receipts.len() >= MAX_UNACKNOWLEDGED_RECEIPTS {
        return Err(ConfidentialRoomError::Capacity);
    }
    let generation = next(live.generation)?;
    let digest = crate::sha256(&envelope.ciphertext);
    let epoch = live.session.epoch();
    let leaves: HashSet<_> = live.session.group_member_keys()?.into_iter().collect();
    if !leaves.contains(&sender) {
        return Err(ConfidentialRoomError::UnauthorisedDevice);
    }
    let validate = |raw: &[u8]| -> std::result::Result<ZeroizingVec, NativeCryptoError> {
        let body = raw
            .strip_prefix(MLS_APP_MSG_PREFIX)
            .ok_or(NativeCryptoError::InvalidInput)?;
        if body.len() > MAX_USER_PLAINTEXT_BYTES {
            return Err(NativeCryptoError::Capacity);
        }
        parse_application_payload(body).map_err(|_| NativeCryptoError::InvalidInput)?;
        Ok(ZeroizingVec(body.to_vec()))
    };
    let incoming = MlsCiphertextEnvelope {
        algorithm: CryptoAlgorithm::OpenMlsDraft,
        channel_id: binding.room.room(),
        epoch: envelope.epoch,
        sender_device_key: sender,
        ciphertext: envelope.ciphertext.clone(),
    };
    let historical = match &live.pending_commit {
        None => None,
        Some(p) => match p.confirmed_sequence {
            None => Some(None),
            Some(cs) if sequence < cs => Some(Some(cs)),
            Some(cs) if sequence == cs => return Err(ConfidentialRoomError::Conflict),
            Some(_) => None,
        },
    };
    let (plain, finalize) = if let Some(confirmed_sequence) = historical {
        let pending = live
            .pending_commit
            .as_mut()
            .ok_or(ConfidentialRoomError::RestoreRequired)?;
        if envelope.epoch == epoch {
            return Err(ConfidentialRoomError::Conflict);
        }
        if envelope.epoch != pending.previous_epoch {
            return Err(ConfidentialRoomError::EpochMismatch);
        }
        if pending.rollback_seen_digests.contains(&digest) {
            return Err(ConfidentialRoomError::Replay);
        }
        if pending.rollback_seen_digests.len() >= MAX_SEEN_DIGESTS {
            return Err(ConfidentialRoomError::Capacity);
        }
        let historical_keys: HashSet<_> = pending
            .rollback_roster
            .iter()
            .filter(|(id, pk)| leaves.contains(*pk) && live.roster.get(*id) == Some(*pk))
            .map(|(_, pk)| *pk)
            .collect();
        if !historical_keys.contains(&sender) {
            return Err(ConfidentialRoomError::UnauthorisedDevice);
        }
        let keys = derive_room_keys(&binding.room, &live.wrapping_seed.0)?;
        let kms1 = SealedMlsState::from_bytes(&pending.rollback_kms1)?;
        let mut session = OpenMlsSession::restore_checkpoint(
            binding.room.clone(),
            live.session.device_key(),
            pending.previous_epoch,
            pending.rollback_generation,
            historical_keys,
            &kms1,
            &keys.kms1_key.0,
        )?;
        let plain = session.open_validated(&incoming, validate)?;
        let sealed = session.seal_eviction_pending_checkpoint(generation, &keys.kms1_key.0)?;
        validate_ingress_length(sealed.as_bytes().len(), state::MAX_KRI1_KMS1_BYTES)?;
        let _ = ZeroizingVec(std::mem::replace(
            &mut pending.rollback_kms1,
            sealed.as_bytes().to_vec(),
        ));
        pending.rollback_generation = generation;
        pending.rollback_seen_digests.push(digest);
        (
            plain,
            confirmed_sequence.filter(|cs| sequence.checked_add(1) == Some(*cs)),
        )
    } else {
        if envelope.epoch != epoch {
            return Err(ConfidentialRoomError::EpochMismatch);
        }
        if live.seen_mls_digests.contains(&digest) {
            return Err(ConfidentialRoomError::Replay);
        }
        if live.seen_mls_digests.len() >= MAX_SEEN_DIGESTS {
            return Err(ConfidentialRoomError::Capacity);
        }
        let plain = live.session.open_validated(&incoming, validate)?;
        live.seen_mls_digests.push(digest);
        (
            plain,
            live.pending_commit
                .as_ref()
                .and_then(|p| p.confirmed_sequence),
        )
    };
    live.advance_cursor_on_read(sequence, finalize);
    live.unacknowledged_receipts.push(DeliveryReceipt {
        kind: ReceiptKind::MlsMessage,
        sequence,
        epoch: envelope.epoch,
        sender_key: sender,
        digest,
        megolm_epoch: 0,
        session_id: String::new(),
        plaintext: ZeroizingVec(plain.0.clone()),
    });
    let mut plain = plain;
    Ok(Zeroizing::new(std::mem::take(&mut plain.0)))
}

#[cfg(test)]
mod history_tests {
    use super::*;

    #[test]
    fn byte_retention_preserves_an_older_handoff_obligation() {
        let item = |sequence| RoomHistoryItem {
            sequence,
            sender_device_id: "01950000-0000-7000-8000-0000000000a1".to_owned(),
            own: false,
            message: RoomMessage {
                text: "界".repeat(ROOM_TEXT_MAX_CHARS),
                attachments: Vec::new(),
            },
        };
        let mut history = (2..=101).map(item).collect::<Vec<_>>();
        append_history(&mut history, item(1)).unwrap();
        assert_eq!(history.first().unwrap().sequence, 1);
        assert!(history.len() < 100);
        let encoded = Zeroizing::new(serde_json::to_vec(&history).unwrap());
        assert!(encoded.len() <= HISTORY_MAX_BYTES - 64);
    }
}
