//! Bounded Web-compatible room records and fail-closed public policy decisions.
use aes_gcm::{aead::AeadInOut, Aes256Gcm, KeyInit, Nonce, Tag};
use base64::{
    engine::{general_purpose::STANDARD, DecodePaddingMode, GeneralPurpose, GeneralPurposeConfig},
    Engine as _,
};
use serde::{
    de::{self, MapAccess, Visitor},
    Deserialize, Serialize,
};
use std::{
    collections::{BTreeMap, HashSet},
    fmt,
};
use zeroize::{Zeroize, Zeroizing};

pub use crate::device_http_record::{
    DeviceHttpAck, DeviceHttpAdmission, DeviceHttpOperation, DeviceHttpPending, DeviceHttpPhase,
    DeviceHttpPublication, DeviceHttpRecord, DeviceHttpRecordError, DeviceHttpScope,
    DEVICE_HTTP_ACK_BYTES, MAX_DEVICE_HTTP_BODY_BYTES, MAX_DEVICE_HTTP_RECORD_BYTES,
};
pub use crate::mobile_vault_envelope::MAX_KMVE1_BYTES;
pub const ROOM_WIRE_MAX_BYTES: usize = 262_144;
pub const ROOM_COMMIT_BODY_MAX_BYTES: usize = 786_432;
pub const ROOM_SEND_BODY_MAX_BYTES: usize = 120_000;
pub const ROOM_TEXT_MAX_CHARS: usize = 4_000;
pub const ROOM_ATTACHMENTS_MAX: usize = 4;
pub const ROOM_KEY_PACKAGE_MAX_BYTES: usize = 16_384;
pub const ROOM_ROSTER_MAX_MEMBERS: usize = 128;
pub const DISCOVERY_CONTAINER_MAX_BYTES: usize = 524_288;
pub const MAX_KRH1_KDR1_BYTES: usize = 12 + crate::browser_room_state::MAX_KDR1_TOTAL_BYTES;
pub const MAX_KRH1_KRI1_BYTES: usize = 12 + crate::browser_room_state::MAX_KRI1_TOTAL_BYTES;
pub const KRS1_EXACT_BYTES: usize = 5;
pub const MAX_KRM1_TOTAL_BYTES: usize = 1_100_000;
pub const HISTORY_MAX_BYTES: usize = 1_048_576;
pub const MAX_KRY1_TOTAL_BYTES: usize = HISTORY_MAX_BYTES + 32;
pub const ROOM_HISTORY_MAX_ITEMS: usize = 200;
pub const MAX_PENDING_SENDS_COUNT: usize = 64;
pub const MAX_PENDING_SEND_ITEM_BYTES: usize = 786_432;
pub const MAX_PENDING_SENDS_TOTAL_BYTES: usize = 2 * 1024 * 1024;
pub const MAX_USER_PLAINTEXT_BYTES: usize = crate::browser_room_state::MAX_USER_PLAINTEXT_BYTES;
pub const MAX_SAFE_INTEGER: u64 = (1 << 53) - 1;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ConfidentialRecordError {
    InvalidInput,
    Capacity,
    InvalidMagic,
    InvalidHeader,
    ScopeMismatch,
    AuthenticationFailed,
    Crypto,
}
impl fmt::Display for ConfidentialRecordError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(match self {
            Self::InvalidInput => "invalid confidential record input",
            Self::Capacity => "confidential record capacity exceeded",
            Self::InvalidMagic => "invalid confidential record magic",
            Self::InvalidHeader => "invalid confidential record header",
            Self::ScopeMismatch => "confidential record scope mismatch",
            Self::AuthenticationFailed => "confidential record authentication failed",
            Self::Crypto => "confidential record cryptographic failure",
        })
    }
}
impl std::error::Error for ConfidentialRecordError {}
type Result<T> = std::result::Result<T, ConfidentialRecordError>;
fn need(value: bool) -> Result<()> {
    if value {
        Ok(())
    } else {
        Err(ConfidentialRecordError::InvalidInput)
    }
}
pub(crate) fn integer(value: u64, positive: bool) -> Result<()> {
    need(value <= MAX_SAFE_INTEGER && (!positive || value != 0))
}
pub(crate) fn uuid(value: &str) -> Result<()> {
    crate::RelayId::parse(value)
        .map(|_| ())
        .map_err(|_| ConfidentialRecordError::InvalidInput)
}
pub fn validate_ingress_length(length: usize, maximum: usize) -> Result<()> {
    if length > maximum {
        Err(ConfidentialRecordError::Capacity)
    } else {
        Ok(())
    }
}
pub fn validate_pending_sends(items: &[RoomPendingSend]) -> Result<()> {
    validate_ingress_length(items.len(), MAX_PENDING_SENDS_COUNT)?;
    let mut total = 0usize;
    let mut ids = HashSet::new();
    for item in items {
        uuid(&item.id)?;
        need(ids.insert(&item.id) && !item.ciphertext.is_empty())?;
        validate_ingress_length(item.ciphertext.len(), MAX_PENDING_SEND_ITEM_BYTES)?;
        total = total
            .checked_add(item.ciphertext.len())
            .ok_or(ConfidentialRecordError::Capacity)?;
        validate_ingress_length(total, MAX_PENDING_SENDS_TOTAL_BYTES)?;
    }
    Ok(())
}
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RoomPendingSend {
    pub id: String,
    pub ciphertext: Vec<u8>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub enum RoomStop {
    #[serde(rename = "re-admission-required")]
    ReAdmissionRequired,
    #[serde(rename = "catch-up-required")]
    CatchUpRequired,
}
pub fn encode_krs1(stop: RoomStop) -> [u8; 5] {
    // Web STOP_CODES.indexOf(stop) + 1; zero is never a stored stop.
    [
        b'K',
        b'R',
        b'S',
        b'1',
        match stop {
            RoomStop::ReAdmissionRequired => 1,
            RoomStop::CatchUpRequired => 2,
        },
    ]
}
pub fn decode_krs1(record: &[u8]) -> Result<RoomStop> {
    need(record.len() == KRS1_EXACT_BYTES)?;
    if &record[..4] != b"KRS1" {
        return Err(ConfidentialRecordError::InvalidMagic);
    }
    match record[4] {
        1 => Ok(RoomStop::ReAdmissionRequired),
        2 => Ok(RoomStop::CatchUpRequired),
        _ => Err(ConfidentialRecordError::InvalidHeader),
    }
}
fn validate_inner_checkpoint(sealed: &[u8]) -> Result<()> {
    need(sealed.len() > 33)?;
    let cap = match sealed.get(..4) {
        Some(b"KRI1") => crate::browser_room_state::MAX_KRI1_TOTAL_BYTES,
        Some(b"KDR1") => crate::browser_room_state::MAX_KDR1_TOTAL_BYTES,
        _ => return Err(ConfidentialRecordError::InvalidMagic),
    };
    validate_ingress_length(sealed.len(), cap)
}
pub fn wrap_krh1(epoch: u64, sealed: &[u8]) -> Result<Vec<u8>> {
    integer(epoch, false)?;
    validate_inner_checkpoint(sealed)?;
    let mut out = Vec::with_capacity(12 + sealed.len());
    out.extend_from_slice(b"KRH1");
    out.extend_from_slice(&epoch.to_be_bytes());
    out.extend_from_slice(sealed);
    Ok(out)
}
/// Borrows the nested record; no allocation precedes either outer or inner cap.
pub fn unwrap_krh1(record: &[u8]) -> Result<(u64, &[u8])> {
    validate_ingress_length(record.len(), MAX_KRH1_KDR1_BYTES)?;
    need(record.len() > 12 + 33)?;
    if &record[..4] != b"KRH1" {
        return Err(ConfidentialRecordError::InvalidMagic);
    }
    let epoch = u64::from_be_bytes(
        record[4..12]
            .try_into()
            .map_err(|_| ConfidentialRecordError::InvalidHeader)?,
    );
    integer(epoch, false)?;
    validate_inner_checkpoint(&record[12..])?;
    Ok((epoch, &record[12..]))
}

#[derive(Clone, PartialEq, Eq)]
pub struct RoomRecordScope {
    pub owner_id: String,
    pub org_id: String,
    pub membership_id: String,
    /// Canonical lower-case hexadecimal signing key, as in the Web worker's device scope.
    pub device_public_key: String,
    pub device_id: String,
    pub room_id: String,
}
impl fmt::Debug for RoomRecordScope {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("RoomRecordScope([redacted])")
    }
}
impl RoomRecordScope {
    pub fn validate(&self) -> Result<()> {
        for id in [
            &self.owner_id,
            &self.org_id,
            &self.membership_id,
            &self.device_id,
            &self.room_id,
        ] {
            uuid(id)?;
        }
        need(
            self.device_public_key.len() == 64
                && self
                    .device_public_key
                    .bytes()
                    .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)),
        )
    }
    fn aad(&self, magic: &str, generation: Option<u64>) -> Result<Vec<u8>> {
        self.validate()?;
        let mut aad = format!(
            "{magic}\0{}\0{}\0{}\0{}\0{}",
            self.owner_id, self.org_id, self.membership_id, self.device_public_key, self.room_id
        );
        if let Some(generation) = generation {
            integer(generation, true)?;
            aad.push('\0');
            aad.push_str(&generation.to_string());
        }
        Ok(aad.into_bytes())
    }
}
/// Public Web protocol domain separator from
/// `apps/web/src/features/confidential/confidential-room.worker-core.ts:1417`.
/// RFC 5869 §2.2 domain separation over the 256-bit `seed32`, not a password salt.
fn room_history_domain_label() -> Vec<u8> {
    ["kodera", "room", "history", "salt", "v1"]
        .join("-")
        .into_bytes()
}

