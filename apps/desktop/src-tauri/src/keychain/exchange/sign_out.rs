use super::*;

const ISSUER_INDEX: &str = "kodera:desktop:exchange-issuer-index:v1";
type IssuerIndex = BTreeMap<String, IssuerStatus>;

#[derive(Clone, Copy, Default, Serialize)]
#[serde(transparent)]
struct IssuerStatus(u8);

impl IssuerStatus {
    const BLOCKED: u8 = 0x01;
    const SEAL_REQUIRED: u8 = 0x02;
    const OIDC_RETIRE_PENDING: u8 = 0x04;

    fn refusal(seal_required: bool, oidc_retire_pending: bool) -> Self {
        Self(
            Self::BLOCKED
                | (u8::from(seal_required) * Self::SEAL_REQUIRED)
                | (u8::from(oidc_retire_pending) * Self::OIDC_RETIRE_PENDING),
        )
    }

    fn blocked(self) -> bool {
        self.0 & Self::BLOCKED != 0
    }

    fn seal_required(self) -> bool {
        self.0 & Self::SEAL_REQUIRED != 0
    }

    fn oidc_retire_pending(self) -> bool {
        self.0 & Self::OIDC_RETIRE_PENDING != 0
    }
}

impl<'de> Deserialize<'de> for IssuerStatus {
    fn deserialize<D: serde::Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        #[derive(Deserialize)]
        #[serde(untagged, deny_unknown_fields)]
        enum Wire {
            Bits(u8),
            Tracked(bool),
            Refusal {
                seal_required: bool,
                oidc_retire_pending: bool,
            },
        }

        match Wire::deserialize(deserializer)? {
            Wire::Bits(bits @ (0 | 1 | 3 | 5 | 7)) => Ok(Self(bits)),
            Wire::Bits(_) => Err(serde::de::Error::custom("invalid issuer status")),
            Wire::Tracked(false) => Ok(Self::default()),
            Wire::Tracked(true) => Ok(Self::refusal(true, true)),
            Wire::Refusal {
                seal_required,
                oidc_retire_pending,
            } => Ok(Self::refusal(seal_required, oidc_retire_pending)),
        }
    }
}

#[derive(Serialize, Deserialize)]
struct LocalIssuerIndex {
    owner: String,
    issuers: IssuerIndex,
}

type ProgressKey = [u8; 16];
type SignOutProgress = BTreeMap<ProgressKey, (ReplayState, u64)>;

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct LocalSignOutProgress<'a> {
    owner: &'a str,
    progress: &'a str,
}

fn cooldown_item(issuer: &str) -> String {
    format!("kodera:desktop:exchange-signout-cooldown:v1:{issuer}")
}

fn progress_key(installation: &str, binding: &IntentBinding) -> Result<ProgressKey, KeychainError> {
    let raw =
        Zeroizing::new(serde_json::to_vec(&(installation, binding)).map_err(serialization_error)?);
    let digest = kodera_rs::sha256(&raw);
    Ok(digest[..16].try_into().expect("128-bit binding key"))
}

// Each 33-byte row encodes to 44 characters: a binding key, a step, and two u64
// deadlines. This is smaller than the shortest replayable intent in the sealed journal.
const PROGRESS_ROW_BYTES: usize = 33;
const PROGRESS_ROW_CHARS: usize = 44;

fn decode_progress(encoded: &str) -> Result<SignOutProgress, KeychainError> {
    if encoded.len() % PROGRESS_ROW_CHARS != 0 {
        return Err(KeychainError::BackendFailure);
    }
    let mut progress = SignOutProgress::new();
    for row in encoded.as_bytes().chunks_exact(PROGRESS_ROW_CHARS) {
        let mut raw = [0; PROGRESS_ROW_BYTES];
        for (encoded, decoded) in row.chunks_exact(4).zip(raw.chunks_exact_mut(3)) {
            let mut bits = 0u32;
            for byte in encoded {
                let digit = BASE64URL
                    .iter()
                    .position(|value| value == byte)
                    .ok_or(KeychainError::BackendFailure)?;
                bits = (bits << 6) | digit as u32;
            }
            decoded.copy_from_slice(&bits.to_be_bytes()[1..]);
        }
        let key = raw[..16].try_into().expect("128-bit binding key");
        let step_until = u64::from_be_bytes(raw[17..25].try_into().expect("step deadline"));
        let cooldown = u64::from_be_bytes(raw[25..].try_into().expect("cooldown deadline"));
        let state = match (raw[16], step_until) {
            (0, 0) => ReplayState::SignOut,
            (1, until) => ReplayState::RetryAfter(until),
            (2, 0) => ReplayState::Logout,
            _ => return Err(KeychainError::BackendFailure),
        };
        if progress.insert(key, (state, cooldown)).is_some() {
            return Err(KeychainError::BackendFailure);
        }
    }
    Ok(progress)
}

