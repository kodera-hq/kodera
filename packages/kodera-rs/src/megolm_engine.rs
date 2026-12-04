//! Real Megolm encryption with authenticated application scope, explicit rekeying and replay bounds.

use std::collections::{BTreeSet, HashSet};
use std::fmt;

use vodozemac::megolm::{
    GroupSession, InboundGroupSession, MegolmMessage, SessionConfig, SessionKey,
};

use crate::{NativeCryptoError, NativeRoomScope, MAX_NATIVE_MESSAGE_BYTES};

const MAX_EPOCH_MESSAGES: usize = 4096;
const MAX_EPOCHS: usize = 4096;

struct ZeroizingBuf(Vec<u8>);

impl Drop for ZeroizingBuf {
    fn drop(&mut self) {
        for byte in &mut self.0 {
            *byte = std::hint::black_box(0);
        }
        std::hint::black_box(self.0.as_slice());
    }
}

#[cfg(any(
    test,
    all(
        feature = "browser-bindings",
        target_arch = "wasm32",
        target_os = "unknown"
    )
))]
struct ZeroizingPickleKey([u8; 32]);

#[cfg(any(
    test,
    all(
        feature = "browser-bindings",
        target_arch = "wasm32",
        target_os = "unknown"
    )
))]
impl Drop for ZeroizingPickleKey {
    fn drop(&mut self) {
        for byte in &mut self.0 {
            *byte = std::hint::black_box(0);
        }
        let _ = std::hint::black_box(&self.0);
    }
}

#[cfg(any(
    test,
    all(
        feature = "browser-bindings",
        target_arch = "wasm32",
        target_os = "unknown"
    )
))]
fn fresh_salted_pickle_key(
    pickle_key: &[u8; 32],
) -> Result<(String, ZeroizingPickleKey), NativeCryptoError> {
    let mut salt = [0u8; 16];
    getrandom::fill(&mut salt).map_err(|_| NativeCryptoError::Storage)?;
    let derived = crate::hkdf_sha256::<32>(&salt, pickle_key, b"kodera-megolm-pickle-salt-v2\0")
        .map_err(|_| NativeCryptoError::AuthenticationFailed)?;
    let mut salt_hex = String::with_capacity(32);
    for b in salt {
        use std::fmt::Write;
        let _ = write!(&mut salt_hex, "{b:02x}");
    }
    for byte in &mut salt {
        *byte = std::hint::black_box(0);
    }
    Ok((salt_hex, ZeroizingPickleKey(derived)))
}

#[cfg(any(
    test,
    all(
        feature = "browser-bindings",
        target_arch = "wasm32",
        target_os = "unknown"
    )
))]
fn parse_salted_pickle<'a>(
    encoded: &'a str,
    pickle_key: &[u8; 32],
) -> Result<(&'a str, ZeroizingPickleKey), NativeCryptoError> {
    let rest = encoded
        .strip_prefix("v2:")
        .ok_or(NativeCryptoError::InvalidInput)?;
    if rest.len() <= 33 || rest.as_bytes().get(32) != Some(&b':') {
        return Err(NativeCryptoError::InvalidInput);
    }
    let hex_part = &rest[..32];
    let body = &rest[33..];
    // Build the salt from the decoded hex pairs, in order, rejecting the first non lower-case
    // hex pair exactly as before.
    let nibble = |b: u8| match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        _ => None,
    };
    let mut decoded = Vec::with_capacity(16);
    for pair in hex_part.as_bytes().chunks_exact(2) {
        match (nibble(pair[0]), nibble(pair[1])) {
            (Some(hi), Some(lo)) => decoded.push((hi << 4) | lo),
            _ => return Err(NativeCryptoError::InvalidInput),
        }
    }
    let salt = <[u8; 16]>::try_from(decoded.as_slice());
    for byte in &mut decoded {
        *byte = std::hint::black_box(0);
    }
    let mut salt = salt.map_err(|_| NativeCryptoError::InvalidInput)?;
    let derived = crate::hkdf_sha256::<32>(&salt, pickle_key, b"kodera-megolm-pickle-salt-v2\0")
        .map_err(|_| NativeCryptoError::AuthenticationFailed)?;
    for byte in &mut salt {
        *byte = std::hint::black_box(0);
    }
    Ok((body, ZeroizingPickleKey(derived)))
}

