//! RFC 9420 group operations backed by OpenMLS, with staged state on every refusal boundary.

use std::collections::HashSet;
use std::fmt;

use openmls::prelude::*;
use openmls_basic_credential::SignatureKeyPair;
use openmls_rust_crypto::OpenMlsRustCrypto;
use openmls_traits::OpenMlsProvider;
use tls_codec::{Deserialize as _, Serialize as _};

use crate::{
    CoreError, CryptoAlgorithm, Ed25519PublicKey, MlsCiphertextEnvelope, MlsGroupSession,
    NativeCryptoError, NativeRoomScope, MAX_NATIVE_MESSAGE_BYTES,
};

#[cfg(test)]
mod provider_generation_tests;

mod session;
pub use session::{
    DurableMlsAccess, DurableMlsAuthority, DurableMlsBinding, DurableMlsCacheHandoff,
    DurableMlsCapability, DurableMlsChange, DurableMlsCommitMarker, DurableMlsCommitObligation,
    DurableMlsCommitResolution, DurableMlsDelivery, DurableMlsEnvelopeKind, DurableMlsError,
    DurableMlsIncoming, DurableMlsInitialCursor, DurableMlsLogicalId, DurableMlsOutcome,
    DurableMlsPendingSend, DurableMlsReadItem, DurableMlsReadObligation, DurableMlsRequest,
    DurableMlsRetirement, DurableMlsRoom, DurableMlsRoster, DurableMlsStore, DurableMlsWrite,
    SealedDurableMlsRoom,
};
mod persistence;
pub use persistence::SealedMlsState;
mod device;
mod relay_statement;
#[cfg(feature = "native-crypto")]
pub(crate) use device::PreparedInitialRoomWrite;
pub use device::{
    InitialMlsRoomWrite, MlsDeviceScope, MlsDeviceStore, MlsDeviceStoreError,
    MlsDeviceWrappingKeys, MlsDeviceWrite, OpenMlsDevice, PendingMlsPackageId, PendingMlsWelcome,
    PreparedMlsKeyPackage, SealedMlsDeviceState, MAX_SEALED_MLS_DEVICE_BYTES,
};
pub use relay_statement::{
    build_verification_statement, RelayAlgorithm, RelayId, RelayStatement, SignedRelayRequest,
};
#[cfg(feature = "native-crypto")]
pub(crate) use relay_statement::{sign_room_relay_request, RoomRelayStatement};

const SUITE: Ciphersuite = Ciphersuite::MLS_128_DHKEMX25519_AES128GCM_SHA256_Ed25519;
const MAX_MEMBERS: usize = 128;
const MAX_STORAGE_BYTES: usize = 16 * 1024 * 1024;
const MAX_HANDSHAKE_BYTES: usize = 256 * 1024;

fn failed<T>(_: T) -> NativeCryptoError {
    NativeCryptoError::AuthenticationFailed
}

// Both authenticated restore paths must validate the decoded signer binding
// before entering the concrete private possession-sign operation.
fn checked_possession_signature(
    signer: &SignatureKeyPair,
    expected: &Ed25519PublicKey,
    challenge: &[u8],
) -> Result<Vec<u8>, NativeCryptoError> {
    if signer.signature_scheme() != SUITE.signature_algorithm() || signer.public() != expected {
        return Err(NativeCryptoError::AuthenticationFailed);
    }
    possession_signature(signer, challenge)
}

// Only the checked helper calls this leaf in production. The observer records
// entry to the real signer call, never a substitute implementation or key data.
fn possession_signature(
    signer: &SignatureKeyPair,
    challenge: &[u8],
) -> Result<Vec<u8>, NativeCryptoError> {
    #[cfg(test)]
    possession_observation::record_call();
    openmls_traits::signatures::Signer::sign(signer, challenge).map_err(failed)
}

#[cfg(test)]
mod possession_observation {
    use std::cell::Cell;
    use std::marker::PhantomData;
    use std::rc::Rc;

    std::thread_local! {
        static CALLS: Cell<Option<u32>> = const { Cell::new(None) };
    }

    // Rc's marker prevents this synchronous thread-local scope from moving to
    // another thread. Drop also disarms it while unwinding a failed assertion.
    pub(super) struct Scope {
        _same_thread: PhantomData<Rc<()>>,
    }

    impl Scope {
        pub(super) fn start() -> Self {
            CALLS.with(|calls| {
                assert!(calls.get().is_none(), "nested possession observation");
                calls.set(Some(0));
            });
            Self {
                _same_thread: PhantomData,
            }
        }

        pub(super) fn calls(&self) -> u32 {
            CALLS.with(|calls| calls.get().expect("active possession observation"))
        }
    }

    pub(super) fn record_call() {
        CALLS.with(|calls| {
            if let Some(count) = calls.get() {
                calls.set(Some(count.checked_add(1).expect("possession call bound")));
            }
        });
    }