pub fn derive_room_history_key(
    seed32: &[u8; 32],
    scope: &RoomRecordScope,
) -> Result<Zeroizing<[u8; 32]>> {
    scope.validate()?;
    let info = format!(
        "kodera-room-history-v1\0{}\0{}\0{}\0{}",
        scope.org_id, scope.membership_id, scope.device_id, scope.room_id
    );
    crate::hkdf_sha256::<32>(&room_history_domain_label(), seed32, info.as_bytes())
        .map(Zeroizing::new)
        .map_err(|_| ConfidentialRecordError::Crypto)
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RoomRosterTarget {
    pub device_id: String,
    pub public_key: [u8; 32],
}
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RoomParkedCommit {
    pub id: String,
    pub commit_request_body: Vec<u8>,
    pub targets: Vec<RoomRosterTarget>,
}
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RoomMarks {
    pub room: u64,
    pub confirmed: u64,
    pub stop: Option<RoomStop>,
    pub parked: Option<RoomParkedCommit>,
}
impl RoomMarks {
    pub fn validate(&self) -> Result<()> {
        integer(self.room, true)?;
        integer(self.confirmed, false)?;
        if let Some(p) = &self.parked {
            uuid(&p.id)?;
            need(!p.commit_request_body.is_empty())?;
            validate_ingress_length(p.commit_request_body.len(), ROOM_COMMIT_BODY_MAX_BYTES)?;
            validate_ingress_length(p.targets.len(), ROOM_ROSTER_MAX_MEMBERS)?;
            let mut seen = HashSet::new();
            for target in &p.targets {
                uuid(&target.device_id)?;
                need(seen.insert(target.device_id.as_str()))?;
            }
        }
        Ok(())
    }
}

// JSON numbers use Web Number.isSafeInteger semantics, including integral exponent
// and fractional spellings accepted by JSON.parse (for example 1e0 and 1.0).
#[derive(Serialize)]
#[serde(transparent)]
struct WebInteger(u64);
impl<'de> Deserialize<'de> for WebInteger {
    fn deserialize<D: serde::Deserializer<'de>>(d: D) -> std::result::Result<Self, D::Error> {
        struct Integer;
        impl Visitor<'_> for Integer {
            type Value = WebInteger;
            fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                f.write_str("safe nonnegative integer")
            }
            fn visit_u64<E: de::Error>(self, value: u64) -> std::result::Result<Self::Value, E> {
                if value > MAX_SAFE_INTEGER {
                    return Err(E::custom("unsafe integer"));
                }
                Ok(WebInteger(value))
            }
            fn visit_i64<E: de::Error>(self, value: i64) -> std::result::Result<Self::Value, E> {
                self.visit_u64(u64::try_from(value).map_err(|_| E::custom("negative integer"))?)
            }
            fn visit_f64<E: de::Error>(self, value: f64) -> std::result::Result<Self::Value, E> {
                if !value.is_finite()
                    || value < 0.0
                    || value > MAX_SAFE_INTEGER as f64
                    || value.fract() != 0.0
                {
                    return Err(E::custom("invalid integer"));
                }
                self.visit_u64(value as u64)
            }
        }
        d.deserialize_any(Integer)
    }
}
fn web_integer<'de, D: serde::Deserializer<'de>>(d: D) -> std::result::Result<u64, D::Error> {
    Ok(WebInteger::deserialize(d)?.0)
}

