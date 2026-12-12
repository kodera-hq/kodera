//! Device-local messaging sessions and sealed sign-out state.
use super::{os_backend::LocalExchangeBackend, *};
use serde::{Deserialize, Serialize};
use zeroize::Zeroizing;

/// Worst-case quoting doubles this cap; with a 512-byte keychain path the CLI stays below 4000.
pub const MAX_EXCHANGE_ENTRY_BYTES: usize = 1600;

// Also serializes distinct store handles targeting the same local item in this process.
static EXCHANGE_IO: Mutex<()> = Mutex::new(());

#[derive(Clone, Serialize, Deserialize)]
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
        struct SecretVisitor;
        impl<'de> serde::de::Visitor<'de> for SecretVisitor {
            type Value = RedactedSessionSecret;
            fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                f.write_str("a session secret")
            }
            fn visit_str<E: serde::de::Error>(self, raw: &str) -> Result<Self::Value, E> {
                if raw.trim() != raw {
                    return Err(E::custom("invalid_secret"));
                }
                RedactedSessionSecret::new(raw).map_err(|_| E::custom("invalid_secret"))
            }
            fn visit_string<E: serde::de::Error>(self, raw: String) -> Result<Self::Value, E> {
                self.visit_str(&Zeroizing::new(raw))
            }
        }
        // Unescaped values borrow the zeroizing input; escaped JSON uses parser-owned scratch.
        d.deserialize_str(SecretVisitor)
    }
}

/// Validated host-only credential, bound to one issuer installation and account.
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ExchangeMatrixSession {
    server_name: String,
    // Older entries can be read but cannot renew until a new exchange binds the origin.
    #[serde(
        default,
        rename = "origin",
        deserialize_with = "deserialize_homeserver_origin",
        skip_serializing_if = "Option::is_none"
    )]
    homeserver_origin: Option<String>,
    user_id: String,
    device_id: String,
    installation_id: ExchangeSecret,
    access_token: ExchangeSecret,
    refresh_token: ExchangeSecret,
    #[serde(default, rename = "at", skip_serializing_if = "is_zero")]
    exchanged_at: u64,
    #[serde(default, rename = "tenant", skip_serializing_if = "Option::is_none")]
    tenant_id: Option<String>,
}

fn deserialize_homeserver_origin<'de, D: serde::Deserializer<'de>>(
    deserializer: D,
) -> Result<Option<String>, D::Error> {
    #[derive(Deserialize)]
    #[serde(untagged)]
    enum Origin {
        Name(String),
        Invalid(serde::de::IgnoredAny),
    }
    // Preserve the distinction between an older entry and a malformed origin for validation.
    Ok(Some(match Origin::deserialize(deserializer)? {
        Origin::Name(origin) => origin,
        Origin::Invalid(_) => String::new(),
    }))
}

