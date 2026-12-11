//! `KDV2` mobile session vault: one entry per issuer, Matrix sessions keyed by
//! `(server_name, user_id)` inside it, each sealed with AES-256-GCM under additional
//! authenticated data binding `(issuer, server_name, user_id)` (ADR-0027, IC-9).
//!
//! Wire format of one sealed session, identical to `KDV1` apart from the magic and the AAD:
//!
//! ```text
//! "KDV2" || nonce (12 bytes) || ciphertext (1..=262_144 bytes) || GCM tag (16 bytes)
//! AAD = "kodera-mobile-session-vault-kdv2\0"
//!       || be32(len issuer) || issuer || be32(len server_name) || server_name
//!       || be32(len user_id) || user_id
//! ```
//!
//! The one-time `KDV1 -> KDV2` migration opens a `KDV1` blob under its `(org_id, device_id)`
//! binding and re-seals the same plaintext bytes under the target `KDV2` binding; it never
//! interprets the legacy payload. Vectors: `vectors/mobile-vault-v2.txt`, which the Swift and
//! Kotlin ports (planned: B1 slices IO1 and AN1) must reproduce byte-for-byte.

use std::fmt;

#[cfg(feature = "openmls-engine")]
use std::collections::{BTreeMap, BTreeSet};

#[cfg(feature = "openmls-engine")]
use aes_gcm::{aead::AeadInOut, Aes256Gcm, KeyInit, Nonce, Tag};

#[cfg(feature = "openmls-engine")]
use crate::mobile_ffi::{
    session_vault_open, FfiJsonValue, MobileFfiError, StrictFfiJson, MAX_UUID_V7_TIMESTAMP_MS,
};
pub use crate::mobile_ffi::{
    MAX_SESSION_VAULT_PLAINTEXT_BYTES, SESSION_VAULT_MAGIC, SESSION_VAULT_NONCE_BYTES,
    SESSION_VAULT_TAG_BYTES,
};
#[cfg(feature = "openmls-engine")]
use crate::{encode_hex, OrganisationId};

/// `KDV2` magic prefix.
pub const SESSION_VAULT_V2_MAGIC: &[u8; 4] = b"KDV2";
/// Domain separator opening every `KDV2` AAD.
pub const SESSION_VAULT_V2_AAD_DOMAIN: &[u8] = b"kodera-mobile-session-vault-kdv2\0";
/// Bounds on the bound identifiers, in UTF-8 bytes.
pub const MAX_VAULT_ISSUER_BYTES: usize = 512;
pub const MAX_VAULT_SERVER_NAME_BYTES: usize = 255;
pub const MAX_VAULT_USER_ID_BYTES: usize = 255;
/// Bounds on the session record fields, in bytes.
pub const MAX_VAULT_TOKEN_BYTES: usize = 4_096;
pub const MAX_VAULT_DEVICE_ID_BYTES: usize = 255;
pub const MAX_VAULT_PUSHER_ID_BYTES: usize = 512;
pub const MAX_VAULT_PUSHERS_PER_SESSION: usize = 16;
/// Sessions held by one issuer entry.
pub const MAX_VAULT_SESSIONS_PER_ISSUER: usize = 64;
/// Canonical issuer entry JSON bound.
pub const MAX_VAULT_ENTRY_JSON_BYTES: usize = 4 * 1_048_576;
/// Issuer entry schema version (`"v"`).
pub const VAULT_ENTRY_SCHEMA_VERSION: u64 = 2;

const SEALED_OVERHEAD: usize = 4 + SESSION_VAULT_NONCE_BYTES + SESSION_VAULT_TAG_BYTES;

/// Refusals of the `KDV2` codec. No variant carries input bytes or secrets.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum VaultV2Error {
    /// A bound identifier, key or record field is empty, oversized or not canonical.
    InvalidInput(&'static str),
    /// Plaintext empty or above `MAX_SESSION_VAULT_PLAINTEXT_BYTES`, or sealed blob too long.
    Capacity,
    /// Shorter than the four magic bytes, or than magic + nonce + 1 + tag.
    Truncated,
    /// A magic prefix that is neither `KDV1` nor `KDV2`.
    UnknownVersion,
    /// A known version presented to the other version's opener (`KDV1` to `open_v2`, ...).
    VersionMismatch {
        expected: SessionVaultVersion,
        found: SessionVaultVersion,
    },
    /// Wrong key, wrong binding, or a modified nonce, ciphertext or tag.
    AuthenticationFailed,
}

impl fmt::Display for VaultV2Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidInput(field) => write!(f, "invalid vault input: {field}"),
            Self::Capacity => f.write_str("vault payload outside size bounds"),
            Self::Truncated => f.write_str("truncated vault blob"),
            Self::UnknownVersion => f.write_str("unknown vault version"),
            Self::VersionMismatch { expected, found } => {
                write!(f, "vault version {found:?} where {expected:?} is required")
            }
            Self::AuthenticationFailed => f.write_str("vault authentication failed"),
        }
    }
}

impl std::error::Error for VaultV2Error {}

/// Versions recognised by [`session_vault_version`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SessionVaultVersion {
    V1,
    V2,
}

/// Classifies a sealed blob by its magic prefix; any other prefix is `UnknownVersion`.
pub fn session_vault_version(sealed: &[u8]) -> Result<SessionVaultVersion, VaultV2Error> {
    match sealed.get(..4) {
        None => Err(VaultV2Error::Truncated),
        Some(m) if m == SESSION_VAULT_MAGIC => Ok(SessionVaultVersion::V1),
        Some(m) if m == SESSION_VAULT_V2_MAGIC => Ok(SessionVaultVersion::V2),
        Some(_) => Err(VaultV2Error::UnknownVersion),
    }
}

fn is_visible_ascii(b: u8) -> bool {
    (0x21..=0x7e).contains(&b)
}

/// Opaque ASCII text stored in the record: visible ASCII without `"` or `\`, so the
/// canonical JSON needs no escaping on any platform.
fn validate_opaque(value: &str, max: usize, field: &'static str) -> Result<(), VaultV2Error> {
    let ok = !value.is_empty()
        && value.len() <= max
        && value
            .bytes()
            .all(|b| is_visible_ascii(b) && b != b'"' && b != b'\\');
    ok.then_some(()).ok_or(VaultV2Error::InvalidInput(field))
}

/// `https://` issuer, compared byte-for-byte with the ID token's `iss`: visible ASCII, a
/// non-empty host, no trailing `/`, no query or fragment.
pub fn validate_vault_issuer(issuer: &str) -> Result<(), VaultV2Error> {
    const ERR: VaultV2Error = VaultV2Error::InvalidInput("issuer");
    validate_opaque(issuer, MAX_VAULT_ISSUER_BYTES, "issuer")?;
    let rest = issuer.strip_prefix("https://").ok_or(ERR)?;
    if rest.is_empty() || rest.starts_with('/') || rest.ends_with('/') || rest.contains(['?', '#'])
    {
        return Err(ERR);
    }
    Ok(())
}