// Enforce nested count bounds during deserialization, before allocating the next item.
#[derive(Serialize)]
#[serde(transparent)]
struct BoundedList<T, const N: usize>(Vec<T>);
impl<T, const N: usize> std::ops::Deref for BoundedList<T, N> {
    type Target = [T];
    fn deref(&self) -> &[T] {
        &self.0
    }
}
impl<'de, T: Deserialize<'de>, const N: usize> Deserialize<'de> for BoundedList<T, N> {
    fn deserialize<D: serde::Deserializer<'de>>(d: D) -> std::result::Result<Self, D::Error> {
        struct List<T, const N: usize>(std::marker::PhantomData<T>);
        impl<'de, T: Deserialize<'de>, const N: usize> Visitor<'de> for List<T, N> {
            type Value = BoundedList<T, N>;
            fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                f.write_str("bounded room list")
            }
            fn visit_seq<A: de::SeqAccess<'de>>(
                self,
                mut seq: A,
            ) -> std::result::Result<Self::Value, A::Error> {
                if seq.size_hint().is_some_and(|size| size > N) {
                    return Err(de::Error::custom("room list capacity"));
                }
                let mut out = Vec::new();
                while out.len() < N {
                    match seq.next_element()? {
                        Some(value) => out.push(value),
                        None => return Ok(BoundedList(out)),
                    }
                }
                if seq.next_element::<de::IgnoredAny>()?.is_some() {
                    return Err(de::Error::custom("room list capacity"));
                }
                Ok(BoundedList(out))
            }
        }
        d.deserialize_seq(List::<T, N>(std::marker::PhantomData))
    }
}
fn attachments_decode<'de, D: serde::Deserializer<'de>>(
    d: D,
) -> std::result::Result<Vec<RoomAttachmentMeta>, D::Error> {
    Ok(BoundedList::<RoomAttachmentMeta, ROOM_ATTACHMENTS_MAX>::deserialize(d)?.0)
}

