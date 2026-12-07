//! Pure-Rust durable state, zeroization wrappers, and `KRI1` / `KDR1` v5 codecs
//! for dedicated confidential room Web Workers (`#![forbid(unsafe_code)]`).

use std::collections::{BTreeMap, BTreeSet, HashSet};

use aes_gcm::{aead::AeadInOut, Aes256Gcm, KeyInit, Nonce, Tag};
use serde_json::json;
use zeroize::Zeroize;

use crate::{
    hkdf_sha256, sha256, Ed25519PublicKey, MegolmEpochReceiver, MegolmEpochSender,
    NativeCryptoError, NativeRoomScope, OpenMlsSession, RelayId, SealedDurableMlsRoom,
    SealedMlsState, UuidV7, MAX_NATIVE_MESSAGE_BYTES, MAX_SEALED_MLS_DEVICE_BYTES,
};

pub(super) const MAX_SAFE_INTEGER: u64 = (1 << 53) - 1;
pub(super) const KWE1_PREFIX_BYTES: usize = 56;
pub(super) const MAX_WORKER_VAULT_BYTES: usize = MAX_SEALED_MLS_DEVICE_BYTES - KWE1_PREFIX_BYTES;
pub(super) const KRI1_HEADER_BYTES: usize = 73;
pub(super) const MAX_KRI1_KMS1_BYTES: usize = 14 * 1024 * 1024;
pub(super) const MAX_KRI1_TOTAL_BYTES: usize = KRI1_HEADER_BYTES + MAX_KRI1_KMS1_BYTES;
pub(super) const MAX_KDR1_TOTAL_BYTES: usize = 17 * 1024 * 1024;
pub(super) const KDR1_MAGIC: &[u8; 4] = b"KDR1";
pub(super) const KDR1_BROWSER_VERSION: u8 = 5;
pub(super) const MAX_MEMBERS: usize = 128;
pub(super) const MAX_SEEN_DIGESTS: usize = 4096;
pub(super) const MAX_MEGOLM_SEEN: usize = 4096;
pub(super) const MAX_KNOWN_MEGOLM_SESSIONS: usize = 8192;
pub(super) const MAX_KEY_PACKAGE_BYTES: usize = 16_384;
pub(super) const MAX_HANDSHAKE_BYTES: usize = 262_144;
pub(super) const MAX_OUTBOX_ITEM_BYTES: usize = 65_536;
pub(super) const MAX_MLS_WIRE_BYTES: usize = MAX_NATIVE_MESSAGE_BYTES + 16_384;
pub(super) const MLS_APP_MSG_PREFIX: &[u8] = b"kodera-mls-app-v1\0";
pub(super) const MLS_MEGOLM_KEY_PREFIX: &[u8] = b"kodera-megolm-key-v2\0";
pub(super) const MEGOLM_INNER_MSG_PREFIX: &[u8] = b"kodera-megolm-msg-v1\0";
pub(super) const MAX_USER_PLAINTEXT_BYTES: usize = MAX_NATIVE_MESSAGE_BYTES - 64;
pub(super) const MAX_UNACKNOWLEDGED_RECEIPTS: usize = 64;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum RoomFailure {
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
}

impl RoomFailure {
    pub(super) const fn as_str(self) -> &'static str {
        match self {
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
        }
    }
}

impl From<NativeCryptoError> for RoomFailure {
    fn from(value: NativeCryptoError) -> Self {
        match value {
            NativeCryptoError::InvalidInput => Self::InvalidInput,
            NativeCryptoError::Capacity => Self::Capacity,
            NativeCryptoError::Storage => Self::Storage,
            NativeCryptoError::Replay => Self::Replay,
            NativeCryptoError::EpochMismatch => Self::EpochMismatch,
            NativeCryptoError::UnauthorisedDevice => Self::UnauthorisedDevice,
            NativeCryptoError::ScopeMismatch => Self::ScopeMismatch,
            NativeCryptoError::AuthenticationFailed => Self::Crypto,
        }
    }
}

pub(super) struct ZeroizingKey(pub(super) [u8; 32]);

impl Drop for ZeroizingKey {
    fn drop(&mut self) {
        self.0.zeroize();
    }
}

pub(super) struct ZeroizingSalt(pub(super) [u8; 16]);

impl Drop for ZeroizingSalt {
    fn drop(&mut self) {
        self.0.zeroize();
    }
}

pub(super) struct ZeroizingVec(pub(super) Vec<u8>);

impl Drop for ZeroizingVec {
    fn drop(&mut self) {
        self.0.zeroize();
    }
}

pub(super) fn hex(bytes: &[u8]) -> String {
    const DIGITS: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(DIGITS[(b >> 4) as usize] as char);
        out.push(DIGITS[(b & 0x0f) as usize] as char);
    }
    out
}

pub(super) fn deterministic_pending_id(request_body: &[u8]) -> Result<RelayId, RoomFailure> {
    let digest = sha256(request_body);
    let mut raw = [0u8; 16];
    raw.copy_from_slice(&digest[0..16]);
    raw[6] = (raw[6] & 0x0f) | 0x40;
    raw[8] = (raw[8] & 0x3f) | 0x80;
    format_uuid_16(&raw)
}

pub(super) fn parse_uuid_v7_or_canonical(text: &str) -> Result<UuidV7, RoomFailure> {
    let raw = parse_uuid_16(text)?;
    UuidV7::from_bytes_checked(raw).map_err(|_| RoomFailure::InvalidInput)
}

pub(super) fn parse_uuid_16(text: &str) -> Result<[u8; 16], RoomFailure> {
    RelayId::parse(text).map_err(RoomFailure::from)?;
    let mut out = [0u8; 16];
    let mut nibble_idx = 0usize;
    let mut high = 0u8;
    for byte in text.bytes() {
        if byte == b'-' {
            continue;
        }
        let val = match byte {
            b'0'..=b'9' => byte - b'0',
            b'a'..=b'f' => byte - b'a' + 10,
            _ => return Err(RoomFailure::InvalidInput),
        };
        if nibble_idx % 2 == 0 {
            high = val;
        } else {
            out[nibble_idx / 2] = (high << 4) | val;
        }
        nibble_idx += 1;
    }
    if nibble_idx != 32 || out == [0u8; 16] {
        return Err(RoomFailure::InvalidInput);
    }
    Ok(out)
}

pub(super) fn format_uuid_16(bytes: &[u8; 16]) -> Result<RelayId, RoomFailure> {
    if bytes == &[0u8; 16] {
        return Err(RoomFailure::InvalidInput);
    }
    let h = hex(bytes);
    let formatted = format!(
        "{}-{}-{}-{}-{}",
        &h[0..8],
        &h[8..12],
        &h[12..16],
        &h[16..20],
        &h[20..32]
    );
    RelayId::parse(&formatted).map_err(RoomFailure::from)
}

pub(super) fn validate_kwe1_identifier(slice_16: &[u8]) -> Result<RelayId, RoomFailure> {
    let raw: [u8; 16] = slice_16.try_into().map_err(|_| RoomFailure::InvalidInput)?;
    let version = raw[6] >> 4;
    let variant = raw[8] >> 6;
    if !(1..=8).contains(&version) || variant != 0b10 {
        return Err(RoomFailure::InvalidInput);
    }
    format_uuid_16(&raw)
}

pub(super) fn verify_own_roster_entry(
    roster: &BTreeMap<RelayId, Ed25519PublicKey>,
    own_device_id: &RelayId,
    own_public_key: &Ed25519PublicKey,
) -> Result<(), RoomFailure> {
    if roster.get(own_device_id) != Some(own_public_key) {
        return Err(RoomFailure::UnauthorisedDevice);
    }
    Ok(())
}

#[derive(Clone)]
pub(super) enum InitialAnchor {
    Creator,
    Welcome {
        epoch: u64,
        sequence: u64,
        envelope: RelayId,
        digest: [u8; 32],
    },
}

pub(super) struct DerivedRoomKeys {
    pub(super) kms1_key: ZeroizingKey,
    pub(super) kdr1_key: ZeroizingKey,
    pub(super) megolm_pickle_key: ZeroizingKey,
}