/// A sensitive room key. It has no plaintext Debug/Display or implicit serialization.
pub struct MegolmEpochKey {
    scope: NativeRoomScope,
    epoch: u64,
    key: SessionKey,
}

impl fmt::Debug for MegolmEpochKey {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("MegolmEpochKey([redacted])")
    }
}

#[cfg(any(
    test,
    all(
        feature = "browser-bindings",
        target_arch = "wasm32",
        target_os = "unknown"
    )
))]
impl MegolmEpochKey {
    pub(crate) fn session_key_bytes(&self) -> Vec<u8> {
        self.key.to_bytes()
    }

    pub(crate) fn from_session_key(scope: NativeRoomScope, epoch: u64, key: SessionKey) -> Self {
        Self { scope, epoch, key }
    }
}

/// Untrusted transport metadata plus an actual signed Megolm ciphertext.
#[derive(Debug, Clone)]
pub struct MegolmPacket {
    pub scope: NativeRoomScope,
    pub epoch: u64,
    pub session_id: String,
    pub ciphertext: Vec<u8>,
}

/// One software-backed Megolm sending session. Native protected persistence is external.
pub struct MegolmEpochSender {
    scope: NativeRoomScope,
    epoch: u64,
    session: GroupSession,
    messages: usize,
}

impl fmt::Debug for MegolmEpochSender {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("MegolmEpochSender([redacted])")
    }
}

impl MegolmEpochSender {
    pub fn new(scope: NativeRoomScope) -> Self {
        Self {
            scope,
            epoch: 1,
            session: GroupSession::new(SessionConfig::version_1()),
            messages: 0,
        }
    }

    pub fn new_at_epoch(scope: NativeRoomScope, epoch: u64) -> Result<Self, NativeCryptoError> {
        if epoch == 0 || epoch > ((1u64 << 53) - 1) {
            return Err(NativeCryptoError::InvalidInput);
        }
        Ok(Self {
            scope,
            epoch,
            session: GroupSession::new(SessionConfig::version_1()),
            messages: 0,
        })
    }

    pub fn epoch(&self) -> u64 {
        self.epoch
    }

    pub fn session_id(&self) -> String {
        self.session.session_id()
    }

