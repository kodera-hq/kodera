//! Ephemeral bridge qualification only; no application or persistence API.
//!
//! UniFFI generates unsafe ABI exports and buffer ownership conversions here.
//! This separate crate is the sole first-party exception for that bridge code;
//! the crypto core retains `#![forbid(unsafe_code)]`. Handwritten adapters remain
//! safe Rust. See FFI-ADR-0001 for the review boundary and proposed CI checks.

#![deny(unsafe_code)]

use kodera_rs::{
    MegolmEpochReceiver, MegolmEpochSender, NativeCryptoError, NativeRoomScope, OpenMlsMember,
    OrganisationId, UuidV7, Zeroizing,
};

uniffi::setup_scaffolding!();

/// Rust plaintext stays protected until UniFFI serializes it into its ABI buffer.
pub struct Plaintext(Zeroizing<Vec<u8>>);

uniffi::custom_type!(Plaintext, Vec<u8>, {
    lower: |value| value.0.to_vec(),
    try_lift: |value| Ok(Plaintext(Zeroizing::new(value))),
});

/// Only public data and the caller's plaintext leave the probe; never private keys.
#[derive(uniffi::Record)]
pub struct CryptoProbe {
    pub device_public_key: Vec<u8>,
    pub ciphertext: Vec<u8>,
    pub decrypted: Plaintext,
}

#[derive(Debug, PartialEq, Eq, uniffi::Error)]
pub enum BridgeError {
    InvalidInput,
    CryptoFailure,
}

impl std::fmt::Display for BridgeError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            Self::InvalidInput => "invalid probe input",
            Self::CryptoFailure => "crypto probe failed",
        })
    }
}

impl std::error::Error for BridgeError {}

impl From<NativeCryptoError> for BridgeError {
    fn from(error: NativeCryptoError) -> Self {
        match error {
            NativeCryptoError::InvalidInput => Self::InvalidInput,
            _ => Self::CryptoFailure,
        }
    }
}

/// Create fresh software credentials and round-trip one scoped Megolm message.
/// The synthetic scope is fixed; this probe never grants membership or retains state.
#[uniffi::export]
pub fn crypto_probe(plaintext: Vec<u8>) -> Result<CryptoProbe, BridgeError> {
    let plaintext = Zeroizing::new(plaintext);
    if plaintext.len() > kodera_rs::MAX_NATIVE_MESSAGE_BYTES {
        return Err(BridgeError::InvalidInput);
    }
    let device = OpenMlsMember::new(b"kodera-ffi-spike")?;
    let organisation = OrganisationId::parse("00000000-0000-4000-8000-000000000001")
        .map_err(|_| BridgeError::CryptoFailure)?;
    let scope = NativeRoomScope::new(organisation, UuidV7::from_parts(1, [0; 10]));
    let mut sender = MegolmEpochSender::new(scope.clone());
    let mut receiver = MegolmEpochReceiver::new(scope, &sender.export_key())?;
    let packet = sender.seal(&plaintext)?;
    let decrypted = receiver.open(&packet)?;
    Ok(CryptoProbe {
        device_public_key: device.device_key().to_vec(),
        ciphertext: packet.ciphertext,
        decrypted: Plaintext(decrypted),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use uniffi::{LiftReturn, Lower, RustCallStatus};

    // Exercise the generated C ABI, including lowering, status and return lifting,
    // rather than calling crypto_probe directly. These converters own each buffer once.
    fn through_scaffolding(plaintext: Vec<u8>) -> Result<CryptoProbe, BridgeError> {
        let input = <Vec<u8> as Lower<UniFfiTag>>::lower(plaintext);
        let mut status = RustCallStatus::default();
        let output = uniffi_kodera_rs_ffi_fn_func_crypto_probe(input, &mut status);
        <Result<CryptoProbe, BridgeError> as LiftReturn<UniFfiTag>>::lift_foreign_return(
            output, status,
        )
    }

    #[test]
    fn scaffolding_round_trips_binary_and_empty_messages() {
        for plaintext in [Vec::new(), vec![0, 255, 1, 128], vec![42; 65_536]] {
            let result = through_scaffolding(plaintext.clone()).expect("probe succeeds");
            assert_eq!(result.device_public_key.len(), 32);
            assert_eq!(*result.decrypted.0, plaintext);
            assert_ne!(result.ciphertext, plaintext);
        }
    }

    #[test]
    fn scaffolding_lifts_typed_errors() {
        assert!(matches!(
            through_scaffolding(vec![0; 65_537]),
            Err(BridgeError::InvalidInput)
        ));
    }

    #[test]
    fn scaffolding_creates_fresh_identities_and_sessions() {
        let first = through_scaffolding(vec![1]).expect("first probe");
        let second = through_scaffolding(vec![1]).expect("second probe");
        assert_ne!(first.device_public_key, second.device_public_key);
        assert_ne!(first.ciphertext, second.ciphertext);
    }

    #[test]
    fn core_keeps_unsafe_forbidden() {
        let core = include_str!("../../kodera-rs/src/lib.rs");
        assert!(core.lines().any(|line| line == "#![forbid(unsafe_code)]"));
    }
}