pub(super) fn derive_room_keys(
    scope: &NativeRoomScope,
    wrapping_seed: &[u8; 32],
) -> Result<DerivedRoomKeys, RoomFailure> {
    let salt = scope.binding();
    let kms1 = hkdf_sha256::<32>(&salt, wrapping_seed, b"kodera-browser-room-kms1-key-v1\0")
        .map_err(|_| RoomFailure::Crypto)?;
    let kdr1 = hkdf_sha256::<32>(&salt, wrapping_seed, b"kodera-browser-room-kdr1-key-v1\0")
        .map_err(|_| RoomFailure::Crypto)?;
    let megolm = hkdf_sha256::<32>(
        &salt,
        wrapping_seed,
        b"kodera-browser-room-megolm-pickle-v1\0",
    )
    .map_err(|_| RoomFailure::Crypto)?;
    Ok(DerivedRoomKeys {
        kms1_key: ZeroizingKey(kms1),
        kdr1_key: ZeroizingKey(kdr1),
        megolm_pickle_key: ZeroizingKey(megolm),
    })
}

pub(super) fn encode_kri1(anchor: &InitialAnchor, kms1: &[u8]) -> Result<Vec<u8>, RoomFailure> {
    if kms1.len() < 36 || kms1.len() > MAX_KRI1_KMS1_BYTES || !kms1.starts_with(b"KMS1") {
        return Err(RoomFailure::InvalidInput);
    }
    let mut out = Vec::with_capacity(KRI1_HEADER_BYTES + kms1.len());
    out.extend_from_slice(b"KRI1");
    match anchor {
        InitialAnchor::Creator => {
            out.push(0);
            out.extend_from_slice(&0u64.to_be_bytes());
            out.extend_from_slice(&0u64.to_be_bytes());
            out.extend_from_slice(&[0u8; 16]);
            out.extend_from_slice(&[0u8; 32]);
        }
        InitialAnchor::Welcome {
            epoch,
            sequence,
            envelope,
            digest,
        } => {
            if *epoch == 0
                || *epoch > MAX_SAFE_INTEGER
                || *sequence == 0
                || *sequence > MAX_SAFE_INTEGER
            {
                return Err(RoomFailure::InvalidInput);
            }
            let uuid_bytes = parse_uuid_16(envelope.as_str())?;
            out.push(1);
            out.extend_from_slice(&epoch.to_be_bytes());
            out.extend_from_slice(&sequence.to_be_bytes());
            out.extend_from_slice(&uuid_bytes);
            out.extend_from_slice(digest);
        }
    }
    out.extend_from_slice(&(kms1.len() as u32).to_be_bytes());
    out.extend_from_slice(kms1);
    Ok(out)
}

pub(super) fn decode_kri1(bytes: &[u8]) -> Result<(InitialAnchor, SealedMlsState), RoomFailure> {
    if bytes.len() < KRI1_HEADER_BYTES + 36
        || bytes.len() > MAX_KRI1_TOTAL_BYTES
        || &bytes[0..4] != b"KRI1"
    {
        return Err(RoomFailure::InvalidInput);
    }
    let epoch = u64::from_be_bytes([
        bytes[5], bytes[6], bytes[7], bytes[8], bytes[9], bytes[10], bytes[11], bytes[12],
    ]);
    let sequence = u64::from_be_bytes([
        bytes[13], bytes[14], bytes[15], bytes[16], bytes[17], bytes[18], bytes[19], bytes[20],
    ]);
    if epoch > MAX_SAFE_INTEGER || sequence > MAX_SAFE_INTEGER {
        return Err(RoomFailure::InvalidInput);
    }
    let uuid_raw: [u8; 16] = bytes[21..37]
        .try_into()
        .map_err(|_| RoomFailure::InvalidInput)?;
    let digest: [u8; 32] = bytes[37..69]
        .try_into()
        .map_err(|_| RoomFailure::InvalidInput)?;
    let kms1_len = u32::from_be_bytes([bytes[69], bytes[70], bytes[71], bytes[72]]) as usize;
    if !(36..=MAX_KRI1_KMS1_BYTES).contains(&kms1_len)
        || KRI1_HEADER_BYTES + kms1_len != bytes.len()
    {
        return Err(RoomFailure::InvalidInput);
    }
    let anchor = match bytes[4] {
        0 => {
            if epoch != 0 || sequence != 0 || uuid_raw != [0u8; 16] || digest != [0u8; 32] {
                return Err(RoomFailure::InvalidInput);
            }
            InitialAnchor::Creator
        }
        1 => {
            if epoch == 0 || sequence == 0 {
                return Err(RoomFailure::InvalidInput);
            }
            let envelope = format_uuid_16(&uuid_raw)?;
            InitialAnchor::Welcome {
                epoch,
                sequence,
                envelope,
                digest,
            }
        }
        _ => return Err(RoomFailure::InvalidInput),
    };
    let sealed =
        SealedMlsState::from_bytes(&bytes[KRI1_HEADER_BYTES..]).map_err(RoomFailure::from)?;
    Ok((anchor, sealed))
}

pub(super) struct RoomBinding {
    pub(super) owner: RelayId,
    pub(super) room: NativeRoomScope,
    pub(super) membership: RelayId,
    pub(super) device_id: RelayId,
}

impl RoomBinding {
    pub(super) fn kdr1_aad(
        &self,
        device_key: &Ed25519PublicKey,
        epoch: u64,
        generation: u64,
    ) -> Vec<u8> {
        let mut aad = b"kodera-browser-durable-room-v5\0".to_vec();
        aad.extend_from_slice(&self.room.binding());
        aad.extend_from_slice(self.owner.as_str().as_bytes());
        aad.extend_from_slice(self.membership.as_str().as_bytes());
        aad.extend_from_slice(self.device_id.as_str().as_bytes());
        aad.extend_from_slice(device_key);
        aad.extend_from_slice(&epoch.to_be_bytes());
        aad.extend_from_slice(&generation.to_be_bytes());
        aad
    }

    pub(super) fn context_json(
        &self,
        device_key: Option<&Ed25519PublicKey>,
        epoch: Option<u64>,
        generation: u64,
    ) -> String {
        json!({
            "version": 1,
            "ownerId": self.owner.as_str(),
            "organisationId": self.room.organisation().as_str(),
            "membershipId": self.membership.as_str(),
            "roomId": self.room.room().to_string(),
            "admittedDeviceId": self.device_id.as_str(),
            "devicePublicKey": device_key.map(|k| hex(k)),
            "epoch": epoch,
            "generation": generation,
        })
        .to_string()
    }
}

pub(super) struct InboundPickleSnapshot {
    pub(super) sender_key: Ed25519PublicKey,
    pub(super) epoch: u64,
    pub(super) pickle: String,
    pub(super) seen_indices: Vec<u32>,
    pub(super) session_ids: Vec<String>,
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) enum ReceiptKind {
    MlsMessage = 1,
    MegolmKey = 2,
    MegolmMessage = 3,
}

pub(super) struct DeliveryReceipt {
    pub(super) kind: ReceiptKind,
    pub(super) sequence: u64,
    pub(super) epoch: u64,
    pub(super) sender_key: Ed25519PublicKey,
    pub(super) digest: [u8; 32],
    pub(super) megolm_epoch: u64,
    pub(super) session_id: String,
    pub(super) plaintext: ZeroizingVec,
}

pub(super) struct PendingOutboundCommit {
    pub(super) id: RelayId,
    pub(super) is_removal: bool,
    pub(super) confirmed_sequence: Option<u64>,
    pub(super) previous_epoch: u64,
    pub(super) epoch: u64,
    pub(super) commit_bytes: Vec<u8>,
    pub(super) welcome_bytes: Option<Vec<u8>>,
    pub(super) request_body: Vec<u8>,
    pub(super) rollback_generation: u64,
    pub(super) rollback_kms1: Vec<u8>,
    pub(super) rollback_roster: BTreeMap<RelayId, Ed25519PublicKey>,
    pub(super) rollback_leaf_directory: BTreeMap<RelayId, Ed25519PublicKey>,
    pub(super) rollback_seen_digests: Vec<[u8; 32]>,
    pub(super) rollback_next_megolm_epoch: u64,
    pub(super) rollback_min_megolm_epochs: BTreeMap<Ed25519PublicKey, u64>,
    pub(super) rollback_known_megolm_sids: BTreeSet<String>,
    pub(super) rollback_outbound_megolm: Option<(u64, u32, String)>,
    pub(super) rollback_inbound_megolm: Vec<InboundPickleSnapshot>,
    /// A confirmed commit still parked behind an unread gap when this commit was
    /// staged. Kept intact, checkpoint included, so that aborting this commit
    /// reinstates it exactly; discarded only once this commit is confirmed.
    pub(super) superseded_parked: Option<Box<PendingOutboundCommit>>,
}

