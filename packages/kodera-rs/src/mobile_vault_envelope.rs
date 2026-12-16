//! Small, scope-bound identity envelope. Only ciphertext leaves this module.
use aes_gcm::{aead::AeadInOut, Aes256Gcm, KeyInit, Nonce, Tag};
use std::fmt;
use zeroize::Zeroizing;

pub const KMVE1_MAGIC: &[u8; 5] = b"KMVE1";
pub const KMVE1_VERSION: u8 = 1;
pub const MAX_KMVE1_BYTES: usize = 4_096;
pub const KMVE1_KDF_DOMAIN: &[u8] = b"kodera-mobile-vault-env-v1\0";
const FIXED_HEADER: usize = 5 + 1 + 4 + 32 + 12;
// Three UUIDs, one nonempty ASCII account, and a 64-byte hexadecimal device key,
// each length-prefixed, followed by the fixed seed and tag.
const MIN_RECORD: usize = FIXED_HEADER + 5 * 4 + 3 * 36 + 1 + 64 + 32 + 16;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum MobileVaultEnvelopeError {
    InvalidInput,
    Capacity,
    InvalidMagic,
    InvalidHeader,
    ScopeMismatch,
    AuthenticationFailed,
    Crypto,
}
impl fmt::Display for MobileVaultEnvelopeError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(match self {
            Self::InvalidInput => "invalid mobile vault input",
            Self::Capacity => "mobile vault capacity exceeded",
            Self::InvalidMagic => "invalid mobile vault magic",
            Self::InvalidHeader => "invalid mobile vault header",
            Self::ScopeMismatch => "mobile vault scope mismatch",
            Self::AuthenticationFailed => "mobile vault authentication failed",
            Self::Crypto => "mobile vault cryptographic failure",
        })
    }
}
impl std::error::Error for MobileVaultEnvelopeError {}
type Result<T> = std::result::Result<T, MobileVaultEnvelopeError>;

#[derive(Clone, PartialEq, Eq)]
pub struct MobileVaultEnvelopeScope {
    pub vault_id: String,
    pub account_id: String,
    pub org_id: String,
    pub membership_id: String,
    /// Canonical lower-case hexadecimal Ed25519 public key.
    pub device_key: String,
}
impl fmt::Debug for MobileVaultEnvelopeScope {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("MobileVaultEnvelopeScope([redacted])")
    }
}
impl MobileVaultEnvelopeScope {
    fn fields(&self) -> [&str; 5] {
        [
            &self.vault_id,
            &self.account_id,
            &self.org_id,
            &self.membership_id,
            &self.device_key,
        ]
    }
    pub fn validate(&self) -> Result<()> {
        for id in [&self.vault_id, &self.org_id, &self.membership_id] {
            crate::RelayId::parse(id).map_err(|_| MobileVaultEnvelopeError::InvalidInput)?;
        }
        if self.account_id.is_empty()
            || self.account_id.len() > 256
            || !self
                .account_id
                .bytes()
                .all(|b| (0x21..=0x7e).contains(&b) && b != b'"' && b != b'\\')
            || self.device_key.len() != 64
            || !self
                .device_key
                .bytes()
                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
        {
            return Err(MobileVaultEnvelopeError::InvalidInput);
        }
        Ok(())
    }
    fn tuple(&self) -> Result<Vec<u8>> {
        self.validate()?;
        let mut out = Vec::new();
        for field in self.fields() {
            let length =
                u32::try_from(field.len()).map_err(|_| MobileVaultEnvelopeError::Capacity)?;
            out.extend_from_slice(&length.to_be_bytes());
            out.extend_from_slice(field.as_bytes());
        }
        Ok(out)
    }
}

/// Canonical HKDF binding, exposed for cross-platform fixture qualification.
pub fn derive_mobile_vault_envelope_key(
    scope: &MobileVaultEnvelopeScope,
    key_version: u32,
    host_secret: &[u8; 32],
    vault_salt: &[u8; 32],
) -> Result<Zeroizing<[u8; 32]>> {
    if key_version == 0 {
        return Err(MobileVaultEnvelopeError::InvalidInput);
    }
    let mut info = KMVE1_KDF_DOMAIN.to_vec();
    info.extend_from_slice(&scope.tuple()?);
    info.extend_from_slice(&key_version.to_be_bytes());
    crate::hkdf_sha256::<32>(vault_salt, host_secret, &info)
        .map(Zeroizing::new)
        .map_err(|_| MobileVaultEnvelopeError::Crypto)
}

pub struct OpenedMobileVaultEnvelope {
    pub key_version: u32,
    pub seed32: Zeroizing<[u8; 32]>,
}
impl fmt::Debug for OpenedMobileVaultEnvelope {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("OpenedMobileVaultEnvelope([redacted])")
    }
}

pub fn seal_kmve1(
    scope: &MobileVaultEnvelopeScope,
    key_version: u32,
    host_secret: &[u8; 32],
    seed32: &[u8; 32],
) -> Result<Vec<u8>> {
    scope.validate()?;
    if key_version == 0 {
        return Err(MobileVaultEnvelopeError::InvalidInput);
    }
    let mut salt = [0; 32];
    let mut nonce = [0; 12];
    getrandom::fill(&mut salt).map_err(|_| MobileVaultEnvelopeError::Crypto)?;
    getrandom::fill(&mut nonce).map_err(|_| MobileVaultEnvelopeError::Crypto)?;
    seal_kmve1_with_entropy(scope, key_version, host_secret, seed32, salt, nonce)
}

