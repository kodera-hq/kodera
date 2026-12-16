use crate::{
    error::{ConfidentialFfiError, Result},
    types::*,
};
use kodera_rs::{confidential_records::*, Zeroizing};
use std::{
    collections::BTreeSet,
    sync::{
        atomic::{AtomicBool, Ordering},
        Mutex, TryLockError,
    },
};

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum FfiRoomBoundary {
    Unknown,
    Ordinary,
    Community,
    ConfidentialUnavailable,
    ConfidentialUnverified,
    ConfidentialVerified,
    Invalid,
}
macro_rules! boundaries {
    ($($name:ident),+) => {
        impl From<RoomBoundary> for FfiRoomBoundary { fn from(v:RoomBoundary)->Self {match v {$(RoomBoundary::$name=>Self::$name),+}} }
        impl From<FfiRoomBoundary> for RoomBoundary { fn from(v:FfiRoomBoundary)->Self {match v {$(FfiRoomBoundary::$name=>Self::$name),+}} }
    }
}
boundaries!(
    Unknown,
    Ordinary,
    Community,
    ConfidentialUnavailable,
    ConfidentialUnverified,
    ConfidentialVerified,
    Invalid
);
#[derive(Clone, uniffi::Enum)]
pub enum FfiStateContentValue {
    Text { value: String },
    Boolean { value: bool },
    Null,
}
#[derive(Clone, uniffi::Record)]
pub struct FfiStateField {
    pub name: String,
    pub value: FfiStateContentValue,
}
/// A typed object/null representation; no host-side untrusted JSON parsing is needed.
#[derive(Clone, uniffi::Record)]
pub struct FfiRoomStateValue {
    pub sender: Option<String>,
    pub object: bool,
    pub fields: Vec<FfiStateField>,
}
redacted_debug!(FfiStateContentValue, FfiStateField, FfiRoomStateValue);
impl FfiRoomStateValue {
    fn into_core(self) -> Result<RoomStateValue> {
        cap(self.fields.len(), 32)?;
        if let Some(sender) = &self.sender {
            cap(sender.len(), 256)?;
        }
        let mut content = RoomStateValue {
            sender: self.sender,
            content: Default::default(),
        };
        if self.object {
            let mut names = BTreeSet::new();
            content.content = std::iter::empty::<(String, String)>().collect();
            for field in self.fields {
                cap(field.name.len(), 256)?;
                let value = match field.value {
                    FfiStateContentValue::Text { value } => {
                        cap(value.len(), 256)?;
                        value.into()
                    }
                    FfiStateContentValue::Boolean { value } => value.into(),
                    FfiStateContentValue::Null => Default::default(),
                };
                if !names.insert(field.name.clone()) {
                    return Err(ConfidentialFfiError::InvalidInput);
                }
                content.content[field.name] = value;
            }
        } else if !self.fields.is_empty() {
            return Err(ConfidentialFfiError::InvalidInput);
        }
        Ok(content)
    }
}
struct BoundaryState {
    tracker: RoomBoundaryTracker,
    rooms: BTreeSet<String>,
}
redacted_debug!(BoundaryState);
#[derive(uniffi::Object)]
pub struct RoomBoundaryClassifier {
    state: Mutex<Option<BoundaryState>>,
    closed: AtomicBool,
}
redacted_debug!(RoomBoundaryClassifier);
impl Default for RoomBoundaryClassifier {
    fn default() -> Self {
        Self::new()
    }
}
impl RoomBoundaryClassifier {
    #[cfg(test)]
    pub(crate) fn test_poison(&self) {
        let _guard = self.state.lock().unwrap();
        panic!("synthetic poison");
    }

