use crate::error::{ConfidentialFfiError, Result};
use kodera_rs::Zeroizing;

/// Input-only transport. Lifting never rejects or creates diagnostic strings.
pub struct HostSecretInput(pub(crate) Zeroizing<Vec<u8>>);
pub struct BackupSecretInput(pub(crate) Zeroizing<Vec<u8>>);
pub(crate) struct HostSecret32(pub(crate) Zeroizing<[u8; 32]>);
pub(crate) struct BackupSecret32(pub(crate) Zeroizing<[u8; 32]>);
/// User message bytes remain guarded until foreign serialization takes ownership.
pub struct MessageBytes(pub(crate) Zeroizing<Vec<u8>>);
redacted_debug!(
    HostSecretInput,
    BackupSecretInput,
    HostSecret32,
    BackupSecret32,
    MessageBytes
);

uniffi::custom_type!(HostSecretInput, Vec<u8>, {
    try_lift: |value| Ok(HostSecretInput(Zeroizing::new(value))),
    lower: |value| value.0.to_vec(),
});
uniffi::custom_type!(BackupSecretInput, Vec<u8>, {
    try_lift: |value| Ok(BackupSecretInput(Zeroizing::new(value))),
    lower: |value| value.0.to_vec(),
});
uniffi::custom_type!(MessageBytes, Vec<u8>, {
    try_lift: |value| Ok(MessageBytes(Zeroizing::new(value))),
    lower: |value| value.0.to_vec(),
});
fn fixed(value: Zeroizing<Vec<u8>>) -> Result<Zeroizing<[u8; 32]>> {
    if value.len() != 32 {
        return Err(ConfidentialFfiError::InvalidInput);
    }
    let mut result = Zeroizing::new([0; 32]);
    result.copy_from_slice(&value);
    Ok(result)
}
impl TryFrom<HostSecretInput> for HostSecret32 {
    type Error = ConfidentialFfiError;
    fn try_from(value: HostSecretInput) -> Result<Self> {
        fixed(value.0).map(Self)
    }
}
impl TryFrom<BackupSecretInput> for BackupSecret32 {
    type Error = ConfidentialFfiError;
    fn try_from(value: BackupSecretInput) -> Result<Self> {
        fixed(value.0).map(Self)
    }
}