    #[cfg(any(
        test,
        all(
            feature = "browser-bindings",
            target_arch = "wasm32",
            target_os = "unknown"
        )
    ))]
    pub(crate) fn seal_pickle(
        &self,
        pickle_key: &[u8; 32],
    ) -> Result<(u64, u32, String), NativeCryptoError> {
        let (salt_hex, derived) = fresh_salted_pickle_key(pickle_key)?;
        let ct = self.session.pickle().encrypt(&derived.0);
        Ok((
            self.epoch,
            self.messages as u32,
            format!("v2:{salt_hex}:{ct}"),
        ))
    }

    #[cfg(any(
        test,
        all(
            feature = "browser-bindings",
            target_arch = "wasm32",
            target_os = "unknown"
        )
    ))]
    pub(crate) fn restore_pickle(
        scope: NativeRoomScope,
        epoch: u64,
        messages: u32,
        encrypted_pickle: &str,
        pickle_key: &[u8; 32],
    ) -> Result<Self, NativeCryptoError> {
        if epoch == 0 || (messages as usize) > MAX_EPOCH_MESSAGES || encrypted_pickle.len() > 8192 {
            return Err(NativeCryptoError::InvalidInput);
        }
        let (ct, derived) = parse_salted_pickle(encrypted_pickle, pickle_key)?;
        let pickle = vodozemac::megolm::GroupSessionPickle::from_encrypted(ct, &derived.0)
            .map_err(|_| NativeCryptoError::AuthenticationFailed)?;
        Ok(Self {
            scope,
            epoch,
            session: GroupSession::from_pickle(pickle),
            messages: messages as usize,
        })
    }

    pub fn export_key(&self) -> MegolmEpochKey {
        MegolmEpochKey {
            scope: self.scope.clone(),
            epoch: self.epoch,
            key: self.session.session_key(),
        }
    }

    pub fn rotate(&mut self) -> Result<MegolmEpochKey, NativeCryptoError> {
        let next = self
            .epoch
            .checked_add(1)
            .ok_or(NativeCryptoError::Capacity)?;
        let fresh = GroupSession::new(SessionConfig::version_1());
        if fresh.session_id() == self.session.session_id() {
            return Err(NativeCryptoError::AuthenticationFailed);
        }
        self.session = fresh;
        self.epoch = next;
        self.messages = 0;
        Ok(self.export_key())
    }

    pub fn seal(&mut self, plaintext: &[u8]) -> Result<MegolmPacket, NativeCryptoError> {
        if plaintext.len() > MAX_NATIVE_MESSAGE_BYTES {
            return Err(NativeCryptoError::InvalidInput);
        }
        if self.messages == MAX_EPOCH_MESSAGES {
            return Err(NativeCryptoError::Capacity);
        }
        let mut bound = ZeroizingBuf(self.scope.binding());
        bound.0.extend_from_slice(&self.epoch.to_be_bytes());
        bound.0.extend_from_slice(plaintext);
        let ciphertext = self.session.encrypt(&bound.0).to_bytes();
        drop(bound);
        self.messages += 1;
        Ok(MegolmPacket {
            scope: self.scope.clone(),
            epoch: self.epoch,
            session_id: self.session.session_id(),
            ciphertext,
        })
    }
}

/// Receiving state for one authorised sender, supplied with keys over an authenticated channel.
/// Every retained index survives until a fresh epoch key; capacity refuses rather than evicts.
pub struct MegolmEpochReceiver {
    scope: NativeRoomScope,
    epoch: u64,
    session: InboundGroupSession,
    seen: BTreeSet<u32>,
    session_ids: HashSet<String>,
}

impl fmt::Debug for MegolmEpochReceiver {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("MegolmEpochReceiver([redacted])")
    }
}

impl MegolmEpochReceiver {
    pub fn new(scope: NativeRoomScope, key: &MegolmEpochKey) -> Result<Self, NativeCryptoError> {
        if scope != key.scope || key.epoch == 0 {
            return Err(NativeCryptoError::ScopeMismatch);
        }
        let session = InboundGroupSession::new(&key.key, SessionConfig::version_1());
        let session_ids = HashSet::from([session.session_id()]);
        Ok(Self {
            scope,
            epoch: key.epoch,
            session,
            seen: BTreeSet::new(),
            session_ids,
        })
    }

    pub fn epoch(&self) -> u64 {
        self.epoch
    }

    pub fn session_id(&self) -> String {
        self.session.session_id()
    }