fn encode_progress(progress: &SignOutProgress) -> Result<Zeroizing<String>, KeychainError> {
    let mut raw = Vec::with_capacity(progress.len() * PROGRESS_ROW_BYTES);
    for (key, &(state, cooldown)) in progress {
        let (step, step_until) = match state {
            ReplayState::SignOut => (0, 0),
            ReplayState::RetryAfter(until) => (1, until),
            ReplayState::Logout => (2, 0),
            ReplayState::Unbound => return Err(KeychainError::InvalidInstallation),
        };
        raw.extend_from_slice(key);
        raw.push(step);
        raw.extend_from_slice(&step_until.to_be_bytes());
        raw.extend_from_slice(&cooldown.to_be_bytes());
    }
    Ok(base64url_encode(&raw))
}

pub(super) fn is_zero(value: &u64) -> bool {
    *value == 0
}

pub(crate) fn valid_tenant_id(id: &str) -> bool {
    id.len() == 36
        && id.bytes().enumerate().all(|(index, byte)| {
            if matches!(index, 8 | 13 | 18 | 23) {
                byte == b'-'
            } else {
                byte.is_ascii_digit() || (b'a'..=b'f').contains(&byte)
            }
        })
}

/// The enclosing issuer entry supplies the issuer and installation ID. Keeping them in the
/// same local item makes admission, session replacement and retirement atomic.
#[derive(Clone, Eq, PartialEq, Serialize, Deserialize)]
pub(crate) struct IntentBinding {
    #[serde(rename = "s")]
    pub subject: String,
    #[serde(rename = "h")]
    pub server: String,
    #[serde(rename = "o")]
    pub origin: String,
    #[serde(rename = "t", default, skip_serializing_if = "Option::is_none")]
    pub tenant_id: Option<String>,
    #[serde(rename = "d", default, skip_serializing_if = "Option::is_none")]
    pub fallback_device: Option<String>,
}

#[derive(Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum ReplayState {
    #[default]
    SignOut,
    RetryAfter(u64),
    Logout,
    Unbound,
}
impl ReplayState {
    fn is_initial(&self) -> bool {
        *self == Self::SignOut
    }
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct MatrixSignOutIntent {
    #[serde(rename = "b")]
    pub binding: IntentBinding,
    #[serde(rename = "a", default, skip_serializing_if = "Option::is_none")]
    access: Option<ExchangeSecret>,
    #[serde(rename = "f", default, skip_serializing_if = "Option::is_none")]
    refresh: Option<ExchangeSecret>,
    #[serde(rename = "r", default, skip_serializing_if = "ReplayState::is_initial")]
    pub state: ReplayState,
    #[serde(default, skip_serializing_if = "is_zero")]
    pub retry_not_before: u64,
}
redacted!(MatrixSignOutIntent);

impl MatrixSignOutIntent {
    pub fn new(binding: IntentBinding, state: ReplayState) -> Self {
        Self {
            binding,
            access: None,
            refresh: None,
            state,
            retry_not_before: 0,
        }
    }
    pub fn access(&self) -> Option<&str> {
        self.access
            .as_ref()
            .map(|secret| secret.0.expose_for_keychain_write())
    }
    pub fn set_access(&mut self, raw: &str) -> Result<(), KeychainError> {
        self.access = Some(ExchangeSecret(RedactedSessionSecret::new(raw)?));
        Ok(())
    }
    pub fn refresh(&self) -> Option<&str> {
        self.refresh
            .as_ref()
            .map(|secret| secret.0.expose_for_keychain_write())
    }
    pub fn set_refresh(&mut self, raw: &str) -> Result<(), KeychainError> {
        self.refresh = Some(ExchangeSecret(RedactedSessionSecret::new(raw)?));
        Ok(())
    }
    pub(super) fn validate(&self) -> Result<(), KeychainError> {
        let binding = &self.binding;
        parse_canonical_matrix_user_id(&format!("@{}:{}", binding.subject, binding.server))?;
        if self.state != ReplayState::Unbound
            && !valid_homeserver_origin(&binding.origin, &binding.server)
        {
            return Err(KeychainError::InvalidHomeserverDomain);
        }
        if binding
            .fallback_device
            .as_deref()
            .is_some_and(|device| !is_valid_device_id(device))
        {
            return Err(KeychainError::InvalidDeviceId);
        }
        if binding
            .tenant_id
            .as_deref()
            .is_some_and(|id| !valid_tenant_id(id))
        {
            return Err(KeychainError::InvalidOrganisation);
        }
        Ok(())
    }