/// Deterministic entropy seam for golden vectors; production uses `seal_kmve1`.
pub fn seal_kmve1_with_entropy(
    scope: &MobileVaultEnvelopeScope,
    key_version: u32,
    host_secret: &[u8; 32],
    seed32: &[u8; 32],
    vault_salt: [u8; 32],
    nonce: [u8; 12],
) -> Result<Vec<u8>> {
    let tuple = scope.tuple()?;
    let key = derive_mobile_vault_envelope_key(scope, key_version, host_secret, &vault_salt)?;
    let mut record = Vec::with_capacity(FIXED_HEADER + tuple.len() + 48);
    record.extend_from_slice(KMVE1_MAGIC);
    record.push(KMVE1_VERSION);
    record.extend_from_slice(&key_version.to_be_bytes());
    record.extend_from_slice(&vault_salt);
    record.extend_from_slice(&nonce);
    record.extend_from_slice(&tuple);
    if record.len() + 48 > MAX_KMVE1_BYTES {
        return Err(MobileVaultEnvelopeError::Capacity);
    }
    let mut body = Zeroizing::new(*seed32);
    let cipher =
        Aes256Gcm::new_from_slice(key.as_ref()).map_err(|_| MobileVaultEnvelopeError::Crypto)?;
    let tag = cipher
        .encrypt_inout_detached(&Nonce::from(nonce), &record, body.as_mut_slice().into())
        .map_err(|_| MobileVaultEnvelopeError::Crypto)?;
    record.extend_from_slice(body.as_ref());
    record.extend_from_slice(&tag);
    Ok(record)
}

pub fn open_kmve1(
    record: &[u8],
    expected_scope: &MobileVaultEnvelopeScope,
    host_secret: &[u8; 32],
) -> Result<OpenedMobileVaultEnvelope> {
    if record.len() > MAX_KMVE1_BYTES {
        return Err(MobileVaultEnvelopeError::Capacity);
    }
    if record.len() < MIN_RECORD {
        return Err(MobileVaultEnvelopeError::InvalidHeader);
    }
    if &record[..5] != KMVE1_MAGIC {
        return Err(MobileVaultEnvelopeError::InvalidMagic);
    }
    if record[5] != KMVE1_VERSION {
        return Err(MobileVaultEnvelopeError::InvalidHeader);
    }
    expected_scope.validate()?;
    let version = u32::from_be_bytes(
        record[6..10]
            .try_into()
            .map_err(|_| MobileVaultEnvelopeError::InvalidHeader)?,
    );
    if version == 0 {
        return Err(MobileVaultEnvelopeError::InvalidHeader);
    }
    let salt = record[10..42]
        .try_into()
        .map_err(|_| MobileVaultEnvelopeError::InvalidHeader)?;
    let nonce: [u8; 12] = record[42..54]
        .try_into()
        .map_err(|_| MobileVaultEnvelopeError::InvalidHeader)?;
    let header_end = record.len() - 48;
    let mut cursor = FIXED_HEADER;
    // Compare each bounded borrowed field without allocating from record-declared lengths.
    for expected in expected_scope.fields() {
        let length_end = cursor
            .checked_add(4)
            .ok_or(MobileVaultEnvelopeError::Capacity)?;
        let length: [u8; 4] = record
            .get(cursor..length_end)
            .ok_or(MobileVaultEnvelopeError::InvalidHeader)?
            .try_into()
            .map_err(|_| MobileVaultEnvelopeError::InvalidHeader)?;
        let length = u32::from_be_bytes(length) as usize;
        if length == 0 || length > 256 {
            return Err(MobileVaultEnvelopeError::InvalidHeader);
        }
        let end = length_end
            .checked_add(length)
            .filter(|end| *end <= header_end)
            .ok_or(MobileVaultEnvelopeError::InvalidHeader)?;
        if &record[length_end..end] != expected.as_bytes() {
            return Err(MobileVaultEnvelopeError::ScopeMismatch);
        }
        cursor = end;
    }
    if cursor != header_end {
        return Err(MobileVaultEnvelopeError::InvalidHeader);
    }
    let key = derive_mobile_vault_envelope_key(expected_scope, version, host_secret, salt)?;
    let mut seed32 = Zeroizing::new([0; 32]);
    seed32.copy_from_slice(&record[header_end..header_end + 32]);
    let tag: [u8; 16] = record[header_end + 32..]
        .try_into()
        .map_err(|_| MobileVaultEnvelopeError::InvalidHeader)?;
    let cipher =
        Aes256Gcm::new_from_slice(key.as_ref()).map_err(|_| MobileVaultEnvelopeError::Crypto)?;
    cipher
        .decrypt_inout_detached(
            &Nonce::from(nonce),
            &record[..header_end],
            seed32.as_mut_slice().into(),
            &Tag::from(tag),
        )
        .map_err(|_| MobileVaultEnvelopeError::AuthenticationFailed)?;
    Ok(OpenedMobileVaultEnvelope {
        key_version: version,
        seed32,
    })
}

pub fn rotate_kmve1(
    existing_record: &[u8],
    expected_scope: &MobileVaultEnvelopeScope,
    old_host_secret: &[u8; 32],
    new_host_secret: &[u8; 32],
) -> Result<(u32, Vec<u8>)> {
    let opened = open_kmve1(existing_record, expected_scope, old_host_secret)?;
    let version = opened
        .key_version
        .checked_add(1)
        .ok_or(MobileVaultEnvelopeError::Capacity)?;
    let record = seal_kmve1(expected_scope, version, new_host_secret, &opened.seed32)?;
    Ok((version, record))
}
