//! Dark storage seam: no caller exchanges or migrates an organisation credential here.
use super::{os_backend::LocalExchangeBackend, *};
use serde::{Deserialize, Serialize};
use zeroize::Zeroizing;

// Also serializes distinct store handles targeting the same local item in this process.
static EXCHANGE_IO: Mutex<()> = Mutex::new(());

#[derive(Serialize, Deserialize)]
struct ExchangeSecret(#[serde(with = "secret_wire")] RedactedSessionSecret);
mod secret_wire {
    use super::*;
    pub fn serialize<S: serde::Serializer>(
        v: &RedactedSessionSecret,
        s: S,
    ) -> Result<S::Ok, S::Error> {
        s.serialize_str(v.expose_for_keychain_write())
    }
    pub fn deserialize<'de, D: serde::Deserializer<'de>>(
        d: D,
    ) -> Result<RedactedSessionSecret, D::Error> {
        let raw = Zeroizing::new(String::deserialize(d)?);
        if raw.trim() != raw.as_str() {
            return Err(serde::de::Error::custom("invalid_secret"));
        }
        RedactedSessionSecret::new(&raw).map_err(|_| serde::de::Error::custom("invalid_secret"))
    }
}

/// Validated host-only credential, bound to one issuer installation and account.
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ExchangeMatrixSession {
    server_name: String,
    user_id: String,
    device_id: String,
    installation_id: ExchangeSecret,
    access_token: ExchangeSecret,
    refresh_token: ExchangeSecret,
}

/// One atomic local item; removing or rotating it retires every session with its installation.
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct IssuerExchangeEntry {
    version: u8,
    issuer: String,
    installation_id: ExchangeSecret,
    sessions: Vec<ExchangeMatrixSession>,
}
macro_rules! redacted {
    ($($t:ty),+) => {$(
        impl fmt::Debug for $t {
            fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result { f.write_str("[REDACTED]") }
        }
        impl fmt::Display for $t {
            fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result { f.write_str("[REDACTED]") }
        }
    )+};
}
redacted!(ExchangeSecret, ExchangeMatrixSession, IssuerExchangeEntry);

/// Accepts only a bare HTTPS origin; DNS case and an optional root slash are normalized.
pub fn canonical_exchange_issuer(raw: &str) -> Result<String, KeychainError> {
    let host = raw
        .strip_prefix("https://")
        .ok_or(KeychainError::InvalidIssuer)?;
    let host = host.strip_suffix('/').unwrap_or(host).to_ascii_lowercase();
    validate_docs_host(&host).map_err(|_| KeychainError::InvalidIssuer)?;
    Ok(format!("https://{host}"))
}
fn installation_valid(raw: &str) -> bool {
    raw.len() == 32
        && raw
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}
impl ExchangeMatrixSession {
    pub fn new(
        server: &str,
        user: &str,
        device: &str,
        installation: &str,
        access: &str,
        refresh: &str,
    ) -> Result<Self, KeychainError> {
        if [installation, access, refresh]
            .iter()
            .any(|raw| raw.trim() != *raw)
        {
            return Err(KeychainError::SecretInvalidCharacters);
        }
        let value = Self {
            server_name: server.into(),
            user_id: user.into(),
            device_id: device.into(),
            installation_id: ExchangeSecret(RedactedSessionSecret::new(installation)?),
            access_token: ExchangeSecret(RedactedSessionSecret::new(access)?),
            refresh_token: ExchangeSecret(RedactedSessionSecret::new(refresh)?),
        };
        value.validate(installation, "")?;
        Ok(value)
    }
    fn validate(&self, installation: &str, issuer: &str) -> Result<(), KeychainError> {
        validate_docs_host(&self.server_name)
            .map_err(|_| KeychainError::InvalidHomeserverDomain)?;
        if parse_canonical_matrix_user_id(&self.user_id)?.1 != self.server_name {
            return Err(KeychainError::InvalidMatrixUserId);
        }
        if !is_valid_device_id(&self.device_id) {
            return Err(KeychainError::InvalidDeviceId);
        }
        if !installation_valid(installation)
            || self.installation_id.0.expose_for_keychain_write() != installation
        {
            return Err(KeychainError::InvalidInstallation);
        }
        for secret in [
            &self.access_token,
            &self.refresh_token,
            &self.installation_id,
        ] {
            let needle = Zeroizing::new(secret.0.expose_for_keychain_write().to_ascii_lowercase());
            if [issuer, &self.server_name, &self.user_id, &self.device_id]
                .iter()
                .any(|v| Zeroizing::new(v.to_ascii_lowercase()).contains(needle.as_str()))
            {
                return Err(KeychainError::SecretLeakedInMetadata);
            }
        }
        Ok(())
    }
    pub fn device_id(&self) -> &str {
        &self.device_id
    }
    pub fn access_token(&self) -> &RedactedSessionSecret {
        &self.access_token.0
    }
    pub fn refresh_token(&self) -> &RedactedSessionSecret {
        &self.refresh_token.0
    }
}
impl IssuerExchangeEntry {
    fn new(issuer: &str) -> Result<Self, KeychainError> {
        let mut bytes = Zeroizing::new([0u8; 16]);
        getrandom::fill(bytes.as_mut()).map_err(|_| KeychainError::BackendUnavailable)?;
        let mut id = Zeroizing::new(String::with_capacity(32));
        use std::fmt::Write;
        for b in bytes.iter() {
            let _ = write!(id, "{b:02x}");
        }
        Ok(Self {
            version: 1,
            issuer: issuer.into(),
            installation_id: ExchangeSecret(RedactedSessionSecret::new(&id)?),
            sessions: Vec::new(),
        })
    }
    pub fn installation_id(&self) -> &str {
        self.installation_id.0.expose_for_keychain_write()
    }
    pub fn session(&self, server: &str, user: &str) -> Option<&ExchangeMatrixSession> {
        self.sessions
            .iter()
            .find(|s| s.server_name == server && s.user_id == user)
    }
    fn validate(&self, issuer: &str) -> Result<(), KeychainError> {
        if self.version != 1
            || self.issuer != issuer
            || !installation_valid(self.installation_id())
            || self.sessions.len() > MAX_KEYCHAIN_SLOTS_PER_ORG
        {
            return Err(KeychainError::InvalidInstallation);
        }
        let metadata =
            std::iter::once(self.issuer.as_str()).chain(self.sessions.iter().flat_map(|s| {
                [
                    s.server_name.as_str(),
                    s.user_id.as_str(),
                    s.device_id.as_str(),
                ]
            }));
        let secrets = std::iter::once(&self.installation_id).chain(
            self.sessions
                .iter()
                .flat_map(|s| [&s.access_token, &s.refresh_token]),
        );
        for secret in secrets {
            let needle = Zeroizing::new(secret.0.expose_for_keychain_write().to_ascii_lowercase());
            if metadata
                .clone()
                .any(|field| Zeroizing::new(field.to_ascii_lowercase()).contains(needle.as_str()))
            {
                return Err(KeychainError::SecretLeakedInMetadata);
            }
        }
        let mut keys = std::collections::BTreeSet::new();
        for session in &self.sessions {
            session.validate(self.installation_id(), issuer)?;
            if !keys.insert((&session.server_name, &session.user_id)) {
                return Err(KeychainError::BackendFailure);
            }
        }
        Ok(())
    }
}

/// No RAM cache: operation buffers and returned entries own zeroizing secrets. Callers must
/// drop any loaded entries before clearing their own session state. No ephemeral fallback.
pub struct IssuerExchangeStore {
    backend: LocalExchangeBackend,
}
impl IssuerExchangeStore {
    pub fn new() -> Self {
        Self {
            backend: LocalExchangeBackend::host(),
        }
    }
    pub fn with_backend(backend: LocalExchangeBackend) -> Self {
        Self { backend }
    }
    fn read(&self, issuer: &str) -> Result<Option<IssuerExchangeEntry>, KeychainError> {
        let Some(raw) = self.backend.read(issuer)? else {
            return Ok(None);
        };
        if raw.len() > MAX_KEYCHAIN_SECRET_BYTES {
            return Err(KeychainError::SecretTooLarge);
        }
        let entry: IssuerExchangeEntry =
            serde_json::from_slice(&raw).map_err(|_| KeychainError::BackendFailure)?;
        entry.validate(issuer)?;
        Ok(Some(entry))
    }
    fn write(&self, issuer: &str, entry: &IssuerExchangeEntry) -> Result<(), KeychainError> {
        entry.validate(issuer)?;
        // A fixed-size writer refuses overflow without reallocating and abandoning secret bytes.
        let mut raw = Zeroizing::new(vec![0u8; MAX_KEYCHAIN_SECRET_BYTES]);
        let length = {
            let mut writer = std::io::Cursor::new(raw.as_mut_slice());
            serde_json::to_writer(&mut writer, entry).map_err(|_| KeychainError::SecretTooLarge)?;
            writer.position() as usize
        };
        raw.truncate(length);
        self.backend.write(issuer, &raw)
    }
    pub fn load(&self, issuer: &str) -> Result<Option<IssuerExchangeEntry>, KeychainError> {
        let issuer = canonical_exchange_issuer(issuer)?;
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        self.read(&issuer)
    }
    pub fn ensure_issuer(&self, issuer: &str) -> Result<IssuerExchangeEntry, KeychainError> {
        let issuer = canonical_exchange_issuer(issuer)?;
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        if let Some(entry) = self.read(&issuer)? {
            return Ok(entry);
        }
        let entry = IssuerExchangeEntry::new(&issuer)?;
        self.write(&issuer, &entry)?;
        Ok(entry)
    }
    pub fn store_session(
        &self,
        issuer: &str,
        session: ExchangeMatrixSession,
    ) -> Result<(), KeychainError> {
        let issuer = canonical_exchange_issuer(issuer)?;
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let mut entry = self
            .read(&issuer)?
            .ok_or(KeychainError::InvalidInstallation)?;
        session.validate(entry.installation_id(), &issuer)?;
        entry
            .sessions
            .retain(|s| s.server_name != session.server_name || s.user_id != session.user_id);
        entry.sessions.push(session);
        self.write(&issuer, &entry)
    }
    pub fn delete_session(
        &self,
        issuer: &str,
        server: &str,
        user: &str,
    ) -> Result<(), KeychainError> {
        let issuer = canonical_exchange_issuer(issuer)?;
        if parse_canonical_matrix_user_id(user)?.1 != server {
            return Err(KeychainError::InvalidMatrixUserId);
        }
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        if let Some(mut entry) = self.read(&issuer)? {
            entry
                .sessions
                .retain(|s| s.server_name != server || s.user_id != user);
            self.write(&issuer, &entry)?;
        }
        Ok(())
    }
    pub fn delete_issuer(&self, issuer: &str) -> Result<(), KeychainError> {
        let issuer = canonical_exchange_issuer(issuer)?;
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        self.backend.delete(&issuer)
    }
    pub fn rotate_issuer(&self, issuer: &str) -> Result<IssuerExchangeEntry, KeychainError> {
        let issuer = canonical_exchange_issuer(issuer)?;
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let entry = IssuerExchangeEntry::new(&issuer)?;
        self.write(&issuer, &entry)?;
        Ok(entry)
    }
    pub fn clear_ram_cache(&self) { /* No credentials retained between operations. */
    }
}
impl Default for IssuerExchangeStore {
    fn default() -> Self {
        Self::new()
    }
}

impl Drop for ExchangeMatrixSession {
    fn drop(&mut self) {
        self.server_name.zeroize();
        self.user_id.zeroize();
        self.device_id.zeroize();
    }
}
impl Drop for IssuerExchangeEntry {
    fn drop(&mut self) {
        self.issuer.zeroize();
    }
}