// Read fields in Web insertion order. Derived Deserialize alone accepts reordered keys.
fn field<'de, A: MapAccess<'de>, T: Deserialize<'de>>(
    map: &mut A,
    expected: &str,
) -> std::result::Result<T, A::Error> {
    let key: Option<String> = map.next_key()?;
    if key.as_deref() != Some(expected) {
        return Err(de::Error::custom("invalid record field order"));
    }
    map.next_value()
}
fn end<'de, A: MapAccess<'de>>(map: &mut A) -> std::result::Result<(), A::Error> {
    if map.next_key::<String>()?.is_some() {
        return Err(de::Error::custom("unexpected record field"));
    }
    Ok(())
}
macro_rules! ordered {
    ($name:ident { $($f:ident : $ty:ty => $wire:literal),+ $(,)? }) => {
        impl<'de> Deserialize<'de> for $name {
            fn deserialize<D: serde::Deserializer<'de>>(d: D) -> std::result::Result<Self, D::Error> {
                struct Fields;
                impl<'de> Visitor<'de> for Fields {
                    type Value = $name;
                    fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result { f.write_str("ordered room object") }
                    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> std::result::Result<$name, A::Error> {
                        $(let $f: $ty = field(&mut map, $wire)?;)+
                        end(&mut map)?;
                        Ok($name { $($f),+ })
                    }
                }
                d.deserialize_map(Fields)
            }
        }
    };
}
#[derive(Serialize)]
struct TargetWire {
    #[serde(rename = "deviceId")]
    device_id: String,
    #[serde(rename = "publicKey")]
    public_key: String,
}
ordered!(TargetWire { device_id: String => "deviceId", public_key: String => "publicKey" });
#[derive(Serialize)]
struct ParkedWire {
    id: String,
    body: String,
    targets: BoundedList<TargetWire, ROOM_ROSTER_MAX_MEMBERS>,
}
ordered!(ParkedWire { id: String => "id", body: String => "body", targets: BoundedList<TargetWire, ROOM_ROSTER_MAX_MEMBERS> => "targets" });
#[derive(Serialize)]
struct MarksWire {
    v: u8,
    room: u64,
    confirmed: u64,
    stop: Option<RoomStop>,
    parked: Option<ParkedWire>,
}
impl<'de> Deserialize<'de> for MarksWire {
    fn deserialize<D: serde::Deserializer<'de>>(d: D) -> std::result::Result<Self, D::Error> {
        struct Fields;
        impl<'de> Visitor<'de> for Fields {
            type Value = MarksWire;
            fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                f.write_str("versioned room marks")
            }
            fn visit_map<A: MapAccess<'de>>(
                self,
                mut map: A,
            ) -> std::result::Result<MarksWire, A::Error> {
                let v = field::<_, WebInteger>(&mut map, "v")?.0;
                if v != 3 && v != 4 {
                    return Err(de::Error::custom("invalid marks version"));
                }
                let room = field::<_, WebInteger>(&mut map, "room")?.0;
                let confirmed = field::<_, WebInteger>(&mut map, "confirmed")?.0;
                let stop = field(&mut map, "stop")?;
                let parked = if v == 4 {
                    field(&mut map, "parked")?
                } else {
                    None
                };
                end(&mut map)?;
                Ok(MarksWire {
                    v: v as u8,
                    room,
                    confirmed,
                    stop,
                    parked,
                })
            }
        }
        d.deserialize_map(Fields)
    }
}
fn marks_wire(marks: &RoomMarks) -> MarksWire {
    MarksWire {
        v: 4,
        room: marks.room,
        confirmed: marks.confirmed,
        stop: marks.stop,
        parked: marks.parked.as_ref().map(|p| ParkedWire {
            id: p.id.clone(),
            body: STANDARD.encode(&p.commit_request_body),
            targets: BoundedList(
                p.targets
                    .iter()
                    .map(|t| TargetWire {
                        device_id: t.device_id.clone(),
                        public_key: STANDARD.encode(t.public_key),
                    })
                    .collect(),
            ),
        }),
    }
}
// `atob` accepts omitted padding, ASCII whitespace and nonzero unused trailing bits.
// Preserve that Web decoder grammar while bounding both encoded and decoded allocations.
fn web_base64(value: &str, max_bytes: usize) -> Result<Vec<u8>> {
    validate_ingress_length(value.len(), MAX_KRM1_TOTAL_BYTES)?;
    let mut clean = value
        .bytes()
        .filter(|b| !matches!(b, b' ' | b'\t' | b'\n' | b'\r' | 0x0c))
        .collect::<Vec<_>>();
    validate_ingress_length(clean.len(), max_bytes.div_ceil(3) * 4)?;
    if clean.len() % 4 == 0 {
        if clean.last() == Some(&b'=') {
            clean.pop();
        }
        if clean.last() == Some(&b'=') {
            clean.pop();
        }
    }
    if clean.len() % 4 == 1
        || clean
            .iter()
            .any(|b| !b.is_ascii_alphanumeric() && !matches!(b, b'+' | b'/'))
    {
        return Err(ConfidentialRecordError::InvalidHeader);
    }
    let decoder = GeneralPurpose::new(
        &base64::alphabet::STANDARD,
        GeneralPurposeConfig::new()
            .with_decode_allow_trailing_bits(true)
            .with_decode_padding_mode(DecodePaddingMode::RequireNone),
    );
    let decoded = decoder
        .decode(clean)
        .map_err(|_| ConfidentialRecordError::InvalidHeader)?;
    validate_ingress_length(decoded.len(), max_bytes)?;
    Ok(decoded)
}
fn decode_marks(plain: &[u8], expected_generation: u64) -> Result<RoomMarks> {
    let wire: MarksWire =
        serde_json::from_slice(plain).map_err(|_| ConfidentialRecordError::InvalidHeader)?;
    if wire.room != expected_generation {
        return Err(ConfidentialRecordError::ScopeMismatch);
    }
    let parked = wire
        .parked
        .map(|p| -> Result<_> {
            validate_ingress_length(p.targets.len(), ROOM_ROSTER_MAX_MEMBERS)?;
            let body = web_base64(&p.body, ROOM_COMMIT_BODY_MAX_BYTES)?;
            let targets = p
                .targets
                .0
                .into_iter()
                .map(|t| -> Result<_> {
                    let raw = web_base64(&t.public_key, 32)?;
                    Ok(RoomRosterTarget {
                        device_id: t.device_id,
                        public_key: raw
                            .try_into()
                            .map_err(|_| ConfidentialRecordError::InvalidHeader)?,
                    })
                })
                .collect::<Result<Vec<_>>>()?;
            Ok(RoomParkedCommit {
                id: p.id,
                commit_request_body: body,
                targets,
            })
        })
        .transpose()?;
    let marks = RoomMarks {
        room: wire.room,
        confirmed: wire.confirmed,
        stop: wire.stop,
        parked,
    };
    marks.validate()?;
    Ok(marks)
}