    #[cfg(any(
        test,
        all(
            feature = "browser-bindings",
            target_arch = "wasm32",
            target_os = "unknown"
        )
    ))]
    pub(crate) fn seal_pickle(
        &self,
        pickle_key: &[u8; 32],
    ) -> Result<(u64, String, Vec<u32>, Vec<String>), NativeCryptoError> {
        let (salt_hex, derived) = fresh_salted_pickle_key(pickle_key)?;
        let mut ids: Vec<String> = self.session_ids.iter().cloned().collect();
        ids.sort_unstable();
        let ct = self.session.pickle().encrypt(&derived.0);
        Ok((
            self.epoch,
            format!("v2:{salt_hex}:{ct}"),
            self.seen.iter().copied().collect(),
            ids,
        ))
    }

    #[cfg(any(
        test,
        all(
            feature = "browser-bindings",
            target_arch = "wasm32",
            target_os = "unknown"
        )
    ))]
    pub(crate) fn restore_pickle(
        scope: NativeRoomScope,
        epoch: u64,
        encrypted_pickle: &str,
        seen_indices: Vec<u32>,
        session_ids: Vec<String>,
        pickle_key: &[u8; 32],
    ) -> Result<Self, NativeCryptoError> {
        if epoch == 0
            || encrypted_pickle.len() > 8192
            || seen_indices.len() > MAX_EPOCH_MESSAGES
            || session_ids.is_empty()
            || session_ids.len() > MAX_EPOCHS
        {
            return Err(NativeCryptoError::InvalidInput);
        }
        let mut seen = BTreeSet::new();
        for index in seen_indices {
            if !seen.insert(index) {
                return Err(NativeCryptoError::InvalidInput);
            }
        }
        let mut ids = HashSet::with_capacity(session_ids.len());
        for id in session_ids {
            if id.is_empty() || id.len() > 128 || !ids.insert(id) {
                return Err(NativeCryptoError::InvalidInput);
            }
        }
        let (ct, derived) = parse_salted_pickle(encrypted_pickle, pickle_key)?;
        let pickle = vodozemac::megolm::InboundGroupSessionPickle::from_encrypted(ct, &derived.0)
            .map_err(|_| NativeCryptoError::AuthenticationFailed)?;
        let session = InboundGroupSession::from_pickle(pickle);
        if !ids.contains(&session.session_id()) {
            return Err(NativeCryptoError::AuthenticationFailed);
        }
        Ok(Self {
            scope,
            epoch,
            session,
            seen,
            session_ids: ids,
        })
    }

    #[cfg(any(
        test,
        all(
            feature = "browser-bindings",
            target_arch = "wasm32",
            target_os = "unknown"
        )
    ))]
    pub(crate) fn can_install_session(&self, sid: &str) -> Result<(), NativeCryptoError> {
        if self.session_ids.len() >= MAX_EPOCHS {
            return Err(NativeCryptoError::Capacity);
        }
        if self.session_ids.contains(sid) {
            return Err(NativeCryptoError::Replay);
        }
        Ok(())
    }

    pub fn install_key(&mut self, key: &MegolmEpochKey) -> Result<(), NativeCryptoError> {
        if key.scope != self.scope {
            return Err(NativeCryptoError::ScopeMismatch);
        }
        if key.epoch <= self.epoch {
            return Err(NativeCryptoError::EpochMismatch);
        }
        if self.session_ids.len() == MAX_EPOCHS {
            return Err(NativeCryptoError::Capacity);
        }
        let session = InboundGroupSession::new(&key.key, SessionConfig::version_1());
        if self.session_ids.contains(&session.session_id()) {
            return Err(NativeCryptoError::Replay);
        }
        self.session_ids.insert(session.session_id());
        self.session = session;
        self.epoch = key.epoch;
        self.seen.clear();
        Ok(())
    }

    pub fn open(&mut self, packet: &MegolmPacket) -> Result<Vec<u8>, NativeCryptoError> {
        if packet.scope != self.scope {
            return Err(NativeCryptoError::ScopeMismatch);
        }
        if packet.epoch != self.epoch {
            return Err(NativeCryptoError::EpochMismatch);
        }
        if packet.session_id != self.session.session_id()
            || packet.ciphertext.len() > MAX_NATIVE_MESSAGE_BYTES + 1024
        {
            return Err(NativeCryptoError::AuthenticationFailed);
        }
        let message = MegolmMessage::from_bytes(&packet.ciphertext)
            .map_err(|_| NativeCryptoError::AuthenticationFailed)?;
        let decrypted = self
            .session
            .decrypt(&message)
            .map_err(|_| NativeCryptoError::AuthenticationFailed)?;
        let message_index = decrypted.message_index;
        let decrypted_buf = ZeroizingBuf(decrypted.plaintext);
        let mut binding = self.scope.binding();
        binding.extend_from_slice(&self.epoch.to_be_bytes());
        if !decrypted_buf.0.starts_with(&binding) {
            return Err(NativeCryptoError::ScopeMismatch);
        }
        if self.seen.contains(&message_index) {
            return Err(NativeCryptoError::Replay);
        }
        if self.seen.len() == MAX_EPOCH_MESSAGES {
            return Err(NativeCryptoError::Capacity);
        }
        let plaintext = &decrypted_buf.0[binding.len()..];
        if plaintext.len() > MAX_NATIVE_MESSAGE_BYTES {
            return Err(NativeCryptoError::InvalidInput);
        }
        self.seen.insert(message_index);
        Ok(plaintext.to_vec())
    }
}