/// Lowercase Matrix server name: a DNS name or IPv4 address, or a bracketed IPv6 literal,
/// with an optional `:port` (1..=65535, no leading zero).
pub fn validate_vault_server_name(server_name: &str) -> Result<(), VaultV2Error> {
    const ERR: VaultV2Error = VaultV2Error::InvalidInput("server_name");
    if server_name.is_empty() || server_name.len() > MAX_VAULT_SERVER_NAME_BYTES {
        return Err(ERR);
    }
    let (host_ok, port) = if let Some(inner) = server_name.strip_prefix('[') {
        let end = inner.find(']').ok_or(ERR)?;
        let literal = &inner[..end];
        let ok = !literal.is_empty()
            && literal.contains(':')
            && literal.bytes().all(|b| {
                b.is_ascii_digit() || (b'a'..=b'f').contains(&b) || b == b':' || b == b'.'
            });
        (ok, &inner[end + 1..])
    } else {
        let split = server_name.find(':').unwrap_or(server_name.len());
        let host = &server_name[..split];
        let ok = !host.is_empty()
            && host.split('.').all(|label| {
                !label.is_empty()
                    && label.len() <= 63
                    && !label.starts_with('-')
                    && !label.ends_with('-')
                    && label
                        .bytes()
                        .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')
            });
        (ok, &server_name[split..])
    };
    if !host_ok {
        return Err(ERR);
    }
    if port.is_empty() {
        return Ok(());
    }
    let digits = port.strip_prefix(':').ok_or(ERR)?;
    let ok = (1..=5).contains(&digits.len())
        && !digits.starts_with('0')
        && digits.bytes().all(|b| b.is_ascii_digit())
        && digits.parse::<u32>().is_ok_and(|p| p <= 65_535);
    ok.then_some(()).ok_or(ERR)
}

/// Canonical Matrix user ID `@localpart:server_name` with the bound `server_name` exactly and a
/// lowercase localpart of `[a-z0-9._=\-/+]`.
pub fn validate_vault_user_id(user_id: &str, server_name: &str) -> Result<(), VaultV2Error> {
    const ERR: VaultV2Error = VaultV2Error::InvalidInput("user_id");
    validate_vault_server_name(server_name)?;
    if user_id.len() > MAX_VAULT_USER_ID_BYTES {
        return Err(ERR);
    }
    let rest = user_id.strip_prefix('@').ok_or(ERR)?;
    let (localpart, server) = rest.split_once(':').ok_or(ERR)?;
    let ok = server == server_name
        && !localpart.is_empty()
        && localpart
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b"._=-/+".contains(&b));
    ok.then_some(()).ok_or(ERR)
}

/// `installation_id`: canonical unpadded base64url of 16 to 32 bytes (ADR-0027 `InstallationId`).
pub fn validate_installation_id(installation_id: &str) -> Result<(), VaultV2Error> {
    const ERR: VaultV2Error = VaultV2Error::InvalidInput("installation_id");
    let len = installation_id.len();
    if !(22..=43).contains(&len) || len % 4 == 1 {
        return Err(ERR);
    }
    let mut last = 0u8;
    for b in installation_id.bytes() {
        last = match b {
            b'A'..=b'Z' => b - b'A',
            b'a'..=b'z' => b - b'a' + 26,
            b'0'..=b'9' => b - b'0' + 52,
            b'-' => 62,
            b'_' => 63,
            _ => return Err(ERR),
        };
    }
    // Unused low bits of the final symbol must be zero, so each byte string has one encoding.
    let unused_bits = (len * 6) % 8;
    if last & ((1u8 << unused_bits) - 1) != 0 {
        return Err(ERR);
    }
    Ok(())
}

/// Canonical domain-separated, length-prefixed AAD binding `(issuer, server_name, user_id)`.
pub fn session_vault_v2_aad(
    issuer: &str,
    server_name: &str,
    user_id: &str,
) -> Result<Vec<u8>, VaultV2Error> {
    validate_vault_issuer(issuer)?;
    validate_vault_user_id(user_id, server_name)?;
    let fields = [
        issuer.as_bytes(),
        server_name.as_bytes(),
        user_id.as_bytes(),
    ];
    let mut aad = Vec::with_capacity(
        SESSION_VAULT_V2_AAD_DOMAIN.len() + 12 + fields.iter().map(|f| f.len()).sum::<usize>(),
    );
    aad.extend_from_slice(SESSION_VAULT_V2_AAD_DOMAIN);
    for field in fields {
        aad.extend_from_slice(&(field.len() as u32).to_be_bytes());
        aad.extend_from_slice(field);
    }
    Ok(aad)
}

#[cfg(feature = "openmls-engine")]
fn random_nonce() -> Result<[u8; SESSION_VAULT_NONCE_BYTES], VaultV2Error> {
    let mut nonce = [0u8; SESSION_VAULT_NONCE_BYTES];
    getrandom::fill(&mut nonce).map_err(|_| VaultV2Error::InvalidInput("nonce"))?;
    Ok(nonce)
}

/// Seals one session for `(issuer, server_name, user_id)`. `nonce` is `None` in production; a
/// fixed nonce exists for the vectors only.
#[cfg(feature = "openmls-engine")]
pub fn session_vault_v2_seal(
    issuer: &str,
    server_name: &str,
    user_id: &str,
    key: &[u8; 32],
    nonce: Option<[u8; SESSION_VAULT_NONCE_BYTES]>,
    plaintext: &[u8],
) -> Result<Vec<u8>, VaultV2Error> {
    if plaintext.is_empty() || plaintext.len() > MAX_SESSION_VAULT_PLAINTEXT_BYTES {
        return Err(VaultV2Error::Capacity);
    }
    let aad = session_vault_v2_aad(issuer, server_name, user_id)?;
    let nonce = match nonce {
        Some(n) => n,
        None => random_nonce()?,
    };
    let cipher = Aes256Gcm::new_from_slice(key).map_err(|_| VaultV2Error::InvalidInput("key"))?;
    let mut buffer = zeroize::Zeroizing::new(plaintext.to_vec());
    let tag = cipher
        .encrypt_inout_detached(&Nonce::from(nonce), &aad, buffer.as_mut_slice().into())
        .map_err(|_| VaultV2Error::AuthenticationFailed)?;
    let mut sealed = Vec::with_capacity(SEALED_OVERHEAD + buffer.len());
    sealed.extend_from_slice(SESSION_VAULT_V2_MAGIC);
    sealed.extend_from_slice(&nonce);
    sealed.extend_from_slice(&buffer);
    sealed.extend_from_slice(&tag);
    Ok(sealed)
}

/// Checks the version and length bounds of a blob expected to be `KDV2`, without a key.
pub fn session_vault_v2_check_frame(sealed: &[u8]) -> Result<(), VaultV2Error> {
    match session_vault_version(sealed)? {
        SessionVaultVersion::V2 => {}
        found => {
            return Err(VaultV2Error::VersionMismatch {
                expected: SessionVaultVersion::V2,
                found,
            })
        }
    }
    if sealed.len() < SEALED_OVERHEAD + 1 {
        return Err(VaultV2Error::Truncated);
    }
    if sealed.len() > SEALED_OVERHEAD + MAX_SESSION_VAULT_PLAINTEXT_BYTES {
        return Err(VaultV2Error::Capacity);
    }
    Ok(())
}

/// Opens a `KDV2` blob under `(issuer, server_name, user_id)`. A `KDV1` blob is refused with
/// `VersionMismatch`, any other prefix with `UnknownVersion`.
#[cfg(feature = "openmls-engine")]
pub fn session_vault_v2_open(
    issuer: &str,
    server_name: &str,
    user_id: &str,
    key: &[u8; 32],
    sealed: &[u8],
) -> Result<zeroize::Zeroizing<Vec<u8>>, VaultV2Error> {
    session_vault_v2_check_frame(sealed)?;
    let aad = session_vault_v2_aad(issuer, server_name, user_id)?;
    let header_end = 4 + SESSION_VAULT_NONCE_BYTES;
    let tag_start = sealed.len() - SESSION_VAULT_TAG_BYTES;
    let mut nonce = [0u8; SESSION_VAULT_NONCE_BYTES];
    nonce.copy_from_slice(&sealed[4..header_end]);
    let mut tag = [0u8; SESSION_VAULT_TAG_BYTES];
    tag.copy_from_slice(&sealed[tag_start..]);
    let mut buffer = zeroize::Zeroizing::new(sealed[header_end..tag_start].to_vec());
    let cipher = Aes256Gcm::new_from_slice(key).map_err(|_| VaultV2Error::InvalidInput("key"))?;
    cipher
        .decrypt_inout_detached(
            &Nonce::from(nonce),
            &aad,
            buffer.as_mut_slice().into(),
            &Tag::from(tag),
        )
        .map_err(|_| VaultV2Error::AuthenticationFailed)?;
    Ok(buffer)
}