impl PendingOutboundCommit {
    /// Every directory this pending commit (and a superseded parked commit it
    /// carries) may restore; roster updates must not contradict any of them.
    pub(super) fn directories(&self) -> Vec<&BTreeMap<RelayId, Ed25519PublicKey>> {
        let mut out = vec![&self.rollback_roster, &self.rollback_leaf_directory];
        if let Some(parked) = &self.superseded_parked {
            out.push(&parked.rollback_roster);
            out.push(&parked.rollback_leaf_directory);
        }
        out
    }

    /// Wipes the rollback checkpoints this commit holds before it is dropped.
    pub(super) fn wipe(&mut self) {
        let _ = ZeroizingVec(std::mem::take(&mut self.rollback_kms1));
        if let Some(mut parked) = self.superseded_parked.take() {
            parked.wipe();
        }
    }
}

pub(super) struct LiveRoom {
    pub(super) session: OpenMlsSession,
    pub(super) wrapping_seed: ZeroizingKey,
    pub(super) anchor: InitialAnchor,
    pub(super) generation: u64,
    pub(super) last_sequence: u64,
    pub(super) roster: BTreeMap<RelayId, Ed25519PublicKey>,
    pub(super) leaf_directory: BTreeMap<RelayId, Ed25519PublicKey>,
    pub(super) seen_mls_digests: Vec<[u8; 32]>,
    pub(super) next_megolm_sender_epoch: u64,
    pub(super) min_megolm_epoch_by_sender: BTreeMap<Ed25519PublicKey, u64>,
    pub(super) known_megolm_session_ids: BTreeSet<String>,
    pub(super) outbound_megolm: Option<MegolmEpochSender>,
    pub(super) inbound_megolm: BTreeMap<Ed25519PublicKey, MegolmEpochReceiver>,
    pub(super) pending_commit: Option<PendingOutboundCommit>,
    pub(super) unacknowledged_receipts: Vec<DeliveryReceipt>,
}

fn put_u32(out: &mut Vec<u8>, v: u32) {
    out.extend_from_slice(&v.to_be_bytes());
}
fn put_u64(out: &mut Vec<u8>, v: u64) {
    out.extend_from_slice(&v.to_be_bytes());
}
fn put_bytes(out: &mut Vec<u8>, bytes: &[u8]) -> Result<(), RoomFailure> {
    let len = u32::try_from(bytes.len()).map_err(|_| RoomFailure::Capacity)?;
    put_u32(out, len);
    out.extend_from_slice(bytes);
    Ok(())
}

fn len_bytes(bytes: &[u8]) -> Result<usize, RoomFailure> {
    u32::try_from(bytes.len()).map_err(|_| RoomFailure::Capacity)?;
    4usize.checked_add(bytes.len()).ok_or(RoomFailure::Capacity)
}

fn len_directory(dir: &BTreeMap<RelayId, Ed25519PublicKey>) -> Result<usize, RoomFailure> {
    if dir.is_empty() || dir.len() > MAX_MEMBERS * 2 {
        return Err(RoomFailure::Capacity);
    }
    dir.len()
        .checked_mul(16 + 32)
        .and_then(|n| 4usize.checked_add(n))
        .ok_or(RoomFailure::Capacity)
}

fn len_digests(digests: &[[u8; 32]]) -> Result<usize, RoomFailure> {
    if digests.len() > MAX_SEEN_DIGESTS {
        return Err(RoomFailure::Capacity);
    }
    digests
        .len()
        .checked_mul(32)
        .and_then(|n| 4usize.checked_add(n))
        .ok_or(RoomFailure::Capacity)
}

fn len_min_epochs(map: &BTreeMap<Ed25519PublicKey, u64>) -> Result<usize, RoomFailure> {
    if map.len() > MAX_MEMBERS * 2 {
        return Err(RoomFailure::Capacity);
    }
    map.len()
        .checked_mul(32 + 8)
        .and_then(|n| 4usize.checked_add(n))
        .ok_or(RoomFailure::Capacity)
}

fn len_sids(sids: &BTreeSet<String>) -> Result<usize, RoomFailure> {
    if sids.len() > MAX_KNOWN_MEGOLM_SESSIONS {
        return Err(RoomFailure::Capacity);
    }
    let mut total = 4usize;
    for sid in sids {
        total = total
            .checked_add(len_bytes(sid.as_bytes())?)
            .ok_or(RoomFailure::Capacity)?;
    }
    Ok(total)
}

fn len_outbound_pickle(snap: &Option<(u64, u32, String)>) -> Result<usize, RoomFailure> {
    match snap {
        None => Ok(1),
        Some((_, _, pickle)) => 1usize
            .checked_add(8 + 4)
            .and_then(|n| n.checked_add(len_bytes(pickle.as_bytes()).ok()?))
            .ok_or(RoomFailure::Capacity),
    }
}

fn len_inbound_pickles(snaps: &[InboundPickleSnapshot]) -> Result<usize, RoomFailure> {
    if snaps.len() > MAX_MEMBERS {
        return Err(RoomFailure::Capacity);
    }
    let mut total = 4usize;
    for snap in snaps {
        let mut entry = 32usize
            .checked_add(8)
            .and_then(|n| n.checked_add(len_bytes(snap.pickle.as_bytes()).ok()?))
            .ok_or(RoomFailure::Capacity)?;
        let seen_len = snap
            .seen_indices
            .len()
            .checked_mul(4)
            .and_then(|n| 4usize.checked_add(n))
            .ok_or(RoomFailure::Capacity)?;
        entry = entry.checked_add(seen_len).ok_or(RoomFailure::Capacity)?;
        entry = entry.checked_add(4).ok_or(RoomFailure::Capacity)?;
        for sid in &snap.session_ids {
            entry = entry
                .checked_add(len_bytes(sid.as_bytes())?)
                .ok_or(RoomFailure::Capacity)?;
        }
        total = total.checked_add(entry).ok_or(RoomFailure::Capacity)?;
    }
    Ok(total)
}

fn len_pending(pending: &PendingOutboundCommit) -> Result<usize, RoomFailure> {
    let mut total = 16usize + 1;
    total += if pending.confirmed_sequence.is_some() {
        1 + 8
    } else {
        1
    };
    total += 8 + 8;
    total = total
        .checked_add(len_bytes(&pending.commit_bytes)?)
        .ok_or(RoomFailure::Capacity)?;
    total = total
        .checked_add(match &pending.welcome_bytes {
            None => 1,
            Some(w) => 1usize
                .checked_add(len_bytes(w)?)
                .ok_or(RoomFailure::Capacity)?,
        })
        .ok_or(RoomFailure::Capacity)?;
    total = total
        .checked_add(len_bytes(&pending.request_body)?)
        .and_then(|n| n.checked_add(8))
        .and_then(|n| n.checked_add(len_bytes(&pending.rollback_kms1).ok()?))
        .and_then(|n| n.checked_add(len_directory(&pending.rollback_roster).ok()?))
        .and_then(|n| n.checked_add(len_directory(&pending.rollback_leaf_directory).ok()?))
        .and_then(|n| n.checked_add(len_digests(&pending.rollback_seen_digests).ok()?))
        .and_then(|n| n.checked_add(8))
        .and_then(|n| n.checked_add(len_min_epochs(&pending.rollback_min_megolm_epochs).ok()?))
        .and_then(|n| n.checked_add(len_sids(&pending.rollback_known_megolm_sids).ok()?))
        .and_then(|n| n.checked_add(len_outbound_pickle(&pending.rollback_outbound_megolm).ok()?))
        .and_then(|n| n.checked_add(len_inbound_pickles(&pending.rollback_inbound_megolm).ok()?))
        .ok_or(RoomFailure::Capacity)?;
    Ok(total)
}

struct SliceReader<'a>(&'a [u8]);