fn seal_record(
    magic: &[u8; 4],
    aad: &[u8],
    key: &[u8; 32],
    plain: &[u8],
    nonce: [u8; 12],
    cap: usize,
) -> Result<Vec<u8>> {
    validate_ingress_length(
        plain
            .len()
            .checked_add(32)
            .ok_or(ConfidentialRecordError::Capacity)?,
        cap,
    )?;
    let cipher = Aes256Gcm::new_from_slice(key).map_err(|_| ConfidentialRecordError::Crypto)?;
    let mut body = Zeroizing::new(plain.to_vec());
    let tag = cipher
        .encrypt_inout_detached(&Nonce::from(nonce), aad, body.as_mut_slice().into())
        .map_err(|_| ConfidentialRecordError::Crypto)?;
    let mut out = Vec::with_capacity(body.len() + 32);
    out.extend_from_slice(magic);
    out.extend_from_slice(&nonce);
    out.extend_from_slice(&body);
    out.extend_from_slice(&tag);
    Ok(out)
}
fn open_record(
    magic: &[u8; 4],
    aad: &[u8],
    key: &[u8; 32],
    record: &[u8],
    cap: usize,
) -> Result<Zeroizing<Vec<u8>>> {
    validate_ingress_length(record.len(), cap)?;
    need(record.len() >= 32)?;
    if record.get(..4) != Some(magic.as_slice()) {
        return Err(ConfidentialRecordError::InvalidMagic);
    }
    let nonce: [u8; 12] = record[4..16]
        .try_into()
        .map_err(|_| ConfidentialRecordError::InvalidHeader)?;
    let tag_start = record
        .len()
        .checked_sub(16)
        .filter(|n| *n >= 16)
        .ok_or(ConfidentialRecordError::InvalidHeader)?;
    let tag: [u8; 16] = record[tag_start..]
        .try_into()
        .map_err(|_| ConfidentialRecordError::InvalidHeader)?;
    let mut plain = Zeroizing::new(record[16..tag_start].to_vec());
    let cipher = Aes256Gcm::new_from_slice(key).map_err(|_| ConfidentialRecordError::Crypto)?;
    cipher
        .decrypt_inout_detached(
            &Nonce::from(nonce),
            aad,
            plain.as_mut_slice().into(),
            &Tag::from(tag),
        )
        .map_err(|_| ConfidentialRecordError::AuthenticationFailed)?;
    Ok(plain)
}
fn nonce() -> Result<[u8; 12]> {
    let mut nonce = [0; 12];
    getrandom::fill(&mut nonce).map_err(|_| ConfidentialRecordError::Crypto)?;
    Ok(nonce)
}
pub fn seal_krm1(marks: &RoomMarks, scope: &RoomRecordScope, key: &[u8; 32]) -> Result<Vec<u8>> {
    seal_krm1_with_nonce(marks, scope, key, nonce()?)
}
pub fn seal_krm1_with_nonce(
    marks: &RoomMarks,
    scope: &RoomRecordScope,
    key: &[u8; 32],
    nonce: [u8; 12],
) -> Result<Vec<u8>> {
    marks.validate()?;
    let plain = Zeroizing::new(
        serde_json::to_vec(&marks_wire(marks))
            .map_err(|_| ConfidentialRecordError::InvalidInput)?,
    );
    seal_record(
        b"KRM1",
        &scope.aad("KRM1", Some(marks.room))?,
        key,
        &plain,
        nonce,
        MAX_KRM1_TOTAL_BYTES,
    )
}
pub fn open_krm1(
    record: &[u8],
    scope: &RoomRecordScope,
    expected_generation: u64,
    key: &[u8; 32],
) -> Result<RoomMarks> {
    validate_ingress_length(record.len(), MAX_KRM1_TOTAL_BYTES)?;
    let plain = open_record(
        b"KRM1",
        &scope.aad("KRM1", Some(expected_generation))?,
        key,
        record,
        MAX_KRM1_TOTAL_BYTES,
    )?;
    decode_marks(&plain, expected_generation)
}