/// Opens a `KDV1` blob, refusing `KDV2` with `VersionMismatch` and any other prefix with
/// `UnknownVersion` before the unchanged `KDV1` opener runs.
#[cfg(feature = "openmls-engine")]
pub fn session_vault_v1_open_checked(
    org_id: &OrganisationId,
    device_id: &str,
    key: &[u8; 32],
    sealed: &[u8],
) -> Result<zeroize::Zeroizing<Vec<u8>>, VaultV2Error> {
    match session_vault_version(sealed)? {
        SessionVaultVersion::V1 => {}
        found => {
            return Err(VaultV2Error::VersionMismatch {
                expected: SessionVaultVersion::V1,
                found,
            })
        }
    }
    session_vault_open(org_id, device_id, key, sealed).map_err(|err| match err {
        MobileFfiError::AuthenticationFailed => VaultV2Error::AuthenticationFailed,
        MobileFfiError::Capacity => VaultV2Error::Capacity,
        _ if sealed.len() < SEALED_OVERHEAD + 1 => VaultV2Error::Truncated,
        _ => VaultV2Error::InvalidInput("kdv1"),
    })
}

/// One-time `KDV1 -> KDV2` migration: opens the `KDV1` blob under `(org_id, device_id)` and
/// re-seals the same plaintext under `(issuer, server_name, user_id)`. Pure and deterministic for
/// a fixed nonce; the `KDV1` blob is not modified, so a failed migration leaves it readable.
#[allow(clippy::too_many_arguments)]
#[cfg(feature = "openmls-engine")]
pub fn migrate_kdv1_to_kdv2(
    kdv1_sealed: &[u8],
    org_id: &OrganisationId,
    device_id: &str,
    kdv1_key: &[u8; 32],
    issuer: &str,
    server_name: &str,
    user_id: &str,
    kdv2_key: &[u8; 32],
    nonce: Option<[u8; SESSION_VAULT_NONCE_BYTES]>,
) -> Result<Vec<u8>, VaultV2Error> {
    session_vault_v2_aad(issuer, server_name, user_id)?;
    let plaintext = session_vault_v1_open_checked(org_id, device_id, kdv1_key, kdv1_sealed)?;
    session_vault_v2_seal(issuer, server_name, user_id, kdv2_key, nonce, &plaintext)
}

// ---------------------------------------------------------------------------
// Session record (the plaintext of one `KDV2` blob) and the issuer entry
// ---------------------------------------------------------------------------

/// The two session roles of ADR-0027.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MatrixSessionRole {
    App,
    Notifications,
}

impl MatrixSessionRole {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::App => "app",
            Self::Notifications => "notifications",
        }
    }

    pub fn parse(raw: &str) -> Result<Self, VaultV2Error> {
        match raw {
            "app" => Ok(Self::App),
            "notifications" => Ok(Self::Notifications),
            _ => Err(VaultV2Error::InvalidInput("role")),
        }
    }
}

/// One Matrix session. Canonical encoding: JSON, keys sorted, no whitespace, `refresh_token`
/// omitted when absent, `pusher_ids` sorted and unique:
/// `{"access_token":…,"device_id":…,"issued_at_ms":N,"pusher_ids":[…],"refresh_token":…,"role":…}`.
#[cfg(feature = "openmls-engine")]
#[derive(PartialEq, Eq)]
pub struct MatrixSessionRecord {
    pub role: MatrixSessionRole,
    pub device_id: String,
    pub access_token: String,
    pub refresh_token: Option<String>,
    pub pusher_ids: BTreeSet<String>,
    pub issued_at_ms: u64,
}

#[cfg(feature = "openmls-engine")]
impl fmt::Debug for MatrixSessionRecord {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("MatrixSessionRecord")
            .field("role", &self.role)
            .field("device_id", &self.device_id)
            .field("access_token", &"[redacted]")
            .field("refresh_token", &"[redacted]")
            .field("pusher_ids", &self.pusher_ids.len())
            .field("issued_at_ms", &self.issued_at_ms)
            .finish()
    }
}

#[cfg(feature = "openmls-engine")]
impl Drop for MatrixSessionRecord {
    fn drop(&mut self) {
        let tokens = [
            Some(std::mem::take(&mut self.access_token)),
            self.refresh_token.take(),
        ];
        for token in tokens.into_iter().flatten() {
            crate::wipe_bytes(&mut token.into_bytes());
        }
    }
}

#[cfg(feature = "openmls-engine")]
fn json_err(_: MobileFfiError) -> VaultV2Error {
    VaultV2Error::InvalidInput("json")
}

#[cfg(feature = "openmls-engine")]
fn only_keys(
    map: &BTreeMap<String, FfiJsonValue>,
    allowed: &[&str],
    field: &'static str,
) -> Result<(), VaultV2Error> {
    map.keys()
        .all(|k| allowed.contains(&k.as_str()))
        .then_some(())
        .ok_or(VaultV2Error::InvalidInput(field))
}

#[cfg(feature = "openmls-engine")]
fn str_field<'a>(
    map: &'a BTreeMap<String, FfiJsonValue>,
    key: &str,
    field: &'static str,
) -> Result<&'a str, VaultV2Error> {
    map.get(key)
        .and_then(FfiJsonValue::as_str)
        .ok_or(VaultV2Error::InvalidInput(field))
}

#[cfg(feature = "openmls-engine")]
impl MatrixSessionRecord {
    pub fn validate(&self) -> Result<(), VaultV2Error> {
        validate_opaque(&self.device_id, MAX_VAULT_DEVICE_ID_BYTES, "device_id")?;
        validate_opaque(&self.access_token, MAX_VAULT_TOKEN_BYTES, "access_token")?;
        if let Some(refresh) = &self.refresh_token {
            validate_opaque(refresh, MAX_VAULT_TOKEN_BYTES, "refresh_token")?;
        }
        if self.pusher_ids.len() > MAX_VAULT_PUSHERS_PER_SESSION {
            return Err(VaultV2Error::InvalidInput("pusher_ids"));
        }
        for pusher in &self.pusher_ids {
            validate_opaque(pusher, MAX_VAULT_PUSHER_ID_BYTES, "pusher_ids")?;
        }
        if self.issued_at_ms > MAX_UUID_V7_TIMESTAMP_MS {
            return Err(VaultV2Error::InvalidInput("issued_at_ms"));
        }
        Ok(())
    }

    pub fn to_canonical_json(&self) -> Result<zeroize::Zeroizing<Vec<u8>>, VaultV2Error> {
        self.validate()?;
        let mut out = zeroize::Zeroizing::new(Vec::with_capacity(256));
        let mut push = |s: &str| out.extend_from_slice(s.as_bytes());
        push("{\"access_token\":\"");
        push(&self.access_token);
        push("\",\"device_id\":\"");
        push(&self.device_id);
        push("\",\"issued_at_ms\":");
        push(&self.issued_at_ms.to_string());
        push(",\"pusher_ids\":[");
        for (i, pusher) in self.pusher_ids.iter().enumerate() {
            push(if i == 0 { "\"" } else { ",\"" });
            push(pusher);
            push("\"");
        }
        push("]");
        if let Some(refresh) = &self.refresh_token {
            push(",\"refresh_token\":\"");
            push(refresh);
            push("\"");
        }
        push(",\"role\":\"");
        push(self.role.as_str());
        push("\"}");
        Ok(out)
    }