impl<'a> SliceReader<'a> {
    fn take(&mut self, len: usize) -> Result<&'a [u8], RoomFailure> {
        if self.0.len() < len {
            return Err(RoomFailure::InvalidInput);
        }
        let (head, tail) = self.0.split_at(len);
        self.0 = tail;
        Ok(head)
    }
    fn byte(&mut self) -> Result<u8, RoomFailure> {
        Ok(self.take(1)?[0])
    }
    fn u32(&mut self) -> Result<u32, RoomFailure> {
        let b = self.take(4)?;
        Ok(u32::from_be_bytes([b[0], b[1], b[2], b[3]]))
    }
    fn u64(&mut self) -> Result<u64, RoomFailure> {
        let b = self.take(8)?;
        Ok(u64::from_be_bytes([
            b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7],
        ]))
    }
    fn blob(&mut self, max: usize) -> Result<&'a [u8], RoomFailure> {
        let len = self.u32()? as usize;
        if len > max {
            return Err(RoomFailure::Capacity);
        }
        self.take(len)
    }
}

/// A roster contradicts a binding when it maps the same device ID to another key
/// or the same key to another device ID.
pub(super) fn check_bindings<'a>(
    fresh_roster: &BTreeMap<RelayId, Ed25519PublicKey>,
    maps: impl IntoIterator<Item = &'a BTreeMap<RelayId, Ed25519PublicKey>>,
) -> Result<(), RoomFailure> {
    for map in maps {
        for (id, pk) in map {
            if fresh_roster.get(id).is_some_and(|fresh_pk| fresh_pk != pk) {
                return Err(RoomFailure::UnauthorisedDevice);
            }
            if fresh_roster.iter().any(|(fid, fpk)| fpk == pk && fid != id) {
                return Err(RoomFailure::UnauthorisedDevice);
            }
        }
    }
    Ok(())
}

fn write_pending(plain: &mut Vec<u8>, pending: &PendingOutboundCommit) -> Result<(), RoomFailure> {
    plain.extend_from_slice(&parse_uuid_16(pending.id.as_str())?);
    plain.push(u8::from(pending.is_removal));
    match pending.confirmed_sequence {
        None => plain.push(0),
        Some(cs) => {
            plain.push(1);
            put_u64(plain, cs);
        }
    }
    put_u64(plain, pending.previous_epoch);
    put_u64(plain, pending.epoch);
    put_bytes(plain, &pending.commit_bytes)?;
    match &pending.welcome_bytes {
        None => plain.push(0),
        Some(w) => {
            plain.push(1);
            put_bytes(plain, w)?;
        }
    }
    put_bytes(plain, &pending.request_body)?;
    put_u64(plain, pending.rollback_generation);
    put_bytes(plain, &pending.rollback_kms1)?;
    write_directory(plain, &pending.rollback_roster)?;
    write_directory(plain, &pending.rollback_leaf_directory)?;
    write_digests(plain, &pending.rollback_seen_digests)?;
    put_u64(plain, pending.rollback_next_megolm_epoch);
    write_min_epochs(plain, &pending.rollback_min_megolm_epochs)?;
    write_sids(plain, &pending.rollback_known_megolm_sids)?;
    write_outbound_pickle(plain, &pending.rollback_outbound_megolm)?;
    write_inbound_pickles(plain, &pending.rollback_inbound_megolm)?;
    Ok(())
}

/// Reads one pending commit; `expected_epoch` is the epoch it stages (the
/// durable room epoch for the live pending commit, the staged commit's previous
/// epoch for a superseded parked commit it carries).
fn read_pending(
    r: &mut SliceReader<'_>,
    last_sequence: u64,
    expected_epoch: u64,
) -> Result<PendingOutboundCommit, RoomFailure> {
    let id_raw: [u8; 16] = r
        .take(16)?
        .try_into()
        .map_err(|_| RoomFailure::InvalidInput)?;
    let id = format_uuid_16(&id_raw)?;
    let is_removal = match r.byte()? {
        0 => false,
        1 => true,
        _ => return Err(RoomFailure::InvalidInput),
    };
    let confirmed_sequence = match r.byte()? {
        0 => None,
        1 => {
            let cs = r.u64()?;
            if cs <= last_sequence || cs > MAX_SAFE_INTEGER {
                return Err(RoomFailure::InvalidInput);
            }
            Some(cs)
        }
        _ => return Err(RoomFailure::InvalidInput),
    };
    let previous_epoch = r.u64()?;
    let p_epoch = r.u64()?;
    if p_epoch != expected_epoch || previous_epoch >= p_epoch {
        return Err(RoomFailure::InvalidInput);
    }
    let commit_bytes = r.blob(MAX_HANDSHAKE_BYTES)?.to_vec();
    let welcome_bytes = match r.byte()? {
        0 => None,
        1 => Some(r.blob(MAX_HANDSHAKE_BYTES)?.to_vec()),
        _ => return Err(RoomFailure::InvalidInput),
    };
    let request_body = r.blob(MAX_OUTBOX_ITEM_BYTES)?.to_vec();
    if deterministic_pending_id(&request_body)? != id {
        return Err(RoomFailure::InvalidInput);
    }
    let rollback_generation = r.u64()?;
    let rollback_kms1 = r.blob(MAX_KRI1_KMS1_BYTES)?.to_vec();
    let rollback_roster = read_directory(r)?;
    let rollback_leaf_directory = read_directory(r)?;
    let rollback_seen_digests = read_digests(r)?;
    let rollback_next_megolm_epoch = r.u64()?;
    let rollback_min_megolm_epochs = read_min_epochs(r)?;
    let rollback_known_megolm_sids = read_sids(r)?;
    let rollback_outbound_megolm = read_outbound_pickle(r)?;
    let rollback_inbound_megolm = read_inbound_pickles(r)?;
    Ok(PendingOutboundCommit {
        id,
        is_removal,
        confirmed_sequence,
        previous_epoch,
        epoch: p_epoch,
        commit_bytes,
        welcome_bytes,
        request_body,
        rollback_generation,
        rollback_kms1,
        rollback_roster,
        rollback_leaf_directory,
        rollback_seen_digests,
        rollback_next_megolm_epoch,
        rollback_min_megolm_epochs,
        rollback_known_megolm_sids,
        rollback_outbound_megolm,
        rollback_inbound_megolm,
        superseded_parked: None,
    })
}

fn write_directory(
    out: &mut Vec<u8>,
    dir: &BTreeMap<RelayId, Ed25519PublicKey>,
) -> Result<(), RoomFailure> {
    if dir.is_empty() || dir.len() > MAX_MEMBERS * 2 {
        return Err(RoomFailure::Capacity);
    }
    put_u32(out, dir.len() as u32);
    for (id, pk) in dir {
        out.extend_from_slice(&parse_uuid_16(id.as_str())?);
        out.extend_from_slice(pk);
    }
    Ok(())
}

fn read_directory(
    r: &mut SliceReader<'_>,
) -> Result<BTreeMap<RelayId, Ed25519PublicKey>, RoomFailure> {
    let count = r.u32()? as usize;
    if count == 0 || count > MAX_MEMBERS * 2 {
        return Err(RoomFailure::InvalidInput);
    }
    let mut map = BTreeMap::new();
    let mut keys = HashSet::with_capacity(count);
    for _ in 0..count {
        let id_raw: [u8; 16] = r
            .take(16)?
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput)?;
        let pk: Ed25519PublicKey = r
            .take(32)?
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput)?;
        let id = format_uuid_16(&id_raw)?;
        if !keys.insert(pk) || map.insert(id, pk).is_some() {
            return Err(RoomFailure::InvalidInput);
        }
    }
    Ok(map)
}

fn write_digests(out: &mut Vec<u8>, digests: &[[u8; 32]]) -> Result<(), RoomFailure> {
    if digests.len() > MAX_SEEN_DIGESTS {
        return Err(RoomFailure::Capacity);
    }
    put_u32(out, digests.len() as u32);
    for d in digests {
        out.extend_from_slice(d);
    }
    Ok(())
}

fn read_digests(r: &mut SliceReader<'_>) -> Result<Vec<[u8; 32]>, RoomFailure> {
    let count = r.u32()? as usize;
    if count > MAX_SEEN_DIGESTS {
        return Err(RoomFailure::Capacity);
    }
    let mut out = Vec::with_capacity(count);
    let mut set = HashSet::with_capacity(count);
    for _ in 0..count {
        let d: [u8; 32] = r
            .take(32)?
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput)?;
        if !set.insert(d) {
            return Err(RoomFailure::InvalidInput);
        }
        out.push(d);
    }
    Ok(out)
}

