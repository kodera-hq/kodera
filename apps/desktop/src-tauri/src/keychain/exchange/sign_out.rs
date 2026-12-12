use super::*;

const ISSUER_INDEX: &str = "kodera:desktop:exchange-issuer-index:v1";
type IssuerIndex = BTreeMap<String, bool>;

#[derive(Serialize, Deserialize)]
struct LocalIssuerIndex {
    owner: String,
    issuers: IssuerIndex,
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
}
redacted!(MatrixSignOutIntent);

impl MatrixSignOutIntent {
    pub fn new(binding: IntentBinding, state: ReplayState) -> Self {
        Self {
            binding,
            access: None,
            refresh: None,
            state,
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

    pub(crate) fn issuers(&self) -> Result<IssuerIndex, KeychainError> {
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        self.index(&self.backend.machine_fingerprint()?)
    }

    pub(crate) fn blocked(&self, issuer: &str) -> Result<bool, KeychainError> {
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let fingerprint = self.backend.machine_fingerprint()?;
        Ok(self.index(&fingerprint)?.get(issuer) == Some(&true)
            || self.read(issuer, &fingerprint)?.is_some_and(|e| e.retired))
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
        if index.get(issuer) == Some(&true) {
            return Err(KeychainError::InvalidInstallation);
        }
        let mut entry = self
            .read(issuer, &fingerprint)?
            .ok_or(KeychainError::InvalidInstallation)?;
        if entry.retired || installation != entry.installation_id() {
            return Err(KeychainError::InvalidInstallation);
        }
        if !index.contains_key(issuer) {
            index.insert(issuer.to_owned(), false);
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
        let mut index = self.index(&fingerprint)?;
        let Some(mut entry) = self.read(issuer, &fingerprint)? else {
            return Ok(false);
        };
        if !entry.retired {
            // If rewriting the credential item fails, the issuer-wide refusal survives restart.
            index.insert(issuer.into(), true);
            self.write_index(&fingerprint, &index)?;
            for session in entry.sessions.drain(..) {
                archive_session(&mut entry.admissions, &session);
            }
            for intent in &mut entry.admissions {
                intent.refresh = None;
            }
            entry.retired = true;
            self.write(issuer, &fingerprint, &entry)?;
        }
        Ok(true)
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
        if entry.retired || index.get(issuer) == Some(&true) {
            return Err(KeychainError::InvalidInstallation);
        }
        if !index.contains_key(issuer) {
            index.insert(issuer.to_owned(), false);
            self.write_index(&fingerprint, &index)?;
        }
        entry.admissions.retain(|v| v.binding != intent.binding);
        entry.admissions.push(intent);
        self.write(issuer, &fingerprint, &entry)
    }

    pub(crate) fn update_intent(
        &self,
        issuer: &str,
        binding: &IntentBinding,
        state: Option<ReplayState>,
    ) -> Result<(), KeychainError> {
        self.update(issuer, |entry| {
            if !entry.retired {
                return Err(KeychainError::InvalidInstallation);
            }
            if let Some(state) = state {
                if let Some(intent) = entry.admissions.iter_mut().find(|v| v.binding == *binding) {
                    intent.state = state;
                }
            } else {
                entry.admissions.retain(|v| v.binding != *binding);
            }
            Ok(())
        })
    }

    pub(crate) fn finish_sign_out(&self, issuer: &str) -> Result<(), KeychainError> {
        let _guard = EXCHANGE_IO
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let fingerprint = self.backend.machine_fingerprint()?;
        let mut index = self.index(&fingerprint)?;
        if let Some(entry) = self.read(issuer, &fingerprint)? {
            if !entry.retired || !entry.admissions.is_empty() {
                return Err(KeychainError::InvalidInstallation);
            }
            self.backend.delete(issuer, &fingerprint)?;
        }
        if index.remove(issuer).is_some() {
            self.write_index(&fingerprint, &index)?;
        }
        Ok(())
    }
}
