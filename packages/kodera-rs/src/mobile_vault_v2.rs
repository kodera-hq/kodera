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
//! Two one-time `KDV1 -> KDV2` migrations exist. [`migrate_kdv1_to_kdv2`] re-seals the legacy
//! plaintext bytes unchanged under the `KDV2` binding; its output opens with
//! [`IssuerVaultEntry::open_sealed`]. [`migrate_kdv1_persisted_session_to_kdv2`] reads the
//! plaintext as the clients' `PersistedMatrixSession` v1 JSON and re-seals it as a canonical
//! [`MatrixSessionRecord`], which opens with [`IssuerVaultEntry::open_session`].
//! Vectors: `vectors/mobile-vault-v2.txt`, which the Swift and Kotlin ports (planned: B1 slices
//! IO1 and AN1) must reproduce byte-for-byte.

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
use crate::OrganisationId;

/// `KDV2` magic prefix.
pub const SESSION_VAULT_V2_MAGIC: &[u8; 4] = b"KDV2";
/// Domain separator opening every `KDV2` AAD.
pub const SESSION_VAULT_V2_AAD_DOMAIN: &[u8] = b"kodera-mobile-session-vault-kdv2\0";
/// Bounds on the bound identifiers, in UTF-8 bytes. The issuer bound also applies to the
/// record's `homeserver_origin`.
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
/// `version` of the clients' `KDV1` `PersistedMatrixSession` payload.
pub const KDV1_PERSISTED_SESSION_VERSION: u64 = 1;

const SEALED_OVERHEAD: usize = 4 + SESSION_VAULT_NONCE_BYTES + SESSION_VAULT_TAG_BYTES;

/// Refusals of the `KDV2` codec. No variant carries input bytes or secrets.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum VaultV2Error {
    /// A bound identifier, key or record field is empty, oversized or not canonical.
    InvalidInput(&'static str),
    /// Plaintext empty or above `MAX_SESSION_VAULT_PLAINTEXT_BYTES`, sealed blob too long, or an
    /// issuer entry above its session count or JSON size bound.
    Capacity,
    /// Shorter than the four magic bytes, or than magic + nonce + 1 + tag.
    Truncated,
    /// A magic prefix that is neither `KDV1` nor `KDV2`, or an unknown schema version.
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

/// Opaque ASCII identifiers (not the tokens, see `validate_token`): visible ASCII without `"`
/// or `\`, so the canonical JSON needs no escaping for them on any platform.
fn validate_opaque(value: &str, max: usize, field: &'static str) -> Result<(), VaultV2Error> {
    let ok = !value.is_empty()
        && value.len() <= max
        && value
            .bytes()
            .all(|b| is_visible_ascii(b) && b != b'"' && b != b'\\');
    ok.then_some(()).ok_or(VaultV2Error::InvalidInput(field))
}

/// Matrix access or refresh token: 1 to 4096 bytes of visible ASCII `0x21..=0x7E`, `"` and `\`
/// included, as both clients' `PersistedMatrixSession` admit. The canonical record JSON escapes
/// exactly those two bytes.
#[cfg(feature = "openmls-engine")]
fn validate_token(value: &str, field: &'static str) -> Result<(), VaultV2Error> {
    let ok = !value.is_empty()
        && value.len() <= MAX_VAULT_TOKEN_BYTES
        && value.bytes().all(is_visible_ascii);
    ok.then_some(()).ok_or(VaultV2Error::InvalidInput(field))
}

/// Length of `value` as a canonical JSON string body: `"` and `\` take two bytes, every other
/// admitted byte one.
#[cfg(feature = "openmls-engine")]
fn escaped_len(value: &[u8]) -> usize {
    value.len() + value.iter().filter(|b| matches!(b, b'"' | b'\\')).count()
}

/// A port of 1 to 5 ASCII digits, no leading zero, `1..=65_535`.
fn port_ok(digits: &str) -> bool {
    (1..=5).contains(&digits.len())
        && !digits.starts_with('0')
        && digits.bytes().all(|b| b.is_ascii_digit())
        && digits.parse::<u32>().is_ok_and(|p| p <= 65_535)
}

/// Lowercase `host` or `host:port`, where `host` is a DNS name or IPv4 address (non-empty
/// labels of `[a-z0-9-]`, at most 63 bytes, no leading or trailing `-`) or a bracketed IPv6
/// literal written in lowercase that `std::net::Ipv6Addr` parses.
fn authority_ok(authority: &str) -> bool {
    let (host_ok, port) = if let Some(inner) = authority.strip_prefix('[') {
        let Some(end) = inner.find(']') else {
            return false;
        };
        let literal = &inner[..end];
        let ok = literal
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b) || b == b':' || b == b'.')
            && literal.parse::<std::net::Ipv6Addr>().is_ok();
        (ok, &inner[end + 1..])
    } else {
        let split = authority.find(':').unwrap_or(authority.len());
        let host = &authority[..split];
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
        (ok, &authority[split..])
    };
    host_ok && (port.is_empty() || port.strip_prefix(':').is_some_and(port_ok))
}

/// The development loopback authority the clients admit over plain HTTP: exactly
/// `localhost:PORT` or `127.0.0.1:PORT`, the port mandatory (`IssuerAdmission`, iOS and Android).
fn loopback_authority_ok(authority: &str) -> bool {
    ["localhost:", "127.0.0.1:"]
        .iter()
        .any(|prefix| authority.strip_prefix(prefix).is_some_and(port_ok))
}

/// Shared shape of issuers and origins: `https://{authority}` or the development loopback
/// `http://{localhost|127.0.0.1}:{port}`, then a path when `allow_path`. Refuses userinfo, a
/// query, a fragment and any trailing `/`.
fn validate_vault_url(
    value: &str,
    allow_path: bool,
    field: &'static str,
) -> Result<(), VaultV2Error> {
    let err = VaultV2Error::InvalidInput(field);
    validate_opaque(value, MAX_VAULT_ISSUER_BYTES, field)?;
    let (https, rest) = match (
        value.strip_prefix("https://"),
        value.strip_prefix("http://"),
    ) {
        (Some(rest), _) => (true, rest),
        (None, Some(rest)) => (false, rest),
        (None, None) => return Err(err),
    };
    let (authority, path) = rest.split_at(rest.find('/').unwrap_or(rest.len()));
    let ok = !authority.is_empty()
        && !authority.contains('@')
        && !rest.contains(['?', '#'])
        && !rest.ends_with('/')
        && (allow_path || path.is_empty())
        && if https {
            authority_ok(authority)
        } else {
            loopback_authority_ok(authority)
        };
    ok.then_some(()).ok_or(err)
}

/// Issuer, compared byte-for-byte with the ID token's `iss`: `https://` with a lowercase host
/// (DNS, IPv4 or bracketed IPv6) and optional port, or the development loopback
/// `http://localhost:PORT` / `http://127.0.0.1:PORT`; an optional path; no userinfo, query,
/// fragment or trailing `/`; visible ASCII without `"` or `\`; at most 512 bytes.
pub fn validate_vault_issuer(issuer: &str) -> Result<(), VaultV2Error> {
    validate_vault_url(issuer, true, "issuer")
}

/// Homeserver origin (scheme, host and port only): the issuer rules without any path.
pub fn validate_vault_origin(origin: &str) -> Result<(), VaultV2Error> {
    validate_vault_url(origin, false, "homeserver_origin")
}