#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(from = "DecodedRoomAttachmentMeta")]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
pub struct RoomAttachmentMeta {
    pub attachment_id: String,
    pub attachment_ref: String,
    pub name: String,
    pub mime: String,
    pub size: u64,
}
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(from = "DecodedRoomMessage")]
#[serde(deny_unknown_fields)]
pub struct RoomMessage {
    pub text: String,
    pub attachments: Vec<RoomAttachmentMeta>,
}
// Keep secret fields guarded even when deserialization fails before the outer
// message or attachment is constructed and its zeroizing Drop can run.
#[derive(Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
struct DecodedRoomAttachmentMeta {
    attachment_id: String,
    attachment_ref: String,
    name: SecretText,
    mime: SecretText,
    #[serde(deserialize_with = "web_integer")]
    size: u64,
}
impl From<DecodedRoomAttachmentMeta> for RoomAttachmentMeta {
    fn from(mut raw: DecodedRoomAttachmentMeta) -> Self {
        Self {
            attachment_id: raw.attachment_id,
            attachment_ref: raw.attachment_ref,
            name: std::mem::take(&mut *raw.name.0),
            mime: std::mem::take(&mut *raw.mime.0),
            size: raw.size,
        }
    }
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct DecodedRoomMessage {
    text: SecretText,
    #[serde(deserialize_with = "attachments_decode")]
    attachments: Vec<RoomAttachmentMeta>,
}
impl From<DecodedRoomMessage> for RoomMessage {
    fn from(mut raw: DecodedRoomMessage) -> Self {
        Self {
            text: std::mem::take(&mut *raw.text.0),
            attachments: raw.attachments,
        }
    }
}
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
pub struct RoomHistoryItem {
    #[serde(deserialize_with = "web_integer")]
    pub sequence: u64,
    pub sender_device_id: String,
    pub own: bool,
    pub message: RoomMessage,
}
macro_rules! redacted {
    ($($name:ty),+ $(,)?) => { $(impl fmt::Debug for $name {
        fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result { f.write_str(concat!(stringify!($name), "([redacted])")) }
    })+ };
}
redacted!(RoomAttachmentMeta, RoomMessage, RoomHistoryItem);
impl Drop for RoomAttachmentMeta {
    fn drop(&mut self) {
        self.name.zeroize();
        self.mime.zeroize();
    }
}
impl Drop for RoomMessage {
    fn drop(&mut self) {
        self.text.zeroize();
    }
}
fn utf16_len(value: &str) -> usize {
    value.encode_utf16().count()
}
fn label(value: &str, max: usize) -> Result<()> {
    need(!value.is_empty() && utf16_len(value) <= max && value.chars().all(|c| u32::from(c) >= 32))
}
fn mime(value: &str) -> bool {
    let token = |v: &str| {
        !v.is_empty()
            && v.bytes()
                .next()
                .is_some_and(|b| b.is_ascii_lowercase() || b.is_ascii_digit())
            && v.bytes()
                .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b"!#$&^_.+-".contains(&b))
    };
    value
        .split_once('/')
        .is_some_and(|(a, b)| token(a) && token(b))
}
pub fn validate_room_message(message: &RoomMessage) -> Result<()> {
    need(
        utf16_len(&message.text) <= ROOM_TEXT_MAX_CHARS
            && (!message.text.is_empty() || !message.attachments.is_empty()),
    )?;
    validate_ingress_length(message.attachments.len(), ROOM_ATTACHMENTS_MAX)?;
    let mut ids = HashSet::new();
    for attachment in &message.attachments {
        uuid(&attachment.attachment_id)?;
        uuid(&attachment.attachment_ref)?;
        need(ids.insert(&attachment.attachment_id))?;
        integer(attachment.size, true)?;
        need(attachment.size <= 25 * 1024 * 1024 - 16)?;
        label(&attachment.name, 255)?;
        label(&attachment.mime, 127)?;
        need(mime(&attachment.mime))?;
    }
    Ok(())
}
pub fn validate_room_history(items: &[RoomHistoryItem]) -> Result<()> {
    validate_ingress_length(items.len(), ROOM_HISTORY_MAX_ITEMS)?;
    let mut previous = 0;
    for item in items {
        integer(item.sequence, true)?;
        need(item.sequence > previous)?;
        previous = item.sequence;
        uuid(&item.sender_device_id)?;
        validate_room_message(&item.message)?;
    }
    Ok(())
}
pub fn seal_kry1(
    items: &[RoomHistoryItem],
    scope: &RoomRecordScope,
    key: &[u8; 32],
) -> Result<Vec<u8>> {
    seal_kry1_with_nonce(items, scope, key, nonce()?)
}
pub fn seal_kry1_with_nonce(
    items: &[RoomHistoryItem],
    scope: &RoomRecordScope,
    key: &[u8; 32],
    nonce: [u8; 12],
) -> Result<Vec<u8>> {
    validate_room_history(items)?;
    let plain = Zeroizing::new(
        serde_json::to_vec(items).map_err(|_| ConfidentialRecordError::InvalidInput)?,
    );
    validate_ingress_length(plain.len(), HISTORY_MAX_BYTES)?;
    seal_record(
        b"KRY1",
        &scope.aad("KRY1", None)?,
        key,
        &plain,
        nonce,
        MAX_KRY1_TOTAL_BYTES,
    )
}
pub fn open_kry1(
    record: &[u8],
    scope: &RoomRecordScope,
    key: &[u8; 32],
) -> Result<Vec<RoomHistoryItem>> {
    validate_ingress_length(record.len(), MAX_KRY1_TOTAL_BYTES)?;
    let plain = open_record(
        b"KRY1",
        &scope.aad("KRY1", None)?,
        key,
        record,
        MAX_KRY1_TOTAL_BYTES,
    )?;
    let items: BoundedList<RoomHistoryItem, ROOM_HISTORY_MAX_ITEMS> =
        serde_json::from_slice(&plain).map_err(|_| ConfidentialRecordError::InvalidHeader)?;
    let items = items.0;
    validate_room_history(&items)?;
    Ok(items)
}