    impl Drop for Scope {
        fn drop(&mut self) {
            CALLS.with(|calls| calls.set(None));
        }
    }

    #[test]
    fn observation_disarms_on_unwind_and_rejects_nested_capture() {
        let outcome = std::panic::catch_unwind(|| {
            let scope = Scope::start();
            record_call();
            assert_eq!(scope.calls(), 1);
            panic!("public observation unwind control");
        });
        assert!(outcome.is_err());
        let scope = Scope::start();
        assert_eq!(scope.calls(), 0);
        assert!(std::panic::catch_unwind(Scope::start).is_err());
        record_call();
        assert_eq!(scope.calls(), 1);
    }
}

/// Ephemeral software credentials and one real HPKE key package. This does not attest hardware.
pub struct OpenMlsMember {
    provider: OpenMlsRustCrypto,
    signer: SignatureKeyPair,
    credential: CredentialWithKey,
    key_package: Vec<u8>,
}

impl fmt::Debug for OpenMlsMember {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("OpenMlsMember([redacted])")
    }
}

impl OpenMlsMember {
    pub fn new(public_device_identity: &[u8]) -> Result<Self, NativeCryptoError> {
        if public_device_identity.is_empty() || public_device_identity.len() > 128 {
            return Err(NativeCryptoError::InvalidInput);
        }
        let provider = OpenMlsRustCrypto::default();
        let signer = SignatureKeyPair::new(SUITE.signature_algorithm()).map_err(failed)?;
        signer.store(provider.storage()).map_err(failed)?;
        let credential = CredentialWithKey {
            credential: BasicCredential::new(public_device_identity.to_vec()).into(),
            signature_key: signer.public().into(),
        };
        let package = KeyPackage::builder()
            .build(SUITE, &provider, &signer, credential.clone())
            .map_err(failed)?;
        let key_package = package
            .key_package()
            .tls_serialize_detached()
            .map_err(failed)?;
        Ok(Self {
            provider,
            signer,
            credential,
            key_package,
        })
    }

    pub fn device_key(&self) -> Ed25519PublicKey {
        self.signer
            .public()
            .try_into()
            .expect("the selected ciphersuite uses 32-byte Ed25519 keys")
    }

    pub fn key_package(&self) -> &[u8] {
        &self.key_package
    }

    pub fn create(self, scope: NativeRoomScope) -> Result<OpenMlsSession, NativeCryptoError> {
        let config = MlsGroupCreateConfig::builder()
            .ciphersuite(SUITE)
            .use_ratchet_tree_extension(true)
            .max_past_epochs(0)
            .build();
        let group = MlsGroup::new_with_group_id(
            &self.provider,
            &self.signer,
            &config,
            GroupId::from_slice(&scope.binding()),
            self.credential.clone(),
        )
        .map_err(failed)?;
        let authorised = HashSet::from([self.device_key()]);
        Ok(OpenMlsSession {
            scope,
            provider: self.provider,
            signer: self.signer,
            group,
            authorised,
        })
    }

    /// The caller obtains this roster from its trusted membership/device admission boundary.
    pub fn join(
        self,
        scope: NativeRoomScope,
        welcome: &[u8],
        authorised: HashSet<Ed25519PublicKey>,
    ) -> Result<OpenMlsSession, NativeCryptoError> {
        if welcome.is_empty()
            || welcome.len() > MAX_HANDSHAKE_BYTES
            || authorised.is_empty()
            || authorised.len() > MAX_MEMBERS
            || !authorised.contains(&self.device_key())
        {
            return Err(NativeCryptoError::InvalidInput);
        }
        let input = MlsMessageIn::tls_deserialize_exact(welcome).map_err(failed)?;
        let MlsMessageBodyIn::Welcome(welcome) = input.extract() else {
            return Err(NativeCryptoError::InvalidInput);
        };
        let config = MlsGroupJoinConfig::builder()
            .use_ratchet_tree_extension(true)
            .max_past_epochs(0)
            .build();
        let group = StagedWelcome::new_from_welcome(&self.provider, &config, welcome, None)
            .map_err(failed)?
            .into_group(&self.provider)
            .map_err(failed)?;
        if group.ciphersuite() != SUITE {
            return Err(NativeCryptoError::AuthenticationFailed);
        }
        if group.group_id().as_slice() != scope.binding() {
            return Err(NativeCryptoError::ScopeMismatch);
        }
        let session = OpenMlsSession {
            scope,
            provider: self.provider,
            signer: self.signer,
            group,
            authorised,
        };
        session.check_members(&session.group)?;
        Ok(session)
    }
}

/// Closed domain labels permitted for 32-byte RFC 9420 epoch secret export.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum MlsExporterDomain {
    /// LiveKit `SFrame v1` / `KSM1` media transform epoch root (`"kodera-livekit-media-v1"`).
    LiveKitMediaV1,
    /// Collaborative document `KDE1` Yjs AEAD epoch root (`"kodera-docs-collab-v1"`).
    DocsCollabV1,
}