#[cfg(feature = "openmls-engine")]
impl MegolmEpochKey {
    /// Encrypt the sensitive Megolm key inside its authenticated MLS room.
    pub fn seal_to_mls(
        &self,
        mls: &mut crate::OpenMlsSession,
    ) -> Result<crate::MlsCiphertextEnvelope, NativeCryptoError> {
        if mls.scope() != &self.scope {
            return Err(NativeCryptoError::ScopeMismatch);
        }
        let key = tls_codec::SecretVLBytes::new(self.key.to_bytes());
        let prefix = b"kodera-megolm-key-v1:\0";
        let mut plaintext = Vec::with_capacity(prefix.len() + 8 + key.as_slice().len());
        plaintext.extend_from_slice(prefix);
        plaintext.extend_from_slice(&self.epoch.to_be_bytes());
        plaintext.extend_from_slice(key.as_slice());
        let plaintext = tls_codec::SecretVLBytes::new(plaintext);
        mls.seal(plaintext.as_slice())
    }

    /// Require the expected sender from the trusted room-key distribution policy.
    /// Validates the payload inside the staged MLS transaction so a malformed or
    /// mis-typed payload never consumes the MLS ratchet.
    pub fn open_from_mls(
        mls: &mut crate::OpenMlsSession,
        envelope: &crate::MlsCiphertextEnvelope,
        expected_sender: &crate::Ed25519PublicKey,
    ) -> Result<Self, NativeCryptoError> {
        if &envelope.sender_device_key != expected_sender {
            return Err(NativeCryptoError::UnauthorisedDevice);
        }
        let scope = mls.scope().clone();
        mls.open_validated(envelope, |plaintext| {
            let prefix = b"kodera-megolm-key-v1:\0";
            if !plaintext.starts_with(prefix) || plaintext.len() < prefix.len() + 8 {
                return Err(NativeCryptoError::InvalidInput);
            }
            let epoch = u64::from_be_bytes(
                plaintext[prefix.len()..prefix.len() + 8]
                    .try_into()
                    .map_err(|_| NativeCryptoError::InvalidInput)?,
            );
            if epoch == 0 {
                return Err(NativeCryptoError::InvalidInput);
            }
            let key = SessionKey::from_bytes(&plaintext[prefix.len() + 8..])
                .map_err(|_| NativeCryptoError::AuthenticationFailed)?;
            Ok(Self { scope, epoch, key })
        })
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

    #[test]
    fn real_ratchet_rekeys_and_refuses_tampering_replay_scope_and_old_epoch() {
        let mut sender = MegolmEpochSender::new(scope(1));
        let old_key = sender.export_key();
        let mut receiver = MegolmEpochReceiver::new(scope(1), &old_key).unwrap();
        let a = sender.seal(b"first confidential message").unwrap();
        let b = sender.seal(b"second confidential message").unwrap();
        assert!(!a.ciphertext.windows(5).any(|part| part == b"first"));
        let mut bad = a.clone();
        let end = bad.ciphertext.len() - 1;
        bad.ciphertext[end] ^= 1;
        assert_eq!(
            receiver.open(&bad),
            Err(NativeCryptoError::AuthenticationFailed)
        );
        assert_eq!(receiver.open(&b).unwrap(), b"second confidential message");
        assert_eq!(receiver.open(&a).unwrap(), b"first confidential message");
        assert_eq!(receiver.open(&a), Err(NativeCryptoError::Replay));
        let next_key = sender.rotate().unwrap();
        receiver.install_key(&next_key).unwrap();
        assert_eq!(receiver.open(&a), Err(NativeCryptoError::EpochMismatch));
        assert_eq!(
            receiver.install_key(&old_key),
            Err(NativeCryptoError::EpochMismatch)
        );
        let current = sender
            .seal(b"after a fresh cryptographic session key")
            .unwrap();
        let mut old_receiver = MegolmEpochReceiver::new(scope(1), &old_key).unwrap();
        let mut relabelled = current.clone();
        relabelled.epoch = 1;
        relabelled.session_id = a.session_id;
        assert_eq!(
            old_receiver.open(&relabelled),
            Err(NativeCryptoError::AuthenticationFailed)
        );
        let mut wrong_scope = current.clone();
        wrong_scope.scope = scope(2);
        assert_eq!(
            receiver.open(&wrong_scope),
            Err(NativeCryptoError::ScopeMismatch)
        );
        assert_eq!(
            receiver.open(&current).unwrap(),
            b"after a fresh cryptographic session key"
        );
        assert!(format!("{old_key:?}").contains("[redacted]"));
    }

    #[test]
    fn relabelling_a_real_key_never_rebinds_scope_or_reuses_an_old_ratchet_epoch() {
        let mut sender = MegolmEpochSender::new(scope(1));
        let mut old = sender.export_key();
        let mut receiver = MegolmEpochReceiver::new(scope(1), &old).unwrap();
        let next = sender.rotate().unwrap();
        receiver.install_key(&next).unwrap();
        old.epoch = next.epoch + 1;
        assert_eq!(
            receiver.can_install_session(&receiver.session_id()),
            Err(NativeCryptoError::Replay)
        );
        assert_eq!(receiver.install_key(&old), Err(NativeCryptoError::Replay));
        assert_eq!(receiver.epoch(), next.epoch);
        let mut relabelled_key = sender.export_key();
        relabelled_key.scope = scope(2);
        let mut foreign = MegolmEpochReceiver::new(scope(2), &relabelled_key).unwrap();
        let message = sender
            .seal(b"the scope is inside the signed ciphertext")
            .unwrap();
        let mut changed = message.clone();
        changed.scope = scope(2);
        assert_eq!(
            foreign.open(&changed),
            Err(NativeCryptoError::ScopeMismatch)
        );
        assert_eq!(
            receiver.open(&message).unwrap(),
            b"the scope is inside the signed ciphertext"
        );
    }

    #[cfg(feature = "openmls-engine")]
    #[test]
    fn actual_megolm_key_delivery_is_encrypted_inside_its_mls_room_and_sender_policy() {
        use crate::{OpenMlsMember, OpenMlsSession};
        let a = OpenMlsMember::new(b"public-key-owner").unwrap();
        let b = OpenMlsMember::new(b"public-key-recipient").unwrap();
        let roster = HashSet::from([a.device_key(), b.device_key()]);
        let owner = a.device_key();
        let mut mls_a: OpenMlsSession = a.create(scope(1)).unwrap();
        mls_a.replace_authorised_roster(roster.clone()).unwrap();
        let welcome = mls_a
            .add_member(b.key_package(), &b.device_key())
            .unwrap()
            .welcome
            .unwrap();
        let mut mls_b = b.join(scope(1), &welcome, roster).unwrap();
        let mut sender = MegolmEpochSender::new(scope(1));
        let encrypted_key = sender.export_key().seal_to_mls(&mut mls_a).unwrap();
        assert!(MegolmEpochKey::open_from_mls(&mut mls_b, &encrypted_key, &[9; 32]).is_err());
        let delivered = MegolmEpochKey::open_from_mls(&mut mls_b, &encrypted_key, &owner).unwrap();
        let mut receiver = MegolmEpochReceiver::new(scope(1), &delivered).unwrap();
        assert_eq!(
            receiver
                .open(&sender.seal(b"protected key distribution").unwrap())
                .unwrap(),
            b"protected key distribution"
        );
        let rotated_key = sender.rotate().unwrap().seal_to_mls(&mut mls_a).unwrap();
        let delivered = MegolmEpochKey::open_from_mls(&mut mls_b, &rotated_key, &owner).unwrap();
        receiver.install_key(&delivered).unwrap();
        assert_eq!(
            receiver.open(&sender.seal(b"fresh key").unwrap()).unwrap(),
            b"fresh key"
        );
    }

    #[test]
    fn encrypted_pickle_persistence_preserves_sender_ratchet_and_receiver_replay_sets() {
        let pickle_key = [0x5au8; 32];
        let mut sender = MegolmEpochSender::new(scope(3));
        let key = sender.export_key();
        let mut receiver = MegolmEpochReceiver::new(scope(3), &key).unwrap();
        let first = sender.seal(b"before restart").unwrap();
        assert_eq!(receiver.open(&first).unwrap(), b"before restart");

        let (s_ep, s_msgs, s_pickle) = sender.seal_pickle(&pickle_key).unwrap();
        let (_, _, s_pickle_2) = sender.seal_pickle(&pickle_key).unwrap();
        assert_ne!(s_pickle, s_pickle_2);
        let (r_ep, r_pickle, seen, s_ids) = receiver.seal_pickle(&pickle_key).unwrap();
        let (_, r_pickle_2, _, _) = receiver.seal_pickle(&pickle_key).unwrap();
        assert_ne!(r_pickle, r_pickle_2);
        assert!(
            MegolmEpochSender::restore_pickle(scope(3), s_ep, s_msgs, &s_pickle, &[0u8; 32])
                .is_err()
        );
        assert!(MegolmEpochReceiver::restore_pickle(
            scope(3),
            r_ep,
            &r_pickle,
            seen.clone(),
            s_ids.clone(),
            &[0u8; 32]
        )
        .is_err());

        let mut restored_sender =
            MegolmEpochSender::restore_pickle(scope(3), s_ep, s_msgs, &s_pickle, &pickle_key)
                .unwrap();
        let mut restored_receiver = MegolmEpochReceiver::restore_pickle(
            scope(3),
            r_ep,
            &r_pickle,
            seen,
            s_ids,
            &pickle_key,
        )
        .unwrap();
        assert_eq!(
            restored_receiver.open(&first),
            Err(NativeCryptoError::Replay)
        );
        let second = restored_sender.seal(b"after restart").unwrap();
        assert_eq!(restored_receiver.open(&second).unwrap(), b"after restart");

        let mut replacement = MegolmEpochSender::new_at_epoch(scope(3), 5).unwrap();
        assert_eq!(replacement.epoch(), 5);
        let raw_sk = replacement.export_key().session_key_bytes();
        let rebuilt =
            MegolmEpochKey::from_session_key(scope(3), 5, SessionKey::from_bytes(&raw_sk).unwrap());
        restored_receiver.install_key(&rebuilt).unwrap();
        assert_eq!(
            restored_receiver
                .open(&replacement.seal(b"post-removal epoch 5").unwrap())
                .unwrap(),
            b"post-removal epoch 5"
        );
    }
}