pub const CONFIDENTIAL_MARKER: &str = "io.kodera.room.confidential";
pub const ROOM_ENCRYPTION: &str = "m.room.encryption";
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RoomBoundary {
    Unknown,
    Ordinary,
    Community,
    ConfidentialUnavailable,
    ConfidentialUnverified,
    ConfidentialVerified,
    Invalid,
}
pub fn permits_plaintext(boundary: RoomBoundary) -> bool {
    matches!(boundary, RoomBoundary::Ordinary | RoomBoundary::Community)
}
pub fn is_confidential_boundary(boundary: RoomBoundary) -> bool {
    matches!(
        boundary,
        RoomBoundary::ConfidentialUnavailable
            | RoomBoundary::ConfidentialUnverified
            | RoomBoundary::ConfidentialVerified
    )
}
#[derive(Clone, Debug)]
pub struct RoomStateValue {
    pub sender: Option<String>,
    pub content: serde_json::Value,
}
#[derive(Default, Debug)]
pub struct RoomBoundaryTracker {
    protected: HashSet<String>,
}
impl RoomBoundaryTracker {
    pub fn new() -> Self {
        Self::default()
    }
    pub fn mark_protected(&mut self, room_id: &str) {
        self.protected.insert(room_id.to_owned());
    }
    pub fn observe(
        &mut self,
        room_id: &str,
        creation: Option<&RoomStateValue>,
        encryption: Option<&RoomStateValue>,
        trusted_creator: &str,
        public_community: bool,
    ) -> RoomBoundary {
        let content = creation.and_then(|c| c.content.as_object());
        let marker = content.is_some_and(|c| c.contains_key(CONFIDENTIAL_MARKER));
        if marker || encryption.is_some() {
            self.mark_protected(room_id);
        }
        let Some(content) = content else {
            return if self.protected.contains(room_id) {
                RoomBoundary::Invalid
            } else {
                RoomBoundary::Unknown
            };
        };
        if !marker {
            return if self.protected.contains(room_id) {
                RoomBoundary::Invalid
            } else if public_community {
                RoomBoundary::Community
            } else {
                RoomBoundary::Ordinary
            };
        }
        let algorithm = content.get(CONFIDENTIAL_MARKER).and_then(|v| v.as_str());
        let initial = encryption.and_then(|c| c.content.as_object());
        if public_community
            || !trusted_creator.starts_with('@')
            || !trusted_creator.contains(':')
            || !matches!(algorithm, Some("io.kodera.mls.v1" | "m.megolm.v1.aes-sha2"))
            || creation.and_then(|c| c.sender.as_deref()) != Some(trusted_creator)
            || encryption.and_then(|c| c.sender.as_deref()) != Some(trusted_creator)
            || !initial.is_some_and(|v| {
                v.len() == 1 && v.get("algorithm").and_then(|v| v.as_str()) == algorithm
            })
        {
            RoomBoundary::Invalid
        } else {
            RoomBoundary::ConfidentialUnavailable
        }
    }
}
#[derive(Clone, Debug)]
pub struct SessionRosterEntry {
    pub device_id: String,
    pub signing_key: String,
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum DiscoveredDeviceState {
    Signed,
    Missing,
    Invalid,
}
#[derive(Clone, Debug)]
pub struct SessionDeviceEvidence {
    pub device_id: String,
    pub state: DiscoveredDeviceState,
    pub signing_key: Option<String>,
    pub master_key: Option<String>,
}
#[derive(Clone, Debug)]
pub struct ConfidentialSessionEvidence {
    pub session_ready: bool,
    pub rekey_required: bool,
    pub roster: Vec<SessionRosterEntry>,
    pub devices: Vec<SessionDeviceEvidence>,
    pub trusted: BTreeMap<String, String>,
    pub own: Option<SessionRosterEntry>,
}
pub fn classify_confidential_session(evidence: &ConfidentialSessionEvidence) -> RoomBoundary {
    use RoomBoundary::*;
    if !evidence.session_ready || evidence.roster.is_empty() {
        return ConfidentialUnavailable;
    }
    if evidence.rekey_required {
        return ConfidentialUnverified;
    }
    let Some(own) = &evidence.own else {
        return ConfidentialUnverified;
    };
    if own.device_id.is_empty()
        || own.signing_key.is_empty()
        || evidence.devices.iter().any(|d| {
            d.device_id.is_empty()
                || d.signing_key.as_ref().is_some_and(|s| s.is_empty())
                || d.master_key.as_ref().is_some_and(|s| s.is_empty())
        })
    {
        return ConfidentialUnverified;
    }
    let verified: BTreeMap<_, _> = evidence.devices.iter().map(|d| (&d.device_id, d)).collect();
    if verified.len() != evidence.devices.len() || verified.len() != evidence.roster.len() {
        return ConfidentialUnverified;
    }
    let mut seen: HashSet<&str> = HashSet::new();
    for member in &evidence.roster {
        if member.device_id.is_empty()
            || member.signing_key.is_empty()
            || !seen.insert(member.device_id.as_str())
        {
            return ConfidentialUnverified;
        }
        let Some(device) = verified.get(&member.device_id) else {
            return ConfidentialUnverified;
        };
        if member.device_id == own.device_id {
            if member.signing_key != own.signing_key {
                return ConfidentialUnverified;
            }
            continue;
        }
        if device.state != DiscoveredDeviceState::Signed
            || device.signing_key.as_ref() != Some(&member.signing_key)
            || device.master_key.is_none()
            || evidence.trusted.get(&member.device_id) != device.master_key.as_ref()
        {
            return ConfidentialUnverified;
        }
    }
    if !evidence.roster.iter().any(|m| m.device_id == own.device_id) {
        return ConfidentialUnverified;
    }
    ConfidentialVerified
}

/// Network failure, timeout and lost response are all `Unknown`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum StagedCommitOutcome {
    Unknown,
    Accepted {
        request_epoch: u64,
        epoch: u64,
        commit_sha256: [u8; 32],
        commit_sequence: u64,
    },
    /// A durable answer for these exact signed request bytes, naming a winning commit.
    Refused {
        request_epoch: u64,
        winning_epoch: u64,
        winning_commit_sha256: [u8; 32],
        room_epoch: u64,
        recorded: bool,
    },
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum StagedCommitDecision {
    KeepStaged,
    Confirm { sequence: u64 },
    Abort,
}
pub fn decide_staged_commit_outcome(
    staged_epoch: u64,
    staged_commit: &[u8],
    outcome: &StagedCommitOutcome,
) -> StagedCommitDecision {
    use StagedCommitDecision::*;
    let Some(next_epoch) = staged_epoch
        .checked_add(1)
        .filter(|e| *e <= MAX_SAFE_INTEGER)
    else {
        return KeepStaged;
    };
    match outcome {
        StagedCommitOutcome::Unknown => KeepStaged,
        StagedCommitOutcome::Accepted {
            request_epoch,
            epoch,
            commit_sha256,
            commit_sequence,
        } if *request_epoch == staged_epoch
            && *epoch == next_epoch
            && *commit_sha256 == crate::sha256(staged_commit)
            && (1..=MAX_SAFE_INTEGER).contains(commit_sequence) =>
        {
            Confirm {
                sequence: *commit_sequence,
            }
        }
        StagedCommitOutcome::Refused {
            request_epoch,
            winning_epoch,
            winning_commit_sha256,
            room_epoch,
            recorded,
        } if *request_epoch == staged_epoch
            && *winning_epoch == next_epoch
            && *winning_commit_sha256 != crate::sha256(staged_commit)
            && *room_epoch >= *winning_epoch
            && *room_epoch <= MAX_SAFE_INTEGER
            && (*recorded || *room_epoch > *winning_epoch) =>
        {
            Abort
        }
        _ => KeepStaged,
    }
}

// Guard each decoded secret string immediately, including when a later field refuses.
struct SecretText(Zeroizing<String>);
impl Serialize for SecretText {
    fn serialize<S: serde::Serializer>(
        &self,
        serializer: S,
    ) -> std::result::Result<S::Ok, S::Error> {
        self.0.as_str().serialize(serializer)
    }
}
impl<'de> Deserialize<'de> for SecretText {
    fn deserialize<D: serde::Deserializer<'de>>(d: D) -> std::result::Result<Self, D::Error> {
        Ok(Self(Zeroizing::new(String::deserialize(d)?)))
    }
}
impl std::ops::Deref for SecretText {
    type Target = str;
    fn deref(&self) -> &str {
        &self.0
    }
}
impl fmt::Debug for SecretText {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("SecretText([redacted])")
    }
}