impl MlsExporterDomain {
    pub fn parse(label: &str) -> Result<Self, NativeCryptoError> {
        match label {
            "kodera-livekit-media-v1" => Ok(Self::LiveKitMediaV1),
            "kodera-docs-collab-v1" => Ok(Self::DocsCollabV1),
            _ => Err(NativeCryptoError::InvalidInput),
        }
    }

    pub fn label(&self) -> &'static str {
        match self {
            Self::LiveKitMediaV1 => "kodera-livekit-media-v1",
            Self::DocsCollabV1 => "kodera-docs-collab-v1",
        }
    }
}

/// Serialized real MLS commit and optional encrypted welcome, not an epoch counter command.
#[derive(Debug, Clone)]
pub struct MlsCommitBundle {
    pub commit: Vec<u8>,
    pub welcome: Option<Vec<u8>>,
    pub epoch: u64,
}

/// An RFC 9420 session with an encrypted checkpoint boundary. Hosts still own
/// durable storage, independent rollback fences, OS key management and IPC.
pub struct OpenMlsSession {
    scope: NativeRoomScope,
    provider: OpenMlsRustCrypto,
    signer: SignatureKeyPair,
    group: MlsGroup,
    authorised: HashSet<Ed25519PublicKey>,
}

impl fmt::Debug for OpenMlsSession {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("OpenMlsSession([redacted])")
    }
}

fn drain_crypto_provider(provider: &OpenMlsRustCrypto) {
    let mut map = provider
        .storage()
        .values
        .write()
        .unwrap_or_else(|e| e.into_inner());
    for (key, value) in map.drain() {
        drop(tls_codec::SecretVLBytes::new(key));
        drop(tls_codec::SecretVLBytes::new(value));
    }
}

struct StagedProviderGuard(Option<OpenMlsRustCrypto>);

impl StagedProviderGuard {
    fn provider(&self) -> &OpenMlsRustCrypto {
        self.0.as_ref().expect("staged provider present")
    }

    fn take(mut self) -> OpenMlsRustCrypto {
        self.0.take().expect("staged provider present")
    }
}

impl Drop for StagedProviderGuard {
    fn drop(&mut self) {
        if let Some(provider) = &self.0 {
            drain_crypto_provider(provider);
        }
    }
}

impl Drop for OpenMlsSession {
    fn drop(&mut self) {
        drain_crypto_provider(&self.provider);
    }
}

impl OpenMlsSession {
    pub fn scope(&self) -> &NativeRoomScope {
        &self.scope
    }
    pub fn epoch(&self) -> u64 {
        self.group.epoch().as_u64()
    }

    /// Export a domain-separated 32-byte secret bound to this room and current MLS epoch.
    ///
    /// No key may be exported while any admitted group leaf has been revoked from
    /// the current authorised roster.
    pub fn export_epoch_secret(
        &self,
        domain: MlsExporterDomain,
    ) -> Result<zeroize::Zeroizing<Vec<u8>>, NativeCryptoError> {
        if !self.authorised.contains(&self.device_key()) {
            return Err(NativeCryptoError::UnauthorisedDevice);
        }
        self.check_members(&self.group)?;
        let mut context = self.scope.binding();
        context.extend_from_slice(&self.epoch().to_be_bytes());
        self.group
            .export_secret(self.provider.crypto(), domain.label(), &context, 32)
            .map(zeroize::Zeroizing::new)
            .map_err(failed)
    }

    /// Export the 32-byte LiveKit key material for this room and current MLS epoch.
    ///
    /// Callers must replace their media key after every accepted commit, erase old
    /// key material, and use a frame-encryption provider with authenticated sender
    /// identity and unique nonces. This exporter alone does not encrypt media.
    /// No key may be exported while an admitted group leaf has been revoked.
    pub fn export_media_key(&self) -> Result<zeroize::Zeroizing<Vec<u8>>, NativeCryptoError> {
        self.export_epoch_secret(MlsExporterDomain::LiveKitMediaV1)
    }