    fn apply_progress(
        &mut self,
        installation: &str,
        progress: &SignOutProgress,
    ) -> Result<(), KeychainError> {
        if let Some(&(state, cooldown)) = progress.get(&progress_key(installation, &self.binding)?)
        {
            self.retry_not_before = self.retry_not_before.max(cooldown);
            self.state = match (self.state, state) {
                (ReplayState::Unbound, _) => ReplayState::Unbound,
                (ReplayState::Logout, _) | (_, ReplayState::Logout) => ReplayState::Logout,
                (ReplayState::RetryAfter(legacy), ReplayState::RetryAfter(until)) => {
                    ReplayState::RetryAfter(legacy.max(until))
                }
                (ReplayState::RetryAfter(legacy), ReplayState::SignOut) => {
                    ReplayState::RetryAfter(legacy)
                }
                (_, state) => state,
            };
        }
        Ok(())
    }
}

fn archive_session(admissions: &mut Vec<MatrixSignOutIntent>, session: &ExchangeMatrixSession) {
    let binding = IntentBinding {
        subject: session.subject().into(),
        server: session.server_name().into(),
        origin: session.homeserver_origin().unwrap_or_default().into(),
        tenant_id: session.tenant_id().map(str::to_owned),
        fallback_device: None,
    };
    if let Some(intent) = admissions.iter_mut().find(|v| v.binding == binding) {
        if intent.access().is_none() {
            intent.access = Some(session.access_token.clone());
        }
    } else {
        let state = if session.homeserver_origin().is_some() {
            ReplayState::SignOut
        } else {
            ReplayState::Unbound
        };
        let mut intent = MatrixSignOutIntent::new(binding, state);
        if state != ReplayState::Unbound {
            intent.access = Some(session.access_token.clone());
        }
        admissions.push(intent);
    }
}

impl IssuerExchangeStore {
    fn read_progress(
        &self,
        issuer: &str,
        fingerprint: &str,
    ) -> Result<SignOutProgress, KeychainError> {
        let Some(raw) = self.backend.read(&cooldown_item(issuer), fingerprint)? else {
            return Ok(SignOutProgress::new());
        };
        if raw.len() > MAX_EXCHANGE_ENTRY_BYTES {
            return Err(KeychainError::SecretTooLarge);
        }
        let sidecar: LocalSignOutProgress<'_> =
            serde_json::from_slice(&raw).map_err(|_| KeychainError::BackendFailure)?;
        if sidecar.owner != fingerprint {
            return Ok(SignOutProgress::new());
        }
        decode_progress(sidecar.progress)
    }

    fn write_progress(
        &self,
        issuer: &str,
        fingerprint: &str,
        progress: &SignOutProgress,
    ) -> Result<(), KeychainError> {
        if progress.is_empty() {
            return self.delete_progress(issuer, fingerprint);
        }
        let encoded = encode_progress(progress)?;
        let raw = serde_json::to_vec(&LocalSignOutProgress {
            owner: fingerprint,
            progress: &encoded,
        })
        .map_err(serialization_error)?;
        self.backend
            .write(&cooldown_item(issuer), fingerprint, &raw)
    }

    pub(super) fn delete_progress(
        &self,
        issuer: &str,
        fingerprint: &str,
    ) -> Result<(), KeychainError> {
        self.backend.delete(&cooldown_item(issuer), fingerprint)
    }

    pub(super) fn apply_sign_out_progress(
        &self,
        issuer: &str,
        fingerprint: &str,
        entry: &mut IssuerExchangeEntry,
    ) -> Result<(), KeychainError> {
        if entry.sign_out_intents().next().is_none() {
            return Ok(());
        }
        let progress = self.read_progress(issuer, fingerprint)?;
        if progress.is_empty() {
            return Ok(());
        }
        if entry.retired {
            let installation = entry.installation_id.0.expose_for_keychain_write();
            for intent in &mut entry.admissions {
                intent.apply_progress(installation, &progress)?;
            }
        }
        for row in &mut entry.retired_installations {
            let installation = row.installation_id.0.expose_for_keychain_write();
            for intent in &mut row.intents {
                intent.apply_progress(installation, &progress)?;
            }
        }
        Ok(())
    }