pub const ROOM_PAYLOAD_MAX_BYTES: usize = 32_768;
#[derive(Serialize)]
struct ApplicationPayload {
    v: WebInteger,
    text: SecretText,
    attachments: BoundedList<PayloadAttachment, ROOM_ATTACHMENTS_MAX>,
}
ordered!(ApplicationPayload { v: WebInteger => "v", text: SecretText => "text", attachments: BoundedList<PayloadAttachment, ROOM_ATTACHMENTS_MAX> => "attachments" });
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct PayloadAttachment {
    attachment_id: String,
    attachment_ref: String,
    name: SecretText,
    mime: SecretText,
    size: WebInteger,
    descriptor: SecretText,
}
ordered!(PayloadAttachment { attachment_id: String => "attachmentId", attachment_ref: String => "attachmentRef", name: SecretText => "name", mime: SecretText => "mime", size: WebInteger => "size", descriptor: SecretText => "descriptor" });
redacted!(ApplicationPayload, PayloadAttachment);

/// Validate the Web worker's canonical application body, including attachment descriptors.
pub fn parse_application_payload(payload: &[u8]) -> Result<RoomMessage> {
    validate_ingress_length(payload.len(), MAX_USER_PLAINTEXT_BYTES)?;
    validate_ingress_length(payload.len(), ROOM_PAYLOAD_MAX_BYTES)?;
    let raw: ApplicationPayload =
        serde_json::from_slice(payload).map_err(|_| ConfidentialRecordError::InvalidInput)?;
    need(raw.v.0 == 1)?;
    validate_ingress_length(raw.attachments.len(), ROOM_ATTACHMENTS_MAX)?;
    let message = RoomMessage {
        text: raw.text.0.as_str().to_owned(),
        attachments: raw
            .attachments
            .iter()
            .map(|a| RoomAttachmentMeta {
                attachment_id: a.attachment_id.clone(),
                attachment_ref: a.attachment_ref.clone(),
                name: a.name.0.as_str().to_owned(),
                mime: a.mime.0.as_str().to_owned(),
                size: a.size.0,
            })
            .collect(),
    };
    for a in raw.attachments.iter() {
        need(utf16_len(&a.descriptor) <= 1024)?;
    }
    validate_room_message(&message)?;
    Ok(message)
}