    #[cfg(any(
        feature = "native-crypto",
        test,
        all(
            feature = "browser-bindings",
            target_arch = "wasm32",
            target_os = "unknown"
        )
    ))]
    pub(crate) fn group_member_keys(&self) -> Result<Vec<Ed25519PublicKey>, NativeCryptoError> {
        if self.group.members().count() > MAX_MEMBERS {
            return Err(NativeCryptoError::Capacity);
        }
        self.group
            .members()
            .map(|member| {
                member
                    .signature_key
                    .as_slice()
                    .try_into()
                    .map_err(|_| NativeCryptoError::UnauthorisedDevice)
            })
            .collect()
    }

    #[cfg(any(
        feature = "native-crypto",
        test,
        all(
            feature = "browser-bindings",
            target_arch = "wasm32",
            target_os = "unknown"
        )
    ))]
    pub(crate) fn ensure_live_members(&self) -> Result<(), NativeCryptoError> {
        if !self.authorised.contains(&self.device_key()) {
            return Err(NativeCryptoError::UnauthorisedDevice);
        }
        self.check_members(&self.group)
    }

    #[cfg(any(
        feature = "native-crypto",
        test,
        all(
            feature = "browser-bindings",
            target_arch = "wasm32",
            target_os = "unknown"
        )
    ))]
    pub(crate) fn sign_session_statement(
        &self,
        statement: &[u8],
    ) -> Result<Vec<u8>, NativeCryptoError> {
        if !self.authorised.contains(&self.device_key()) {
            return Err(NativeCryptoError::UnauthorisedDevice);
        }
        checked_possession_signature(&self.signer, &self.device_key(), statement)
    }
    pub fn device_key(&self) -> Ed25519PublicKey {
        self.signer
            .public()
            .try_into()
            .expect("the selected ciphersuite uses 32-byte Ed25519 keys")
    }

    /// Missing local authority fails closed, including if the caller ignores the error.
    pub fn replace_authorised_roster(
        &mut self,
        authorised: HashSet<Ed25519PublicKey>,
    ) -> Result<(), NativeCryptoError> {
        if authorised.is_empty()
            || authorised.len() > MAX_MEMBERS
            || !authorised.contains(&self.device_key())
        {
            self.authorised.clear();
            return Err(NativeCryptoError::UnauthorisedDevice);
        }
        self.authorised = authorised;
        Ok(())
    }

    fn check_members(&self, group: &MlsGroup) -> Result<(), NativeCryptoError> {
        if group.members().count() > MAX_MEMBERS
            || group.members().any(|member| {
                let key: Result<Ed25519PublicKey, _> = member.signature_key.as_slice().try_into();
                !key.is_ok_and(|key| self.authorised.contains(&key))
            })
        {
            return Err(NativeCryptoError::UnauthorisedDevice);
        }
        Ok(())
    }

    /// Stage a bounded copy of the provider store, load its real MLS state and only
    /// publish it after the entire authenticated operation succeeds. No test-util
    /// cloning or plaintext diagnostic feature is enabled in the dependencies.
    fn transaction<T>(
        &mut self,
        operation: impl FnOnce(&Self, &OpenMlsRustCrypto, &mut MlsGroup) -> Result<T, NativeCryptoError>,
    ) -> Result<T, NativeCryptoError> {
        let staged_guard = StagedProviderGuard(Some(OpenMlsRustCrypto::default()));
        {
            let values = self
                .provider
                .storage()
                .values
                .read()
                .map_err(|_| NativeCryptoError::Storage)?;
            let size = values.iter().try_fold(0usize, |total, (key, value)| {
                total.checked_add(key.len())?.checked_add(value.len())
            });
            if !size.is_some_and(|size| size <= MAX_STORAGE_BYTES) {
                return Err(NativeCryptoError::Capacity);
            }
            *staged_guard
                .provider()
                .storage()
                .values
                .write()
                .map_err(|_| NativeCryptoError::Storage)? = values.clone();
        }
        let mut staged_group =
            MlsGroup::load(staged_guard.provider().storage(), self.group.group_id())
                .map_err(|_| NativeCryptoError::Storage)?
                .ok_or(NativeCryptoError::Storage)?;
        let result = operation(self, staged_guard.provider(), &mut staged_group)?;
        let old_provider = std::mem::replace(&mut self.provider, staged_guard.take());
        drain_crypto_provider(&old_provider);
        self.group = staged_group;
        Ok(result)
    }

    pub fn add_member(
        &mut self,
        key_package: &[u8],
        expected_key: &Ed25519PublicKey,
    ) -> Result<MlsCommitBundle, NativeCryptoError> {
        self.add_members(&[(key_package, *expected_key)])
    }

    pub fn add_members(
        &mut self,
        additions: &[(&[u8], Ed25519PublicKey)],
    ) -> Result<MlsCommitBundle, NativeCryptoError> {
        if additions.is_empty() || additions.len() > MAX_MEMBERS {
            return Err(NativeCryptoError::InvalidInput);
        }
        let own_key = self.device_key();
        if !self.authorised.contains(&own_key)
            || self
                .group
                .members()
                .count()
                .checked_add(additions.len())
                .map_or(true, |total| total > MAX_MEMBERS)
        {
            return Err(NativeCryptoError::UnauthorisedDevice);
        }
        let existing: HashSet<Vec<u8>> = self
            .group
            .members()
            .map(|member| member.signature_key.clone())
            .collect();
        let mut seen = HashSet::with_capacity(additions.len());
        for (key_package, expected_key) in additions {
            if key_package.is_empty() || key_package.len() > 16_384 || !seen.insert(*expected_key) {
                return Err(NativeCryptoError::InvalidInput);
            }
            if expected_key == &own_key
                || !self.authorised.contains(expected_key)
                || existing.contains(expected_key.as_slice())
            {
                return Err(NativeCryptoError::UnauthorisedDevice);
            }
        }
        self.transaction(|own, provider, group| {
            own.check_members(group)?;
            let previous = group.epoch().as_u64();
            let mut packages = Vec::with_capacity(additions.len());
            for (raw_package, expected_key) in additions {
                let package = KeyPackageIn::tls_deserialize_exact(raw_package)
                    .map_err(failed)?
                    .validate(provider.crypto(), ProtocolVersion::Mls10)
                    .map_err(failed)?;
                if package.ciphersuite() != SUITE || package.last_resort() {
                    return Err(NativeCryptoError::AuthenticationFailed);
                }
                if package.leaf_node().signature_key().as_slice() != expected_key {
                    return Err(NativeCryptoError::UnauthorisedDevice);
                }
                packages.push(package);
            }
            let (commit, welcome, _) = group
                .add_members(provider, &own.signer, &packages)
                .map_err(failed)?;
            let commit = commit.tls_serialize_detached().map_err(failed)?;
            let welcome = welcome.tls_serialize_detached().map_err(failed)?;
            group.merge_pending_commit(provider).map_err(failed)?;
            if previous.checked_add(1) != Some(group.epoch().as_u64()) {
                return Err(NativeCryptoError::EpochMismatch);
            }
            own.check_members(group)?;
            Ok(MlsCommitBundle {
                commit,
                welcome: Some(welcome),
                epoch: group.epoch().as_u64(),
            })
        })
    }

    pub fn rotate(&mut self) -> Result<MlsCommitBundle, NativeCryptoError> {
        self.transaction(|own, provider, group| {
            own.check_members(group)?;
            let previous = group.epoch().as_u64();
            let commit = group
                .self_update(provider, &own.signer, LeafNodeParameters::default())
                .map_err(failed)?
                .into_commit()
                .tls_serialize_detached()
                .map_err(failed)?;
            group.merge_pending_commit(provider).map_err(failed)?;
            if previous.checked_add(1) != Some(group.epoch().as_u64()) {
                return Err(NativeCryptoError::EpochMismatch);
            }
            Ok(MlsCommitBundle {
                commit,
                welcome: None,
                epoch: group.epoch().as_u64(),
            })
        })
    }

    /// First replace the trusted roster to revoke the device. Encryption remains
    /// blocked while a revoked member still holds a leaf in the current group.
    pub fn remove_member(
        &mut self,
        key: &Ed25519PublicKey,
    ) -> Result<MlsCommitBundle, NativeCryptoError> {
        self.remove_members(std::slice::from_ref(key))
    }

    /// Remove every revoked leaf for a bounded set of devices in one Commit.
    /// This also permits recovery when a restored group has several revoked peers.
    pub fn remove_members(
        &mut self,
        keys: &[Ed25519PublicKey],
    ) -> Result<MlsCommitBundle, NativeCryptoError> {
        if keys.is_empty() || keys.len() > MAX_MEMBERS {
            return Err(NativeCryptoError::InvalidInput);
        }
        let own_key = self.device_key();
        if !self.authorised.contains(&own_key)
            || keys
                .iter()
                .any(|key| key == &own_key || self.authorised.contains(key))
        {
            return Err(NativeCryptoError::UnauthorisedDevice);
        }
        let mut seen = HashSet::new();
        let mut indices = Vec::new();
        for key in keys {
            if !seen.insert(*key) {
                return Err(NativeCryptoError::InvalidInput);
            }
            let before = indices.len();
            indices.extend(
                self.group
                    .members()
                    .filter(|member| member.signature_key.as_slice() == key)
                    .map(|member| member.index),
            );
            if indices.len() == before {
                return Err(NativeCryptoError::InvalidInput);
            }
        }
        if indices.len() > MAX_MEMBERS {
            return Err(NativeCryptoError::Capacity);
        }
        self.transaction(|own, provider, group| {
            let (commit, _, _) = group
                .remove_members(provider, &own.signer, &indices)
                .map_err(failed)?;
            let commit = commit.tls_serialize_detached().map_err(failed)?;
            group.merge_pending_commit(provider).map_err(failed)?;
            own.check_members(group)?;
            Ok(MlsCommitBundle {
                commit,
                welcome: None,
                epoch: group.epoch().as_u64(),
            })
        })
    }

    pub fn apply_commit(&mut self, bytes: &[u8]) -> Result<(), NativeCryptoError> {
        if bytes.is_empty() || bytes.len() > MAX_HANDSHAKE_BYTES {
            return Err(NativeCryptoError::InvalidInput);
        }
        self.transaction(|own, provider, group| {
            let before = group.epoch().as_u64();
            let message = MlsMessageIn::tls_deserialize_exact(bytes)
                .map_err(failed)?
                .try_into_protocol_message()
                .map_err(failed)?;
            let processed = group.process_message(provider, message).map_err(failed)?;
            let Sender::Member(index) = processed.sender() else {
                return Err(NativeCryptoError::UnauthorisedDevice);
            };
            let member = group
                .member_at(*index)
                .ok_or(NativeCryptoError::UnauthorisedDevice)?;
            let key: Ed25519PublicKey =
                member.signature_key.as_slice().try_into().map_err(failed)?;
            if !own.authorised.contains(&key) {
                return Err(NativeCryptoError::UnauthorisedDevice);
            }
            let ProcessedMessageContent::StagedCommitMessage(commit) = processed.into_content()
            else {
                return Err(NativeCryptoError::InvalidInput);
            };
            group
                .merge_staged_commit(provider, *commit)
                .map_err(failed)?;
            if before.checked_add(1) != Some(group.epoch().as_u64()) {
                return Err(NativeCryptoError::EpochMismatch);
            }
            own.check_members(group)
        })
    }

    pub fn seal(&mut self, plaintext: &[u8]) -> Result<MlsCiphertextEnvelope, NativeCryptoError> {
        if plaintext.len() > MAX_NATIVE_MESSAGE_BYTES {
            return Err(NativeCryptoError::InvalidInput);
        }
        self.transaction(|own, provider, group| {
            if !own.authorised.contains(&own.device_key()) {
                return Err(NativeCryptoError::UnauthorisedDevice);
            }
            own.check_members(group)?;
            group.set_aad(own.scope.binding());
            let ciphertext = group
                .create_message(provider, &own.signer, plaintext)
                .map_err(failed)?
                .tls_serialize_detached()
                .map_err(failed)?;
            Ok(MlsCiphertextEnvelope {
                algorithm: CryptoAlgorithm::OpenMlsDraft,
                channel_id: own.scope.room(),
                epoch: group.epoch().as_u64(),
                sender_device_key: own.device_key(),
                ciphertext,
            })
        })
    }

    pub fn open(&mut self, envelope: &MlsCiphertextEnvelope) -> Result<Vec<u8>, NativeCryptoError> {
        self.open_validated(envelope, |plaintext| Ok(plaintext.to_vec()))
    }

    pub(crate) fn open_validated<T>(
        &mut self,
        envelope: &MlsCiphertextEnvelope,
        validate: impl FnOnce(&[u8]) -> Result<T, NativeCryptoError>,
    ) -> Result<T, NativeCryptoError> {
        if envelope.algorithm != CryptoAlgorithm::OpenMlsDraft
            || envelope.channel_id != self.scope.room()
        {
            return Err(NativeCryptoError::ScopeMismatch);
        }
        if envelope.epoch != self.epoch() {
            return Err(NativeCryptoError::EpochMismatch);
        }
        if !self.authorised.contains(&envelope.sender_device_key) {
            return Err(NativeCryptoError::UnauthorisedDevice);
        }
        if envelope.ciphertext.is_empty()
            || envelope.ciphertext.len() > MAX_NATIVE_MESSAGE_BYTES + 16_384
        {
            return Err(NativeCryptoError::InvalidInput);
        }
        self.transaction(|own, provider, group| {
            let input =
                MlsMessageIn::tls_deserialize_exact(&envelope.ciphertext).map_err(failed)?;
            if input.wire_format() != WireFormat::PrivateMessage {
                return Err(NativeCryptoError::InvalidInput);
            }
            let message = input.try_into_protocol_message().map_err(failed)?;
            let processed = group.process_message(provider, message).map_err(failed)?;
            if processed.aad() != own.scope.binding()
                || processed.epoch().as_u64() != envelope.epoch
            {
                return Err(NativeCryptoError::ScopeMismatch);
            }
            let Sender::Member(index) = processed.sender() else {
                return Err(NativeCryptoError::UnauthorisedDevice);
            };
            let member = group
                .member_at(*index)
                .ok_or(NativeCryptoError::UnauthorisedDevice)?;
            if member.signature_key.as_slice() != envelope.sender_device_key {
                return Err(NativeCryptoError::UnauthorisedDevice);
            }
            let ProcessedMessageContent::ApplicationMessage(application) = processed.into_content()
            else {
                return Err(NativeCryptoError::InvalidInput);
            };
            let secret = tls_codec::SecretVLBytes::new(application.into_bytes());
            if secret.as_slice().len() > MAX_NATIVE_MESSAGE_BYTES {
                return Err(NativeCryptoError::InvalidInput);
            }
            validate(secret.as_slice())
        })
    }
}