/// Lowercase Matrix server name: a DNS name or IPv4 address, or a bracketed IPv6 literal,
/// with an optional `:port` (1..=65535, no leading zero).
pub fn validate_vault_server_name(server_name: &str) -> Result<(), VaultV2Error> {
    let ok = !server_name.is_empty()
        && server_name.len() <= MAX_VAULT_SERVER_NAME_BYTES
        && authority_ok(server_name);
    ok.then_some(())
        .ok_or(VaultV2Error::InvalidInput("server_name"))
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

/// Raw one-time `KDV1 -> KDV2` migration: opens the `KDV1` blob under `(org_id, device_id)` and
/// re-seals the same plaintext bytes under `(issuer, server_name, user_id)`, without reading
/// them. The output opens with [`IssuerVaultEntry::open_sealed`], not as a
/// [`MatrixSessionRecord`]; for the clients' `PersistedMatrixSession` payload use
/// [`migrate_kdv1_persisted_session_to_kdv2`]. Pure and deterministic for a fixed nonce; the
/// `KDV1` blob is not modified, so a failed migration leaves it readable.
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

/// Typed one-time `KDV1 -> KDV2` migration of a client `PersistedMatrixSession` v1: opens the
/// `KDV1` blob, converts its JSON with [`MatrixSessionRecord::from_kdv1_persisted_session_json`]
/// (an `app` session with no pushers, issued at `issued_at_ms`), and seals the canonical record
/// under `(issuer, server_name, user_id)`. Pure and deterministic for a fixed nonce; the `KDV1`
/// blob is not modified, so a failed migration leaves it readable.
#[allow(clippy::too_many_arguments)]
#[cfg(feature = "openmls-engine")]
pub fn migrate_kdv1_persisted_session_to_kdv2(
    kdv1_sealed: &[u8],
    org_id: &OrganisationId,
    kdv1_device_id: &str,
    kdv1_key: &[u8; 32],
    issuer: &str,
    server_name: &str,
    user_id: &str,
    kdv2_key: &[u8; 32],
    issued_at_ms: u64,
    nonce: Option<[u8; SESSION_VAULT_NONCE_BYTES]>,
) -> Result<Vec<u8>, VaultV2Error> {
    session_vault_v2_aad(issuer, server_name, user_id)?;
    let plaintext = session_vault_v1_open_checked(org_id, kdv1_device_id, kdv1_key, kdv1_sealed)?;
    let record = MatrixSessionRecord::from_kdv1_persisted_session_json(
        &plaintext,
        server_name,
        user_id,
        issued_at_ms,
    )?;
    let canonical = record.to_canonical_json()?;
    session_vault_v2_seal(issuer, server_name, user_id, kdv2_key, nonce, &canonical)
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
/// omitted (never `null`) when absent, `pusher_ids` sorted and unique, and the only escapes
/// `\"` and `\\` inside the tokens (`/` is never escaped, `\uXXXX` never written):
/// `{"access_token":…,"device_id":…,"homeserver_origin":…,"issued_at_ms":N,"pusher_ids":[…],"refresh_token":…,"role":…}`.
/// `homeserver_origin` is the client-API origin the session talks to (for example
/// `https://matrix.{server_name}`), checked by [`validate_vault_origin`]. The tokens are
/// `Zeroizing`, so assigning a new token wipes the replaced one at once.
#[cfg(feature = "openmls-engine")]
#[derive(PartialEq, Eq)]
pub struct MatrixSessionRecord {
    pub role: MatrixSessionRole,
    pub homeserver_origin: String,
    pub device_id: String,
    pub access_token: zeroize::Zeroizing<String>,
    pub refresh_token: Option<zeroize::Zeroizing<String>>,
    pub pusher_ids: BTreeSet<String>,
    pub issued_at_ms: u64,
}

#[cfg(feature = "openmls-engine")]
impl fmt::Debug for MatrixSessionRecord {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("MatrixSessionRecord")
            .field("role", &self.role)
            .field("homeserver_origin", &self.homeserver_origin)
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
        use zeroize::Zeroize;
        self.access_token.zeroize();
        if let Some(refresh) = self.refresh_token.as_mut() {
            refresh.zeroize();
        }
    }
}

#[cfg(feature = "openmls-engine")]
fn parse_json_object(
    raw: &[u8],
    byte_limit: usize,
) -> Result<BTreeMap<String, FfiJsonValue>, VaultV2Error> {
    StrictFfiJson::parse_object(raw, byte_limit).map_err(|_| VaultV2Error::InvalidInput("json"))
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

/// The record's scalar fields, checked on borrowed text before any owned copy exists.
#[cfg(feature = "openmls-engine")]
fn validate_record_fields(
    homeserver_origin: &str,
    device_id: &str,
    access_token: &str,
    refresh_token: Option<&str>,
    issued_at_ms: u64,
) -> Result<(), VaultV2Error> {
    validate_vault_origin(homeserver_origin)?;
    validate_opaque(device_id, MAX_VAULT_DEVICE_ID_BYTES, "device_id")?;
    validate_token(access_token, "access_token")?;
    if let Some(refresh) = refresh_token {
        validate_token(refresh, "refresh_token")?;
    }
    if issued_at_ms > MAX_UUID_V7_TIMESTAMP_MS {
        return Err(VaultV2Error::InvalidInput("issued_at_ms"));
    }
    Ok(())
}

/// Decimal digits of `value` in a stack buffer, so no heap copy is made while encoding.
#[cfg(feature = "openmls-engine")]
fn decimal(mut value: u64, buf: &mut [u8; 20]) -> &[u8] {
    let mut start = buf.len();
    loop {
        start -= 1;
        buf[start] = b'0' + (value % 10) as u8;
        value /= 10;
        if value == 0 {
            return &buf[start..];
        }
    }
}

#[cfg(feature = "openmls-engine")]
impl MatrixSessionRecord {
    pub fn validate(&self) -> Result<(), VaultV2Error> {
        validate_record_fields(
            &self.homeserver_origin,
            &self.device_id,
            self.access_token.as_str(),
            self.refresh_token.as_ref().map(|t| t.as_str()),
            self.issued_at_ms,
        )?;
        if self.pusher_ids.len() > MAX_VAULT_PUSHERS_PER_SESSION {
            return Err(VaultV2Error::InvalidInput("pusher_ids"));
        }
        for pusher in &self.pusher_ids {
            validate_opaque(pusher, MAX_VAULT_PUSHER_ID_BYTES, "pusher_ids")?;
        }
        Ok(())
    }

    /// Canonical encoding. The output buffer is allocated once at its exact final length, escapes
    /// included, before any byte is copied, so it never reallocates: no released allocation ever
    /// holds token bytes that `Zeroizing` cannot reach.
    pub fn to_canonical_json(&self) -> Result<zeroize::Zeroizing<Vec<u8>>, VaultV2Error> {
        self.validate()?;
        let mut digits = [0u8; 20];
        let issued_at_ms = decimal(self.issued_at_ms, &mut digits);
        // Borrowed pieces only (pointers, never copies), in output order; `true` marks a token,
        // whose `"` and `\` are escaped on output.
        let mut parts: Vec<(&[u8], bool)> = Vec::with_capacity(15 + 3 * self.pusher_ids.len());
        let head: [(&[u8], bool); 9] = [
            (b"{\"access_token\":\"", false),
            (self.access_token.as_bytes(), true),
            (b"\",\"device_id\":\"", false),
            (self.device_id.as_bytes(), false),
            (b"\",\"homeserver_origin\":\"", false),
            (self.homeserver_origin.as_bytes(), false),
            (b"\",\"issued_at_ms\":", false),
            (issued_at_ms, false),
            (b",\"pusher_ids\":[", false),
        ];
        parts.extend(head);
        for (i, pusher) in self.pusher_ids.iter().enumerate() {
            let open: &[u8] = if i == 0 { b"\"" } else { b",\"" };
            parts.extend([(open, false), (pusher.as_bytes(), false), (b"\"", false)]);
        }
        parts.push((b"]", false));
        if let Some(refresh) = &self.refresh_token {
            let refresh: [(&[u8], bool); 3] = [
                (b",\"refresh_token\":\"", false),
                (refresh.as_bytes(), true),
                (b"\"", false),
            ];
            parts.extend(refresh);
        }
        let tail: [(&[u8], bool); 3] = [
            (b",\"role\":\"", false),
            (self.role.as_str().as_bytes(), false),
            (b"\"}", false),
        ];
        parts.extend(tail);
        let exact_len = parts
            .iter()
            .map(|&(part, token)| if token { escaped_len(part) } else { part.len() })
            .sum::<usize>();
        let mut out = zeroize::Zeroizing::new(Vec::with_capacity(exact_len));
        for (part, token) in parts {
            if !token {
                out.extend_from_slice(part);
                continue;
            }
            for &b in part {
                if matches!(b, b'"' | b'\\') {
                    out.push(b'\\');
                }
                out.push(b);
            }
        }
        debug_assert_eq!(out.len(), exact_len);
        debug_assert_eq!(out.capacity(), exact_len);
        Ok(out)
    }

    /// Parses the canonical encoding only: any other spelling of the same record is refused.
    /// Every field is checked on borrowed text first; the owned record (whose `Drop` wipes its
    /// tokens) is built only once all checks pass, so no refusal drops an unwiped token copy.
    pub fn from_canonical_json(raw: &[u8]) -> Result<Self, VaultV2Error> {
        const FIELD: &str = "session_record";
        let map = parse_json_object(raw, MAX_SESSION_VAULT_PLAINTEXT_BYTES)?;
        only_keys(
            &map,
            &[
                "access_token",
                "device_id",
                "homeserver_origin",
                "issued_at_ms",
                "pusher_ids",
                "refresh_token",
                "role",
            ],
            FIELD,
        )?;
        let role = MatrixSessionRole::parse(str_field(&map, "role", "role")?)?;
        let homeserver_origin = str_field(&map, "homeserver_origin", "homeserver_origin")?;
        let device_id = str_field(&map, "device_id", "device_id")?;
        let access_token = str_field(&map, "access_token", "access_token")?;
        let refresh_token = match map.get("refresh_token") {
            None => None,
            Some(v) => Some(
                v.as_str()
                    .ok_or(VaultV2Error::InvalidInput("refresh_token"))?,
            ),
        };
        let issued_at_ms = map
            .get("issued_at_ms")
            .and_then(FfiJsonValue::as_u64)
            .ok_or(VaultV2Error::InvalidInput("issued_at_ms"))?;
        validate_record_fields(
            homeserver_origin,
            device_id,
            access_token,
            refresh_token,
            issued_at_ms,
        )?;
        let pushers = map
            .get("pusher_ids")
            .and_then(FfiJsonValue::as_array)
            .ok_or(VaultV2Error::InvalidInput("pusher_ids"))?;
        if pushers.len() > MAX_VAULT_PUSHERS_PER_SESSION {
            return Err(VaultV2Error::InvalidInput("pusher_ids"));
        }
        let mut pusher_ids: Vec<&str> = Vec::with_capacity(pushers.len());
        for pusher in pushers {
            let p = pusher
                .as_str()
                .ok_or(VaultV2Error::InvalidInput("pusher_ids"))?;
            validate_opaque(p, MAX_VAULT_PUSHER_ID_BYTES, "pusher_ids")?;
            // Strictly increasing: sorted and unique.
            if pusher_ids.last().is_some_and(|last| *last >= p) {
                return Err(VaultV2Error::InvalidInput("pusher_ids"));
            }
            pusher_ids.push(p);
        }
        let record = Self {
            role,
            homeserver_origin: homeserver_origin.to_owned(),
            device_id: device_id.to_owned(),
            access_token: zeroize::Zeroizing::new(access_token.to_owned()),
            refresh_token: refresh_token.map(|t| zeroize::Zeroizing::new(t.to_owned())),
            pusher_ids: pusher_ids.into_iter().map(str::to_owned).collect(),
            issued_at_ms,
        };
        if record.to_canonical_json()?.as_slice() != raw {
            return Err(VaultV2Error::InvalidInput(FIELD));
        }
        Ok(record)
    }

    /// Converts the clients' `KDV1` `PersistedMatrixSession` v1 JSON
    /// (`{"access_token","device_id","homeserver_origin","refresh_token"?,"server_name","user_id","version":1}`,
    /// any key order and JSON spelling, `refresh_token` absent or `null` for none) into an `app`
    /// record with no pushers, issued at `issued_at_ms`. The payload's `server_name` and
    /// `user_id` must equal the expected binding, and `device_id` must pass the `KDV1` rule
    /// (`validate_vault_device_id`). All fields are checked on borrowed text before any owned
    /// copy is made.
    pub fn from_kdv1_persisted_session_json(
        raw: &[u8],
        expected_server_name: &str,
        expected_user_id: &str,
        issued_at_ms: u64,
    ) -> Result<Self, VaultV2Error> {
        validate_vault_user_id(expected_user_id, expected_server_name)?;
        let map = parse_json_object(raw, MAX_SESSION_VAULT_PLAINTEXT_BYTES)?;
        only_keys(
            &map,
            &[
                "access_token",
                "device_id",
                "homeserver_origin",
                "refresh_token",
                "server_name",
                "user_id",
                "version",
            ],
            "kdv1_session",
        )?;
        if map.get("version").and_then(FfiJsonValue::as_u64) != Some(KDV1_PERSISTED_SESSION_VERSION)
        {
            return Err(VaultV2Error::UnknownVersion);
        }
        if str_field(&map, "server_name", "server_name")? != expected_server_name {
            return Err(VaultV2Error::InvalidInput("server_name"));
        }
        if str_field(&map, "user_id", "user_id")? != expected_user_id {
            return Err(VaultV2Error::InvalidInput("user_id"));
        }
        let homeserver_origin = str_field(&map, "homeserver_origin", "homeserver_origin")?;
        let device_id = str_field(&map, "device_id", "device_id")?;
        // The `KDV1` device rule both clients' decoders apply to this payload field.
        crate::mobile_ffi::validate_vault_device_id(device_id)
            .map_err(|_| VaultV2Error::InvalidInput("device_id"))?;
        let access_token = str_field(&map, "access_token", "access_token")?;
        let refresh_token = match map.get("refresh_token") {
            None | Some(FfiJsonValue::Null) => None,
            Some(v) => Some(
                v.as_str()
                    .ok_or(VaultV2Error::InvalidInput("refresh_token"))?,
            ),
        };
        validate_record_fields(
            homeserver_origin,
            device_id,
            access_token,
            refresh_token,
            issued_at_ms,
        )?;
        let record = Self {
            role: MatrixSessionRole::App,
            homeserver_origin: homeserver_origin.to_owned(),
            device_id: device_id.to_owned(),
            access_token: zeroize::Zeroizing::new(access_token.to_owned()),
            refresh_token: refresh_token.map(|t| zeroize::Zeroizing::new(t.to_owned())),
            pusher_ids: BTreeSet::new(),
            issued_at_ms,
        };
        record.validate()?;
        Ok(record)
    }
}

/// The vault entry of one issuer within one role's vault: its `installation_id` and its sealed
/// sessions, at most one per `(server_name, user_id)`. The role lives only inside the sealed
/// record, so sealing a second session for the same account replaces the first. Each role
/// therefore keeps its own vault: under ADR-0027 (slice IO4), the iOS notification service
/// extension holds its `notifications` session in its own vault in the shared keychain access
/// group, not in the slot of the app's `app` session.
///
/// Canonical encoding (keys sorted, sessions sorted by `(server_name, user_id)`):
/// `{"installation_id":…,"issuer":…,"sessions":[{"sealed_hex":…,"server_name":…,"user_id":…}],"v":2}`,
/// `installation_id` omitted (never `null`) when absent.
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
    /// with the encryption store). Refused with `Capacity`, leaving the entry unchanged, when the
    /// entry would outgrow `MAX_VAULT_ENTRY_JSON_BYTES`.
    pub fn set_installation_id(
        &mut self,
        installation_id: Option<&str>,
    ) -> Result<(), VaultV2Error> {
        if let Some(id) = installation_id {
            validate_installation_id(id)?;
        }
        let previous = std::mem::replace(
            &mut self.installation_id,
            installation_id.map(str::to_owned),
        );
        if self.canonical_json_len() > MAX_VAULT_ENTRY_JSON_BYTES {
            self.installation_id = previous;
            return Err(VaultV2Error::Capacity);
        }
        Ok(())
    }

    pub fn session_keys(&self) -> impl Iterator<Item = (&str, &str)> {
        self.sessions.keys().map(|(s, u)| (s.as_str(), u.as_str()))
    }

    /// Validates the pair before allocating the lookup key, so an invalid or oversized
    /// identifier is refused rather than copied.
    fn lookup_key(server_name: &str, user_id: &str) -> Result<(String, String), VaultV2Error> {
        validate_vault_user_id(user_id, server_name)?;
        Ok((server_name.to_owned(), user_id.to_owned()))
    }

    /// The stored blob, or `None` when absent (an invalid pair is never stored).
    pub fn sealed_session(&self, server_name: &str, user_id: &str) -> Option<&[u8]> {
        let key = Self::lookup_key(server_name, user_id).ok()?;
        self.sessions.get(&key).map(Vec::as_slice)
    }

    /// Stores an already sealed `KDV2` blob, such as the output of [`migrate_kdv1_to_kdv2`] or
    /// [`migrate_kdv1_persisted_session_to_kdv2`], replacing any blob held for the same pair.
    pub fn insert_sealed(
        &mut self,
        server_name: &str,
        user_id: &str,
        sealed: Vec<u8>,
    ) -> Result<(), VaultV2Error> {
        session_vault_v2_check_frame(&sealed)?;
        let key = Self::lookup_key(server_name, user_id)?;
        if !self.sessions.contains_key(&key) && self.sessions.len() >= MAX_VAULT_SESSIONS_PER_ISSUER
        {
            return Err(VaultV2Error::Capacity);
        }
        let previous = self.sessions.insert(key.clone(), sealed);
        // Never build an entry its own parser would refuse.
        if self.canonical_json_len() > MAX_VAULT_ENTRY_JSON_BYTES {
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

    /// Opens the stored blob as raw plaintext bytes. The pair is validated first, so an invalid
    /// identifier is `InvalidInput` even when nothing is stored for it.
    pub fn open_sealed(
        &self,
        server_name: &str,
        user_id: &str,
        key: &[u8; 32],
    ) -> Result<Option<zeroize::Zeroizing<Vec<u8>>>, VaultV2Error> {
        let lookup = Self::lookup_key(server_name, user_id)?;
        let Some(sealed) = self.sessions.get(&lookup) else {
            return Ok(None);
        };
        session_vault_v2_open(&self.issuer, server_name, user_id, key, sealed).map(Some)
    }

    /// Opens the stored blob as a canonical [`MatrixSessionRecord`].
    pub fn open_session(
        &self,
        server_name: &str,
        user_id: &str,
        key: &[u8; 32],
    ) -> Result<Option<MatrixSessionRecord>, VaultV2Error> {
        match self.open_sealed(server_name, user_id, key)? {
            None => Ok(None),
            Some(plaintext) => MatrixSessionRecord::from_canonical_json(&plaintext).map(Some),
        }
    }

    pub fn remove_session(&mut self, server_name: &str, user_id: &str) -> bool {
        Self::lookup_key(server_name, user_id).is_ok_and(|key| self.sessions.remove(&key).is_some())
    }

    /// Length of [`Self::to_canonical_json`], computed without rendering it.
    fn canonical_json_len(&self) -> usize {
        const FIXED: usize = "{\"issuer\":\"\",\"sessions\":[],\"v\":2}".len();
        const INSTALLATION: usize = "\"installation_id\":\"\",".len();
        const SESSION: usize = "{\"sealed_hex\":\"\",\"server_name\":\"\",\"user_id\":\"\"}".len();
        let mut len = FIXED + self.issuer.len();
        if let Some(id) = &self.installation_id {
            len += INSTALLATION + id.len();
        }
        for (i, ((server_name, user_id), sealed)) in self.sessions.iter().enumerate() {
            len +=
                usize::from(i > 0) + SESSION + 2 * sealed.len() + server_name.len() + user_id.len();
        }
        len
    }

    pub fn to_canonical_json(&self) -> String {
        const HEX: &[u8; 16] = b"0123456789abcdef";
        let exact_len = self.canonical_json_len();
        let mut out = String::with_capacity(exact_len);
        out.push('{');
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
            for byte in sealed {
                out.push(char::from(HEX[usize::from(byte >> 4)]));
                out.push(char::from(HEX[usize::from(byte & 0x0f)]));
            }
            out.push_str("\",\"server_name\":\"");
            out.push_str(server_name);
            out.push_str("\",\"user_id\":\"");
            out.push_str(user_id);
            out.push_str("\"}");
        }
        out.push_str("],\"v\":");
        out.push_str(&VAULT_ENTRY_SCHEMA_VERSION.to_string());
        out.push('}');
        debug_assert_eq!(out.len(), exact_len);
        out
    }

    /// Parses the canonical encoding only; every sealed session must be framed as `KDV2`. Linear
    /// in the input: each session is checked once and the canonical re-encoding is compared once.
    pub fn from_canonical_json(raw: &[u8]) -> Result<Self, VaultV2Error> {
        const FIELD: &str = "issuer_entry";
        let map = parse_json_object(raw, MAX_VAULT_ENTRY_JSON_BYTES)?;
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
        if sessions.len() > MAX_VAULT_SESSIONS_PER_ISSUER {
            return Err(VaultV2Error::Capacity);
        }
        for session in sessions {
            let obj = session
                .as_object()
                .ok_or(VaultV2Error::InvalidInput(FIELD))?;
            only_keys(obj, &["sealed_hex", "server_name", "user_id"], FIELD)?;
            let server_name = str_field(obj, "server_name", "server_name")?;
            let user_id = str_field(obj, "user_id", "user_id")?;
            validate_vault_user_id(user_id, server_name)?;
            let sealed_hex = str_field(obj, "sealed_hex", "sealed_hex")?;
            if !sealed_hex
                .bytes()
                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
            {
                return Err(VaultV2Error::InvalidInput("sealed_hex"));
            }
            let sealed = crate::decode_hex(sealed_hex)
                .map_err(|_| VaultV2Error::InvalidInput("sealed_hex"))?;
            session_vault_v2_check_frame(&sealed)?;
            let key = (server_name.to_owned(), user_id.to_owned());
            if entry.sessions.contains_key(&key) {
                return Err(VaultV2Error::InvalidInput(FIELD));
            }
            entry.sessions.insert(key, sealed);
        }
        // Order, spacing and escapes are settled here; the size bound already held for `raw`.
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

    #[cfg(feature = "openmls-engine")]
    fn tok(value: impl Into<String>) -> zeroize::Zeroizing<String> {
        zeroize::Zeroizing::new(value.into())
    }

    const ISS: &str = "https://id.example.test/realms/kodera-fixture";
    const SRV: &str = "matrix.example.test";
    const UID: &str = "@01935800-0000-7000-8000-0000000000aa:matrix.example.test";
    const SRV2: &str = "b.example.test";
    const UID2: &str = "@bob:b.example.test";

    #[test]
    fn vector_bindings_and_aad_match() {
        let v = vectors();
        assert_eq!(
            (v["issuer"].as_str(), v["server_name"].as_str()),
            (ISS, SRV)
        );
        assert_eq!(v["user_id"], UID);
        assert_eq!(
            (v["server_name_2"].as_str(), v["user_id_2"].as_str()),
            (SRV2, UID2)
        );
        // The second account sorts first, so the entry vector pins the session order.
        assert!((SRV2, UID2) < (SRV, UID));
        validate_installation_id(&v["installation_id"]).unwrap();
        assert_eq!(
            session_vault_v2_aad(ISS, SRV, UID).unwrap(),
            hex(&v["vault_v2_aad_hex"])
        );
        assert_eq!(
            session_vault_v2_aad(ISS, SRV2, UID2).unwrap(),
            hex(&v["vault_v2_aad_2_hex"])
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
            let blob = hex(&v[refused]);
            assert_eq!(
                blob[4..],
                v2[4..],
                "{refused} is the fixture with its magic replaced"
            );
            assert_eq!(
                session_vault_version(&blob),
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
        let truncated = hex(&v["refused_truncated_hex"]);
        assert_eq!(truncated[..], v2[..8]);
        assert_eq!(
            session_vault_v2_check_frame(&truncated),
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
        let v = vectors();
        for ok in [
            ISS,
            v["admitted_dev_loopback_issuer"].as_str(),
            "https://id.example.test",
            "https://id.example.test:8443/realms/a",
            "https://id.example.test:65535/realms/a",
            "https://10.0.0.1/realms/a",
            "https://[::1]:8443/realms/a",
            "https://[2001:db8::1]/realms/a",
            "http://localhost:8080",
            "http://127.0.0.1:8080/realms/kodera-dev",
            "http://localhost:1/realms/a",
            "http://localhost:65535/realms/a",
        ] {
            assert_eq!(validate_vault_issuer(ok), Ok(()), "{ok:?}");
        }
        let long = format!("https://{}", "a".repeat(MAX_VAULT_ISSUER_BYTES));
        for bad in [
            v["refused_issuer_no_host"].as_str(),
            v["refused_issuer_userinfo"].as_str(),
            v["refused_issuer_uppercase_host"].as_str(),
            v["refused_issuer_http_non_loopback"].as_str(),
            "",
            "https://",
            "https:///realms/a",
            "https://:443/realms/a",
            "https://user@id.example.test/realms/a",
            "https://user:pass@id.example.test/realms/a",
            "https://@id.example.test/realms/a",
            "https://ID.EXAMPLE.TEST/realms/a",
            "https://Id.example.test/realms/a",
            "https://id.example.test/",
            "https://id.example.test/realms/a/",
            "https://id.example.test/realms/a?x=1",
            "https://id.example.test/realms/a#f",
            "https://id.example.test?x=1",
            "https://id.example.test:/realms/a",
            "https://id.example.test:0/realms/a",
            "https://id.example.test:08443/realms/a",
            "https://id.example.test:65536/realms/a",
            "https://id..example.test/realms/a",
            "https://-id.example.test/realms/a",
            "https://id_x.example.test/realms/a",
            "https://[1:2:3]/realms/a",
            "https://[2001:DB8::1]/realms/a",
            "https://[::1/realms/a",
            "HTTPS://id.example.test/realms/a",
            "ftp://id.example.test/realms/a",
            "id.example.test/realms/a",
            "http://id.example.test/realms/a",
            "http://localhost/realms/a",
            "http://127.0.0.1/realms/a",
            "http://localhost:/realms/a",
            "http://localhost:0/realms/a",
            "http://localhost:08080/realms/a",
            "http://localhost:65536/realms/a",
            "http://localhost:8080/realms/a/",
            "http://localhost:8080/",
            "http://localhost:8080?x=1",
            "http://user@localhost:8080/realms/a",
            "http://localhost.example.test:8080/realms/a",
            "http://127.0.0.2:8080/realms/a",
            "http://10.0.0.1:8080/realms/a",
            "http://[::1]:8080/realms/a",
            "http://LOCALHOST:8080/realms/a",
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
    fn origin_validation_is_the_issuer_rule_without_a_path() {
        for ok in [
            "https://matrix.example.test",
            "https://matrix.example.test:8448",
            "https://[::1]:8448",
            "http://localhost:8008",
            "http://127.0.0.1:8008",
        ] {
            assert_eq!(validate_vault_origin(ok), Ok(()), "{ok:?}");
        }
        for bad in [
            "",
            "https://matrix.example.test/",
            "https://matrix.example.test/_matrix",
            "https://matrix.example.test?x=1",
            "https://matrix.example.test#f",
            "https://user@matrix.example.test",
            "https://Matrix.example.test",
            "https://:8448",
            "https://[1:2:3]",
            "http://localhost",
            "http://localhost:8008/",
            "http://localhost:8008/_matrix",
            "http://matrix.example.test:8008",
            "matrix.example.test",
        ] {
            assert_eq!(
                validate_vault_origin(bad),
                Err(VaultV2Error::InvalidInput("homeserver_origin")),
                "{bad:?}"
            );
        }
    }

    #[test]
    fn server_name_and_user_id_validation() {
        let v = vectors();
        for ok in [
            SRV,
            "matrix.example.test:8448",
            "127.0.0.1",
            "[::1]",
            "[2001:db8::1]:8448",
            "[2001:db8::1]:443",
            "[::ffff:192.0.2.1]",
            "localhost",
        ] {
            assert_eq!(validate_vault_server_name(ok), Ok(()), "{ok:?}");
        }
        let long = "a.".repeat(128);
        for bad in [
            v["refused_server_name_bad_ipv6"].as_str(),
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
            "[::1]:",
            "[::1]:0",
            "[g::1]",
            "[1:2:3]",
            "[:::]",
            "[1::2::3]",
            "[2001:DB8::1]",
            "[::FFFF:192.0.2.1]",
            "[::1%25eth0]",
            "[::ffff:192.0.2.256]",
            long.as_str(),
        ] {
            assert_eq!(
                validate_vault_server_name(bad),
                Err(VaultV2Error::InvalidInput("server_name")),
                "{bad:?}"
            );
        }
        validate_vault_user_id(UID, SRV).unwrap();
        validate_vault_user_id(UID2, SRV2).unwrap();
        validate_vault_user_id("@a.b_c=d-e/f+g:[::1]:8448", "[::1]:8448").unwrap();
        assert_eq!(
            validate_vault_user_id("@a:[1:2:3]", "[1:2:3]"),
            Err(VaultV2Error::InvalidInput("server_name"))
        );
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
        let v = vectors();
        let max = format!("{}A", "_".repeat(42));
        for ok in [
            "AAECAwQFBgcICQoLDA0ODw",
            "AAECAwQFBgcICQoLDA0ODxAR",
            "AAECAwQFBgcICQoLDA0ODwA", // 17 bytes, two zero trailing bits
            max.as_str(),
        ] {
            validate_installation_id(ok).unwrap();
        }
        assert_eq!(
            v["refused_noncanonical_installation_id"],
            "AAECAwQFBgcICQoLDA0ODx"
        );
        for bad in [
            v["refused_noncanonical_installation_id"].as_str(),
            "",
            "AAECAwQFBgcICQoLDA0OD",     // 21 chars: 15 bytes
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
        use crate::mobile_ffi::session_vault_seal;

        fn key(v: &Map<String, String>) -> [u8; 32] {
            fixed(&v["public_fixture_vault_v2_material"])
        }

        fn record() -> MatrixSessionRecord {
            MatrixSessionRecord {
                role: MatrixSessionRole::App,
                homeserver_origin: "https://matrix.example.test".into(),
                device_id: "KDRFIXTUREFIXTUREFIXTUREFIXTU".into(),
                access_token: tok("syt_fixture_access_aaaa"),
                refresh_token: Some(tok("syr_fixture_refresh_aaaa")),
                // Inserted out of order: the encoding sorts them.
                pusher_ids: ["fixture-pusher-b", "fixture-pusher-a"]
                    .into_iter()
                    .map(str::to_owned)
                    .collect(),
                issued_at_ms: 1_732_320_000_123,
            }
        }

        fn notifications_record() -> MatrixSessionRecord {
            MatrixSessionRecord {
                role: MatrixSessionRole::Notifications,
                homeserver_origin: "https://matrix.b.example.test".into(),
                device_id: "KDRFIXTUREBOB".into(),
                access_token: tok("syt_fixture_access_bbbb"),
                refresh_token: None,
                pusher_ids: BTreeSet::new(),
                issued_at_ms: 1_732_320_000_456,
            }
        }

        fn frame(len: usize) -> Vec<u8> {
            let mut blob = vec![0u8; len];
            blob[..4].copy_from_slice(SESSION_VAULT_V2_MAGIC);
            blob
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

            // Notifications role, no pushers, refresh_token omitted rather than null.
            let notifications = notifications_record().to_canonical_json().unwrap();
            assert_eq!(
                notifications.as_slice(),
                v["session_record_notifications_json"].as_bytes()
            );
            let sealed_2 = hex(&v["vault_sealed_notifications_kdv2_hex"]);
            assert_eq!(
                session_vault_v2_seal(
                    ISS,
                    SRV2,
                    UID2,
                    &key(&v),
                    Some(fixed(&v["public_fixture_vault_v2_nonce_2"])),
                    &notifications,
                )
                .unwrap(),
                sealed_2
            );
            let opened_2 = session_vault_v2_open(ISS, SRV2, UID2, &key(&v), &sealed_2).unwrap();
            assert_eq!(
                MatrixSessionRecord::from_canonical_json(&opened_2).unwrap(),
                notifications_record()
            );
            // Each blob is bound to its own account.
            assert_eq!(
                session_vault_v2_open(ISS, SRV, UID, &key(&v), &sealed_2).unwrap_err(),
                VaultV2Error::AuthenticationFailed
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
            let v = vectors();
            let k = key(&v);
            let n: [u8; 12] = fixed(&v["public_fixture_vault_v2_nonce"]);
            let seal = |iss: &str, srv: &str, uid: &str, pt: &[u8]| {
                session_vault_v2_seal(iss, srv, uid, &k, Some(n), pt)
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
        fn raw_kdv1_migration_matches_vector_and_opens_as_raw_bytes_from_the_entry() {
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
            // Stored under its own binding, the migrated blob opens to the exact legacy bytes,
            // which are not a session record.
            let mut entry = IssuerVaultEntry::new(ISS, None).unwrap();
            entry.insert_sealed(SRV, UID, out.clone()).unwrap();
            assert_eq!(
                entry
                    .open_sealed(SRV, UID, &v2_key)
                    .unwrap()
                    .unwrap()
                    .as_slice(),
                hex(&v["migration_plaintext_hex"])
            );
            assert_eq!(
                entry.open_session(SRV, UID, &v2_key),
                Err(VaultV2Error::InvalidInput("session_record"))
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
            let mut wrong_v1_key = v1_key;
            wrong_v1_key[0] ^= 1;
            assert_eq!(
                migrate(&v1, &wrong_v1_key, UID).unwrap_err(),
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
        fn typed_kdv1_session_migration_matches_vector_and_opens_from_the_entry() {
            let v = vectors();
            let org = OrganisationId::parse(&v["migration_kdv1_organisation"]).unwrap();
            let dev = v["migration_kdv1_device_id"].as_str();
            let v1_key: [u8; 32] = fixed(&v["migration_kdv1_material"]);
            let v2_key: [u8; 32] = fixed(&v["migration_kdv2_material"]);
            let issued: u64 = v["migration_v1_session_issued_at_ms"].parse().unwrap();
            let v1 = hex(&v["migration_v1_session_kdv1_sealed_hex"]);
            // The KDV1 vector is the iOS-shaped payload sealed by the unchanged KDV1 codec.
            assert!(v["migration_v1_session_json"].contains("https:\\/\\/"));
            assert_eq!(
                session_vault_seal(
                    &org,
                    dev,
                    &v1_key,
                    Some(fixed(&v["migration_v1_session_kdv1_nonce"])),
                    v["migration_v1_session_json"].as_bytes(),
                )
                .unwrap(),
                v1
            );
            let migrate = |blob: &[u8], srv: &str, uid: &str, nonce| {
                migrate_kdv1_persisted_session_to_kdv2(
                    blob, &org, dev, &v1_key, ISS, srv, uid, &v2_key, issued, nonce,
                )
            };
            let out = migrate(
                &v1,
                SRV,
                UID,
                Some(fixed(&v["migration_v1_session_kdv2_nonce"])),
            )
            .unwrap();
            assert_eq!(out, hex(&v["migration_v1_session_expected_kdv2_hex"]));
            let expected = MatrixSessionRecord {
                role: MatrixSessionRole::App,
                homeserver_origin: "https://matrix.example.test".into(),
                device_id: "KDRFIXTUREV1".into(),
                access_token: tok("syt_fixture_access_v1"),
                refresh_token: Some(tok("syr_fixture_refresh_v1")),
                pusher_ids: BTreeSet::new(),
                issued_at_ms: issued,
            };
            assert_eq!(
                expected.to_canonical_json().unwrap().as_slice(),
                v["migration_v1_session_expected_record_json"].as_bytes()
            );
            let mut entry = IssuerVaultEntry::new(ISS, None).unwrap();
            entry.insert_sealed(SRV, UID, out.clone()).unwrap();
            assert_eq!(
                entry.open_session(SRV, UID, &v2_key).unwrap(),
                Some(expected)
            );
            assert_eq!(
                entry
                    .open_sealed(SRV, UID, &v2_key)
                    .unwrap()
                    .unwrap()
                    .as_slice(),
                v["migration_v1_session_expected_record_json"].as_bytes()
            );

            // Full round trip with a production nonce and the Android payload shape
            // (insertion order, unescaped slashes, no refresh token, loopback homeserver).
            let android = format!(
                "{{\"version\":1,\"homeserver_origin\":\"http://localhost:8008\",\"server_name\":\"{SRV}\",\"user_id\":\"{UID}\",\"device_id\":\"KDRANDROID\",\"access_token\":\"syt_android\"}}"
            );
            let android_v1 =
                session_vault_seal(&org, dev, &v1_key, None, android.as_bytes()).unwrap();
            let android_v2 = migrate(&android_v1, SRV, UID, None).unwrap();
            let mut android_entry = IssuerVaultEntry::new(ISS, None).unwrap();
            android_entry.insert_sealed(SRV, UID, android_v2).unwrap();
            let restored = android_entry
                .open_session(SRV, UID, &v2_key)
                .unwrap()
                .unwrap();
            assert_eq!(
                (
                    restored.role,
                    restored.homeserver_origin.as_str(),
                    restored.device_id.as_str(),
                    restored.access_token.as_str(),
                    restored.refresh_token.as_deref().map(String::as_str),
                    restored.pusher_ids.len(),
                    restored.issued_at_ms,
                ),
                (
                    MatrixSessionRole::App,
                    "http://localhost:8008",
                    "KDRANDROID",
                    "syt_android",
                    None,
                    0,
                    issued,
                )
            );

            // The raw fixture is no PersistedMatrixSession; a payload for another account, an
            // already migrated blob and a wrong key are refused. The KDV1 blob stays readable.
            assert_eq!(
                migrate(&hex(&v["migration_kdv1_sealed_hex"]), SRV, UID, None),
                Err(VaultV2Error::InvalidInput("kdv1_session"))
            );
            assert_eq!(
                migrate(
                    &v1,
                    SRV,
                    "@01935800-0000-7000-8000-0000000000ab:matrix.example.test",
                    None
                ),
                Err(VaultV2Error::InvalidInput("user_id"))
            );
            assert_eq!(
                migrate(
                    &v1,
                    "matrix.example.test:8448",
                    "@01935800-0000-7000-8000-0000000000aa:matrix.example.test:8448",
                    None
                ),
                Err(VaultV2Error::InvalidInput("server_name"))
            );
            assert_eq!(
                migrate(&out, SRV, UID, None),
                Err(VaultV2Error::VersionMismatch {
                    expected: SessionVaultVersion::V1,
                    found: SessionVaultVersion::V2
                })
            );
            let mut wrong_v1_key = v1_key;
            wrong_v1_key[0] ^= 1;
            assert_eq!(
                migrate_kdv1_persisted_session_to_kdv2(
                    &v1,
                    &org,
                    dev,
                    &wrong_v1_key,
                    ISS,
                    SRV,
                    UID,
                    &v2_key,
                    issued,
                    None
                ),
                Err(VaultV2Error::AuthenticationFailed)
            );
            assert_eq!(
                migrate(&v1, SRV, "@x:other.example.test", None),
                Err(VaultV2Error::InvalidInput("user_id"))
            );
            assert!(session_vault_v1_open_checked(&org, dev, &v1_key, &v1).is_ok());
        }

        #[test]
        fn kdv1_persisted_session_conversion_refuses_malformed_payloads() {
            let convert = |json: &str| {
                MatrixSessionRecord::from_kdv1_persisted_session_json(json.as_bytes(), SRV, UID, 7)
            };
            let base = format!(
                "{{\"version\":1,\"homeserver_origin\":\"https://matrix.example.test\",\"server_name\":\"{SRV}\",\"user_id\":\"{UID}\",\"device_id\":\"KDRDEV\",\"access_token\":\"syt_a\"}}"
            );
            assert_eq!(convert(&base).unwrap().refresh_token, None);
            // Both v1 decoders read an explicit null as no refresh token.
            let null_refresh = base.replace("\"syt_a\"", "\"syt_a\",\"refresh_token\":null");
            assert_eq!(convert(&null_refresh).unwrap().refresh_token, None);
            let with_refresh = base.replace("\"syt_a\"", "\"syt_a\",\"refresh_token\":\"syr_a\"");
            assert_eq!(
                convert(&with_refresh)
                    .unwrap()
                    .refresh_token
                    .as_deref()
                    .map(String::as_str),
                Some("syr_a")
            );
            let other_user = base.replace(UID, "@b:matrix.example.test");
            let other_server = base.replace(
                &format!("\"server_name\":\"{SRV}\""),
                "\"server_name\":\"other.example.test\"",
            );
            for (bad, err) in [
                (
                    base.replace("\"version\":1", "\"version\":2"),
                    VaultV2Error::UnknownVersion,
                ),
                (
                    base.replace("\"version\":1,", ""),
                    VaultV2Error::UnknownVersion,
                ),
                (
                    base.replace("\"syt_a\"", "\"syt_a\",\"extra\":1"),
                    VaultV2Error::InvalidInput("kdv1_session"),
                ),
                (
                    base.replace("\"syt_a\"", "\"syt_a\",\"refresh_token\":5"),
                    VaultV2Error::InvalidInput("refresh_token"),
                ),
                (
                    base.replace("\"syt_a\"", "\"syt_a\",\"refresh_token\":\"\""),
                    VaultV2Error::InvalidInput("refresh_token"),
                ),
                (
                    base.replace(
                        "https://matrix.example.test",
                        "http://matrix.example.test:8008",
                    ),
                    VaultV2Error::InvalidInput("homeserver_origin"),
                ),
                (
                    base.replace(
                        "https://matrix.example.test",
                        "https://matrix.example.test/",
                    ),
                    VaultV2Error::InvalidInput("homeserver_origin"),
                ),
                (
                    base.replace(",\"access_token\":\"syt_a\"", ""),
                    VaultV2Error::InvalidInput("access_token"),
                ),
                (
                    base.replace("syt_a", "syt a"),
                    VaultV2Error::InvalidInput("access_token"),
                ),
                (
                    base.replace("KDRDEV", ""),
                    VaultV2Error::InvalidInput("device_id"),
                ),
                (other_user, VaultV2Error::InvalidInput("user_id")),
                (other_server, VaultV2Error::InvalidInput("server_name")),
                (String::from("[]"), VaultV2Error::InvalidInput("json")),
            ] {
                assert_eq!(convert(&bad), Err(err), "{bad}");
            }
            assert_eq!(
                MatrixSessionRecord::from_kdv1_persisted_session_json(
                    base.as_bytes(),
                    SRV,
                    UID,
                    MAX_UUID_V7_TIMESTAMP_MS + 1
                ),
                Err(VaultV2Error::InvalidInput("issued_at_ms"))
            );
            assert_eq!(
                MatrixSessionRecord::from_kdv1_persisted_session_json(base.as_bytes(), "", UID, 7),
                Err(VaultV2Error::InvalidInput("server_name"))
            );
        }

        #[test]
        fn escaped_token_typed_migration_matches_vector_and_restores_exact_tokens() {
            let v = vectors();
            let org = OrganisationId::parse(&v["migration_kdv1_organisation"]).unwrap();
            let dev = v["migration_kdv1_device_id"].as_str();
            let v1_key: [u8; 32] = fixed(&v["migration_kdv1_material"]);
            let v2_key: [u8; 32] = fixed(&v["migration_kdv2_material"]);
            let issued: u64 = v["migration_escaped_v1_session_issued_at_ms"]
                .parse()
                .unwrap();
            let access = v["migration_escaped_v1_access_token"].as_str();
            let refresh = v["migration_escaped_v1_refresh_token"].as_str();
            for token in [access, refresh] {
                assert!(token.contains('"') && token.contains('\\'), "{token}");
            }
            let v1_json = v["migration_escaped_v1_session_json"].as_str();
            assert!(
                v1_json.contains("\\\"") && v1_json.contains("\\\\") && v1_json.contains("\\/")
            );
            let v1 = hex(&v["migration_escaped_v1_session_kdv1_sealed_hex"]);
            assert_eq!(
                session_vault_seal(
                    &org,
                    dev,
                    &v1_key,
                    Some(fixed(&v["migration_escaped_v1_session_kdv1_nonce"])),
                    v1_json.as_bytes(),
                )
                .unwrap(),
                v1
            );
            let out = migrate_kdv1_persisted_session_to_kdv2(
                &v1,
                &org,
                dev,
                &v1_key,
                ISS,
                SRV,
                UID,
                &v2_key,
                issued,
                Some(fixed(&v["migration_escaped_v1_session_kdv2_nonce"])),
            )
            .unwrap();
            assert_eq!(
                out,
                hex(&v["migration_escaped_v1_session_expected_kdv2_hex"])
            );
            let record_json = v["migration_escaped_v1_session_expected_record_json"].as_str();
            // Only `\"` and `\\` are escaped; `/` stays literal and no `\u` escape appears.
            assert!(!record_json.contains("\\/") && !record_json.contains("\\u"));
            let mut entry = IssuerVaultEntry::new(ISS, None).unwrap();
            entry.insert_sealed(SRV, UID, out).unwrap();
            assert_eq!(
                entry
                    .open_sealed(SRV, UID, &v2_key)
                    .unwrap()
                    .unwrap()
                    .as_slice(),
                record_json.as_bytes()
            );
            let restored = entry.open_session(SRV, UID, &v2_key).unwrap().unwrap();
            assert_eq!(restored.access_token.as_str(), access);
            assert_eq!(
                restored.refresh_token.as_deref().map(String::as_str),
                Some(refresh)
            );
            assert_eq!(
                (
                    restored.role,
                    restored.device_id.as_str(),
                    restored.issued_at_ms
                ),
                (MatrixSessionRole::App, "KDRFIXTUREV1ESC", issued)
            );
            assert_eq!(
                restored.to_canonical_json().unwrap().as_slice(),
                record_json.as_bytes()
            );
        }

        #[test]
        fn canonical_record_escapes_only_quote_and_backslash_at_its_exact_length() {
            let mut rec = record();
            rec.access_token = tok("a\"b\\c/d!~");
            rec.refresh_token = Some(tok("\\\"\\\""));
            let json = rec.to_canonical_json().unwrap();
            let text = std::str::from_utf8(&json).unwrap();
            assert!(text.starts_with("{\"access_token\":\"a\\\"b\\\\c/d!~\",\"device_id\""));
            assert!(text.contains(",\"refresh_token\":\"\\\\\\\"\\\\\\\"\",\"role\""));
            assert_eq!(json.capacity(), json.len());
            assert_eq!(
                MatrixSessionRecord::from_canonical_json(&json).unwrap(),
                rec
            );

            // Every visible ASCII byte, `"` and `\` included, at the 4096-byte bound.
            let all: String = (0x21u8..=0x7e).map(char::from).collect();
            let mut widest = record();
            widest.access_token = tok(all.repeat(MAX_VAULT_TOKEN_BYTES / all.len() + 1)
                [..MAX_VAULT_TOKEN_BYTES]
                .to_owned());
            widest.refresh_token = Some(tok("\\".repeat(MAX_VAULT_TOKEN_BYTES)));
            let json = widest.to_canonical_json().unwrap();
            assert_eq!(json.capacity(), json.len());
            assert_eq!(
                MatrixSessionRecord::from_canonical_json(&json).unwrap(),
                widest
            );
            for (bad, field) in [
                (String::new(), "access_token"),
                ("a".repeat(MAX_VAULT_TOKEN_BYTES + 1), "access_token"),
                ("a b".to_owned(), "access_token"),
                ("a\u{7f}".to_owned(), "access_token"),
                ("a\u{e9}".to_owned(), "access_token"),
            ] {
                let mut r = record();
                r.access_token = tok(bad.as_str());
                assert_eq!(
                    r.to_canonical_json(),
                    Err(VaultV2Error::InvalidInput(field))
                );
                let mut r = record();
                r.refresh_token = Some(tok(bad.as_str()));
                assert_eq!(
                    r.to_canonical_json(),
                    Err(VaultV2Error::InvalidInput("refresh_token"))
                );
            }
            // Identifiers other than the tokens still refuse `"` and `\`.
            let mut device = record();
            device.device_id = "KDR\\DEV".into();
            assert_eq!(
                device.to_canonical_json(),
                Err(VaultV2Error::InvalidInput("device_id"))
            );
            let mut pusher = record();
            pusher.pusher_ids.insert("p\"q".into());
            assert_eq!(
                pusher.to_canonical_json(),
                Err(VaultV2Error::InvalidInput("pusher_ids"))
            );
        }

        #[test]
        fn typed_conversion_applies_the_kdv1_device_id_rule_to_the_payload() {
            let v = vectors();
            let org = OrganisationId::parse(&v["migration_kdv1_organisation"]).unwrap();
            let dev = v["migration_kdv1_device_id"].as_str();
            let v1_key: [u8; 32] = fixed(&v["migration_kdv1_material"]);
            let v2_key: [u8; 32] = fixed(&v["migration_kdv2_material"]);
            let payload = |device_id: &str| {
                format!(
                    "{{\"version\":1,\"homeserver_origin\":\"https://matrix.example.test\",\"server_name\":\"{SRV}\",\"user_id\":\"{UID}\",\"device_id\":\"{device_id}\",\"access_token\":\"syt_a\"}}"
                )
            };
            let long_ok = "D".repeat(128);
            for ok in ["KDRDEV", "a-b_c.d:e", long_ok.as_str()] {
                assert!(crate::mobile_ffi::validate_vault_device_id(ok).is_ok());
                MatrixSessionRecord::from_kdv1_persisted_session_json(
                    payload(ok).as_bytes(),
                    SRV,
                    UID,
                    7,
                )
                .unwrap();
            }
            let long_bad = "D".repeat(129);
            for bad in ["dev/id", "dev id", "dev+id", "dév", long_bad.as_str()] {
                // The outer KDV1 binding `dev` is valid; only the payload field is refused.
                assert!(crate::mobile_ffi::validate_vault_device_id(bad).is_err());
                let json = payload(bad);
                assert_eq!(
                    MatrixSessionRecord::from_kdv1_persisted_session_json(
                        json.as_bytes(),
                        SRV,
                        UID,
                        7
                    ),
                    Err(VaultV2Error::InvalidInput("device_id")),
                    "{bad}"
                );
                let sealed = session_vault_seal(&org, dev, &v1_key, None, json.as_bytes()).unwrap();
                assert_eq!(
                    migrate_kdv1_persisted_session_to_kdv2(
                        &sealed, &org, dev, &v1_key, ISS, SRV, UID, &v2_key, 7, None,
                    ),
                    Err(VaultV2Error::InvalidInput("device_id")),
                    "{bad}"
                );
            }
        }

        #[test]
        fn session_record_refuses_non_canonical_or_invalid_encodings() {
            let v = vectors();
            let canonical = v["session_record_json"].clone();
            let parse = |s: &str| MatrixSessionRecord::from_canonical_json(s.as_bytes());
            assert_eq!(parse(&canonical), Ok(record()));
            let notifications = v["session_record_notifications_json"].clone();
            assert_eq!(parse(&notifications), Ok(notifications_record()));
            assert!(!notifications.contains("refresh_token"));
            for (bad, err) in [
                (
                    canonical.replace("\"role\":\"app\"", "\"role\":\"web\""),
                    "role",
                ),
                (
                    canonical.replace(
                        "[\"fixture-pusher-a\",\"fixture-pusher-b\"]",
                        "[\"fixture-pusher-b\",\"fixture-pusher-a\"]",
                    ),
                    "pusher_ids",
                ),
                (
                    canonical.replace("\"fixture-pusher-b\"", "\"fixture-pusher-a\""),
                    "pusher_ids",
                ),
                (
                    canonical.replace("]", ",\"fixture-pusher-a\"]"),
                    "pusher_ids",
                ),
                (
                    canonical.replace(
                        "https://matrix.example.test",
                        "https://matrix.example.test/",
                    ),
                    "homeserver_origin",
                ),
                (
                    canonical.replace("https://matrix.example.test", "http://matrix.example.test"),
                    "homeserver_origin",
                ),
                (
                    canonical.replace("\"homeserver_origin\":\"https://matrix.example.test\",", ""),
                    "homeserver_origin",
                ),
                (
                    canonical.replace("\"syr_fixture_refresh_aaaa\"", "null"),
                    "refresh_token",
                ),
                (
                    canonical.replace("1732320000123", "\"1732320000123\""),
                    "issued_at_ms",
                ),
                (
                    canonical.replace("1732320000123", "281474976710656"),
                    "issued_at_ms",
                ),
                (
                    canonical.replace("syt_fixture", "syt fixture"),
                    "access_token",
                ),
                (
                    canonical.replace("syt_fixture", "syt\\u0001fixture"),
                    "access_token",
                ),
                (
                    canonical.replace("syt_fixture", "syt\u{7f}fixture"),
                    "access_token",
                ),
                (
                    canonical.replace("\"access_token\":\"syt_fixture_access_aaaa\",", ""),
                    "access_token",
                ),
                (canonical.replace(",\"role\":\"app\"", ""), "role"),
                (
                    canonical.replace("\"role\"", "\"extra\":1,\"role\""),
                    "session_record",
                ),
                // Valid fields spelt differently: refused by the canonical comparison, after
                // the owned record exists (its Drop wipes the tokens).
                (canonical.replace(",\"", ", \""), "session_record"),
                (
                    canonical.replace("syt_fixture_access_aaaa", "syt_fixture_access_aaa\\u0061"),
                    "session_record",
                ),
                (
                    canonical.replace("https://", "https:\\/\\/"),
                    "session_record",
                ),
                // A token's `"`, `\` and `/` have exactly one spelling: `\"`, `\\` and `/`.
                (
                    canonical.replace("syt_fixture", "syt\\u0022fixture"),
                    "session_record",
                ),
                (
                    canonical.replace("syt_fixture", "syt\\u005cfixture"),
                    "session_record",
                ),
                (
                    canonical.replace("syt_fixture", "syt\\/fixture"),
                    "session_record",
                ),
                (format!("{canonical}{canonical}"), "json"),
                (String::new(), "json"),
            ] {
                assert_eq!(parse(&bad), Err(VaultV2Error::InvalidInput(err)), "{bad}");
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
            long.access_token = tok("a".repeat(MAX_VAULT_TOKEN_BYTES + 1));
            assert_eq!(
                long.to_canonical_json().unwrap_err(),
                VaultV2Error::InvalidInput("access_token")
            );
            let mut bad_origin = record();
            bad_origin.homeserver_origin = "https://matrix.example.test/_matrix".into();
            assert_eq!(
                bad_origin.to_canonical_json().unwrap_err(),
                VaultV2Error::InvalidInput("homeserver_origin")
            );
            let debug = format!("{:?}", record());
            assert!(!debug.contains("syt_fixture") && !debug.contains("syr_fixture"));
        }

        #[test]
        fn canonical_record_is_allocated_once_at_its_exact_length() {
            let mut big = record();
            big.access_token = tok("a".repeat(200));
            big.device_id = "D".repeat(255);
            big.refresh_token = Some(tok("r".repeat(200)));
            let json = big.to_canonical_json().unwrap();
            let expected_len = "{\"access_token\":\"\",\"device_id\":\"\",\"homeserver_origin\":\"\",\"issued_at_ms\":,\"pusher_ids\":[],\"refresh_token\":\"\",\"role\":\"app\"}".len()
                + 200
                + 255
                + "https://matrix.example.test".len()
                + "1732320000123".len()
                + "\"fixture-pusher-a\",\"fixture-pusher-b\"".len()
                + 200;
            assert!(json.len() > 256);
            assert_eq!(json.len(), expected_len);
            // No spare capacity: the buffer was created at its final size and never grew.
            assert_eq!(json.capacity(), json.len());
            assert_eq!(
                MatrixSessionRecord::from_canonical_json(&json).unwrap(),
                big
            );

            let mut widest = big;
            widest.access_token = tok("a".repeat(MAX_VAULT_TOKEN_BYTES));
            widest.refresh_token = Some(tok("r".repeat(MAX_VAULT_TOKEN_BYTES)));
            widest.pusher_ids = (0..MAX_VAULT_PUSHERS_PER_SESSION)
                .map(|i| format!("{i:02}{}", "p".repeat(MAX_VAULT_PUSHER_ID_BYTES - 2)))
                .collect();
            widest.issued_at_ms = MAX_UUID_V7_TIMESTAMP_MS;
            let json = widest.to_canonical_json().unwrap();
            assert_eq!(json.capacity(), json.len());
            assert_eq!(
                MatrixSessionRecord::from_canonical_json(&json).unwrap(),
                widest
            );
            let mut zero = notifications_record();
            zero.issued_at_ms = 0;
            let json = zero.to_canonical_json().unwrap();
            assert!(std::str::from_utf8(&json)
                .unwrap()
                .contains("\"issued_at_ms\":0,"));
            assert_eq!(json.capacity(), json.len());
        }

        #[test]
        fn issuer_entry_round_trips_vectors_and_refuses_malformed_entries() {
            let v = vectors();
            let k = key(&v);
            let installation = v["installation_id"].as_str();
            let mut entry = IssuerVaultEntry::new(ISS, None).unwrap();
            entry
                .seal_session(
                    SRV,
                    UID,
                    &k,
                    Some(fixed(&v["public_fixture_vault_v2_nonce"])),
                    &record(),
                )
                .unwrap();
            let single = v["issuer_entry_without_installation_id_json"].as_str();
            assert_eq!(entry.to_canonical_json(), single);
            assert_eq!(
                IssuerVaultEntry::from_canonical_json(single.as_bytes()).unwrap(),
                entry
            );
            entry
                .seal_session(
                    SRV2,
                    UID2,
                    &k,
                    Some(fixed(&v["public_fixture_vault_v2_nonce_2"])),
                    &notifications_record(),
                )
                .unwrap();
            entry.set_installation_id(Some(installation)).unwrap();
            assert_eq!(entry.to_canonical_json(), v["issuer_entry_json"]);
            let parsed =
                IssuerVaultEntry::from_canonical_json(v["issuer_entry_json"].as_bytes()).unwrap();
            assert_eq!(parsed, entry);
            assert_eq!(parsed.installation_id(), Some(installation));
            assert_eq!(
                parsed.session_keys().collect::<Vec<_>>(),
                vec![(SRV2, UID2), (SRV, UID)]
            );
            assert_eq!(parsed.open_session(SRV, UID, &k).unwrap(), Some(record()));
            assert_eq!(
                parsed.open_session(SRV2, UID2, &k).unwrap(),
                Some(notifications_record())
            );
            assert!(!format!("{parsed:?}").contains(installation));
            let mut retired = parsed.clone();
            retired.set_installation_id(None).unwrap();
            assert!(retired.remove_session(SRV2, UID2));
            assert_eq!(retired.to_canonical_json(), single);

            let canonical = v["issuer_entry_json"].clone();
            let sealed_hex = v["vault_sealed_kdv2_hex"].clone();
            let sessions = &canonical
                [canonical.find("{\"sealed_hex\"").unwrap()..canonical.find("],\"v\"").unwrap()];
            let (first, second) = sessions.split_once("},{").unwrap();
            let (first, second) = (format!("{first}}}"), format!("{{{second}"));
            assert!(first.contains(UID2) && second.contains(UID));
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
                    canonical.replace(&sealed_hex, &sealed_hex[1..]),
                    VaultV2Error::InvalidInput("sealed_hex"),
                ),
                (
                    canonical.replace("ODw", "ODx"),
                    VaultV2Error::InvalidInput("installation_id"),
                ),
                (
                    canonical.replace("\"AAECAwQFBgcICQoLDA0ODw\"", "null"),
                    VaultV2Error::InvalidInput("issuer_entry"),
                ),
                (
                    canonical.replace("https://", "http://"),
                    VaultV2Error::InvalidInput("issuer"),
                ),
                (
                    canonical.replace("https://id.example.test", "https://user@id.example.test"),
                    VaultV2Error::InvalidInput("issuer"),
                ),
                (
                    canonical.replace(sessions, &format!("{second},{first}")),
                    VaultV2Error::InvalidInput("issuer_entry"),
                ),
                (
                    canonical.replace(sessions, &format!("{first},{first},{second}")),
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
                (
                    canonical.replace("\"b.example.test\"", "\"[1:2:3]\""),
                    VaultV2Error::InvalidInput("server_name"),
                ),
            ] {
                assert_eq!(
                    IssuerVaultEntry::from_canonical_json(bad.as_bytes()),
                    Err(err),
                    "{bad}"
                );
            }
        }

        #[test]
        fn entry_session_count_and_size_bounds_hold_on_insert_parse_and_installation_id() {
            let v = vectors();
            let installation = v["installation_id"].as_str();
            let migrated = hex(&v["migration_expected_kdv2_hex"]);
            let mut full = IssuerVaultEntry::new(ISS, None).unwrap();
            for i in 0..MAX_VAULT_SESSIONS_PER_ISSUER {
                full.insert_sealed(SRV, &format!("@u{i}:{SRV}"), migrated.clone())
                    .unwrap();
            }
            assert_eq!(
                full.insert_sealed(SRV, "@overflow:matrix.example.test", migrated.clone()),
                Err(VaultV2Error::Capacity)
            );
            full.insert_sealed(SRV, "@u0:matrix.example.test", migrated.clone())
                .unwrap();
            // A 65-session entry is refused by count before any session is decoded.
            let json = full.to_canonical_json();
            let extra = format!(
                ",{{\"sealed_hex\":\"{}\",\"server_name\":\"{SRV}\",\"user_id\":\"@z:{SRV}\"}}]",
                crate::encode_hex(&migrated)
            );
            let over = json.replacen("],\"v\"", &format!("{extra},\"v\""), 1);
            assert_eq!(
                IssuerVaultEntry::from_canonical_json(over.as_bytes()),
                Err(VaultV2Error::Capacity)
            );
            full.set_installation_id(Some(installation)).unwrap();
            assert_eq!(full.installation_id(), Some(installation));
            assert_eq!(
                full.set_installation_id(Some("short")),
                Err(VaultV2Error::InvalidInput("installation_id"))
            );
            assert_eq!(full.installation_id(), Some(installation));
            full.set_installation_id(None).unwrap();
            assert_eq!(full.installation_id(), None);

            // An entry never grows beyond what its parser accepts.
            let max_frame = SEALED_OVERHEAD + MAX_SESSION_VAULT_PLAINTEXT_BYTES;
            let mut heavy = IssuerVaultEntry::new(ISS, None).unwrap();
            let mut stored = 0;
            let refused = loop {
                match heavy.insert_sealed(SRV, &format!("@h{stored}:{SRV}"), frame(max_frame)) {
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

            // Seven full frames and one sized so the entry is exactly `target` bytes long.
            let entry_of_len = |target: usize| {
                let mut entry = IssuerVaultEntry::new(ISS, None).unwrap();
                for i in 0..7 {
                    entry
                        .insert_sealed(SRV, &format!("@h{i}:{SRV}"), frame(max_frame))
                        .unwrap();
                }
                for localpart in ["z", "zz"] {
                    let uid = format!("@{localpart}:{SRV}");
                    let mut probe = entry.clone();
                    probe
                        .insert_sealed(SRV, &uid, frame(SEALED_OVERHEAD + 1))
                        .unwrap();
                    let base = probe.to_canonical_json().len() - 2 * (SEALED_OVERHEAD + 1);
                    if (target - base) % 2 == 0 {
                        entry
                            .insert_sealed(SRV, &uid, frame((target - base) / 2))
                            .unwrap();
                        assert_eq!(entry.to_canonical_json().len(), target);
                        return entry;
                    }
                }
                unreachable!("one of two localpart lengths fixes the parity");
            };
            let id_bytes = "\"installation_id\":\"\",".len() + installation.len();
            assert_eq!(id_bytes, 43);
            // One byte over once the ID is added: refused, and the entry is left unchanged.
            let mut over = entry_of_len(MAX_VAULT_ENTRY_JSON_BYTES - id_bytes + 1);
            let before = over.to_canonical_json();
            assert_eq!(
                over.set_installation_id(Some(installation)),
                Err(VaultV2Error::Capacity)
            );
            assert_eq!(over.installation_id(), None);
            assert_eq!(over.to_canonical_json(), before);
            assert_eq!(
                IssuerVaultEntry::from_canonical_json(before.as_bytes()).unwrap(),
                over
            );
            // Exactly at the bound once the ID is added: accepted and still readable.
            let mut fits = entry_of_len(MAX_VAULT_ENTRY_JSON_BYTES - id_bytes);
            fits.set_installation_id(Some(installation)).unwrap();
            let json = fits.to_canonical_json();
            assert_eq!(json.len(), MAX_VAULT_ENTRY_JSON_BYTES);
            assert_eq!(
                IssuerVaultEntry::from_canonical_json(json.as_bytes()).unwrap(),
                fits
            );
        }

        #[test]
        fn entry_lookups_validate_identifiers_before_reporting_a_miss() {
            let v = vectors();
            let k = key(&v);
            let mut entry =
                IssuerVaultEntry::from_canonical_json(v["issuer_entry_json"].as_bytes()).unwrap();
            let long_server = "a".repeat(100_000);
            let long_user = format!("@{}:{SRV}", "a".repeat(100_000));
            for (srv, uid, field) in [
                ("", UID, "server_name"),
                (long_server.as_str(), UID, "server_name"),
                ("Matrix.example.test", UID, "server_name"),
                (SRV, "", "user_id"),
                (SRV, "@x:other.example.test", "user_id"),
                (SRV, long_user.as_str(), "user_id"),
            ] {
                let err = Err(VaultV2Error::InvalidInput(field));
                assert_eq!(entry.open_sealed(srv, uid, &k).map(|o| o.is_some()), err);
                assert_eq!(entry.open_session(srv, uid, &k).map(|o| o.is_some()), err);
                assert_eq!(entry.sealed_session(srv, uid), None);
                assert!(!entry.remove_session(srv, uid));
            }
            // A valid pair that is not stored is a miss.
            assert_eq!(
                entry.open_session(SRV, "@other:matrix.example.test", &k),
                Ok(None)
            );
            assert_eq!(
                entry
                    .open_sealed(SRV, "@other:matrix.example.test", &k)
                    .map(|o| o.is_some()),
                Ok(false)
            );
            assert!(entry.sealed_session(SRV, UID).is_some());
            assert!(entry.remove_session(SRV, UID));
            assert_eq!(entry.open_session(SRV, UID, &k), Ok(None));
        }

        #[test]
        fn one_entry_holds_one_session_per_account_so_each_role_keeps_its_own_vault() {
            let v = vectors();
            let k = key(&v);
            let mut notifications = notifications_record();
            notifications.homeserver_origin = "https://matrix.example.test".into();
            let mut app_vault = IssuerVaultEntry::new(ISS, None).unwrap();
            app_vault
                .seal_session(SRV, UID, &k, None, &record())
                .unwrap();
            // The extension's own vault holds the same account's notifications session apart.
            let mut extension_vault = IssuerVaultEntry::new(ISS, None).unwrap();
            extension_vault
                .seal_session(SRV, UID, &k, None, &notifications)
                .unwrap();
            assert_eq!(
                app_vault.open_session(SRV, UID, &k).unwrap(),
                Some(record())
            );
            assert_eq!(
                extension_vault.open_session(SRV, UID, &k).unwrap(),
                Some(notifications_record_with_origin(&notifications))
            );
            // Within one vault, a second role for the same account replaces the first.
            let mut shared = app_vault.clone();
            shared
                .seal_session(SRV, UID, &k, None, &notifications)
                .unwrap();
            assert_eq!(shared.session_keys().count(), 1);
            assert_eq!(
                shared.open_session(SRV, UID, &k).unwrap().map(|r| r.role),
                Some(MatrixSessionRole::Notifications)
            );
        }

        fn notifications_record_with_origin(source: &MatrixSessionRecord) -> MatrixSessionRecord {
            let mut out = notifications_record();
            out.homeserver_origin = source.homeserver_origin.clone();
            out
        }
    }
}