    /// Parses the canonical encoding only: any other spelling of the same record is refused.
    pub fn from_canonical_json(raw: &[u8]) -> Result<Self, VaultV2Error> {
        const FIELD: &str = "session_record";
        let map = StrictFfiJson::parse_object(raw, MAX_SESSION_VAULT_PLAINTEXT_BYTES)
            .map_err(json_err)?;
        only_keys(
            &map,
            &[
                "access_token",
                "device_id",
                "issued_at_ms",
                "pusher_ids",
                "refresh_token",
                "role",
            ],
            FIELD,
        )?;
        let pushers = map
            .get("pusher_ids")
            .and_then(FfiJsonValue::as_array)
            .ok_or(VaultV2Error::InvalidInput("pusher_ids"))?;
        let mut pusher_ids = BTreeSet::new();
        for pusher in pushers {
            let p = pusher
                .as_str()
                .ok_or(VaultV2Error::InvalidInput("pusher_ids"))?;
            pusher_ids.insert(p.to_owned());
        }
        let refresh_token = match map.get("refresh_token") {
            None => None,
            Some(v) => Some(
                v.as_str()
                    .ok_or(VaultV2Error::InvalidInput("refresh_token"))?
                    .to_owned(),
            ),
        };
        let record = Self {
            role: MatrixSessionRole::parse(str_field(&map, "role", "role")?)?,
            device_id: str_field(&map, "device_id", "device_id")?.to_owned(),
            access_token: str_field(&map, "access_token", "access_token")?.to_owned(),
            refresh_token,
            pusher_ids,
            issued_at_ms: map
                .get("issued_at_ms")
                .and_then(FfiJsonValue::as_u64)
                .ok_or(VaultV2Error::InvalidInput("issued_at_ms"))?,
        };
        if record.to_canonical_json()?.as_slice() != raw {
            return Err(VaultV2Error::InvalidInput(FIELD));
        }
        Ok(record)
    }
}

/// The vault entry of one issuer: its `installation_id` and its sealed sessions keyed by
/// `(server_name, user_id)`. Canonical encoding (keys sorted, sessions sorted by key):
/// `{"installation_id":…,"issuer":…,"sessions":[{"sealed_hex":…,"server_name":…,"user_id":…}],"v":2}`,
/// `installation_id` omitted when absent.
#[cfg(feature = "openmls-engine")]
#[derive(Clone, PartialEq, Eq)]
pub struct IssuerVaultEntry {
    issuer: String,
    installation_id: Option<String>,
    sessions: BTreeMap<(String, String), Vec<u8>>,
}

#[cfg(feature = "openmls-engine")]
impl fmt::Debug for IssuerVaultEntry {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("IssuerVaultEntry")
            .field("issuer", &self.issuer)
            .field(
                "installation_id",
                &self.installation_id.as_ref().map(|_| "[redacted]"),
            )
            .field("sessions", &self.sessions.keys().collect::<Vec<_>>())
            .finish()
    }
}

#[cfg(feature = "openmls-engine")]
impl IssuerVaultEntry {
    pub fn new(issuer: &str, installation_id: Option<&str>) -> Result<Self, VaultV2Error> {
        validate_vault_issuer(issuer)?;
        if let Some(id) = installation_id {
            validate_installation_id(id)?;
        }
        Ok(Self {
            issuer: issuer.to_owned(),
            installation_id: installation_id.map(str::to_owned),
            sessions: BTreeMap::new(),
        })
    }

    pub fn issuer(&self) -> &str {
        &self.issuer
    }

    pub fn installation_id(&self) -> Option<&str> {
        self.installation_id.as_deref()
    }

    /// Sets or retires (`None`) the issuer's `installation_id` (IC-17: it is discarded together
    /// with the encryption store).
    pub fn set_installation_id(
        &mut self,
        installation_id: Option<&str>,
    ) -> Result<(), VaultV2Error> {
        if let Some(id) = installation_id {
            validate_installation_id(id)?;
        }
        self.installation_id = installation_id.map(str::to_owned);
        Ok(())
    }

    pub fn session_keys(&self) -> impl Iterator<Item = (&str, &str)> {
        self.sessions.keys().map(|(s, u)| (s.as_str(), u.as_str()))
    }

    pub fn sealed_session(&self, server_name: &str, user_id: &str) -> Option<&[u8]> {
        self.sessions
            .get(&(server_name.to_owned(), user_id.to_owned()))
            .map(Vec::as_slice)
    }

    /// Stores an already sealed `KDV2` blob, such as the output of [`migrate_kdv1_to_kdv2`].
    pub fn insert_sealed(
        &mut self,
        server_name: &str,
        user_id: &str,
        sealed: Vec<u8>,
    ) -> Result<(), VaultV2Error> {
        validate_vault_user_id(user_id, server_name)?;
        session_vault_v2_check_frame(&sealed)?;
        let key = (server_name.to_owned(), user_id.to_owned());
        if !self.sessions.contains_key(&key) && self.sessions.len() >= MAX_VAULT_SESSIONS_PER_ISSUER
        {
            return Err(VaultV2Error::Capacity);
        }
        let previous = self.sessions.insert(key.clone(), sealed);
        // Never build an entry its own parser would refuse.
        if self.to_canonical_json().len() > MAX_VAULT_ENTRY_JSON_BYTES {
            match previous {
                Some(old) => self.sessions.insert(key, old),
                None => self.sessions.remove(&key),
            };
            return Err(VaultV2Error::Capacity);
        }
        Ok(())
    }

    pub fn seal_session(
        &mut self,
        server_name: &str,
        user_id: &str,
        key: &[u8; 32],
        nonce: Option<[u8; SESSION_VAULT_NONCE_BYTES]>,
        record: &MatrixSessionRecord,
    ) -> Result<(), VaultV2Error> {
        let plaintext = record.to_canonical_json()?;
        let sealed =
            session_vault_v2_seal(&self.issuer, server_name, user_id, key, nonce, &plaintext)?;
        self.insert_sealed(server_name, user_id, sealed)
    }

    pub fn open_session(
        &self,
        server_name: &str,
        user_id: &str,
        key: &[u8; 32],
    ) -> Result<Option<MatrixSessionRecord>, VaultV2Error> {
        let Some(sealed) = self.sealed_session(server_name, user_id) else {
            return Ok(None);
        };
        let plaintext = session_vault_v2_open(&self.issuer, server_name, user_id, key, sealed)?;
        MatrixSessionRecord::from_canonical_json(&plaintext).map(Some)
    }

    pub fn remove_session(&mut self, server_name: &str, user_id: &str) -> bool {
        self.sessions
            .remove(&(server_name.to_owned(), user_id.to_owned()))
            .is_some()
    }