/// One atomic local item; removing or rotating it retires every session with its installation.
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct IssuerExchangeEntry {
    version: u8,
    issuer: String,
    machine_fingerprint: String,
    installation_id: ExchangeSecret,
    sessions: Vec<ExchangeMatrixSession>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    admissions: Vec<MatrixSignOutIntent>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    retired_installations: Vec<RetiredInstallation>,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    retired: bool,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct RetiredInstallation {
    installation_id: ExchangeSecret,
    intents: Vec<MatrixSignOutIntent>,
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

/// Accepts the complete realm issuer; only host case and a trailing slash normalize.
pub fn canonical_exchange_issuer(raw: &str) -> Result<String, KeychainError> {
    let raw = raw.strip_suffix('/').unwrap_or(raw);
    let (host, realm) = raw
        .strip_prefix("https://")
        .and_then(|v| v.split_once("/realms/"))
        .ok_or(KeychainError::InvalidIssuer)?;
    let host = host.to_ascii_lowercase();
    validate_docs_host(&host).map_err(|_| KeychainError::InvalidIssuer)?;
    if !(1..=63).contains(&realm.len())
        || !realm
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')
        || !realm.as_bytes()[0].is_ascii_alphanumeric()
        || !realm.as_bytes()[realm.len() - 1].is_ascii_alphanumeric()
    {
        return Err(KeychainError::InvalidIssuer);
    }
    Ok(format!("https://{host}/realms/{realm}"))
}
const BASE64URL: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
fn installation_valid(raw: &str) -> bool {
    let bytes = raw.len() * 6 / 8;
    if !(16..=32).contains(&bytes) || raw.len() != (bytes * 8).div_ceil(6) {
        return false;
    }
    let mut last = 0;
    for b in raw.bytes() {
        let Some(index) = BASE64URL.iter().position(|v| *v == b) else {
            return false;
        };
        last = index;
    }
    last & ((1 << (raw.len() * 6 % 8)) - 1) == 0
}
fn base64url_encode(bytes: &[u8]) -> Zeroizing<String> {
    let mut output = Zeroizing::new(String::with_capacity((bytes.len() * 8).div_ceil(6)));
    let mut bits = 0u32;
    let mut count = 0;
    for b in bytes {
        bits = (bits << 8) | u32::from(*b);
        count += 8;
        while count >= 6 {
            count -= 6;
            output.push(BASE64URL[((bits >> count) & 63) as usize] as char);
        }
    }
    if count > 0 {
        output.push(BASE64URL[((bits << (6 - count)) & 63) as usize] as char);
    }
    output
}
pub(crate) fn valid_homeserver_origin(origin: &str, server: &str) -> bool {
    origin.strip_prefix("https://").is_some_and(|host| {
        validate_docs_host(host).is_ok()
            && (host == server
                || host
                    .strip_suffix(server)
                    .is_some_and(|prefix| prefix.ends_with('.')))
    })
}

impl ExchangeMatrixSession {
    pub fn new(
        server: &str,
        origin: &str,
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
            homeserver_origin: Some(origin.into()),
            user_id: user.into(),
            device_id: device.into(),
            installation_id: ExchangeSecret(RedactedSessionSecret::new(installation)?),
            access_token: ExchangeSecret(RedactedSessionSecret::new(access)?),
            refresh_token: ExchangeSecret(RedactedSessionSecret::new(refresh)?),
            exchanged_at: 0,
            tenant_id: None,
        };
        value.validate(installation, "")?;
        Ok(value)
    }
    fn validate(&self, installation: &str, issuer: &str) -> Result<(), KeychainError> {
        if self.tenant_id().is_some_and(|id| !valid_tenant_id(id)) {
            return Err(KeychainError::InvalidOrganisation);
        }
        validate_docs_host(&self.server_name)
            .map_err(|_| KeychainError::InvalidHomeserverDomain)?;
        if self
            .homeserver_origin()
            .is_some_and(|origin| !valid_homeserver_origin(origin, &self.server_name))
        {
            return Err(KeychainError::InvalidHomeserverDomain);
        }
        if parse_canonical_matrix_user_id(&self.user_id)?.1 != self.server_name {
            return Err(KeychainError::InvalidMatrixUserId);
        }
        if self.device_id.len() != 29
            || !self.device_id.starts_with("KDR")
            || !self.device_id.as_bytes()[3..]
                .iter()
                .all(|b| b.is_ascii_uppercase() || (b'2'..=b'7').contains(b))
        {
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
            if [
                issuer,
                &self.server_name,
                self.homeserver_origin().unwrap_or_default(),
                &self.user_id,
                &self.device_id,
            ]
            .iter()
            .any(|v| Zeroizing::new(v.to_ascii_lowercase()).contains(needle.as_str()))
            {
                return Err(KeychainError::SecretLeakedInMetadata);
            }
        }
        Ok(())
    }
    pub(crate) fn bind_exchange(&mut self, tenant: Option<&str>, exchanged_at: u64) {
        self.tenant_id = tenant.map(str::to_owned);
        self.exchanged_at = exchanged_at;
    }
    pub(crate) fn tenant_id(&self) -> Option<&str> {
        self.tenant_id.as_deref()
    }
    pub(crate) fn exchanged_at(&self) -> u64 {
        self.exchanged_at
    }
    pub(crate) fn subject(&self) -> &str {
        self.user_id[1..]
            .split_once(':')
            .expect("validated user ID")
            .0
    }
    pub fn server_name(&self) -> &str {
        &self.server_name
    }
    pub(crate) fn homeserver_origin(&self) -> Option<&str> {
        self.homeserver_origin.as_deref()
    }
    pub fn user_id(&self) -> &str {
        &self.user_id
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
    fn new(issuer: &str, machine_fingerprint: String) -> Result<Self, KeychainError> {
        let mut bytes = Zeroizing::new([0u8; 16]);
        getrandom::fill(bytes.as_mut()).map_err(|_| KeychainError::BackendUnavailable)?;
        let id = base64url_encode(bytes.as_ref());
        Ok(Self {
            version: 1,
            machine_fingerprint,
            issuer: issuer.into(),
            installation_id: ExchangeSecret(RedactedSessionSecret::new(&id)?),
            sessions: Vec::new(),
            admissions: Vec::new(),
            retired_installations: Vec::new(),
            retired: false,
        })
    }
    pub(crate) fn sessions(&self) -> &[ExchangeMatrixSession] {
        &self.sessions
    }
    pub(crate) fn intents(&self) -> &[MatrixSignOutIntent] {
        if self.retired {
            &self.admissions
        } else {
            &[]
        }
    }
    pub(crate) fn sign_out_intents(&self) -> impl Iterator<Item = (&str, &MatrixSignOutIntent)> {
        self.intents()
            .iter()
            .map(|intent| (self.installation_id(), intent))
            .chain(self.retired_installations.iter().flat_map(|installation| {
                installation.intents.iter().map(|intent| {
                    (
                        installation.installation_id.0.expose_for_keychain_write(),
                        intent,
                    )
                })
            }))
    }

    fn sign_out_pending(&self) -> bool {
        self.retired || !self.retired_installations.is_empty()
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
            || self.admissions.len() > MAX_KEYCHAIN_SLOTS_PER_ORG
            || (self.retired && !self.sessions.is_empty())
        {
            return Err(KeychainError::InvalidInstallation);
        }
        let metadata = [self.issuer.as_str(), self.machine_fingerprint.as_str()]
            .into_iter()
            .chain(self.sessions.iter().flat_map(|s| {
                [
                    s.server_name.as_str(),
                    s.homeserver_origin().unwrap_or_default(),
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
        for intent in &self.admissions {
            intent.validate()?;
        }
        let mut installations = std::collections::BTreeSet::from([self.installation_id()]);
        for retired in &self.retired_installations {
            let id = retired.installation_id.0.expose_for_keychain_write();
            if !installation_valid(id)
                || !installations.insert(id)
                || retired.intents.is_empty()
                || retired.intents.len() > MAX_KEYCHAIN_SLOTS_PER_ORG
            {
                return Err(KeychainError::InvalidInstallation);
            }
            for intent in &retired.intents {
                intent.validate()?;
            }
        }
        let mut keys = std::collections::BTreeSet::new();
        for session in &self.sessions {
            session.validate(self.installation_id(), issuer)?;
            if !keys.insert((&session.server_name, &session.user_id)) {
                return Err(KeychainError::InvalidMatrixUserId);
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
    pub(crate) fn is_missing_linux_secret_tool(&self) -> bool {
        self.backend.is_missing_linux_secret_tool()
    }

    fn read(
        &self,
        issuer: &str,
        fingerprint: &str,
    ) -> Result<Option<IssuerExchangeEntry>, KeychainError> {
        let Some(raw) = self.backend.read(issuer, fingerprint)? else {
            return Ok(None);
        };
        if raw.len() > MAX_EXCHANGE_ENTRY_BYTES {
            return Err(KeychainError::SecretTooLarge);
        }
        let entry: IssuerExchangeEntry =
            serde_json::from_slice(&raw).map_err(|_| KeychainError::BackendFailure)?;
        if entry.machine_fingerprint != fingerprint {
            return Ok(None);
        }
        entry.validate(issuer)?;
        Ok(Some(entry))
    }
    fn write(
        &self,
        issuer: &str,
        fingerprint: &str,
        entry: &IssuerExchangeEntry,
    ) -> Result<(), KeychainError> {
        entry.validate(issuer)?;
        if entry.machine_fingerprint != fingerprint {
            return Err(KeychainError::InvalidInstallation);
        }
        // A fixed-size writer refuses overflow without reallocating and abandoning secret bytes.
        let mut raw = Zeroizing::new(vec![0u8; MAX_EXCHANGE_ENTRY_BYTES]);
        let length = {
            let mut writer = std::io::Cursor::new(raw.as_mut_slice());
            serde_json::to_writer(&mut writer, entry).map_err(serialization_error)?;
            writer.position() as usize
        };
        raw.truncate(length);
        self.backend.write(issuer, fingerprint, &raw)
    }
    pub fn load(&self, issuer: &str) -> Result<Option<IssuerExchangeEntry>, KeychainError> {
        let issuer = canonical_exchange_issuer(issuer)?;
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let fingerprint = self.backend.machine_fingerprint()?;
        let mut entry = self.read(&issuer, &fingerprint)?;
        if let Some(entry) = &mut entry {
            self.apply_sign_out_progress(&issuer, &fingerprint, entry)?;
        }
        Ok(entry)
    }
    pub fn ensure_issuer(&self, issuer: &str) -> Result<IssuerExchangeEntry, KeychainError> {
        let issuer = canonical_exchange_issuer(issuer)?;
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let fingerprint = self.backend.machine_fingerprint()?;
        if let Some(entry) = self.read(&issuer, &fingerprint)? {
            return Ok(entry);
        }
        let entry = IssuerExchangeEntry::new(&issuer, fingerprint.clone())?;
        self.write(&issuer, &fingerprint, &entry)?;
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
        let fingerprint = self.backend.machine_fingerprint()?;
        let mut entry = self
            .read(&issuer, &fingerprint)?
            .ok_or(KeychainError::InvalidInstallation)?;
        if entry.retired {
            return Err(KeychainError::InvalidInstallation);
        }
        session.validate(entry.installation_id(), &issuer)?;
        entry
            .sessions
            .retain(|s| s.server_name != session.server_name || s.user_id != session.user_id);
        entry.sessions.push(session);
        self.write(&issuer, &fingerprint, &entry)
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
        let fingerprint = self.backend.machine_fingerprint()?;
        if let Some(mut entry) = self.read(&issuer, &fingerprint)? {
            entry
                .sessions
                .retain(|s| s.server_name != server || s.user_id != user);
            self.write(&issuer, &fingerprint, &entry)?;
        }
        Ok(())
    }
    pub fn delete_issuer(&self, issuer: &str) -> Result<(), KeychainError> {
        let issuer = canonical_exchange_issuer(issuer)?;
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let fingerprint = self.backend.machine_fingerprint()?;
        self.backend.delete(&issuer, &fingerprint)?;
        self.delete_progress(&issuer, &fingerprint)
    }
    pub fn rotate_issuer(&self, issuer: &str) -> Result<IssuerExchangeEntry, KeychainError> {
        let issuer = canonical_exchange_issuer(issuer)?;
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let fingerprint = self.backend.machine_fingerprint()?;
        let mut entry = IssuerExchangeEntry::new(&issuer, fingerprint.clone())?;
        self.preserve_retired_installations(&issuer, &fingerprint, &mut entry)?;
        self.write(&issuer, &fingerprint, &entry)?;
        self.apply_sign_out_progress(&issuer, &fingerprint, &mut entry)?;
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
        self.homeserver_origin.zeroize();
        self.user_id.zeroize();
        self.device_id.zeroize();
    }
}
impl Drop for IssuerExchangeEntry {
    fn drop(&mut self) {
        self.issuer.zeroize();
        self.machine_fingerprint.zeroize();
    }
}

mod sign_out;
use sign_out::is_zero;
pub(crate) use sign_out::{valid_tenant_id, IntentBinding, MatrixSignOutIntent, ReplayState};

fn serialization_error(error: serde_json::Error) -> KeychainError {
    if error.io_error_kind() == Some(std::io::ErrorKind::WriteZero) {
        KeychainError::SecretTooLarge
    } else {
        KeychainError::BackendFailure
    }
}
#[cfg(test)]
mod validation_tests {
    use super::*;
    #[test]
    fn installation_encoding_is_canonical_for_the_entire_contract_range() {
        for size in 16..=32 {
            let raw = base64url_encode(&vec![255; size]);
            assert!(installation_valid(&raw));
            assert!(!installation_valid(&format!("{}=", raw.as_str())));
        }
        assert_eq!(
            base64url_encode(&[0; 16]).as_str(),
            "AAAAAAAAAAAAAAAAAAAAAA"
        );
        for raw in [
            "AAAAAAAAAAAAAAAAAAAAAB",
            "AAAAAAAAAAAAAAAAAAAAA",
            "AAAAAAAAAAAAAAAAAAAAAA=",
            "0123456789abcdef",
            "!!!!!!!!!!!!!!!!!!!!!!",
        ] {
            assert!(!installation_valid(raw));
        }
    }
    #[test]
    fn installation_encoding_matches_base64url_known_answer() {
        let encoded = base64url_encode(&[0xff; 16]);
        assert_eq!(encoded.as_str(), "_____________________w");
        assert!(installation_valid(&encoded));
        let mut decoded = Vec::new();
        let mut bits = 0u32;
        let mut count = 0;
        for b in encoded.bytes() {
            let value = BASE64URL.iter().position(|v| *v == b).unwrap() as u32;
            bits = (bits << 6) | value;
            count += 6;
            if count >= 8 {
                count -= 8;
                decoded.push((bits >> count) as u8);
            }
        }
        assert_eq!(decoded, [0xff; 16]);
    }
    #[test]
    fn serialization_errors_distinguish_capacity_from_other_failures() {
        let error =
            serde_json::to_writer(std::io::Cursor::new(&mut [0u8; 1][..]), "long").unwrap_err();
        assert_eq!(serialization_error(error), KeychainError::SecretTooLarge);
        struct Broken;
        impl std::io::Write for Broken {
            fn write(&mut self, _: &[u8]) -> std::io::Result<usize> {
                Err(std::io::Error::other("unavailable"))
            }
            fn flush(&mut self) -> std::io::Result<()> {
                Ok(())
            }
        }
        assert_eq!(
            serialization_error(serde_json::to_writer(Broken, "value").unwrap_err()),
            KeychainError::BackendFailure
        );
    }
}
