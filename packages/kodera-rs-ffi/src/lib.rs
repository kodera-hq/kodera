//! Synchronous, bounded confidential vault and MLS room boundary (FFI-ADR-0002).
//! Only procedural-macro scaffolding owns ABI conversions; handwritten Rust is safe.
#![deny(unsafe_code)]

macro_rules! redacted_debug {
    ($($name:ty),+ $(,)?) => { $(impl std::fmt::Debug for $name {
        fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
            f.write_str(concat!(stringify!($name), "([redacted])"))
        }
    })+ };
}

mod boundary;
mod callback;
mod device;
mod error;
mod room;
mod secrets;
mod types;

pub use boundary::*;
pub use callback::HostVaultCallback;
pub use device::*;
pub use error::ConfidentialFfiError;
pub use room::ConfidentialRoomActor;
pub use secrets::{BackupSecretInput, HostSecretInput, MessageBytes};
pub use types::*;

uniffi::setup_scaffolding!("kodera_crypto");

#[cfg(test)]
mod tests;