fn write_min_epochs(
    out: &mut Vec<u8>,
    map: &BTreeMap<Ed25519PublicKey, u64>,
) -> Result<(), RoomFailure> {
    if map.len() > MAX_MEMBERS * 2 {
        return Err(RoomFailure::Capacity);
    }
    put_u32(out, map.len() as u32);
    for (pk, ep) in map {
        out.extend_from_slice(pk);
        put_u64(out, *ep);
    }
    Ok(())
}

fn read_min_epochs(
    r: &mut SliceReader<'_>,
) -> Result<BTreeMap<Ed25519PublicKey, u64>, RoomFailure> {
    let count = r.u32()? as usize;
    if count > MAX_MEMBERS * 2 {
        return Err(RoomFailure::Capacity);
    }
    let mut map = BTreeMap::new();
    for _ in 0..count {
        let pk: Ed25519PublicKey = r
            .take(32)?
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput)?;
        let ep = r.u64()?;
        if ep == 0 || ep > MAX_SAFE_INTEGER || map.insert(pk, ep).is_some() {
            return Err(RoomFailure::InvalidInput);
        }
    }
    Ok(map)
}

fn write_sids(out: &mut Vec<u8>, sids: &BTreeSet<String>) -> Result<(), RoomFailure> {
    if sids.len() > MAX_KNOWN_MEGOLM_SESSIONS {
        return Err(RoomFailure::Capacity);
    }
    put_u32(out, sids.len() as u32);
    for sid in sids {
        put_bytes(out, sid.as_bytes())?;
    }
    Ok(())
}

fn read_sids(r: &mut SliceReader<'_>) -> Result<BTreeSet<String>, RoomFailure> {
    let count = r.u32()? as usize;
    if count > MAX_KNOWN_MEGOLM_SESSIONS {
        return Err(RoomFailure::Capacity);
    }
    let mut set = BTreeSet::new();
    for _ in 0..count {
        let s = std::str::from_utf8(r.blob(128)?)
            .map_err(|_| RoomFailure::InvalidInput)?
            .to_owned();
        if s.is_empty() || !set.insert(s) {
            return Err(RoomFailure::InvalidInput);
        }
    }
    Ok(set)
}

fn write_outbound_pickle(
    out: &mut Vec<u8>,
    snap: &Option<(u64, u32, String)>,
) -> Result<(), RoomFailure> {
    match snap {
        None => out.push(0),
        Some((m_epoch, messages, pickle)) => {
            out.push(1);
            put_u64(out, *m_epoch);
            put_u32(out, *messages);
            put_bytes(out, pickle.as_bytes())?;
        }
    }
    Ok(())
}

fn read_outbound_pickle(
    r: &mut SliceReader<'_>,
) -> Result<Option<(u64, u32, String)>, RoomFailure> {
    match r.byte()? {
        0 => Ok(None),
        1 => {
            let m_ep = r.u64()?;
            let msgs = r.u32()?;
            let p_str = std::str::from_utf8(r.blob(8192)?)
                .map_err(|_| RoomFailure::InvalidInput)?
                .to_owned();
            Ok(Some((m_ep, msgs, p_str)))
        }
        _ => Err(RoomFailure::InvalidInput),
    }
}

fn write_inbound_pickles(
    out: &mut Vec<u8>,
    snaps: &[InboundPickleSnapshot],
) -> Result<(), RoomFailure> {
    if snaps.len() > MAX_MEMBERS {
        return Err(RoomFailure::Capacity);
    }
    put_u32(out, snaps.len() as u32);
    for snap in snaps {
        out.extend_from_slice(&snap.sender_key);
        put_u64(out, snap.epoch);
        put_bytes(out, snap.pickle.as_bytes())?;
        put_u32(out, snap.seen_indices.len() as u32);
        for &idx in &snap.seen_indices {
            put_u32(out, idx);
        }
        put_u32(out, snap.session_ids.len() as u32);
        for sid in &snap.session_ids {
            put_bytes(out, sid.as_bytes())?;
        }
    }
    Ok(())
}

fn read_inbound_pickles(
    r: &mut SliceReader<'_>,
) -> Result<Vec<InboundPickleSnapshot>, RoomFailure> {
    let count = r.u32()? as usize;
    if count > MAX_MEMBERS {
        return Err(RoomFailure::Capacity);
    }
    let mut out = Vec::with_capacity(count);
    for _ in 0..count {
        let sender_key: Ed25519PublicKey = r
            .take(32)?
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput)?;
        let epoch = r.u64()?;
        let pickle = std::str::from_utf8(r.blob(8192)?)
            .map_err(|_| RoomFailure::InvalidInput)?
            .to_owned();
        let s_len = r.u32()? as usize;
        if s_len > MAX_MEGOLM_SEEN {
            return Err(RoomFailure::Capacity);
        }
        let mut seen_indices = Vec::with_capacity(s_len);
        for _ in 0..s_len {
            seen_indices.push(r.u32()?);
        }
        let id_len = r.u32()? as usize;
        if id_len == 0 || id_len > MAX_MEGOLM_SEEN {
            return Err(RoomFailure::Capacity);
        }
        let mut session_ids = Vec::with_capacity(id_len);
        for _ in 0..id_len {
            session_ids.push(
                std::str::from_utf8(r.blob(128)?)
                    .map_err(|_| RoomFailure::InvalidInput)?
                    .to_owned(),
            );
        }
        out.push(InboundPickleSnapshot {
            sender_key,
            epoch,
            pickle,
            seen_indices,
            session_ids,
        });
    }
    Ok(out)
}

pub(super) type CommitRollbackTuple = (
    Vec<u8>,
    Option<(u64, u32, String)>,
    Vec<InboundPickleSnapshot>,
);

impl LiveRoom {
    pub(super) fn snapshot_outbound_pickle(
        &self,
        pickle_key: &[u8; 32],
    ) -> Result<Option<(u64, u32, String)>, RoomFailure> {
        self.outbound_megolm
            .as_ref()
            .map(|s| s.seal_pickle(pickle_key).map_err(RoomFailure::from))
            .transpose()
    }

    pub(super) fn snapshot_inbound_pickles(
        &self,
        pickle_key: &[u8; 32],
    ) -> Result<Vec<InboundPickleSnapshot>, RoomFailure> {
        let mut out = Vec::with_capacity(self.inbound_megolm.len());
        for (sk, recv) in &self.inbound_megolm {
            let (epoch, pickle, seen_indices, session_ids) =
                recv.seal_pickle(pickle_key).map_err(RoomFailure::from)?;
            out.push(InboundPickleSnapshot {
                sender_key: *sk,
                epoch,
                pickle,
                seen_indices,
                session_ids,
            });
        }
        Ok(out)
    }

    pub(super) fn has_unconfirmed_pending_commit(&self) -> bool {
        self.pending_commit
            .as_ref()
            .is_some_and(|p| p.confirmed_sequence.is_none())
    }

    pub(super) fn active_pending_send(&self) -> Option<(&RelayId, &[u8])> {
        self.pending_commit.as_ref().and_then(|p| {
            if p.confirmed_sequence.is_none() {
                Some((&p.id, p.request_body.as_slice()))
            } else {
                None
            }
        })
    }

    pub(super) fn finalize_confirmed_commit(&mut self, confirmed_seq: u64) {
        if let Some(mut cleared) = self.pending_commit.take() {
            let live_keys: HashSet<_> = self.roster.values().copied().collect();
            for (sk, min_ep) in std::mem::take(&mut cleared.rollback_min_megolm_epochs) {
                if live_keys.contains(&sk) {
                    let entry = self.min_megolm_epoch_by_sender.entry(sk).or_insert(min_ep);
                    if min_ep > *entry {
                        *entry = min_ep;
                    }
                }
            }
            for sid in std::mem::take(&mut cleared.rollback_known_megolm_sids) {
                if self.known_megolm_session_ids.len() < MAX_KNOWN_MEGOLM_SESSIONS {
                    self.known_megolm_session_ids.insert(sid);
                }
            }
            cleared.wipe();
        }
        if confirmed_seq > self.last_sequence {
            self.last_sequence = confirmed_seq;
        }
    }

