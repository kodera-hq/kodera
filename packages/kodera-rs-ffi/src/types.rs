use crate::{
    error::{ConfidentialFfiError, Result},
    MessageBytes,
};
use kodera_rs::{confidential_records::*, confidential_room::*};
use std::sync::Arc;

pub(crate) fn cap(length: usize, maximum: usize) -> Result<()> {
    if length > maximum {
        Err(ConfidentialFfiError::Capacity)
    } else {
        Ok(())
    }
}
pub(crate) fn key(value: &[u8]) -> Result<[u8; 32]> {
    value
        .try_into()
        .map_err(|_| ConfidentialFfiError::InvalidInput)
}
pub(crate) fn id(value: &str) -> Result<()> {
    cap(value.len(), 36)?;
    kodera_rs::RelayId::parse(value)?;
    Ok(())
}
#[derive(Clone, uniffi::Record)]
pub struct FfiVaultScope {
    pub vault_id: String,
    pub account_id: String,
    pub org_id: String,
    pub membership_id: String,
    /// None before Core registration; Some only after an authoritative admission.
    pub device_id: Option<String>,
}
redacted_debug!(FfiVaultScope);
impl FfiVaultScope {
    pub(crate) fn validate(&self) -> Result<()> {
        id(&self.vault_id)?;
        id(&self.account_id)?;
        id(&self.org_id)?;
        id(&self.membership_id)?;
        if let Some(value) = &self.device_id {
            id(value)?;
        }
        Ok(())
    }
}
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum FfiBackupKdfKind {
    RecoveryKey,
    Passphrase,
}
impl From<FfiBackupKdfKind> for kodera_rs::KeyBackupKdfKind {
    fn from(value: FfiBackupKdfKind) -> Self {
        match value {
            FfiBackupKdfKind::RecoveryKey => Self::RecoveryKey,
            FfiBackupKdfKind::Passphrase => Self::Passphrase,
        }
    }
}
impl From<kodera_rs::KeyBackupKdfKind> for FfiBackupKdfKind {
    fn from(value: kodera_rs::KeyBackupKdfKind) -> Self {
        match value {
            kodera_rs::KeyBackupKdfKind::RecoveryKey => Self::RecoveryKey,
            kodera_rs::KeyBackupKdfKind::Passphrase => Self::Passphrase,
        }
    }
}
#[derive(uniffi::Record)]
pub struct FfiKvkb1Header {
    pub kdf_kind: FfiBackupKdfKind,
    pub iterations: u32,
    pub salt: Vec<u8>,
    pub backup_epoch: u64,
}
#[derive(uniffi::Record)]
pub struct FfiCreatedVault {
    pub device: Arc<crate::ConfidentialDevice>,
    pub kmve1_envelope: Vec<u8>,
    pub device_checkpoint: Vec<u8>,
    pub device_public_key: Vec<u8>,
    pub native_generation: u64,
}
#[derive(uniffi::Record)]
pub struct FfiRestoredVault {
    pub device: Arc<crate::ConfidentialDevice>,
    pub kmve1_envelope: Vec<u8>,
    pub device_checkpoint: Vec<u8>,
    pub device_public_key: Vec<u8>,
    pub native_generation: u64,
    pub device_http_record: Option<Vec<u8>>,
    pub host_generation: Option<u64>,
}
#[derive(uniffi::Record)]
pub struct FfiRotatedVaultEnvelope {
    pub kmve1_envelope: Vec<u8>,
    pub key_version: u32,
}
#[derive(uniffi::Record)]
pub struct FfiPreparedKeyPackage {
    pub key_package: Vec<u8>,
    pub package_id: Vec<u8>,
    pub device_checkpoint: Vec<u8>,
    pub native_generation: u64,
}
#[derive(uniffi::Record)]
pub struct FfiDeviceCheckpoint {
    pub device_checkpoint: Vec<u8>,
    pub native_generation: u64,
}
redacted_debug!(
    FfiKvkb1Header,
    FfiCreatedVault,
    FfiRestoredVault,
    FfiRotatedVaultEnvelope,
    FfiPreparedKeyPackage,
    FfiDeviceCheckpoint
);
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum FfiEnvelopeKind {
    Application,
    Commit,
    Welcome,
}
impl From<FfiEnvelopeKind> for RoomEnvelopeKind {
    fn from(v: FfiEnvelopeKind) -> Self {
        match v {
            FfiEnvelopeKind::Application => Self::Application,
            FfiEnvelopeKind::Commit => Self::Commit,
            FfiEnvelopeKind::Welcome => Self::Welcome,
        }
    }
}
impl From<RoomEnvelopeKind> for FfiEnvelopeKind {
    fn from(v: RoomEnvelopeKind) -> Self {
        match v {
            RoomEnvelopeKind::Application => Self::Application,
            RoomEnvelopeKind::Commit => Self::Commit,
            RoomEnvelopeKind::Welcome => Self::Welcome,
        }
    }
}
#[derive(Clone, uniffi::Record)]
pub struct FfiPendingDigest {
    pub id: String,
    pub digest: Vec<u8>,
}
redacted_debug!(FfiPendingDigest);
#[derive(Clone, uniffi::Record)]
pub struct FfiRoomScope {
    pub owner_id: String,
    pub org_id: String,
    pub membership_id: String,
    pub device_public_key: String,
    pub device_id: String,
    pub room_id: String,
}
redacted_debug!(FfiRoomScope);
impl From<&RoomRecordScope> for FfiRoomScope {
    fn from(v: &RoomRecordScope) -> Self {
        Self {
            owner_id: v.owner_id.clone(),
            org_id: v.org_id.clone(),
            membership_id: v.membership_id.clone(),
            device_public_key: v.device_public_key.clone(),
            device_id: v.device_id.clone(),
            room_id: v.room_id.clone(),
        }
    }
}
impl TryFrom<FfiRoomScope> for RoomRecordScope {
    type Error = ConfidentialFfiError;
    fn try_from(v: FfiRoomScope) -> Result<Self> {
        Ok(Self {
            owner_id: v.owner_id,
            org_id: v.org_id,
            membership_id: v.membership_id,
            device_public_key: v.device_public_key,
            device_id: v.device_id,
            room_id: v.room_id,
        })
    }
}
#[derive(Clone, uniffi::Record)]
pub struct FfiRosterEntry {
    pub device_id: String,
    pub public_key: Vec<u8>,
}
redacted_debug!(FfiRosterEntry);
impl From<&RoomRosterTarget> for FfiRosterEntry {
    fn from(v: &RoomRosterTarget) -> Self {
        Self {
            device_id: v.device_id.clone(),
            public_key: v.public_key.to_vec(),
        }
    }
}
impl TryFrom<FfiRosterEntry> for RoomRosterTarget {
    type Error = ConfidentialFfiError;
    fn try_from(v: FfiRosterEntry) -> Result<Self> {
        Ok(Self {
            device_id: v.device_id,
            public_key: key(&v.public_key)?,
        })
    }
}
#[derive(Clone, uniffi::Record)]
pub struct FfiFeedEnvelope {
    pub id: String,
    pub kind: FfiEnvelopeKind,
    pub epoch: u64,
    pub sequence: u64,
    pub sender_device_id: String,
    pub ciphertext: Vec<u8>,
}
redacted_debug!(FfiFeedEnvelope);
impl From<&RoomFeedEnvelope> for FfiFeedEnvelope {
    fn from(v: &RoomFeedEnvelope) -> Self {
        Self {
            id: v.id.clone(),
            kind: v.kind.into(),
            epoch: v.epoch,
            sequence: v.sequence,
            sender_device_id: v.sender_device_id.clone(),
            ciphertext: v.ciphertext.clone(),
        }
    }
}
impl TryFrom<FfiFeedEnvelope> for RoomFeedEnvelope {
    type Error = ConfidentialFfiError;
    fn try_from(v: FfiFeedEnvelope) -> Result<Self> {
        Ok(Self {
            id: v.id,
            kind: v.kind.into(),
            epoch: v.epoch,
            sequence: v.sequence,
            sender_device_id: v.sender_device_id,
            ciphertext: v.ciphertext,
        })
    }
}
#[derive(Clone, uniffi::Record)]
pub struct FfiHistoryReceipt {
    pub sequence: u64,
    pub receipt_id: String,
    pub digest: Vec<u8>,
}
redacted_debug!(FfiHistoryReceipt);
impl From<&HistoryReceiptBinding> for FfiHistoryReceipt {
    fn from(v: &HistoryReceiptBinding) -> Self {
        Self {
            sequence: v.sequence,
            receipt_id: v.receipt_id.clone(),
            digest: v.digest.to_vec(),
        }
    }
}
impl TryFrom<FfiHistoryReceipt> for HistoryReceiptBinding {
    type Error = ConfidentialFfiError;
    fn try_from(v: FfiHistoryReceipt) -> Result<Self> {
        Ok(Self {
            sequence: v.sequence,
            receipt_id: v.receipt_id,
            digest: key(&v.digest)?,
        })
    }
}
#[derive(Clone, uniffi::Record)]
pub struct FfiHistoryPin {
    pub scope: FfiRoomScope,
    pub expected_generation: u64,
    pub generation: u64,
    pub checkpoint_sha256: Vec<u8>,
    pub cursor: u64,
    pub receipts: Vec<FfiHistoryReceipt>,
    pub sealed_history: Vec<u8>,
}
redacted_debug!(FfiHistoryPin);
impl From<&HistoryPin> for FfiHistoryPin {
    fn from(v: &HistoryPin) -> Self {
        Self {
            scope: (&v.scope).into(),
            expected_generation: v.expected_generation,
            generation: v.generation,
            checkpoint_sha256: v.checkpoint_sha256.to_vec(),
            cursor: v.cursor,
            receipts: v.receipts.iter().map(Into::into).collect(),
            sealed_history: v.sealed_history.clone(),
        }
    }
}
#[derive(Clone, uniffi::Record)]
pub struct FfiDeviceAcknowledgement {
    pub host_generation: u64,
    pub native_generation: u64,
    pub checkpoint_sha256: Vec<u8>,
    pub http_record_sha256: Vec<u8>,
}
redacted_debug!(FfiDeviceAcknowledgement);
impl From<&DeviceCommitAck> for FfiDeviceAcknowledgement {
    fn from(v: &DeviceCommitAck) -> Self {
        Self {
            host_generation: v.host_generation,
            native_generation: v.native_generation,
            checkpoint_sha256: v.checkpoint_sha256.to_vec(),
            http_record_sha256: v.http_record_sha256.to_vec(),
        }
    }
}
impl TryFrom<FfiDeviceAcknowledgement> for DeviceCommitAck {
    type Error = ConfidentialFfiError;
    fn try_from(v: FfiDeviceAcknowledgement) -> Result<Self> {
        Ok(Self {
            host_generation: v.host_generation,
            native_generation: v.native_generation,
            checkpoint_sha256: key(&v.checkpoint_sha256)?,
            http_record_sha256: key(&v.http_record_sha256)?,
        })
    }
}
#[derive(Clone, uniffi::Record)]
pub struct FfiCasAcknowledgement {
    pub room_generation: u64,
    pub marks_generation: u64,
    pub checkpoint_sha256: Vec<u8>,
    pub marks_sha256: Vec<u8>,
    pub pending_sends: Vec<FfiPendingDigest>,
    pub device: Option<FfiDeviceAcknowledgement>,
}
redacted_debug!(FfiCasAcknowledgement);
impl From<&VaultCommitAck> for FfiCasAcknowledgement {
    fn from(v: &VaultCommitAck) -> Self {
        Self {
            room_generation: v.room_generation,
            marks_generation: v.marks_generation,
            checkpoint_sha256: v.checkpoint_sha256.to_vec(),
            marks_sha256: v.marks_sha256.to_vec(),
            pending_sends: v
                .pending_sends
                .iter()
                .map(|(id, digest)| FfiPendingDigest {
                    id: id.clone(),
                    digest: digest.to_vec(),
                })
                .collect(),
            device: v.device.as_ref().map(Into::into),
        }
    }
}
impl TryFrom<FfiCasAcknowledgement> for VaultCommitAck {
    type Error = ConfidentialFfiError;
    fn try_from(v: FfiCasAcknowledgement) -> Result<Self> {
        Ok(Self {
            room_generation: v.room_generation,
            marks_generation: v.marks_generation,
            checkpoint_sha256: key(&v.checkpoint_sha256)?,
            marks_sha256: key(&v.marks_sha256)?,
            pending_sends: v
                .pending_sends
                .into_iter()
                .map(|p| Ok((p.id, key(&p.digest)?)))
                .collect::<Result<_>>()?,
            device: v.device.map(TryInto::try_into).transpose()?,
        })
    }
}
#[derive(Clone, uniffi::Record)]
pub struct FfiWelcomeBinding {
    pub epoch: u64,
    pub sequence: u64,
    pub envelope_id: String,
    pub digest: Vec<u8>,
}
redacted_debug!(FfiWelcomeBinding);
impl From<&WelcomeBinding> for FfiWelcomeBinding {
    fn from(v: &WelcomeBinding) -> Self {
        Self {
            epoch: v.epoch,
            sequence: v.sequence,
            envelope_id: v.envelope_id.clone(),
            digest: v.digest.to_vec(),
        }
    }
}
#[derive(Clone, uniffi::Record)]
pub struct FfiPendingSend {
    pub id: String,
    pub ciphertext: Vec<u8>,
}
redacted_debug!(FfiPendingSend);
impl From<&RoomPendingSend> for FfiPendingSend {
    fn from(v: &RoomPendingSend) -> Self {
        Self {
            id: v.id.clone(),
            ciphertext: v.ciphertext.clone(),
        }
    }
}
impl TryFrom<FfiPendingSend> for RoomPendingSend {
    type Error = ConfidentialFfiError;
    fn try_from(v: FfiPendingSend) -> Result<Self> {
        Ok(Self {
            id: v.id,
            ciphertext: v.ciphertext,
        })
    }
}
#[derive(Clone, uniffi::Record)]
pub struct FfiRoomCasRequest {
    pub scope: FfiRoomScope,
    pub expected_room_generation: u64,
    pub room_generation: u64,
    pub expected_marks_generation: u64,
    pub marks_generation: u64,
    pub epoch: u64,
    pub cursor: u64,
    pub checkpoint: Vec<u8>,
    pub marks: Vec<u8>,
    pub pending_sends: Vec<FfiPendingSend>,
    pub history_pin: Option<FfiHistoryPin>,
}
redacted_debug!(FfiRoomCasRequest);
impl From<&RoomCasRequest> for FfiRoomCasRequest {
    fn from(v: &RoomCasRequest) -> Self {
        Self {
            scope: (&v.scope).into(),
            expected_room_generation: v.expected_room_generation,
            room_generation: v.room_generation,
            expected_marks_generation: v.expected_marks_generation,
            marks_generation: v.marks_generation,
            epoch: v.epoch,
            cursor: v.cursor,
            checkpoint: v.checkpoint.clone(),
            marks: v.marks.clone(),
            pending_sends: v.pending_sends.iter().map(Into::into).collect(),
            history_pin: v.history_pin.as_ref().map(Into::into),
        }
    }
}
#[derive(Clone, uniffi::Record)]
pub struct FfiInitialRoomCasRequest {
    pub scope: FfiRoomScope,
    pub expected_device_host_generation: u64,
    pub device_host_generation: u64,
    pub expected_device_native_generation: u64,
    pub device_native_generation: u64,
    pub sealed_device: Vec<u8>,
    pub device_http_record: Vec<u8>,
    pub room: FfiRoomCasRequest,
    pub welcome: Option<FfiWelcomeBinding>,
}
redacted_debug!(FfiInitialRoomCasRequest);
impl From<&InitialRoomCasRequest> for FfiInitialRoomCasRequest {
    fn from(v: &InitialRoomCasRequest) -> Self {
        Self {
            scope: (&v.scope).into(),
            expected_device_host_generation: v.expected_device_host_generation,
            device_host_generation: v.device_host_generation,
            expected_device_native_generation: v.expected_device_native_generation,
            device_native_generation: v.device_native_generation,
            sealed_device: v.sealed_device.clone(),
            device_http_record: v.device_http_record.clone(),
            room: (&v.room).into(),
            welcome: v.welcome.as_ref().map(Into::into),
        }
    }
}
#[derive(Clone, uniffi::Record)]
pub struct FfiPeerPackage {
    pub device_id: String,
    pub public_key: Vec<u8>,
    pub key_package: Vec<u8>,
}
redacted_debug!(FfiPeerPackage);
impl From<&RoomPeerPackage> for FfiPeerPackage {
    fn from(v: &RoomPeerPackage) -> Self {
        Self {
            device_id: v.device_id.clone(),
            public_key: v.public_key.to_vec(),
            key_package: v.key_package.clone(),
        }
    }
}
impl TryFrom<FfiPeerPackage> for RoomPeerPackage {
    type Error = ConfidentialFfiError;
    fn try_from(v: FfiPeerPackage) -> Result<Self> {
        Ok(Self {
            device_id: v.device_id,
            public_key: key(&v.public_key)?,
            key_package: v.key_package,
        })
    }
}
#[derive(Clone, uniffi::Record)]
pub struct FfiPendingCommit {
    pub id: String,
    pub previous_epoch: u64,
    pub epoch: u64,
    pub commit: Vec<u8>,
    pub welcome: Option<Vec<u8>>,
    pub commit_request_body: Vec<u8>,
}
redacted_debug!(FfiPendingCommit);
impl From<&PendingRoomCommit> for FfiPendingCommit {
    fn from(v: &PendingRoomCommit) -> Self {
        Self {
            id: v.id.clone(),
            previous_epoch: v.previous_epoch,
            epoch: v.epoch,
            commit: v.commit.clone(),
            welcome: v.welcome.clone(),
            commit_request_body: v.commit_request_body.clone(),
        }
    }
}
#[derive(Clone, uniffi::Record)]
pub struct FfiSealedMessage {
    pub epoch: u64,
    pub ciphertext: Vec<u8>,
    pub send_request_body: Vec<u8>,
}
redacted_debug!(FfiSealedMessage);
impl From<&SealedApplicationMessage> for FfiSealedMessage {
    fn from(v: &SealedApplicationMessage) -> Self {
        Self {
            epoch: v.epoch,
            ciphertext: v.ciphertext.clone(),
            send_request_body: v.send_request_body.clone(),
        }
    }
}

