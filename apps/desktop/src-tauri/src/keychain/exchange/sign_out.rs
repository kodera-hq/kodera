use super::*;

const ISSUER_INDEX: &str = "kodera:desktop:exchange-issuer-index:v1";
type IssuerIndex = BTreeMap<String, IssuerStatus>;

#[derive(Clone, Copy, Serialize, Deserialize)]
#[serde(untagged)]
enum IssuerStatus {
    Tracked(bool),
    Refusal {
        seal_required: bool,
        oidc_retire_pending: bool,
    },
}

impl IssuerStatus {
    fn blocked(self) -> bool {
        !matches!(self, Self::Tracked(false))
    }

    fn seal_required(self) -> bool {
        matches!(
            self,
            Self::Tracked(true)
                | Self::Refusal {
                    seal_required: true,
                    ..
                }
        )
    }

    fn oidc_retire_pending(self) -> bool {
        matches!(
            self,
            Self::Refusal {
                oidc_retire_pending: true,
                ..
            }
        )
    }
}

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
            index.insert(issuer.to_owned(), IssuerStatus::Tracked(false));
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
        index.insert(
            issuer.into(),
            IssuerStatus::Refusal {
                seal_required: !entry.retired,
                oidc_retire_pending: true,
            },
        );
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
        if let Some(IssuerStatus::Refusal {
            oidc_retire_pending,
            ..
        }) = index.get_mut(issuer)
        {
            if *oidc_retire_pending {
                *oidc_retire_pending = false;
                self.write_index(&fingerprint, &index)?;
            }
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
        let status = index
            .get(issuer)
            .copied()
            .unwrap_or(IssuerStatus::Tracked(false));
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
                IssuerStatus::Refusal {
                    seal_required: false,
                    oidc_retire_pending: status.oidc_retire_pending(),
                },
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
            index.insert(issuer.to_owned(), IssuerStatus::Tracked(false));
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
        self.update(issuer, |entry| {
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
            if let Some((state, retry_not_before)) = progress {
                if let Some(intent) = intents.iter_mut().find(|v| v.binding == *binding) {
                    intent.state = state;
                    intent.retry_not_before = retry_not_before;
                }
            } else {
                intents.retain(|v| v.binding != *binding);
                entry
                    .retired_installations
                    .retain(|row| !row.intents.is_empty());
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
        let status = index
            .get(issuer)
            .copied()
            .unwrap_or(IssuerStatus::Tracked(false));
        if status.oidc_retire_pending() {
            return Err(KeychainError::InvalidInstallation);
        }
        if let Some(entry) = self.read(issuer, &fingerprint)? {
            if entry.sign_out_intents().next().is_some()
                || (!entry.retired && status.seal_required())
            {
                return Err(KeychainError::InvalidInstallation);
            }
            if !entry.retired {
                if status.blocked() {
                    index.insert(issuer.into(), IssuerStatus::Tracked(false));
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