    /// The one cursor rule. `last_sequence` and a parked commit's previous-epoch
    /// checkpoint only move forward through these three methods:
    /// - `confirm_pending_at`: the relay placed this device's commit at `seq`.
    ///   With no gap it is final; across a gap it parks, keeping the checkpoint
    ///   so the earlier previous-epoch messages still open.
    /// - `advance_cursor_on_read`: a message at `seq` was opened. Reading the
    ///   last gap message (`seq + 1 == cs`) or any message past `cs` ends the
    ///   parked window.
    /// - `supersede_parked_commit`: a new local epoch change is staged over a
    ///   parked commit. Nothing is discarded: the parked commit moves, intact,
    ///   into the staged one and the cursor stays put, so an abort reinstates
    ///   both exactly (`reinstate_superseded`). Reads wait (`Conflict`) while it
    ///   is held. Only confirming the staged commit discards it: messages of the
    ///   superseded window that were never read are then lost, which is why the
    ///   host drains the ordered feed before a new epoch change.
    pub(super) fn confirm_pending_at(&mut self, seq: u64) {
        if seq == self.last_sequence + 1 {
            self.finalize_confirmed_commit(seq);
        } else if let Some(pending) = &mut self.pending_commit {
            pending.confirmed_sequence = Some(seq);
            if let Some(mut parked) = pending.superseded_parked.take() {
                parked.wipe();
            }
        }
    }

    pub(super) fn advance_cursor_on_read(&mut self, seq: u64, finalize_cs: Option<u64>) {
        self.last_sequence = seq;
        if let Some(cs) = finalize_cs {
            self.finalize_confirmed_commit(cs);
            if seq > self.last_sequence {
                self.last_sequence = seq;
            }
        }
    }

    pub(super) fn supersede_parked_commit(&mut self) -> Option<Box<PendingOutboundCommit>> {
        if !self
            .pending_commit
            .as_ref()
            .is_some_and(|p| p.confirmed_sequence.is_some())
        {
            return None;
        }
        let parked = self.pending_commit.take()?;
        let live_keys: HashSet<_> = self.roster.values().copied().collect();
        for (sk, min_ep) in &parked.rollback_min_megolm_epochs {
            if live_keys.contains(sk) {
                let entry = self
                    .min_megolm_epoch_by_sender
                    .entry(*sk)
                    .or_insert(*min_ep);
                if *min_ep > *entry {
                    *entry = *min_ep;
                }
            }
        }
        for sid in &parked.rollback_known_megolm_sids {
            if self.known_megolm_session_ids.len() < MAX_KNOWN_MEGOLM_SESSIONS {
                self.known_megolm_session_ids.insert(sid.clone());
            }
        }
        Some(Box::new(parked))
    }

    /// Fresh reads wait while a staged epoch change holds a superseded parked
    /// commit, so that confirming or aborting it never meets a moved cursor.
    pub(super) fn refuse_read_while_superseded(&self) -> Result<(), RoomFailure> {
        if self
            .pending_commit
            .as_ref()
            .is_some_and(|p| p.superseded_parked.is_some())
        {
            return Err(RoomFailure::Conflict);
        }
        Ok(())
    }

    pub(super) fn purge_megolm_after_member_removal(
        &mut self,
        after_members: &HashSet<Ed25519PublicKey>,
    ) {
        self.outbound_megolm = None;
        let previous = std::mem::take(&mut self.inbound_megolm);
        for (sk, recv) in previous {
            if after_members.contains(&sk) {
                let next_min = recv.epoch().saturating_add(1);
                let entry = self
                    .min_megolm_epoch_by_sender
                    .entry(sk)
                    .or_insert(next_min);
                if next_min > *entry {
                    *entry = next_min;
                }
            } else {
                self.min_megolm_epoch_by_sender.remove(&sk);
            }
        }
        self.min_megolm_epoch_by_sender
            .retain(|sk, _| after_members.contains(sk));
        self.unacknowledged_receipts
            .retain(|r| after_members.contains(&r.sender_key));
    }

    /// The one view of every device ID/key binding this room can still act or
    /// publish under: the live roster and leaf directory, plus the rollback
    /// directories of a pending commit and of a superseded parked commit it
    /// carries. Roster ingestion (idle and busy), the busy-operation directory,
    /// the pre-CAS and release checks, `finish`, abort and restore all validate
    /// a roster against exactly this view.
    pub(super) fn known_bindings(&self) -> Vec<&BTreeMap<RelayId, Ed25519PublicKey>> {
        let mut out = vec![&self.roster, &self.leaf_directory];
        if let Some(pending) = &self.pending_commit {
            out.extend(pending.directories());
        }
        out
    }

    pub(super) fn check_roster_and_retain(
        &self,
        own_id: &RelayId,
        own_key: &Ed25519PublicKey,
        fresh_roster: &BTreeMap<RelayId, Ed25519PublicKey>,
    ) -> Result<BTreeMap<RelayId, Ed25519PublicKey>, RoomFailure> {
        verify_own_roster_entry(fresh_roster, own_id, own_key)?;
        check_bindings(fresh_roster, self.known_bindings())?;
        let mut retained = BTreeMap::new();
        for (id, pk) in &self.roster {
            if fresh_roster.get(id) == Some(pk) {
                retained.insert(id.clone(), *pk);
            }
        }
        Ok(retained)
    }

    pub(super) fn apply_retained_revocations(
        &mut self,
        retained: BTreeMap<RelayId, Ed25519PublicKey>,
    ) {
        let keys: HashSet<Ed25519PublicKey> = retained.values().copied().collect();
        let _ = self.session.replace_authorised_roster(keys.clone());
        self.roster = retained;
        self.inbound_megolm.retain(|k, _| keys.contains(k));
        self.min_megolm_epoch_by_sender
            .retain(|k, _| keys.contains(k));
        self.unacknowledged_receipts
            .retain(|r| keys.contains(&r.sender_key));
    }

    pub(super) fn capture_commit_rollback(
        &self,
        binding: &RoomBinding,
        rollback_gen: u64,
    ) -> Result<CommitRollbackTuple, RoomFailure> {
        let keys = derive_room_keys(&binding.room, &self.wrapping_seed.0)?;
        let kms1 = self
            .session
            .seal_eviction_pending_checkpoint(rollback_gen, &keys.kms1_key.0)
            .map_err(RoomFailure::from)?;
        if kms1.as_bytes().len() > MAX_KRI1_KMS1_BYTES {
            return Err(RoomFailure::Capacity);
        }
        Ok((
            kms1.as_bytes().to_vec(),
            self.snapshot_outbound_pickle(&keys.megolm_pickle_key.0)?,
            self.snapshot_inbound_pickles(&keys.megolm_pickle_key.0)?,
        ))
    }