    fn with<T>(&self, room: &str, f: impl FnOnce(&mut RoomBoundaryTracker) -> T) -> Result<T> {
        cap(room.len(), 256)?;
        if self.closed.load(Ordering::Acquire) {
            return Err(ConfidentialFfiError::Closed);
        }
        let mut guard = self.state.try_lock().map_err(|e| match e {
            TryLockError::WouldBlock => ConfidentialFfiError::Busy,
            TryLockError::Poisoned(_) => ConfidentialFfiError::Quarantined,
        })?;
        let s = guard.as_mut().ok_or(ConfidentialFfiError::Closed)?;
        if !s.rooms.contains(room) {
            cap(s.rooms.len() + 1, 4096)?;
            s.rooms.insert(room.to_owned());
        }
        let result = f(&mut s.tracker);
        if self.closed.load(Ordering::Acquire) {
            return Err(ConfidentialFfiError::Closed);
        }
        Ok(result)
    }
}
#[uniffi::export]
impl RoomBoundaryClassifier {
    #[uniffi::constructor]
    pub fn new() -> Self {
        Self {
            state: Mutex::new(Some(BoundaryState {
                tracker: RoomBoundaryTracker::new(),
                rooms: BTreeSet::new(),
            })),
            closed: AtomicBool::new(false),
        }
    }
    pub fn mark_protected(&self, room_id: String) -> Result<()> {
        self.with(&room_id, |t| t.mark_protected(&room_id))
    }
    pub fn observe(
        &self,
        room_id: String,
        creation: Option<FfiRoomStateValue>,
        encryption: Option<FfiRoomStateValue>,
        trusted_creator: String,
        public_community: bool,
    ) -> Result<FfiRoomBoundary> {
        cap(trusted_creator.len(), 256)?;
        let creation = creation.map(FfiRoomStateValue::into_core).transpose()?;
        let encryption = encryption.map(FfiRoomStateValue::into_core).transpose()?;
        self.with(&room_id, |t| {
            t.observe(
                &room_id,
                creation.as_ref(),
                encryption.as_ref(),
                &trusted_creator,
                public_community,
            )
            .into()
        })
    }
    pub fn is_closed(&self) -> bool {
        self.closed.load(Ordering::Acquire) || self.state.is_poisoned()
    }
    pub fn close(&self) {
        self.closed.store(true, Ordering::Release);
        match self.state.lock() {
            Ok(mut s) => *s = None,
            Err(poison) => *poison.into_inner() = None,
        }
    }
}
#[derive(Clone, uniffi::Record)]
pub struct FfiSessionRosterEntry {
    pub device_id: String,
    pub signing_key: String,
}
#[derive(Clone, Copy, Debug, uniffi::Enum)]
pub enum FfiDiscoveredDeviceState {
    Signed,
    Missing,
    Invalid,
}
#[derive(Clone, uniffi::Record)]
pub struct FfiSessionDeviceEvidence {
    pub device_id: String,
    pub state: FfiDiscoveredDeviceState,
    pub signing_key: Option<String>,
    pub master_key: Option<String>,
}
#[derive(uniffi::Record)]
pub struct FfiSessionEvidence {
    pub session_ready: bool,
    pub rekey_required: bool,
    pub roster: Vec<FfiSessionRosterEntry>,
    pub devices: Vec<FfiSessionDeviceEvidence>,
    pub trusted: std::collections::HashMap<String, String>,
    pub own: Option<FfiSessionRosterEntry>,
}
redacted_debug!(
    FfiSessionRosterEntry,
    FfiSessionDeviceEvidence,
    FfiSessionEvidence
);
fn roster(v: FfiSessionRosterEntry) -> Result<SessionRosterEntry> {
    cap(v.device_id.len(), 256)?;
    cap(v.signing_key.len(), 256)?;
    Ok(SessionRosterEntry {
        device_id: v.device_id,
        signing_key: v.signing_key,
    })
}
#[uniffi::export]
pub fn classify_confidential_session(evidence: FfiSessionEvidence) -> Result<FfiRoomBoundary> {
    cap(evidence.roster.len(), ROOM_ROSTER_MAX_MEMBERS)?;
    cap(evidence.devices.len(), ROOM_ROSTER_MAX_MEMBERS)?;
    cap(evidence.trusted.len(), ROOM_ROSTER_MAX_MEMBERS)?;
    for (id, key) in &evidence.trusted {
        cap(id.len(), 256)?;
        cap(key.len(), 256)?;
    }
    let mut devices = Vec::with_capacity(evidence.devices.len());
    for d in evidence.devices {
        cap(d.device_id.len(), 256)?;
        for field in [&d.signing_key, &d.master_key].into_iter().flatten() {
            cap(field.len(), 256)?;
        }
        devices.push(SessionDeviceEvidence {
            device_id: d.device_id,
            state: match d.state {
                FfiDiscoveredDeviceState::Signed => DiscoveredDeviceState::Signed,
                FfiDiscoveredDeviceState::Missing => DiscoveredDeviceState::Missing,
                FfiDiscoveredDeviceState::Invalid => DiscoveredDeviceState::Invalid,
            },
            signing_key: d.signing_key,
            master_key: d.master_key,
        });
    }
    let e = ConfidentialSessionEvidence {
        session_ready: evidence.session_ready,
        rekey_required: evidence.rekey_required,
        roster: evidence
            .roster
            .into_iter()
            .map(roster)
            .collect::<Result<_>>()?,
        devices,
        trusted: evidence.trusted.into_iter().collect(),
        own: evidence.own.map(roster).transpose()?,
    };
    Ok(kodera_rs::confidential_records::classify_confidential_session(&e).into())
}
#[uniffi::export]
pub fn permits_plaintext(boundary: FfiRoomBoundary) -> bool {
    kodera_rs::confidential_records::permits_plaintext(boundary.into())
}
#[uniffi::export]
pub fn is_confidential_boundary(boundary: FfiRoomBoundary) -> bool {
    kodera_rs::confidential_records::is_confidential_boundary(boundary.into())
}
#[uniffi::export]
pub fn decide_staged_commit_outcome(
    staged_epoch: u64,
    staged_commit: Vec<u8>,
    outcome: FfiStagedCommitOutcome,
) -> Result<FfiStagedCommitDecision> {
    cap(staged_commit.len(), ROOM_WIRE_MAX_BYTES)?;
    Ok(
        kodera_rs::confidential_records::decide_staged_commit_outcome(
            staged_epoch,
            &staged_commit,
            &outcome.try_into()?,
        )
        .into(),
    )
}