    pub fn to_canonical_json(&self) -> String {
        let mut out = String::from("{");
        if let Some(id) = &self.installation_id {
            out.push_str("\"installation_id\":\"");
            out.push_str(id);
            out.push_str("\",");
        }
        out.push_str("\"issuer\":\"");
        out.push_str(&self.issuer);
        out.push_str("\",\"sessions\":[");
        for (i, ((server_name, user_id), sealed)) in self.sessions.iter().enumerate() {
            if i > 0 {
                out.push(',');
            }
            out.push_str("{\"sealed_hex\":\"");
            out.push_str(&encode_hex(sealed));
            out.push_str("\",\"server_name\":\"");
            out.push_str(server_name);
            out.push_str("\",\"user_id\":\"");
            out.push_str(user_id);
            out.push_str("\"}");
        }
        out.push_str("],\"v\":");
        out.push_str(&VAULT_ENTRY_SCHEMA_VERSION.to_string());
        out.push('}');
        out
    }

    /// Parses the canonical encoding only; every sealed session must be framed as `KDV2`.
    pub fn from_canonical_json(raw: &[u8]) -> Result<Self, VaultV2Error> {
        const FIELD: &str = "issuer_entry";
        let map = StrictFfiJson::parse_object(raw, MAX_VAULT_ENTRY_JSON_BYTES).map_err(json_err)?;
        only_keys(&map, &["installation_id", "issuer", "sessions", "v"], FIELD)?;
        if map.get("v").and_then(FfiJsonValue::as_u64) != Some(VAULT_ENTRY_SCHEMA_VERSION) {
            return Err(VaultV2Error::UnknownVersion);
        }
        let installation_id = match map.get("installation_id") {
            None => None,
            Some(v) => Some(v.as_str().ok_or(VaultV2Error::InvalidInput(FIELD))?),
        };
        let mut entry = Self::new(str_field(&map, "issuer", "issuer")?, installation_id)?;
        let sessions = map
            .get("sessions")
            .and_then(FfiJsonValue::as_array)
            .ok_or(VaultV2Error::InvalidInput(FIELD))?;
        for session in sessions {
            let obj = session
                .as_object()
                .ok_or(VaultV2Error::InvalidInput(FIELD))?;
            only_keys(obj, &["sealed_hex", "server_name", "user_id"], FIELD)?;
            let server_name = str_field(obj, "server_name", "server_name")?;
            let user_id = str_field(obj, "user_id", "user_id")?;
            let sealed_hex = str_field(obj, "sealed_hex", "sealed_hex")?;
            if !sealed_hex
                .bytes()
                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
            {
                return Err(VaultV2Error::InvalidInput("sealed_hex"));
            }
            let sealed = crate::decode_hex(sealed_hex)
                .map_err(|_| VaultV2Error::InvalidInput("sealed_hex"))?;
            if entry.sealed_session(server_name, user_id).is_some() {
                return Err(VaultV2Error::InvalidInput(FIELD));
            }
            entry.insert_sealed(server_name, user_id, sealed)?;
        }
        if entry.to_canonical_json().as_bytes() != raw {
            return Err(VaultV2Error::InvalidInput(FIELD));
        }
        Ok(entry)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::BTreeMap as Map;

    fn vectors() -> Map<String, String> {
        let mut map = Map::new();
        for line in include_str!("../vectors/mobile-vault-v2.txt").lines() {
            let line = line.trim();
            if line.is_empty() || line.starts_with('#') {
                continue;
            }
            let (k, v) = line.split_once('=').expect("key=value vector line");
            assert!(map.insert(k.to_owned(), v.to_owned()).is_none(), "{k}");
        }
        map
    }

    fn hex(v: &str) -> Vec<u8> {
        crate::decode_hex(v).unwrap()
    }

    #[cfg(feature = "openmls-engine")]
    fn fixed<const N: usize>(v: &str) -> [u8; N] {
        hex(v).try_into().unwrap()
    }

    const ISS: &str = "https://id.example.test/realms/kodera-fixture";
    const SRV: &str = "matrix.example.test";
    const UID: &str = "@01935800-0000-7000-8000-0000000000aa:matrix.example.test";

    #[test]
    fn vector_bindings_and_aad_match() {
        let v = vectors();
        assert_eq!(
            (v["issuer"].as_str(), v["server_name"].as_str()),
            (ISS, SRV)
        );
        assert_eq!(v["user_id"], UID);
        validate_installation_id(&v["installation_id"]).unwrap();
        assert_eq!(
            session_vault_v2_aad(ISS, SRV, UID).unwrap(),
            hex(&v["vault_v2_aad_hex"])
        );
        assert_eq!(
            hex(&v["vault_v2_plaintext_hex"]),
            v["session_record_json"].as_bytes()
        );
    }

    #[test]
    fn version_classifier_refuses_unknown_and_truncated_prefixes() {
        let v = vectors();
        let v2 = hex(&v["vault_sealed_kdv2_hex"]);
        let v1 = hex(&v["migration_kdv1_sealed_hex"]);
        assert_eq!(session_vault_version(&v2), Ok(SessionVaultVersion::V2));
        assert_eq!(session_vault_version(&v1), Ok(SessionVaultVersion::V1));
        for refused in ["refused_kdv0_hex", "refused_kdv3_hex"] {
            assert_eq!(
                session_vault_version(&hex(&v[refused])),
                Err(VaultV2Error::UnknownVersion)
            );
        }
        for junk in [&b"kdv2abcd"[..], b"\0\0\0\0", b"KDV\x02", b"JSON{}"] {
            assert_eq!(
                session_vault_version(junk),
                Err(VaultV2Error::UnknownVersion)
            );
        }
        for short in [&b""[..], b"K", b"KDV"] {
            assert_eq!(session_vault_version(short), Err(VaultV2Error::Truncated));
        }
        assert_eq!(
            session_vault_v2_check_frame(&hex(&v["refused_truncated_hex"])),
            Err(VaultV2Error::Truncated)
        );
        assert_eq!(
            session_vault_v2_check_frame(&v2[..SEALED_OVERHEAD]),
            Err(VaultV2Error::Truncated)
        );
        let mut huge = v2.clone();
        huge.resize(SEALED_OVERHEAD + MAX_SESSION_VAULT_PLAINTEXT_BYTES + 1, 0);
        assert_eq!(
            session_vault_v2_check_frame(&huge),
            Err(VaultV2Error::Capacity)
        );
    }

    #[test]
    fn issuer_validation_refuses_non_canonical_values() {
        for ok in [
            ISS,
            "https://id.example.test",
            "https://id.example.test:8443/realms/a",
        ] {
            validate_vault_issuer(ok).unwrap();
        }
        let long = format!("https://{}", "a".repeat(MAX_VAULT_ISSUER_BYTES));
        for bad in [
            "",
            "http://id.example.test/realms/a",
            "https://",
            "https:///realms/a",
            "https://id.example.test/realms/a/",
            "https://id.example.test/realms/a?x=1",
            "https://id.example.test/realms/a#f",
            "https://id.example.test/realms/a b",
            "https://id.example.test/realms/\u{7f}",
            "https://id.example.test/realms/a\0",
            "https://id.example.test/realms/a\n",
            "https://id.example.test/realms/\"a",
            "https://id.example.test/realms/\\a",
            "https://id.example.test/réalm",
            long.as_str(),
        ] {
            assert_eq!(
                validate_vault_issuer(bad),
                Err(VaultV2Error::InvalidInput("issuer")),
                "{bad:?}"
            );
        }
    }

    #[test]
    fn server_name_and_user_id_validation() {
        for ok in [
            SRV,
            "matrix.example.test:8448",
            "127.0.0.1",
            "[::1]",
            "[2001:db8::1]:443",
            "localhost",
        ] {
            validate_vault_server_name(ok).unwrap();
        }
        let long = "a.".repeat(128);
        for bad in [
            "",
            "Matrix.example.test",
            "matrix.example.test/",
            "/matrix.example.test",
            "matrix .example.test",
            "matrix.example.test\0",
            "matrix.example.test\t",
            ".example.test",
            "example..test",
            "-a.example.test",
            "a-.example.test",
            "matrix.example.test:",
            "matrix.example.test:0",
            "matrix.example.test:08448",
            "matrix.example.test:65536",
            "matrix.example.test:80:80",
            "[]",
            "[::1",
            "[::1]x",
            "[g::1]",
            long.as_str(),
        ] {
            assert_eq!(
                validate_vault_server_name(bad),
                Err(VaultV2Error::InvalidInput("server_name")),
                "{bad:?}"
            );
        }
        validate_vault_user_id(UID, SRV).unwrap();
        validate_vault_user_id("@a.b_c=d-e/f+g:[::1]:8448", "[::1]:8448").unwrap();
        let long_user = format!("@{}:{SRV}", "a".repeat(MAX_VAULT_USER_ID_BYTES));
        for bad in [
            "",
            "@:matrix.example.test",
            "01935800:matrix.example.test",
            "@Alice:matrix.example.test",
            "@alice:other.example.test",
            "@alice:matrix.example.test:8448",
            "@alice",
            "@al ice:matrix.example.test",
            "@al\u{1}ice:matrix.example.test",
            "@alicé:matrix.example.test",
            long_user.as_str(),
        ] {
            assert_eq!(
                validate_vault_user_id(bad, SRV),
                Err(VaultV2Error::InvalidInput("user_id")),
                "{bad:?}"
            );
        }
        assert!(session_vault_v2_aad(ISS, "bad server", UID).is_err());
    }

    #[test]
    fn installation_id_is_canonical_unpadded_base64url_of_16_to_32_bytes() {
        let max = format!("{}A", "_".repeat(42));
        for ok in [
            "AAECAwQFBgcICQoLDA0ODw",
            "AAECAwQFBgcICQoLDA0ODxAR",
            "AAECAwQFBgcICQoLDA0ODwA", // 17 bytes, two zero trailing bits
            max.as_str(),
        ] {
            validate_installation_id(ok).unwrap();
        }
        for bad in [
            "",
            "AAECAwQFBgcICQoLDA0OD",     // 21 chars: 15 bytes
            "AAECAwQFBgcICQoLDA0ODx",    // non-zero trailing bits
            "AAECAwQFBgcICQoLDA0ODw==",  // padded
            "AAECAwQFBgcICQoLDA0ODw+/",  // standard alphabet
            "AAECAwQFBgcICQoLDA0ODwB",   // 17 bytes, non-zero trailing bits
            "AAECAwQFBgcICQoLDA0ODwAAA", // len % 4 == 1
            "AAECAwQFBgcICQoLDA0OD w",
            &"A".repeat(44), // 33 bytes
        ] {
            assert_eq!(
                validate_installation_id(bad),
                Err(VaultV2Error::InvalidInput("installation_id")),
                "{bad:?}"
            );
        }
    }

    #[cfg(feature = "openmls-engine")]
    mod crypto {
        use super::*;

        fn key(v: &Map<String, String>) -> [u8; 32] {
            fixed(&v["public_fixture_vault_v2_material"])
        }

        fn record() -> MatrixSessionRecord {
            MatrixSessionRecord {
                role: MatrixSessionRole::App,
                device_id: "KDRFIXTUREFIXTUREFIXTUREFIXTU".into(),
                access_token: "syt_fixture_access_aaaa".into(),
                refresh_token: Some("syr_fixture_refresh_aaaa".into()),
                pusher_ids: ["fixture-pusher-a".to_owned()].into_iter().collect(),
                issued_at_ms: 1_732_320_000_123,
            }
        }

        #[test]
        fn seal_open_and_record_round_trip_vectors() {
            let v = vectors();
            let sealed = hex(&v["vault_sealed_kdv2_hex"]);
            let json = record().to_canonical_json().unwrap();
            assert_eq!(json.as_slice(), v["session_record_json"].as_bytes());
            let ours = session_vault_v2_seal(
                ISS,
                SRV,
                UID,
                &key(&v),
                Some(fixed(&v["public_fixture_vault_v2_nonce"])),
                &json,
            )
            .unwrap();
            assert_eq!(ours, sealed);
            let opened = session_vault_v2_open(ISS, SRV, UID, &key(&v), &sealed).unwrap();
            assert_eq!(opened.as_slice(), hex(&v["vault_v2_plaintext_hex"]));
            assert_eq!(
                MatrixSessionRecord::from_canonical_json(&opened).unwrap(),
                record()
            );

            let random = session_vault_v2_seal(ISS, SRV, UID, &key(&v), None, &json).unwrap();
            assert_ne!(random[4..16], sealed[4..16]);
            assert_eq!(
                session_vault_v2_open(ISS, SRV, UID, &key(&v), &random)
                    .unwrap()
                    .as_slice(),
                json.as_slice()
            );
        }

        #[test]
        fn one_mutation_per_field_fails_authentication() {
            let v = vectors();
            let sealed = hex(&v["vault_sealed_kdv2_hex"]);
            let k = key(&v);
            let open = |iss: &str, srv: &str, uid: &str, k: &[u8; 32], s: &[u8]| {
                session_vault_v2_open(iss, srv, uid, k, s).map(|_| ())
            };
            let auth = Err(VaultV2Error::AuthenticationFailed);
            assert_eq!(open(ISS, SRV, UID, &k, &sealed), Ok(()));
            assert_eq!(
                open(
                    "https://id.example.test/realms/kodera-other",
                    SRV,
                    UID,
                    &k,
                    &sealed
                ),
                auth
            );
            assert_eq!(
                open(
                    ISS,
                    SRV,
                    "@01935800-0000-7000-8000-0000000000ab:matrix.example.test",
                    &k,
                    &sealed
                ),
                auth
            );
            // A user ID names its server, so a server_name alone cannot change: the mismatch is
            // refused before decryption, and a consistent change of both fails authentication.
            assert_eq!(
                open(ISS, "other.example.test", UID, &k, &sealed),
                Err(VaultV2Error::InvalidInput("user_id"))
            );
            assert_eq!(
                open(
                    ISS,
                    "matrix.example.test:8448",
                    "@01935800-0000-7000-8000-0000000000aa:matrix.example.test:8448",
                    &k,
                    &sealed
                ),
                auth
            );
            let mut wrong_key = k;
            wrong_key[31] ^= 1;
            assert_eq!(open(ISS, SRV, UID, &wrong_key, &sealed), auth);
            for (region, index) in [
                ("nonce", 4),
                ("nonce", 15),
                ("ciphertext", 16),
                ("ciphertext", sealed.len() - 17),
                ("tag", sealed.len() - 16),
                ("tag", sealed.len() - 1),
            ] {
                let mut flipped = sealed.clone();
                flipped[index] ^= 0x01;
                assert_eq!(
                    open(ISS, SRV, UID, &k, &flipped),
                    auth,
                    "{region} byte {index}"
                );
            }
            let mut v1_magic = sealed.clone();
            v1_magic[3] = b'1';
            assert_eq!(
                open(ISS, SRV, UID, &k, &v1_magic),
                Err(VaultV2Error::VersionMismatch {
                    expected: SessionVaultVersion::V2,
                    found: SessionVaultVersion::V1
                })
            );
            assert_eq!(open(ISS, SRV, UID, &k, &sealed[..sealed.len() - 1]), auth);
        }

        #[test]
        fn open_refuses_other_versions_with_distinct_errors() {
            let v = vectors();
            let k = key(&v);
            let v1 = hex(&v["migration_kdv1_sealed_hex"]);
            let v2 = hex(&v["vault_sealed_kdv2_hex"]);
            let org = OrganisationId::parse(&v["migration_kdv1_organisation"]).unwrap();
            let dev = &v["migration_kdv1_device_id"];
            let v1_key = fixed(&v["migration_kdv1_material"]);
            for refused in ["refused_kdv0_hex", "refused_kdv3_hex"] {
                let blob = hex(&v[refused]);
                assert_eq!(
                    session_vault_v2_open(ISS, SRV, UID, &k, &blob).unwrap_err(),
                    VaultV2Error::UnknownVersion
                );
                assert_eq!(
                    session_vault_v1_open_checked(&org, dev, &v1_key, &blob).unwrap_err(),
                    VaultV2Error::UnknownVersion
                );
            }
            assert_eq!(
                session_vault_v2_open(ISS, SRV, UID, &k, &v1).unwrap_err(),
                VaultV2Error::VersionMismatch {
                    expected: SessionVaultVersion::V2,
                    found: SessionVaultVersion::V1
                }
            );
            assert_eq!(
                session_vault_v1_open_checked(&org, dev, &v1_key, &v2).unwrap_err(),
                VaultV2Error::VersionMismatch {
                    expected: SessionVaultVersion::V1,
                    found: SessionVaultVersion::V2
                }
            );
            // The unchanged KDV1 opener still refuses a KDV2 blob.
            assert!(session_vault_open(&org, dev, &v1_key, &v2).is_err());
            assert_eq!(
                session_vault_v1_open_checked(&org, dev, &v1_key, b"KDV1\x04\x04").unwrap_err(),
                VaultV2Error::Truncated
            );
            assert_eq!(
                session_vault_v2_open(ISS, SRV, UID, &k, &hex(&v["refused_truncated_hex"]))
                    .unwrap_err(),
                VaultV2Error::Truncated
            );
            assert_eq!(
                session_vault_v1_open_checked(&org, dev, &v1_key, &v1)
                    .unwrap()
                    .as_slice(),
                hex(&v["migration_plaintext_hex"])
            );
        }

        #[test]
        fn seal_refuses_empty_oversized_and_invalid_bindings() {
            let k = [5u8; 32];
            let seal = |iss: &str, srv: &str, uid: &str, pt: &[u8]| {
                session_vault_v2_seal(iss, srv, uid, &k, Some([6; 12]), pt)
            };
            assert_eq!(seal(ISS, SRV, UID, b""), Err(VaultV2Error::Capacity));
            let big = vec![b'a'; MAX_SESSION_VAULT_PLAINTEXT_BYTES + 1];
            assert_eq!(seal(ISS, SRV, UID, &big), Err(VaultV2Error::Capacity));
            let max = vec![b'a'; MAX_SESSION_VAULT_PLAINTEXT_BYTES];
            let sealed = seal(ISS, SRV, UID, &max).unwrap();
            assert_eq!(
                sealed.len(),
                SEALED_OVERHEAD + MAX_SESSION_VAULT_PLAINTEXT_BYTES
            );
            assert_eq!(
                seal("", SRV, UID, b"x"),
                Err(VaultV2Error::InvalidInput("issuer"))
            );
            assert_eq!(
                seal(ISS, "", UID, b"x"),
                Err(VaultV2Error::InvalidInput("server_name"))
            );
            assert_eq!(
                seal(ISS, SRV, "", b"x"),
                Err(VaultV2Error::InvalidInput("user_id"))
            );
            assert_eq!(
                seal("https://id.example.test/\u{0}", SRV, UID, b"x"),
                Err(VaultV2Error::InvalidInput("issuer"))
            );
        }

        #[test]
        fn kdv1_migration_matches_vector_and_refuses_other_versions() {
            let v = vectors();
            let org = OrganisationId::parse(&v["migration_kdv1_organisation"]).unwrap();
            let dev = v["migration_kdv1_device_id"].as_str();
            let v1 = hex(&v["migration_kdv1_sealed_hex"]);
            let v1_key: [u8; 32] = fixed(&v["migration_kdv1_material"]);
            let v2_key: [u8; 32] = fixed(&v["migration_kdv2_material"]);
            let nonce = Some(fixed(&v["migration_kdv2_nonce"]));
            let migrate = |blob: &[u8], k1: &[u8; 32], uid: &str| {
                migrate_kdv1_to_kdv2(blob, &org, dev, k1, ISS, SRV, uid, &v2_key, nonce)
            };
            let out = migrate(&v1, &v1_key, UID).unwrap();
            assert_eq!(out, hex(&v["migration_expected_kdv2_hex"]));
            assert_eq!(migrate(&v1, &v1_key, UID).unwrap(), out, "deterministic");
            assert_eq!(
                session_vault_v2_open(ISS, SRV, UID, &v2_key, &out)
                    .unwrap()
                    .as_slice(),
                hex(&v["migration_plaintext_hex"])
            );
            // The source stays readable as KDV1.
            assert!(session_vault_v1_open_checked(&org, dev, &v1_key, &v1).is_ok());
            // An already migrated blob, unknown versions, a wrong key, a bad target.
            assert_eq!(
                migrate(&out, &v1_key, UID).unwrap_err(),
                VaultV2Error::VersionMismatch {
                    expected: SessionVaultVersion::V1,
                    found: SessionVaultVersion::V2
                }
            );
            for refused in ["refused_kdv0_hex", "refused_kdv3_hex"] {
                assert_eq!(
                    migrate(&hex(&v[refused]), &v1_key, UID).unwrap_err(),
                    VaultV2Error::UnknownVersion
                );
            }
            assert_eq!(
                migrate(&v1, &[4u8; 32], UID).unwrap_err(),
                VaultV2Error::AuthenticationFailed
            );
            let mut tampered = v1.clone();
            *tampered.last_mut().unwrap() ^= 1;
            assert_eq!(
                migrate(&tampered, &v1_key, UID).unwrap_err(),
                VaultV2Error::AuthenticationFailed
            );
            assert_eq!(
                migrate(&v1, &v1_key, "@x:other.example.test").unwrap_err(),
                VaultV2Error::InvalidInput("user_id")
            );
        }

        #[test]
        fn session_record_refuses_non_canonical_or_invalid_encodings() {
            let canonical = std::str::from_utf8(&record().to_canonical_json().unwrap())
                .unwrap()
                .to_owned();
            let parse = |s: &str| MatrixSessionRecord::from_canonical_json(s.as_bytes());
            assert!(parse(&canonical).is_ok());
            let no_refresh = MatrixSessionRecord {
                role: MatrixSessionRole::Notifications,
                device_id: "KDRFIXTUREFIXTUREFIXTUREFIXTU".into(),
                access_token: "syt_fixture_access_aaaa".into(),
                refresh_token: None,
                pusher_ids: BTreeSet::new(),
                issued_at_ms: 1_732_320_000_123,
            };
            let json = no_refresh.to_canonical_json().unwrap();
            assert_eq!(
                std::str::from_utf8(&json).unwrap(),
                "{\"access_token\":\"syt_fixture_access_aaaa\",\"device_id\":\"KDRFIXTUREFIXTUREFIXTUREFIXTU\",\"issued_at_ms\":1732320000123,\"pusher_ids\":[],\"role\":\"notifications\"}"
            );
            assert_eq!(
                MatrixSessionRecord::from_canonical_json(&json).unwrap(),
                no_refresh
            );
            for bad in [
                canonical.replace(",\"", ", \""),
                canonical.replace("\"role\":\"app\"", "\"role\":\"web\""),
                canonical.replace("]", ",\"fixture-pusher-a\"]"),
                canonical.replace("[\"fixture-pusher-a\"]", "[\"z\",\"a\"]"),
                canonical.replace("\"role\"", "\"extra\":1,\"role\""),
                canonical.replace("1732320000123", "\"1732320000123\""),
                canonical.replace("1732320000123", "281474976710656"),
                canonical.replace("syt_fixture", "syt fixture"),
                canonical.replace("syt_fixture", "syt\\u0001fixture"),
                canonical.replace("syt_fixture", "syt\\\"fixture"),
                canonical.replace(",\"role\":\"app\"", ""),
                canonical.replace("\"access_token\":\"syt_fixture_access_aaaa\",", ""),
                format!("{canonical}{canonical}"),
                String::new(),
            ] {
                assert!(parse(&bad).is_err(), "{bad}");
            }
            let mut many = record();
            many.pusher_ids = (0..=MAX_VAULT_PUSHERS_PER_SESSION)
                .map(|i| format!("p{i}"))
                .collect();
            assert_eq!(
                many.to_canonical_json().unwrap_err(),
                VaultV2Error::InvalidInput("pusher_ids")
            );
            let mut long = record();
            long.access_token = "a".repeat(MAX_VAULT_TOKEN_BYTES + 1);
            assert_eq!(
                long.to_canonical_json().unwrap_err(),
                VaultV2Error::InvalidInput("access_token")
            );
            let debug = format!("{:?}", record());
            assert!(!debug.contains("syt_fixture") && !debug.contains("syr_fixture"));
        }

        #[test]
        fn issuer_entry_round_trips_vector_and_refuses_malformed_entries() {
            let v = vectors();
            let k = key(&v);
            let installation = v["installation_id"].as_str();
            let mut entry = IssuerVaultEntry::new(ISS, Some(installation)).unwrap();
            entry
                .seal_session(
                    SRV,
                    UID,
                    &k,
                    Some(fixed(&v["public_fixture_vault_v2_nonce"])),
                    &record(),
                )
                .unwrap();
            assert_eq!(entry.to_canonical_json(), v["issuer_entry_json"]);
            let parsed =
                IssuerVaultEntry::from_canonical_json(v["issuer_entry_json"].as_bytes()).unwrap();
            assert_eq!(parsed, entry);
            assert_eq!(parsed.installation_id(), Some(installation));
            assert_eq!(parsed.session_keys().collect::<Vec<_>>(), vec![(SRV, UID)]);
            assert_eq!(parsed.open_session(SRV, UID, &k).unwrap(), Some(record()));
            assert_eq!(
                parsed.open_session(SRV, "@other:matrix.example.test", &k),
                Ok(None)
            );
            assert!(!format!("{parsed:?}").contains(installation));

            // A second session on another homeserver sorts by key; the migrated blob is stored as is.
            let migrated = hex(&v["migration_expected_kdv2_hex"]);
            let mut two = parsed.clone();
            two.insert_sealed("a.example.test", "@x:a.example.test", migrated.clone())
                .unwrap();
            let json = two.to_canonical_json();
            assert!(json.find("a.example.test").unwrap() < json.find(SRV).unwrap());
            assert_eq!(
                IssuerVaultEntry::from_canonical_json(json.as_bytes()).unwrap(),
                two
            );
            // The migrated blob is bound to its own key, not the one this session was sealed for.
            assert_eq!(
                two.open_session("a.example.test", "@x:a.example.test", &k),
                Err(VaultV2Error::AuthenticationFailed)
            );
            assert!(two.remove_session("a.example.test", "@x:a.example.test"));
            assert_eq!(two, parsed);

            let canonical = v["issuer_entry_json"].clone();
            let sealed_hex = v["vault_sealed_kdv2_hex"].clone();
            let session = canonical
                [canonical.find("{\"sealed_hex\"").unwrap()..canonical.find("],\"v\"").unwrap()]
                .to_owned();
            for (bad, err) in [
                (
                    canonical.replace("\"v\":2", "\"v\":3"),
                    VaultV2Error::UnknownVersion,
                ),
                (
                    canonical.replace("4b445632", "4b445631"),
                    VaultV2Error::VersionMismatch {
                        expected: SessionVaultVersion::V2,
                        found: SessionVaultVersion::V1,
                    },
                ),
                (
                    canonical.replace("4b445632", "4b445633"),
                    VaultV2Error::UnknownVersion,
                ),
                (
                    canonical.replace(&sealed_hex, "4b445632"),
                    VaultV2Error::Truncated,
                ),
                (
                    canonical.replace(&sealed_hex, &sealed_hex.to_uppercase()),
                    VaultV2Error::InvalidInput("sealed_hex"),
                ),
                (
                    canonical.replace("ODw", "ODx"),
                    VaultV2Error::InvalidInput("installation_id"),
                ),
                (
                    canonical.replace("https://", "http://"),
                    VaultV2Error::InvalidInput("issuer"),
                ),
                (
                    canonical.replace(&session, &format!("{session},{session}")),
                    VaultV2Error::InvalidInput("issuer_entry"),
                ),
                (
                    canonical.replace("\"sessions\"", " \"sessions\""),
                    VaultV2Error::InvalidInput("issuer_entry"),
                ),
                (
                    canonical.replace("\"v\":2", "\"v\":2,\"x\":1"),
                    VaultV2Error::InvalidInput("issuer_entry"),
                ),
                (
                    canonical.replace(":matrix.example.test\"", ":other.example.test\""),
                    VaultV2Error::InvalidInput("user_id"),
                ),
            ] {
                assert_eq!(
                    IssuerVaultEntry::from_canonical_json(bad.as_bytes()),
                    Err(err),
                    "{bad}"
                );
            }
            let mut full = IssuerVaultEntry::new(ISS, None).unwrap();
            for i in 0..MAX_VAULT_SESSIONS_PER_ISSUER {
                full.insert_sealed(SRV, &format!("@u{i}:{SRV}"), migrated.clone())
                    .unwrap();
            }
            assert_eq!(
                full.insert_sealed(SRV, "@overflow:matrix.example.test", migrated.clone()),
                Err(VaultV2Error::Capacity)
            );
            full.insert_sealed(SRV, "@u0:matrix.example.test", migrated)
                .unwrap();
            assert!(!full.to_canonical_json().contains("installation_id"));
            full.set_installation_id(Some(installation)).unwrap();
            assert_eq!(full.installation_id(), Some(installation));
            assert_eq!(
                full.set_installation_id(Some("short")),
                Err(VaultV2Error::InvalidInput("installation_id"))
            );
            full.set_installation_id(None).unwrap();
            assert_eq!(full.installation_id(), None);

            // An entry never grows beyond what its parser accepts.
            let mut big = vec![0u8; SEALED_OVERHEAD + MAX_SESSION_VAULT_PLAINTEXT_BYTES];
            big[..4].copy_from_slice(SESSION_VAULT_V2_MAGIC);
            let mut heavy = IssuerVaultEntry::new(ISS, None).unwrap();
            let mut stored = 0;
            let refused = loop {
                match heavy.insert_sealed(SRV, &format!("@h{stored}:{SRV}"), big.clone()) {
                    Ok(()) => stored += 1,
                    Err(err) => break err,
                }
            };
            assert_eq!((refused, stored), (VaultV2Error::Capacity, 7));
            let json = heavy.to_canonical_json();
            assert!(json.len() <= MAX_VAULT_ENTRY_JSON_BYTES);
            assert_eq!(
                IssuerVaultEntry::from_canonical_json(json.as_bytes()).unwrap(),
                heavy
            );
        }
    }
}