    pub(super) fn seal_kdr1(
        &self,
        binding: &RoomBinding,
        next_generation: u64,
    ) -> Result<SealedDurableMlsRoom, RoomFailure> {
        if !(2..=MAX_SAFE_INTEGER).contains(&next_generation) {
            return Err(RoomFailure::InvalidInput);
        }
        let keys = derive_room_keys(&binding.room, &self.wrapping_seed.0)?;
        let epoch = self.session.epoch();
        let kms1 = self
            .session
            .seal_eviction_pending_checkpoint(next_generation, &keys.kms1_key.0)
            .map_err(RoomFailure::from)?;
        if kms1.as_bytes().len() > MAX_KRI1_KMS1_BYTES {
            return Err(RoomFailure::Capacity);
        }
        let outbound_pickle = self.snapshot_outbound_pickle(&keys.megolm_pickle_key.0)?;
        let inbound_pickles = self.snapshot_inbound_pickles(&keys.megolm_pickle_key.0)?;
        if self.unacknowledged_receipts.len() > MAX_UNACKNOWLEDGED_RECEIPTS {
            return Err(RoomFailure::Capacity);
        }
        let mut exact_len = 1usize + 8 + 8 + 8;
        exact_len += match &self.anchor {
            InitialAnchor::Creator => 1,
            InitialAnchor::Welcome { .. } => 1 + 8 + 8 + 16 + 32,
        };
        exact_len = exact_len
            .checked_add(len_bytes(kms1.as_bytes())?)
            .and_then(|n| n.checked_add(len_directory(&self.leaf_directory).ok()?))
            .and_then(|n| n.checked_add(len_digests(&self.seen_mls_digests).ok()?))
            .and_then(|n| n.checked_add(8))
            .and_then(|n| n.checked_add(len_min_epochs(&self.min_megolm_epoch_by_sender).ok()?))
            .and_then(|n| n.checked_add(len_sids(&self.known_megolm_session_ids).ok()?))
            .and_then(|n| n.checked_add(len_outbound_pickle(&outbound_pickle).ok()?))
            .and_then(|n| n.checked_add(len_inbound_pickles(&inbound_pickles).ok()?))
            .and_then(|n| {
                let pending_len = match &self.pending_commit {
                    None => 1usize,
                    Some(pending) => {
                        let parked_len = match &pending.superseded_parked {
                            None => 1usize,
                            Some(parked) => 1usize.checked_add(len_pending(parked).ok()?)?,
                        };
                        1usize
                            .checked_add(len_pending(pending).ok()?)?
                            .checked_add(parked_len)?
                    }
                };
                n.checked_add(pending_len)
            })
            .and_then(|n| n.checked_add(4))
            .ok_or(RoomFailure::Capacity)?;
        for receipt in &self.unacknowledged_receipts {
            exact_len = exact_len
                .checked_add(1 + 8 + 8 + 32 + 32 + 8)
                .and_then(|n| n.checked_add(len_bytes(receipt.session_id.as_bytes()).ok()?))
                .and_then(|n| n.checked_add(len_bytes(&receipt.plaintext.0).ok()?))
                .ok_or(RoomFailure::Capacity)?;
        }
        if exact_len
            .checked_add(32)
            .map_or(true, |total| total > MAX_KDR1_TOTAL_BYTES)
        {
            return Err(RoomFailure::Capacity);
        }
        let mut plain = ZeroizingVec(Vec::with_capacity(exact_len));
        plain.0.push(KDR1_BROWSER_VERSION);
        put_u64(&mut plain.0, epoch);
        put_u64(&mut plain.0, next_generation);
        put_u64(&mut plain.0, self.last_sequence);
        match &self.anchor {
            InitialAnchor::Creator => plain.0.push(0),
            InitialAnchor::Welcome {
                epoch: w_ep,
                sequence: w_seq,
                envelope,
                digest,
            } => {
                plain.0.push(1);
                put_u64(&mut plain.0, *w_ep);
                put_u64(&mut plain.0, *w_seq);
                plain
                    .0
                    .extend_from_slice(&parse_uuid_16(envelope.as_str())?);
                plain.0.extend_from_slice(digest);
            }
        }
        put_bytes(&mut plain.0, kms1.as_bytes())?;
        write_directory(&mut plain.0, &self.leaf_directory)?;
        write_digests(&mut plain.0, &self.seen_mls_digests)?;
        put_u64(&mut plain.0, self.next_megolm_sender_epoch);
        write_min_epochs(&mut plain.0, &self.min_megolm_epoch_by_sender)?;
        write_sids(&mut plain.0, &self.known_megolm_session_ids)?;
        write_outbound_pickle(&mut plain.0, &outbound_pickle)?;
        write_inbound_pickles(&mut plain.0, &inbound_pickles)?;
        match &self.pending_commit {
            None => plain.0.push(0),
            Some(pending) => {
                plain.0.push(1);
                write_pending(&mut plain.0, pending)?;
                match &pending.superseded_parked {
                    None => plain.0.push(0),
                    Some(parked) => {
                        plain.0.push(1);
                        write_pending(&mut plain.0, parked)?;
                    }
                }
            }
        }
        put_u32(&mut plain.0, self.unacknowledged_receipts.len() as u32);
        for receipt in &self.unacknowledged_receipts {
            plain.0.push(receipt.kind as u8);
            put_u64(&mut plain.0, receipt.sequence);
            put_u64(&mut plain.0, receipt.epoch);
            plain.0.extend_from_slice(&receipt.sender_key);
            plain.0.extend_from_slice(&receipt.digest);
            put_u64(&mut plain.0, receipt.megolm_epoch);
            put_bytes(&mut plain.0, receipt.session_id.as_bytes())?;
            put_bytes(&mut plain.0, &receipt.plaintext.0)?;
        }
        debug_assert_eq!(plain.0.len(), exact_len);
        debug_assert_eq!(plain.0.capacity(), exact_len);
        if plain.0.len() != exact_len || plain.0.capacity() != exact_len {
            return Err(RoomFailure::Capacity);
        }
        let mut nonce = [0u8; 12];
        getrandom::fill(&mut nonce).map_err(|_| RoomFailure::Storage)?;
        let aad = binding.kdr1_aad(&self.session.device_key(), epoch, next_generation);
        let cipher =
            Aes256Gcm::new_from_slice(&keys.kdr1_key.0).map_err(|_| RoomFailure::Crypto)?;
        let tag = cipher
            .encrypt_inout_detached(&Nonce::from(nonce), &aad, plain.0.as_mut_slice().into())
            .map_err(|_| RoomFailure::Crypto)?;
        let mut out = Vec::with_capacity(32 + plain.0.len());
        out.extend_from_slice(KDR1_MAGIC);
        out.extend_from_slice(&nonce);
        out.extend_from_slice(&plain.0);
        out.extend_from_slice(&tag);
        SealedDurableMlsRoom::from_bytes(&out).map_err(|_| RoomFailure::Capacity)
    }