    fn index(&self, fingerprint: &str) -> Result<IssuerIndex, KeychainError> {
        match self.backend.read(ISSUER_INDEX, fingerprint)? {
            Some(data) => {
                let index: LocalIssuerIndex =
                    serde_json::from_slice(&data).map_err(|_| KeychainError::BackendFailure)?;
                Ok(if index.owner == fingerprint {
                    index.issuers
                } else {
                    IssuerIndex::new()
                })
            }
            None => Ok(IssuerIndex::new()),
        }
    }

    fn write_index(&self, fingerprint: &str, index: &IssuerIndex) -> Result<(), KeychainError> {
        let data = serde_json::to_vec(&LocalIssuerIndex {
            owner: fingerprint.into(),
            issuers: index.clone(),
        })
        .map_err(serialization_error)?;
        self.backend.write(ISSUER_INDEX, fingerprint, &data)
    }

    pub(crate) fn issuers(&self) -> Result<BTreeMap<String, bool>, KeychainError> {
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        Ok(self
            .index(&self.backend.machine_fingerprint()?)?
            .into_iter()
            .map(|(issuer, status)| (issuer, status.blocked()))
            .collect())
    }

    pub(crate) fn blocked(&self, issuer: &str) -> Result<bool, KeychainError> {
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let fingerprint = self.backend.machine_fingerprint()?;
        Ok(self
            .index(&fingerprint)?
            .get(issuer)
            .is_some_and(|status| status.blocked())
            || self
                .read(issuer, &fingerprint)?
                .is_some_and(|entry| entry.sign_out_pending()))
    }

    /// The caller serializes the whole send and response classification against issuer retirement.
    /// A crash between admission and response leaves the journal entry for recovery.
    pub(crate) fn admit(
        &self,
        issuer: &str,
        installation: &str,
        binding: &IntentBinding,
    ) -> Result<bool, KeychainError> {
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let fingerprint = self.backend.machine_fingerprint()?;
        let mut index = self.index(&fingerprint)?;
        if index.get(issuer).is_some_and(|status| status.blocked()) {
            return Err(KeychainError::InvalidInstallation);
        }
        let mut entry = self
            .read(issuer, &fingerprint)?
            .ok_or(KeychainError::InvalidInstallation)?;
        if entry.sign_out_pending() || installation != entry.installation_id() {
            return Err(KeychainError::InvalidInstallation);
        }
        if !index.contains_key(issuer) {
            index.insert(issuer.to_owned(), IssuerStatus::default());
            self.write_index(&fingerprint, &index)?;
        }
        if entry
            .admissions
            .iter()
            .any(|intent| intent.binding == *binding)
        {
            return Ok(false);
        }
        entry.admissions.push(MatrixSignOutIntent::new(
            binding.clone(),
            ReplayState::SignOut,
        ));
        self.write(issuer, &fingerprint, &entry)?;
        Ok(true)
    }

    pub(crate) fn finish_attempt(
        &self,
        issuer: &str,
        binding: &IntentBinding,
        remove: bool,
        access: Option<&str>,
    ) -> Result<(), KeychainError> {
        if access.is_none() && !remove {
            return Ok(());
        }
        self.update(issuer, |entry| {
            let at = entry
                .admissions
                .iter()
                .position(|v| v.binding == *binding)
                .ok_or(KeychainError::InvalidInstallation)?;
            if remove {
                entry.admissions.remove(at);
            } else {
                let intent = &mut entry.admissions[at];
                if let Some(raw) = access {
                    intent.set_access(raw)?;
                }
            }
            Ok(())
        })
    }

    pub(crate) fn complete_exchange(
        &self,
        issuer: &str,
        binding: &IntentBinding,
        session: ExchangeMatrixSession,
    ) -> Result<(), KeychainError> {
        self.update(issuer, |entry| {
            if entry.retired {
                return Err(KeychainError::InvalidInstallation);
            }
            session.validate(entry.installation_id(), issuer)?;
            entry.sessions.retain(|v| {
                v.server_name() != session.server_name() || v.user_id() != session.user_id()
            });
            entry.admissions.retain(|v| v.binding != *binding);
            entry.sessions.push(session);
            Ok(())
        })
    }

