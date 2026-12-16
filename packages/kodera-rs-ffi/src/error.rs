use kodera_rs::confidential_records::ConfidentialRecordError;
use kodera_rs::confidential_room::{ConfidentialRoomError, HostVaultError};
use kodera_rs::mobile_vault_envelope::MobileVaultEnvelopeError;
use kodera_rs::{KeyBackupError, NativeCryptoError};

/// Closed, fieldless discriminants: foreign error buffers contain no diagnostic text.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Error)]
pub enum ConfidentialFfiError {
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
    CapsuleBounds,
    InvalidMagic,
    InvalidHeader,
    InvalidPrincipal,
    InvalidEpoch,
    InvalidKdfParameters,
    InvalidEncoding,
    CiphertextTooShort,
    OrganisationMismatch,
    AccountMismatch,
    BackupEpochMismatch,
    InvalidBackupSecret,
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
impl std::fmt::Display for ConfidentialFfiError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            Self::InvalidInput => "InvalidInput",
            Self::Busy => "Busy",
            Self::Closed => "Closed",
            Self::RestoreRequired => "RestoreRequired",
            Self::Context => "Context",
            Self::Storage => "Storage",
            Self::Conflict => "Conflict",
            Self::Crypto => "Crypto",
            Self::Capacity => "Capacity",
            Self::Replay => "Replay",
            Self::EpochMismatch => "EpochMismatch",
            Self::UnauthorisedDevice => "UnauthorisedDevice",
            Self::ScopeMismatch => "ScopeMismatch",
            Self::CapsuleBounds => "CapsuleBounds",
            Self::InvalidMagic => "InvalidMagic",
            Self::InvalidHeader => "InvalidHeader",
            Self::InvalidPrincipal => "InvalidPrincipal",
            Self::InvalidEpoch => "InvalidEpoch",
            Self::InvalidKdfParameters => "InvalidKdfParameters",
            Self::InvalidEncoding => "InvalidEncoding",
            Self::CiphertextTooShort => "CiphertextTooShort",
            Self::OrganisationMismatch => "OrganisationMismatch",
            Self::AccountMismatch => "AccountMismatch",
            Self::BackupEpochMismatch => "BackupEpochMismatch",
            Self::InvalidBackupSecret => "InvalidBackupSecret",
            Self::AuthenticationFailed => "AuthenticationFailed",
            Self::HostCipherUnavailable => "HostCipherUnavailable",
            Self::HostStorageConflict => "HostStorageConflict",
            Self::HostStorageUnavailable => "HostStorageUnavailable",
            Self::HostCallbackFailed => "HostCallbackFailed",
            Self::Cancelled => "Cancelled",
            Self::Quarantined => "Quarantined",
            Self::ReAdmissionRequired => "ReAdmissionRequired",
            Self::CatchUpRequired => "CatchUpRequired",
        })
    }
}
impl std::error::Error for ConfidentialFfiError {}
impl From<uniffi::UnexpectedUniFFICallbackError> for ConfidentialFfiError {
    fn from(_: uniffi::UnexpectedUniFFICallbackError) -> Self {
        Self::HostCallbackFailed
    }
}
impl From<ConfidentialRoomError> for ConfidentialFfiError {
    fn from(error: ConfidentialRoomError) -> Self {
        match error {
            ConfidentialRoomError::InvalidInput => Self::InvalidInput,
            ConfidentialRoomError::Busy => Self::Busy,
            ConfidentialRoomError::Closed => Self::Closed,
            ConfidentialRoomError::RestoreRequired => Self::RestoreRequired,
            ConfidentialRoomError::Context => Self::Context,
            ConfidentialRoomError::Storage => Self::Storage,
            ConfidentialRoomError::Conflict => Self::Conflict,
            ConfidentialRoomError::Crypto => Self::Crypto,
            ConfidentialRoomError::Capacity => Self::Capacity,
            ConfidentialRoomError::Replay => Self::Replay,
            ConfidentialRoomError::EpochMismatch => Self::EpochMismatch,
            ConfidentialRoomError::UnauthorisedDevice => Self::UnauthorisedDevice,
            ConfidentialRoomError::ScopeMismatch => Self::ScopeMismatch,
            ConfidentialRoomError::AuthenticationFailed => Self::AuthenticationFailed,
            ConfidentialRoomError::HostCipherUnavailable => Self::HostCipherUnavailable,
            ConfidentialRoomError::HostStorageConflict => Self::HostStorageConflict,
            ConfidentialRoomError::HostStorageUnavailable => Self::HostStorageUnavailable,
            ConfidentialRoomError::HostCallbackFailed => Self::HostCallbackFailed,
            ConfidentialRoomError::Cancelled => Self::Cancelled,
            ConfidentialRoomError::Quarantined => Self::Quarantined,
            ConfidentialRoomError::ReAdmissionRequired => Self::ReAdmissionRequired,
            ConfidentialRoomError::CatchUpRequired => Self::CatchUpRequired,
        }
    }
}
impl From<KeyBackupError> for ConfidentialFfiError {
    fn from(error: KeyBackupError) -> Self {
        match error {
            KeyBackupError::CapsuleBounds => Self::CapsuleBounds,
            KeyBackupError::InvalidMagic => Self::InvalidMagic,
            KeyBackupError::InvalidHeader => Self::InvalidHeader,
            KeyBackupError::AuthenticationFailed => Self::InvalidBackupSecret,
            KeyBackupError::InvalidPrincipal => Self::InvalidPrincipal,
            KeyBackupError::InvalidEpoch => Self::InvalidEpoch,
            KeyBackupError::InvalidKdfParameters => Self::InvalidKdfParameters,
            KeyBackupError::InvalidEncoding => Self::InvalidEncoding,
            KeyBackupError::CiphertextTooShort => Self::CiphertextTooShort,
            KeyBackupError::OrganisationMismatch => Self::OrganisationMismatch,
            KeyBackupError::AccountMismatch => Self::AccountMismatch,
            KeyBackupError::EpochMismatch => Self::BackupEpochMismatch,
        }
    }
}
impl From<MobileVaultEnvelopeError> for ConfidentialFfiError {
    fn from(error: MobileVaultEnvelopeError) -> Self {
        match error {
            MobileVaultEnvelopeError::InvalidInput => Self::InvalidInput,
            MobileVaultEnvelopeError::Capacity => Self::Capacity,
            MobileVaultEnvelopeError::InvalidMagic => Self::InvalidMagic,
            MobileVaultEnvelopeError::InvalidHeader => Self::InvalidHeader,
            MobileVaultEnvelopeError::ScopeMismatch => Self::ScopeMismatch,
            MobileVaultEnvelopeError::AuthenticationFailed => Self::AuthenticationFailed,
            MobileVaultEnvelopeError::Crypto => Self::Crypto,
        }
    }
}
impl From<NativeCryptoError> for ConfidentialFfiError {
    fn from(error: NativeCryptoError) -> Self {
        match error {
            NativeCryptoError::InvalidInput => Self::InvalidInput,
            NativeCryptoError::ScopeMismatch => Self::ScopeMismatch,
            NativeCryptoError::EpochMismatch => Self::EpochMismatch,
            NativeCryptoError::UnauthorisedDevice => Self::UnauthorisedDevice,
            NativeCryptoError::AuthenticationFailed => Self::AuthenticationFailed,
            NativeCryptoError::Replay => Self::Replay,
            NativeCryptoError::Capacity => Self::Capacity,
            NativeCryptoError::Storage => Self::Storage,
        }
    }
}
impl From<ConfidentialRecordError> for ConfidentialFfiError {
    fn from(error: ConfidentialRecordError) -> Self {
        match error {
            ConfidentialRecordError::InvalidInput => Self::InvalidInput,
            ConfidentialRecordError::Capacity => Self::Capacity,
            ConfidentialRecordError::InvalidMagic => Self::InvalidMagic,
            ConfidentialRecordError::InvalidHeader => Self::InvalidHeader,
            ConfidentialRecordError::ScopeMismatch => Self::ScopeMismatch,
            ConfidentialRecordError::AuthenticationFailed => Self::AuthenticationFailed,
            ConfidentialRecordError::Crypto => Self::Crypto,
        }
    }
}
impl From<HostVaultError> for ConfidentialFfiError {
    fn from(error: HostVaultError) -> Self {
        match error {
            HostVaultError::CipherUnavailable => Self::HostCipherUnavailable,
            HostVaultError::StorageConflict => Self::HostStorageConflict,
            HostVaultError::StorageUnavailable => Self::HostStorageUnavailable,
            HostVaultError::CallbackFailed => Self::HostCallbackFailed,
            HostVaultError::Cancelled => Self::Cancelled,
            HostVaultError::CommittedDuringAbort => Self::Quarantined,
        }
    }
}
impl From<ConfidentialFfiError> for HostVaultError {
    fn from(error: ConfidentialFfiError) -> Self {
        match error {
            ConfidentialFfiError::HostCipherUnavailable => Self::CipherUnavailable,
            ConfidentialFfiError::HostStorageConflict => Self::StorageConflict,
            ConfidentialFfiError::HostStorageUnavailable => Self::StorageUnavailable,
            ConfidentialFfiError::Cancelled => Self::Cancelled,
            ConfidentialFfiError::Quarantined => Self::CommittedDuringAbort,
            _ => Self::CallbackFailed,
        }
    }
}
pub(crate) type Result<T> = std::result::Result<T, ConfidentialFfiError>;