    pub(super) fn restore_kdr1(
        binding: &RoomBinding,
        expected_device_key: Ed25519PublicKey,
        expected_epoch: u64,
        expected_generation: u64,
        sealed: &SealedDurableMlsRoom,
        wrapping_seed: ZeroizingKey,
        fresh_roster: BTreeMap<RelayId, Ed25519PublicKey>,
    ) -> Result<Self, RoomFailure> {
        if !(2..=MAX_SAFE_INTEGER).contains(&expected_generation) {
            return Err(RoomFailure::InvalidInput);
        }
        let raw = sealed.as_bytes();
        if raw.len() < 33 || raw.len() > MAX_KDR1_TOTAL_BYTES || &raw[0..4] != KDR1_MAGIC {
            return Err(RoomFailure::InvalidInput);
        }
        let keys = derive_room_keys(&binding.room, &wrapping_seed.0)?;
        let aad = binding.kdr1_aad(&expected_device_key, expected_epoch, expected_generation);
        let nonce: [u8; 12] = raw[4..16]
            .try_into()
            .map_err(|_| RoomFailure::InvalidInput)?;
        let tag_start = raw.len() - 16;
        let tag = Tag::from(
            <[u8; 16]>::try_from(&raw[tag_start..]).map_err(|_| RoomFailure::InvalidInput)?,
        );
        let mut plain = ZeroizingVec(raw[16..tag_start].to_vec());
        let cipher =
            Aes256Gcm::new_from_slice(&keys.kdr1_key.0).map_err(|_| RoomFailure::Crypto)?;
        cipher
            .decrypt_inout_detached(
                &Nonce::from(nonce),
                &aad,
                plain.0.as_mut_slice().into(),
                &tag,
            )
            .map_err(|_| RoomFailure::Crypto)?;

        let mut r = SliceReader(&plain.0);
        if r.byte()? != KDR1_BROWSER_VERSION {
            return Err(RoomFailure::InvalidInput);
        }
        let inner_epoch = r.u64()?;
        let inner_gen = r.u64()?;
        let last_sequence = r.u64()?;
        if inner_epoch != expected_epoch
            || inner_gen != expected_generation
            || last_sequence > MAX_SAFE_INTEGER
        {
            return Err(RoomFailure::InvalidInput);
        }
        let anchor = match r.byte()? {
            0 => InitialAnchor::Creator,
            1 => {
                let w_ep = r.u64()?;
                let w_seq = r.u64()?;
                let uuid_raw: [u8; 16] = r
                    .take(16)?
                    .try_into()
                    .map_err(|_| RoomFailure::InvalidInput)?;
                let digest: [u8; 32] = r
                    .take(32)?
                    .try_into()
                    .map_err(|_| RoomFailure::InvalidInput)?;
                if w_ep == 0
                    || w_ep > expected_epoch
                    || w_seq == 0
                    || w_seq > MAX_SAFE_INTEGER
                    || last_sequence < w_seq
                {
                    return Err(RoomFailure::InvalidInput);
                }
                InitialAnchor::Welcome {
                    epoch: w_ep,
                    sequence: w_seq,
                    envelope: format_uuid_16(&uuid_raw)?,
                    digest,
                }
            }
            _ => return Err(RoomFailure::InvalidInput),
        };
        let kms1 =
            SealedMlsState::from_bytes(r.blob(MAX_KRI1_KMS1_BYTES)?).map_err(RoomFailure::from)?;
        let stored_directory = read_directory(&mut r)?;
        let seen_mls_digests = read_digests(&mut r)?;
        let next_megolm_sender_epoch = r.u64()?;
        if next_megolm_sender_epoch == 0 || next_megolm_sender_epoch > MAX_SAFE_INTEGER {
            return Err(RoomFailure::InvalidInput);
        }
        let mut min_megolm_epoch_by_sender = read_min_epochs(&mut r)?;
        let known_megolm_session_ids = read_sids(&mut r)?;
        let outbound_raw = read_outbound_pickle(&mut r)?;
        let inbound_raw = read_inbound_pickles(&mut r)?;
        let pending_commit = match r.byte()? {
            0 => None,
            1 => {
                let mut pending = read_pending(&mut r, last_sequence, expected_epoch)?;
                pending.superseded_parked = match r.byte()? {
                    0 => None,
                    1 => {
                        let parked = read_pending(&mut r, last_sequence, pending.previous_epoch)?;
                        if pending.confirmed_sequence.is_some()
                            || parked.confirmed_sequence.is_none()
                        {
                            return Err(RoomFailure::InvalidInput);
                        }
                        Some(Box::new(parked))
                    }
                    _ => return Err(RoomFailure::InvalidInput),
                };
                Some(pending)
            }
            _ => return Err(RoomFailure::InvalidInput),
        };
        let receipt_count = r.u32()? as usize;
        if receipt_count > MAX_UNACKNOWLEDGED_RECEIPTS {
            return Err(RoomFailure::Capacity);
        }
        let mut unacknowledged_receipts = Vec::with_capacity(receipt_count);
        let mut prev_receipt_seq = 0u64;
        for _ in 0..receipt_count {
            let kind = match r.byte()? {
                1 => ReceiptKind::MlsMessage,
                2 => ReceiptKind::MegolmKey,
                3 => ReceiptKind::MegolmMessage,
                _ => return Err(RoomFailure::InvalidInput),
            };
            let sequence = r.u64()?;
            let r_epoch = r.u64()?;
            let sender_key: Ed25519PublicKey = r
                .take(32)?
                .try_into()
                .map_err(|_| RoomFailure::InvalidInput)?;
            let digest: [u8; 32] = r
                .take(32)?
                .try_into()
                .map_err(|_| RoomFailure::InvalidInput)?;
            let megolm_epoch = r.u64()?;
            let session_id = std::str::from_utf8(r.blob(128)?)
                .map_err(|_| RoomFailure::InvalidInput)?
                .to_owned();
            let plaintext = ZeroizingVec(r.blob(MAX_USER_PLAINTEXT_BYTES)?.to_vec());
            if sequence <= prev_receipt_seq
                || sequence > last_sequence
                || sequence > MAX_SAFE_INTEGER
                || r_epoch > MAX_SAFE_INTEGER
                || megolm_epoch >= MAX_SAFE_INTEGER
                || pending_commit
                    .as_ref()
                    .and_then(|p| p.confirmed_sequence)
                    .is_some_and(|cs| sequence == cs)
            {
                return Err(RoomFailure::InvalidInput);
            }
            match kind {
                ReceiptKind::MlsMessage => {
                    if megolm_epoch != 0 || !session_id.is_empty() {
                        return Err(RoomFailure::InvalidInput);
                    }
                }
                ReceiptKind::MegolmKey => {
                    if megolm_epoch == 0 || session_id.is_empty() || !plaintext.0.is_empty() {
                        return Err(RoomFailure::InvalidInput);
                    }
                }
                ReceiptKind::MegolmMessage => {
                    if megolm_epoch == 0 || session_id.is_empty() {
                        return Err(RoomFailure::InvalidInput);
                    }
                }
            }
            prev_receipt_seq = sequence;
            unacknowledged_receipts.push(DeliveryReceipt {
                kind,
                sequence,
                epoch: r_epoch,
                sender_key,
                digest,
                megolm_epoch,
                session_id,
                plaintext,
            });
        }
        if !r.0.is_empty() {
            return Err(RoomFailure::InvalidInput);
        }

        let authorised_keys: HashSet<Ed25519PublicKey> = fresh_roster.values().copied().collect();
        unacknowledged_receipts.retain(|rec| authorised_keys.contains(&rec.sender_key));
        let mut session = OpenMlsSession::restore_checkpoint(
            binding.room.clone(),
            expected_device_key,
            expected_epoch,
            expected_generation,
            authorised_keys.clone(),
            &kms1,
            &keys.kms1_key.0,
        )
        .map_err(RoomFailure::from)?;

        let outbound_megolm = if let Some((m_ep, msgs, p_str)) = outbound_raw {
            if m_ep >= next_megolm_sender_epoch {
                return Err(RoomFailure::InvalidInput);
            }
            Some(
                MegolmEpochSender::restore_pickle(
                    binding.room.clone(),
                    m_ep,
                    msgs,
                    &p_str,
                    &keys.megolm_pickle_key.0,
                )
                .map_err(RoomFailure::from)?,
            )
        } else {
            None
        };
        let mut inbound_megolm = BTreeMap::new();
        for snap in inbound_raw {
            if inbound_megolm.contains_key(&snap.sender_key) {
                return Err(RoomFailure::InvalidInput);
            }
            let receiver = MegolmEpochReceiver::restore_pickle(
                binding.room.clone(),
                snap.epoch,
                &snap.pickle,
                snap.seen_indices,
                snap.session_ids,
                &keys.megolm_pickle_key.0,
            )
            .map_err(RoomFailure::from)?;
            if authorised_keys.contains(&snap.sender_key) {
                inbound_megolm.insert(snap.sender_key, receiver);
            } else {
                min_megolm_epoch_by_sender.remove(&snap.sender_key);
            }
        }
        let group_leaf_keys: HashSet<Ed25519PublicKey> = session
            .group_member_keys()
            .map_err(RoomFailure::from)?
            .into_iter()
            .collect();
        let mut effective_roster = fresh_roster.clone();
        if pending_commit.is_some() {
            effective_roster.retain(|_, pk| group_leaf_keys.contains(pk));
            let effective_auth: HashSet<Ed25519PublicKey> =
                effective_roster.values().copied().collect();
            session
                .replace_authorised_roster(effective_auth.clone())
                .map_err(RoomFailure::from)?;
            inbound_megolm.retain(|sk, _| effective_auth.contains(sk));
            min_megolm_epoch_by_sender.retain(|sk, _| effective_auth.contains(sk));
            unacknowledged_receipts.retain(|rec| effective_auth.contains(&rec.sender_key));
        }
        // Same binding view as the live actor (`known_bindings`): the stored leaf
        // directory and every rollback directory a pending or superseded parked
        // commit can still restore or publish under.
        let mut restore_bindings = vec![&stored_directory];
        if let Some(pending) = &pending_commit {
            restore_bindings.extend(pending.directories());
        }
        check_bindings(&fresh_roster, restore_bindings)?;
        let mut leaf_directory = BTreeMap::new();
        for (id, pk) in stored_directory {
            if group_leaf_keys.contains(&pk) || effective_roster.contains_key(&id) {
                leaf_directory.insert(id, pk);
            }
        }
        for (id, pk) in &effective_roster {
            leaf_directory.insert(id.clone(), *pk);
        }
        if leaf_directory.len() > MAX_MEMBERS * 2 {
            return Err(RoomFailure::Capacity);
        }
        Ok(Self {
            session,
            wrapping_seed,
            anchor,
            generation: expected_generation,
            last_sequence,
            roster: effective_roster,
            leaf_directory,
            seen_mls_digests,
            next_megolm_sender_epoch,
            min_megolm_epoch_by_sender,
            known_megolm_session_ids,
            outbound_megolm,
            inbound_megolm,
            pending_commit,
            unacknowledged_receipts,
        })
    }
}