    fn update(
        &self,
        issuer: &str,
        change: impl FnOnce(&mut IssuerExchangeEntry) -> Result<(), KeychainError>,
    ) -> Result<(), KeychainError> {
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let fingerprint = self.backend.machine_fingerprint()?;
        let mut entry = self
            .read(issuer, &fingerprint)?
            .ok_or(KeychainError::InvalidInstallation)?;
        change(&mut entry)?;
        self.write(issuer, &fingerprint, &entry)
    }

    pub(crate) fn seal_sign_out(&self, issuer: &str) -> Result<bool, KeychainError> {
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let fingerprint = self.backend.machine_fingerprint()?;
        let Some(mut entry) = self.read(issuer, &fingerprint)? else {
            return Ok(false);
        };
        let mut index = self.index(&fingerprint)?;
        // Record both obligations before rewriting the entry or touching the active grant.
        index.insert(issuer.into(), IssuerStatus::refusal(!entry.retired, true));
        self.write_index(&fingerprint, &index)?;
        self.seal_entry(issuer, &fingerprint, &mut entry)?;
        Ok(true)
    }

    fn seal_entry(
        &self,
        issuer: &str,
        fingerprint: &str,
        entry: &mut IssuerExchangeEntry,
    ) -> Result<(), KeychainError> {
        if !entry.retired {
            for session in entry.sessions.drain(..) {
                archive_session(&mut entry.admissions, &session);
            }
            for intent in &mut entry.admissions {
                intent.refresh = None;
            }
            entry.retired = true;
            self.write(issuer, fingerprint, entry)?;
        }
        Ok(())
    }

    pub(crate) fn resume_sign_out(&self, issuer: &str) -> Result<(), KeychainError> {
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let fingerprint = self.backend.machine_fingerprint()?;
        if self
            .index(&fingerprint)?
            .get(issuer)
            .is_some_and(|status| status.seal_required())
        {
            if let Some(mut entry) = self.read(issuer, &fingerprint)? {
                self.seal_entry(issuer, &fingerprint, &mut entry)?;
            }
        }
        Ok(())
    }

    pub(crate) fn oidc_retire_pending(&self, issuer: &str) -> Result<bool, KeychainError> {
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let fingerprint = self.backend.machine_fingerprint()?;
        Ok(self
            .index(&fingerprint)?
            .get(issuer)
            .is_some_and(|status| status.oidc_retire_pending()))
    }

    pub(crate) fn finish_oidc_retirement(&self, issuer: &str) -> Result<(), KeychainError> {
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let fingerprint = self.backend.machine_fingerprint()?;
        let mut index = self.index(&fingerprint)?;
        if let Some(status) = index
            .get_mut(issuer)
            .filter(|status| status.oidc_retire_pending())
        {
            status.0 &= !IssuerStatus::OIDC_RETIRE_PENDING;
            self.write_index(&fingerprint, &index)?;
        }
        Ok(())
    }

    pub(super) fn preserve_retired_installations(
        &self,
        issuer: &str,
        fingerprint: &str,
        replacement: &mut IssuerExchangeEntry,
    ) -> Result<(), KeychainError> {
        let mut index = self.index(fingerprint)?;
        let status = index.get(issuer).copied().unwrap_or_default();
        if let Some(mut previous) = self.read(issuer, fingerprint)? {
            if status.seal_required() {
                self.seal_entry(issuer, fingerprint, &mut previous)?;
            }
            replacement.retired_installations = std::mem::take(&mut previous.retired_installations);
            if !previous.admissions.is_empty() {
                for intent in &mut previous.admissions {
                    intent.refresh = None;
                }
                replacement.retired_installations.push(RetiredInstallation {
                    installation_id: previous.installation_id.clone(),
                    intents: std::mem::take(&mut previous.admissions),
                });
            }
        }
        if status.seal_required() || (!status.blocked() && replacement.sign_out_pending()) {
            // The old entry already holds any interrupted seal. Replay must leave the new
            // installation active even if the old entry had no remaining intents.
            index.insert(
                issuer.into(),
                IssuerStatus::refusal(false, status.oidc_retire_pending()),
            );
            self.write_index(fingerprint, &index)?;
        }
        Ok(())
    }

    pub(crate) fn archive_ended_session(
        &self,
        issuer: &str,
        server: &str,
        user: &str,
    ) -> Result<(), KeychainError> {
        self.update(issuer, |entry| {
            if let Some(index) = entry
                .sessions
                .iter()
                .position(|v| v.server_name() == server && v.user_id() == user)
            {
                let session = entry.sessions.remove(index);
                archive_session(&mut entry.admissions, &session);
            }
            Ok(())
        })
    }