#[derive(Clone, uniffi::Enum)]
pub enum FfiCasOutcome {
    Committed {
        acknowledgement: FfiCasAcknowledgement,
    },
    Conflict,
}
redacted_debug!(FfiCasOutcome);
impl TryFrom<FfiCasOutcome> for CasOutcome {
    type Error = ConfidentialFfiError;
    fn try_from(v: FfiCasOutcome) -> Result<Self> {
        match v {
            FfiCasOutcome::Conflict => Ok(Self::Conflict),
            FfiCasOutcome::Committed { acknowledgement } => {
                cap(acknowledgement.pending_sends.len(), MAX_PENDING_SENDS_COUNT)?;
                for p in &acknowledgement.pending_sends {
                    id(&p.id)?;
                    key(&p.digest)?;
                }
                Ok(Self::Committed(acknowledgement.try_into()?))
            }
        }
    }
}
#[derive(Clone, uniffi::Record)]
pub struct FfiFeedPage {
    pub page_id: String,
    pub after: u64,
    pub head: u64,
    pub at_head: bool,
    pub envelopes: Vec<FfiFeedEnvelope>,
    /// Live Core evidence for exactly one signed staged request, fetched outside the executor.
    pub staged_commit: Option<FfiCommitResolution>,
}
#[derive(Clone, uniffi::Record)]
pub struct FfiCommitResolution {
    pub id: String,
    pub request_sha256: Vec<u8>,
    pub outcome: FfiStagedCommitOutcome,
}
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum FfiStagedCommitOutcome {
    Unknown,
    Accepted {
        request_epoch: u64,
        epoch: u64,
        commit_sha256: Vec<u8>,
        commit_sequence: u64,
    },
    Refused {
        request_epoch: u64,
        winning_epoch: u64,
        winning_commit_sha256: Vec<u8>,
        room_epoch: u64,
        recorded: bool,
    },
}
impl TryFrom<FfiStagedCommitOutcome> for StagedCommitOutcome {
    type Error = ConfidentialFfiError;
    fn try_from(v: FfiStagedCommitOutcome) -> Result<Self> {
        Ok(match v {
            FfiStagedCommitOutcome::Unknown => Self::Unknown,
            FfiStagedCommitOutcome::Accepted {
                request_epoch,
                epoch,
                commit_sha256,
                commit_sequence,
            } => Self::Accepted {
                request_epoch,
                epoch,
                commit_sha256: key(&commit_sha256)?,
                commit_sequence,
            },
            FfiStagedCommitOutcome::Refused {
                request_epoch,
                winning_epoch,
                winning_commit_sha256,
                room_epoch,
                recorded,
            } => Self::Refused {
                request_epoch,
                winning_epoch,
                winning_commit_sha256: key(&winning_commit_sha256)?,
                room_epoch,
                recorded,
            },
        })
    }
}
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum FfiStagedCommitDecision {
    KeepStaged,
    Confirm { sequence: u64 },
    Abort,
}
impl From<StagedCommitDecision> for FfiStagedCommitDecision {
    fn from(v: StagedCommitDecision) -> Self {
        match v {
            StagedCommitDecision::KeepStaged => Self::KeepStaged,
            StagedCommitDecision::Confirm { sequence } => Self::Confirm { sequence },
            StagedCommitDecision::Abort => Self::Abort,
        }
    }
}
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum FfiRoomStop {
    ReAdmissionRequired,
    CatchUpRequired,
}
impl From<FfiRoomStop> for RoomStop {
    fn from(v: FfiRoomStop) -> Self {
        match v {
            FfiRoomStop::ReAdmissionRequired => Self::ReAdmissionRequired,
            FfiRoomStop::CatchUpRequired => Self::CatchUpRequired,
        }
    }
}
#[derive(uniffi::Record)]
pub struct FfiOpenedMessage {
    pub sequence: u64,
    pub sender_device_id: String,
    pub message: MessageBytes,
}
#[derive(uniffi::Record)]
pub struct FfiHistoryItem {
    pub sequence: u64,
    pub sender_device_id: String,
    pub own: bool,
    pub text: MessageBytes,
    pub attachments: Vec<FfiAttachment>,
}
#[derive(uniffi::Record)]
pub struct FfiAttachment {
    pub attachment_id: String,
    pub attachment_ref: String,
    pub name: MessageBytes,
    pub mime: MessageBytes,
    pub size: u64,
}
redacted_debug!(
    FfiFeedPage,
    FfiCommitResolution,
    FfiOpenedMessage,
    FfiHistoryItem,
    FfiAttachment
);
#[derive(uniffi::Record)]
pub struct FfiSignedRequest {
    pub body: Vec<u8>,
    pub idempotency_key: String,
    pub clock_unix_ms: u64,
}
#[derive(uniffi::Record)]
pub struct FfiVerificationBundle {
    pub master_key: Vec<u8>,
    pub self_signing_key: Vec<u8>,
    pub request_body: Vec<u8>,
}
#[derive(Clone, uniffi::Record)]
pub struct FfiRoomDeviceSnapshot {
    pub device_checkpoint: Vec<u8>,
    pub native_generation: u64,
    pub host_generation: u64,
    pub device_http_record: Vec<u8>,
    pub marks_generation: u64,
}
redacted_debug!(
    FfiSignedRequest,
    FfiVerificationBundle,
    FfiRoomDeviceSnapshot
);