#[derive(Clone, uniffi::Record)]
pub struct FfiSecurityDevice {
    pub id: String,
    pub public_key: Vec<u8>,
}
#[derive(Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiSecurityCodes {
    pub decimal: Vec<String>,
    pub symbols: Vec<String>,
}
redacted_debug!(FfiSecurityDevice, FfiSecurityCodes);
fn public_text(s: &str) -> Result<()> {
    cap(s.len(), 1024)?;
    cap(s.encode_utf16().count(), 256)?;
    if s.is_empty() || s.chars().any(|c| u32::from(c) < 32) {
        return Err(ConfidentialFfiError::InvalidInput);
    }
    Ok(())
}
fn json_string(s: &str) -> String {
    let mut out = String::from("\"");
    for ch in s.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            _ => out.push(ch),
        }
    }
    out.push('"');
    out
}
fn base64(bytes: &[u8]) -> String {
    const ALPHABET: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(4 * bytes.len().div_ceil(3));
    for c in bytes.chunks(3) {
        let a = c[0] as usize;
        let b = c.get(1).copied().unwrap_or(0) as usize;
        let d = c.get(2).copied().unwrap_or(0) as usize;
        out.push(ALPHABET[a >> 2] as char);
        out.push(ALPHABET[((a & 3) << 4) | (b >> 4)] as char);
        out.push(if c.len() > 1 {
            ALPHABET[((b & 15) << 2) | (d >> 6)] as char
        } else {
            '='
        });
        out.push(if c.len() > 2 {
            ALPHABET[d & 63] as char
        } else {
            '='
        });
    }
    out
}
const SYMBOLS: [&str; 64] = [
    "anchor",
    "apple",
    "arrow",
    "badger",
    "balloon",
    "beacon",
    "beetle",
    "bell",
    "bicycle",
    "bird",
    "book",
    "bridge",
    "butterfly",
    "cactus",
    "camera",
    "candle",
    "castle",
    "cat",
    "cherry",
    "cloud",
    "compass",
    "crab",
    "crown",
    "diamond",
    "dolphin",
    "drum",
    "eagle",
    "elephant",
    "feather",
    "fern",
    "fish",
    "flag",
    "flower",
    "fox",
    "frog",
    "giraffe",
    "globe",
    "guitar",
    "hammer",
    "hat",
    "heart",
    "horse",
    "island",
    "key",
    "kite",
    "ladder",
    "leaf",
    "lion",
    "moon",
    "mountain",
    "mushroom",
    "octopus",
    "owl",
    "panda",
    "pear",
    "penguin",
    "piano",
    "pineapple",
    "rabbit",
    "rainbow",
    "rocket",
    "sailboat",
    "star",
    "turtle",
];
/// Web-compatible 8-by-4 decimal codes plus seven vocabulary symbols. Mobile v1
/// admits only 32-byte signing keys; legacy P-256 discovery is outside this MLS API.
#[uniffi::export]
pub fn derive_security_codes(
    org_id: String,
    account_id: String,
    device_a: FfiSecurityDevice,
    device_b: FfiSecurityDevice,
    session_nonce: Vec<u8>,
) -> Result<FfiSecurityCodes> {
    public_text(&org_id)?;
    public_text(&account_id)?;
    public_text(&device_a.id)?;
    public_text(&device_b.id)?;
    key(&device_a.public_key)?;
    key(&device_b.public_key)?;
    key(&session_nonce)?;
    if device_a.id == device_b.id
        || device_a.public_key == device_b.public_key
        || [&device_a, &device_b]
            .iter()
            .any(|d| d.public_key.iter().all(|b| *b == 0))
    {
        return Err(ConfidentialFfiError::InvalidInput);
    }
    let mut devices = [device_a, device_b];
    devices.sort_by(|a, b| a.id.encode_utf16().cmp(b.id.encode_utf16()));
    let transcript = format!(
        "[\"kodera-device-sas\",1,{},{},[[{},{}],[{},{}]],{}]",
        json_string(&org_id),
        json_string(&account_id),
        json_string(&devices[0].id),
        json_string(&base64(&devices[0].public_key)),
        json_string(&devices[1].id),
        json_string(&base64(&devices[1].public_key)),
        json_string(&base64(&session_nonce))
    );
    let domain = ["kodera", "device", "sas", "v1"].join("-").into_bytes();
    let digits = Zeroizing::new(
        kodera_rs::hkdf_sha256::<256>(&domain, transcript.as_bytes(), b"decimal")
            .map_err(|_| ConfidentialFfiError::Crypto)?,
    );
    let symbols = Zeroizing::new(
        kodera_rs::hkdf_sha256::<7>(&domain, transcript.as_bytes(), b"symbols")
            .map_err(|_| ConfidentialFfiError::Crypto)?,
    );
    let decimal: Vec<_> = digits
        .as_chunks::<2>()
        .0
        .iter()
        .map(|p| u16::from_be_bytes(*p))
        .filter(|n| *n < 60_000)
        .take(8)
        .map(|n| format!("{:04}", n % 10_000))
        .collect();
    if decimal.len() != 8 {
        return Err(ConfidentialFfiError::Crypto);
    }
    Ok(FfiSecurityCodes {
        decimal,
        symbols: symbols
            .iter()
            .map(|b| SYMBOLS[(b & 63) as usize].to_owned())
            .collect(),
    })
}
#[uniffi::export]
pub fn verify_security_codes(
    org_id: String,
    account_id: String,
    device_a: FfiSecurityDevice,
    device_b: FfiSecurityDevice,
    session_nonce: Vec<u8>,
    expected: FfiSecurityCodes,
) -> Result<bool> {
    cap(expected.decimal.len(), 8)?;
    cap(expected.symbols.len(), 7)?;
    for s in &expected.decimal {
        cap(s.len(), 4)?;
    }
    for s in &expected.symbols {
        cap(s.len(), 16)?;
    }
    Ok(derive_security_codes(org_id, account_id, device_a, device_b, session_nonce)? == expected)
}