    pub(crate) fn load_fallback(
        &self,
        issuer: &str,
        binding: &IntentBinding,
    ) -> Result<Option<MatrixSignOutIntent>, KeychainError> {
        Ok(self
            .load(issuer)?
            .filter(|entry| !entry.retired)
            .and_then(|entry| {
                entry
                    .admissions
                    .iter()
                    .find(|intent| &intent.binding == binding)
                    .cloned()
            }))
    }

    pub(crate) fn remember_fallback(
        &self,
        issuer: &str,
        intent: MatrixSignOutIntent,
    ) -> Result<(), KeychainError> {
        self.ensure_issuer(issuer)?;
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let fingerprint = self.backend.machine_fingerprint()?;
        let mut index = self.index(&fingerprint)?;
        let mut entry = self
            .read(issuer, &fingerprint)?
            .ok_or(KeychainError::InvalidInstallation)?;
        if entry.sign_out_pending() || index.get(issuer).is_some_and(|status| status.blocked()) {
            return Err(KeychainError::InvalidInstallation);
        }
        if !index.contains_key(issuer) {
            index.insert(issuer.to_owned(), IssuerStatus::default());
            self.write_index(&fingerprint, &index)?;
        }
        entry.admissions.retain(|v| v.binding != intent.binding);
        entry.admissions.push(intent);
        self.write(issuer, &fingerprint, &entry)
    }

    pub(crate) fn update_intent(
        &self,
        issuer: &str,
        installation: &str,
        binding: &IntentBinding,
        progress: Option<(ReplayState, u64)>,
    ) -> Result<(), KeychainError> {
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let fingerprint = self.backend.machine_fingerprint()?;
        let mut entry = self
            .read(issuer, &fingerprint)?
            .ok_or(KeychainError::InvalidInstallation)?;
        let intents = if entry.retired && installation == entry.installation_id() {
            &mut entry.admissions
        } else {
            &mut entry
                .retired_installations
                .iter_mut()
                .find(|row| row.installation_id.0.expose_for_keychain_write() == installation)
                .ok_or(KeychainError::InvalidInstallation)?
                .intents
        };
        let mut sidecar = self.read_progress(issuer, &fingerprint)?;
        let previous_count = sidecar.len();
        if let Some(progress) = progress {
            if !intents.iter().any(|intent| intent.binding == *binding) {
                return Ok(());
            }
            sidecar.insert(progress_key(installation, binding)?, progress);
        } else {
            // Remove the intent first so an interrupted cleanup cannot lose its cooldown.
            intents.retain(|intent| intent.binding != *binding);
            entry
                .retired_installations
                .retain(|row| !row.intents.is_empty());
            self.write(issuer, &fingerprint, &entry)?;
        }
        // A crash after the journal write can leave an orphaned sidecar record.
        let live_keys = entry
            .sign_out_intents()
            .map(|(id, intent)| progress_key(id, &intent.binding))
            .collect::<Result<std::collections::BTreeSet<_>, _>>()?;
        sidecar.retain(|key, _| live_keys.contains(key));
        if progress.is_some() || sidecar.len() != previous_count {
            self.write_progress(issuer, &fingerprint, &sidecar)?;
        }
        Ok(())
    }

    pub(crate) fn finish_sign_out(&self, issuer: &str) -> Result<(), KeychainError> {
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let fingerprint = self.backend.machine_fingerprint()?;
        let mut index = self.index(&fingerprint)?;
        let status = index.get(issuer).copied().unwrap_or_default();
        if status.oidc_retire_pending() {
            return Err(KeychainError::InvalidInstallation);
        }
        let entry = self.read(issuer, &fingerprint)?;
        if entry.as_ref().is_some_and(|entry| {
            entry.sign_out_intents().next().is_some() || (!entry.retired && status.seal_required())
        }) {
            return Err(KeychainError::InvalidInstallation);
        }
        self.delete_progress(issuer, &fingerprint)?;
        if let Some(entry) = entry {
            if !entry.retired {
                if status.blocked() {
                    index.insert(issuer.into(), IssuerStatus::default());
                    self.write_index(&fingerprint, &index)?;
                }
                return Ok(());
            }
            self.backend.delete(issuer, &fingerprint)?;
        }
        if index.remove(issuer).is_some() {
            self.write_index(&fingerprint, &index)?;
        }
        Ok(())
    }
}