impl MlsGroupSession for OpenMlsSession {
    fn current_epoch(&self) -> u64 {
        self.epoch()
    }
    fn seal_application_message(
        &mut self,
        plaintext: &[u8],
    ) -> Result<MlsCiphertextEnvelope, CoreError> {
        self.seal(plaintext).map_err(|_| CoreError::CryptoFailure)
    }
    fn open_application_message(
        &mut self,
        envelope: &MlsCiphertextEnvelope,
    ) -> Result<Vec<u8>, CoreError> {
        self.open(envelope).map_err(|_| CoreError::CryptoFailure)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{OrganisationId, UuidV7};

    fn scope(index: u8) -> NativeRoomScope {
        NativeRoomScope::new(
            OrganisationId::parse("00000000-0000-4000-8000-000000000001").unwrap(),
            UuidV7::from_parts(1000, [index; 10]),
        )
    }

    fn pair() -> (OpenMlsSession, OpenMlsSession) {
        let alice = OpenMlsMember::new(b"public-device-a").unwrap();
        let bob = OpenMlsMember::new(b"public-device-b").unwrap();
        let roster = HashSet::from([alice.device_key(), bob.device_key()]);
        let key = bob.device_key();
        let mut a = alice.create(scope(1)).unwrap();
        a.replace_authorised_roster(roster.clone()).unwrap();
        let welcome = a
            .add_member(bob.key_package(), &key)
            .unwrap()
            .welcome
            .unwrap();
        let b = bob.join(scope(1), &welcome, roster).unwrap();
        (a, b)
    }

    #[test]
    fn actual_welcome_application_authentication_commit_and_epoch_rekey() {
        let (mut a, mut b) = pair();
        let first = a.seal(b"MLS confidential message").unwrap();
        assert!(!first
            .ciphertext
            .windows(12)
            .any(|part| part == b"confidential"));
        let mut corrupt = first.clone();
        let last = corrupt.ciphertext.len() - 1;
        corrupt.ciphertext[last] ^= 1;
        assert!(b.open(&corrupt).is_err());
        assert_eq!(b.open(&first).unwrap(), b"MLS confidential message");
        assert!(b.open(&first).is_err());
        let before = a.epoch();
        let rotated = a.rotate().unwrap();
        assert_eq!(a.epoch(), before + 1);
        let current = a.seal(b"new HPKE update-path secrets").unwrap();
        assert_eq!(b.open(&current), Err(NativeCryptoError::EpochMismatch));
        let mut tampered = rotated.commit.clone();
        let end = tampered.len() - 1;
        tampered[end] ^= 1;
        assert!(b.apply_commit(&tampered).is_err());
        assert_eq!(b.epoch(), before);
        b.apply_commit(&rotated.commit).unwrap();
        assert_eq!(b.open(&current).unwrap(), b"new HPKE update-path secrets");
        assert_eq!(b.open(&first), Err(NativeCryptoError::EpochMismatch));
        assert!(b.apply_commit(&rotated.commit).is_err());
    }

    #[test]
    fn metadata_scope_and_roster_refusals_do_not_burn_the_real_message() {
        let (mut a, mut b) = pair();
        let message = a
            .seal(b"only the authenticated sender owns this message")
            .unwrap();
        let mut corrupt = message.clone();
        corrupt.sender_device_key = b.device_key();
        assert_eq!(b.open(&corrupt), Err(NativeCryptoError::UnauthorisedDevice));
        corrupt = message.clone();
        corrupt.channel_id = scope(2).room();
        assert_eq!(b.open(&corrupt), Err(NativeCryptoError::ScopeMismatch));
        assert_eq!(
            b.open(&message).unwrap(),
            b"only the authenticated sender owns this message"
        );
        b.replace_authorised_roster(HashSet::from([b.device_key()]))
            .unwrap();
        assert_eq!(
            b.open(&a.seal(b"revoked sender").unwrap()),
            Err(NativeCryptoError::UnauthorisedDevice)
        );
        assert_eq!(
            b.seal(b"must not encrypt to the revoked member"),
            Err(NativeCryptoError::UnauthorisedDevice)
        );
    }

    #[test]
    fn a_removed_member_cannot_read_fresh_group_secrets() {
        let (mut a, mut b) = pair();
        let before = a.epoch();
        a.replace_authorised_roster(HashSet::from([a.device_key()]))
            .unwrap();
        let removed = a.remove_member(&b.device_key()).unwrap();
        assert_eq!(removed.epoch, before + 1);
        let current = a.seal(b"after membership removal").unwrap();
        let mut relabelled = current;
        relabelled.epoch = b.epoch();
        assert!(b.open(&relabelled).is_err());
    }

    #[test]
    fn media_exporter_agrees_across_members_and_rotates_only_after_valid_commit() {
        let (mut a, mut b) = pair();
        let before = a.export_media_key().unwrap();
        assert_eq!(before.len(), 32);
        assert_eq!(before, b.export_media_key().unwrap());
        assert_eq!(before, a.export_media_key().unwrap());
        let rotated = a.rotate().unwrap();
        let after = a.export_media_key().unwrap();
        assert_ne!(before, after);
        assert_eq!(before, b.export_media_key().unwrap());
        let mut corrupt = rotated.commit.clone();
        let end = corrupt.len() - 1;
        corrupt[end] ^= 1;
        assert!(b.apply_commit(&corrupt).is_err());
        assert_eq!(before, b.export_media_key().unwrap());
        b.apply_commit(&rotated.commit).unwrap();
        assert_eq!(after, b.export_media_key().unwrap());
        assert!(b.apply_commit(&rotated.commit).is_err());
        assert_eq!(after, b.export_media_key().unwrap());
    }

    #[test]
    fn media_exporter_refuses_stale_roster_until_removal_rekeys_the_group() {
        let (mut a, mut b) = pair();
        let before = b.export_media_key().unwrap();
        a.replace_authorised_roster(HashSet::from([a.device_key()]))
            .unwrap();
        assert_eq!(
            a.export_media_key(),
            Err(NativeCryptoError::UnauthorisedDevice)
        );
        a.remove_member(&b.device_key()).unwrap();
        assert_ne!(a.export_media_key().unwrap(), before);
        assert_eq!(b.export_media_key().unwrap(), before);
        assert_eq!(
            b.replace_authorised_roster(HashSet::new()),
            Err(NativeCryptoError::UnauthorisedDevice)
        );
        assert_eq!(
            b.export_media_key(),
            Err(NativeCryptoError::UnauthorisedDevice)
        );
    }

    #[test]
    fn a_cryptographically_valid_welcome_cannot_change_the_admitted_ciphersuite() {
        let alice = OpenMlsMember::new(b"public-device-a").unwrap();
        let bob = OpenMlsMember::new(b"public-device-b").unwrap();
        let suite = Ciphersuite::MLS_128_DHKEMX25519_CHACHA20POLY1305_SHA256_Ed25519;
        let package = KeyPackage::builder()
            .build(suite, &bob.provider, &bob.signer, bob.credential.clone())
            .unwrap();
        let config = MlsGroupCreateConfig::builder()
            .ciphersuite(suite)
            .use_ratchet_tree_extension(true)
            .build();
        let mut group = MlsGroup::new_with_group_id(
            &alice.provider,
            &alice.signer,
            &config,
            GroupId::from_slice(&scope(1).binding()),
            alice.credential.clone(),
        )
        .unwrap();
        let (_, welcome, _) = group
            .add_members(
                &alice.provider,
                &alice.signer,
                &[package.key_package().clone()],
            )
            .unwrap();
        let welcome = welcome.tls_serialize_detached().unwrap();
        let roster = HashSet::from([alice.device_key(), bob.device_key()]);
        assert!(matches!(
            bob.join(scope(1), &welcome, roster),
            Err(NativeCryptoError::AuthenticationFailed)
        ));
    }

    #[test]
    fn exporter_domains_are_strictly_separated_and_multi_member_add_agrees_across_all_peers() {
        let alice = OpenMlsMember::new(b"public-device-a").unwrap();
        let bob = OpenMlsMember::new(b"public-device-b").unwrap();
        let carol = OpenMlsMember::new(b"public-device-c").unwrap();
        let roster = HashSet::from([alice.device_key(), bob.device_key(), carol.device_key()]);
        let bob_key = bob.device_key();
        let carol_key = carol.device_key();
        let mut a = alice.create(scope(7)).unwrap();
        a.replace_authorised_roster(roster.clone()).unwrap();
        let bundle = a
            .add_members(&[
                (bob.key_package(), bob_key),
                (carol.key_package(), carol_key),
            ])
            .unwrap();
        assert_eq!(bundle.epoch, 1);
        let welcome = bundle.welcome.unwrap();
        let b = bob.join(scope(7), &welcome, roster.clone()).unwrap();
        let c = carol.join(scope(7), &welcome, roster).unwrap();

        let a_media = a
            .export_epoch_secret(MlsExporterDomain::LiveKitMediaV1)
            .unwrap();
        let a_collab = a
            .export_epoch_secret(MlsExporterDomain::DocsCollabV1)
            .unwrap();
        assert_eq!(a_media.len(), 32);
        assert_eq!(a_collab.len(), 32);
        assert_ne!(a_media, a_collab);
        assert_eq!(a_media, a.export_media_key().unwrap());
        assert_eq!(
            a_media,
            b.export_epoch_secret(MlsExporterDomain::LiveKitMediaV1)
                .unwrap()
        );
        assert_eq!(
            a_collab,
            c.export_epoch_secret(MlsExporterDomain::DocsCollabV1)
                .unwrap()
        );
        assert_eq!(
            MlsExporterDomain::parse("kodera-unknown-v1"),
            Err(NativeCryptoError::InvalidInput)
        );
    }
}
