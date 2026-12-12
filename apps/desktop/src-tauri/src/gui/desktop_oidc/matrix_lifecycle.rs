use super::*;
use crate::{
    keychain::{
        canonical_exchange_issuer, valid_homeserver_origin, valid_tenant_id, IntentBinding,
        IssuerExchangeStore, KeychainError, MatrixSignOutIntent, ReplayState,
    },
    matrix_exchange::{
        self, http,
        sign_out::{self, Replay, SignOutGrant},
        unix_time, Request, Runtime, REEXCHANGE_AGE,
    },
    RedactedSessionSecret,
};
use std::collections::{BTreeMap, BTreeSet};

type MatrixResult<T> = Result<T, &'static str>;
type Grant = (Zeroizing<String>, OneShotIdToken);
type DetachedGrants = Mutex<BTreeMap<String, Vec<RedactedSessionSecret>>>;

pub(super) struct MatrixLifecycle {
    pub(super) store: IssuerExchangeStore,
    clearing: Arc<Mutex<BTreeMap<String, usize>>>,
    failed_seals: Mutex<BTreeSet<String>>,
    detached: DetachedGrants,
    ephemeral_detached: DetachedGrants,
    running: AtomicBool,
}

impl Default for MatrixLifecycle {
    fn default() -> Self {
        Self {
            #[cfg(not(test))]
            store: IssuerExchangeStore::new(),
            #[cfg(test)]
            store: crate::keychain::test_exchange_store(),
            clearing: Arc::default(),
            failed_seals: Mutex::default(),
            detached: Mutex::default(),
            ephemeral_detached: Mutex::default(),
            running: AtomicBool::new(false),
        }
    }
}

impl MatrixLifecycle {
    pub(super) fn is_clearing(&self, issuer: &str) -> bool {
        self.clearing
            .lock()
            .map_or(true, |v| v.contains_key(issuer))
    }
    pub(super) fn rotate_detached(
        &self,
        issuer: &str,
        predecessor: &RedactedSessionSecret,
        successor: &str,
    ) -> NativeResult<bool> {
        for grants in [&self.detached, &self.ephemeral_detached] {
            let mut grants = grants.lock().map_err(|_| "oidc_keychain")?;
            if let Some(grant) = grants.get_mut(issuer).and_then(|grants| {
                grants.iter_mut().find(|grant| {
                    constant_time_equal(
                        grant.expose_for_keychain_write().as_bytes(),
                        predecessor.expose_for_keychain_write().as_bytes(),
                    )
                })
            }) {
                *grant =
                    RedactedSessionSecret::new(successor).map_err(|_| "oidc_invalid_refresh")?;
                return Ok(true);
            }
        }
        Ok(false)
    }
}

pub(in crate::gui) struct ClearFence {
    clearing: Arc<Mutex<BTreeMap<String, usize>>>,
    issuers: Vec<String>,
}
impl Drop for ClearFence {
    fn drop(&mut self) {
        if let Ok(mut clearing) = self.clearing.lock() {
            for issuer in &self.issuers {
                if let Some(count) = clearing.get_mut(issuer) {
                    *count -= 1;
                    if *count == 0 {
                        clearing.remove(issuer);
                    }
                }
            }
        }
    }
}

fn distinct_realm_sessions(
    active: &RedactedSessionSecret,
    retired: &RedactedSessionSecret,
) -> bool {
    #[derive(Deserialize)]
    struct SessionClaims {
        sid: Option<String>,
        session_state: Option<String>,
    }
    let session_id = |grant: &RedactedSessionSecret| {
        let payload = decode_payload(grant.expose_for_keychain_write()).ok()?;
        let claims: SessionClaims = serde_json::from_slice(&payload).ok()?;
        claims
            .sid
            .or(claims.session_state)
            .filter(|id| !id.is_empty())
    };
    match (session_id(active), session_id(retired)) {
        (Some(active), Some(retired)) => active != retired,
        _ => false,
    }
}

fn renewal_due(exchanged_at: u64, now: u64) -> bool {
    now.saturating_sub(exchanged_at) >= REEXCHANGE_AGE
}

fn grant_args(origin: &str, realm: &str) -> OidcArgs {
    OidcArgs {
        command: None,
        issuer_origin: origin.into(),
        realm: realm.into(),
        client_id: "kodera-desktop".into(),
        registration: false,
        ui_locales: None,
        prompt: None,
        kc_action: None,
    }
}

fn take_grant((mut payload, id): (Value, OneShotIdToken)) -> NativeResult<Grant> {
    match payload.get_mut("access_token") {
        Some(Value::String(access)) => Ok((Zeroizing::new(std::mem::take(access)), id)),
        _ => Err("oidc_invalid_response".into()),
    }
}

pub(super) fn checked_id(mut id: OneShotIdToken, subject: &str) -> MatrixResult<Zeroizing<String>> {
    if id.1 != subject {
        return Err("matrix_other_person");
    }
    id.take()
        .filter(|value| value.len() <= 8192)
        .ok_or("matrix_unauthenticated")
}

pub(super) fn core_exchange_url(
    tenant: &str,
    realm: &str,
    server: &str,
    access: &str,
) -> MatrixResult<Option<String>> {
    if !valid_tenant_id(tenant) {
        return Err("matrix_invalid_args");
    }
    let origin = super::super::desktop_core_api::core_origin().map_err(|_| "matrix_protocol")?;
    let response = http::get(&format!("{origin}/api/v1/tenants/{tenant}"), access)?;
    advertised_exchange_url(&response, tenant, realm, server)
}

fn advertised_exchange_url(
    response: &matrix_exchange::Response,
    tenant: &str,
    realm: &str,
    server: &str,
) -> MatrixResult<Option<String>> {
    match response.status {
        200 if !response.oversized => {}
        403 | 404 | 410 => return Ok(None),
        _ => return Err("matrix_unreachable"),
    }
    #[derive(Deserialize)]
    struct Tenant<'a> {
        id: &'a str,
        realm: Option<&'a str>,
        slug: &'a str,
        matrix_session_exchange_url: Option<&'a str>,
    }
    let row: Tenant<'_> = serde_json::from_slice(&response.body).map_err(|_| "matrix_protocol")?;
    if row.id != tenant
        || row.realm != Some(realm)
        || !server
            .strip_prefix(row.slug)
            .is_some_and(|suffix| suffix.starts_with('.'))
    {
        return Ok(None);
    }
    Ok(row
        .matrix_session_exchange_url
        .filter(|url| matrix_exchange::exchange_origin(url, server).is_some())
        .map(str::to_owned))
}

impl NativeOidcServices {
    pub(in crate::gui) fn fence_matrix_clear(&self, body: &str) -> Option<ClearFence> {
        let args = self.clear_args(body).ok()?;
        let origins = match args.issuer_origin {
            Some(Value::String(origin)) => vec![origin],
            _ => self
                .allowlist
                .admitted_origins()
                .map(str::to_owned)
                .collect(),
        };
        let issuers: Vec<_> = origins
            .into_iter()
            .map(|origin| format!("{origin}/realms/{}", args.realm))
            .collect();
        let mut clearing = self.matrix_lifecycle.clearing.lock().ok()?;
        for issuer in &issuers {
            *clearing.entry(issuer.clone()).or_default() += 1;
        }
        Some(ClearFence {
            clearing: self.matrix_lifecycle.clearing.clone(),
            issuers,
        })
    }

    pub(super) fn active_matrix_grant(
        &self,
        origin: &str,
        realm: &str,
        epoch: u64,
    ) -> NativeResult<Grant> {
        // Only callers that already admitted the issuer may use this helper.
        self.refresh(&grant_args(origin, realm), epoch)
            .and_then(take_grant)
    }

    pub(super) fn retire_matrix_issuer(&self, origin: &str, realm: &str) -> NativeResult<()> {
        let issuer = format!("{origin}/realms/{realm}");
        let slot = self.refresh_slot(origin, realm)?;
        let _operation = slot.matrix_operation.lock().map_err(|_| "oidc_keychain")?;
        let matrix = &self.matrix_lifecycle;
        let sealed = matrix.store.seal_sign_out(&issuer);
        let unavailable = matches!(sealed, Err(KeychainError::BackendUnavailable));
        if unavailable {
            if let Ok(mut keychain) = self.keychain.lock() {
                if self.allows_ephemeral_oidc(&issuer, &keychain) {
                    return self.detach_oidc_grant(
                        &issuer,
                        &slot,
                        true,
                        &mut keychain,
                        &matrix.ephemeral_detached,
                    );
                }
            }
        }
        let mut failed = matrix.failed_seals.lock().map_err(|_| "matrix_storage")?;
        if sealed.is_err() {
            failed.insert(issuer);
            return Err("matrix_storage".into());
        }
        failed.remove(&issuer);
        drop(failed);

        {
            let mut keychain = self.keychain.lock().map_err(|_| "oidc_keychain")?;
            self.detach_oidc_grant(&issuer, &slot, true, &mut keychain, &matrix.detached)?;
        }
        matrix
            .store
            .finish_oidc_retirement(&issuer)
            .map_err(|_| "matrix_storage".into())
    }

    fn allows_ephemeral_oidc(&self, issuer: &str, keychain: &KeychainCredentialStore) -> bool {
        self.matrix_lifecycle.store.is_missing_linux_secret_tool()
            && issuer
                .split_once("/realms/")
                .is_some_and(|(origin, realm)| {
                    let (org, user) = credential_slot(origin, realm);
                    keychain
                        .load_credential_status(KeychainSecretKind::OidcRefresh, &org, &user)
                        .is_ok_and(|status| !status.native_keychain)
                })
    }

    fn detach_oidc_grant(
        &self,
        issuer: &str,
        slot: &RefreshSlot,
        bump_clear_epoch: bool,
        keychain: &mut KeychainCredentialStore,
        detached: &DetachedGrants,
    ) -> NativeResult<()> {
        let (origin, realm) = issuer.split_once("/realms/").ok_or("matrix_invalid_args")?;
        let (org, user) = credential_slot(origin, realm);
        if let Some((_, grant)) = keychain
            .load_credential_secret(KeychainSecretKind::OidcRefresh, &org, &user)
            .map_err(|_| "oidc_keychain")?
        {
            let mut detached = detached.lock().map_err(|_| "oidc_keychain")?;
            let grants = detached.entry(issuer.into()).or_default();
            if !grants.iter().any(|previous| {
                constant_time_equal(
                    previous.expose_for_keychain_write().as_bytes(),
                    grant.expose_for_keychain_write().as_bytes(),
                )
            }) {
                grants.push(grant);
            }
        }
        slot.revision.fetch_add(1, Ordering::SeqCst);
        if bump_clear_epoch {
            slot.clear_epoch.fetch_add(1, Ordering::SeqCst);
        }
        keychain
            .delete_credential(KeychainSecretKind::OidcRefresh, &org, &user)
            .map(|_| ())
            .map_err(|_| "oidc_keychain".into())
    }

    fn recover_oidc_retirement(&self, issuer: &str, slot: &RefreshSlot) -> MatrixResult<()> {
        let matrix = &self.matrix_lifecycle;
        let store = &matrix.store;
        if store
            .oidc_retire_pending(issuer)
            .map_err(|_| "matrix_storage")?
        {
            {
                let mut keychain = self.keychain.lock().map_err(|_| "oidc_keychain")?;
                self.detach_oidc_grant(issuer, slot, false, &mut keychain, &matrix.detached)
                    .map_err(|_| "oidc_keychain")?;
            }
            store
                .finish_oidc_retirement(issuer)
                .map_err(|_| "matrix_storage")?;
        }
        Ok(())
    }

    pub(super) fn oidc_retirement_pending(
        &self,
        issuer: &str,
        keychain: &KeychainCredentialStore,
    ) -> NativeResult<bool> {
        let matrix = &self.matrix_lifecycle;
        if matrix
            .failed_seals
            .lock()
            .map_err(|_| "matrix_storage")?
            .contains(issuer)
        {
            return Err("oidc_cancelled".into());
        }
        match matrix.store.oidc_retire_pending(issuer) {
            Ok(pending) => Ok(pending),
            Err(KeychainError::BackendUnavailable)
                if self.allows_ephemeral_oidc(issuer, keychain) =>
            {
                Ok(false)
            }
            Err(_) => Err("matrix_storage".into()),
        }
    }

    pub(super) fn recover_before_realm_auth(&self, origin: &str, realm: &str) -> NativeResult<()> {
        let issuer = format!("{origin}/realms/{realm}");
        let pending = {
            let keychain = self.keychain.lock().map_err(|_| "oidc_keychain")?;
            self.oidc_retirement_pending(&issuer, &keychain)?
        };
        if pending {
            let slot = self.refresh_slot(origin, realm)?;
            let _operation = slot.matrix_operation.lock().map_err(|_| "matrix_storage")?;
            self.recover_oidc_retirement(&issuer, &slot)?;
        }
        Ok(())
    }

    fn replay_grant(
        &self,
        issuer: &str,
        binding: &IntentBinding,
    ) -> MatrixResult<Option<SignOutGrant>> {
        let Some(tenant) = binding.tenant_id.as_deref() else {
            return Ok(None);
        };
        let (origin, realm) = issuer.split_once("/realms/").ok_or("matrix_invalid_args")?;
        let args = grant_args(origin, realm);
        let mut grants = self
            .matrix_lifecycle
            .detached
            .lock()
            .map_err(|_| "matrix_storage")?
            .remove(issuer)
            .unwrap_or_default();
        let mut selected = Ok(None);
        let mut index = 0;
        while index < grants.len() {
            let revision = TokenRevision {
                reset: 0,
                slot: 0,
                clear_epoch: 0,
            };
            // Detached credentials have their own issuer reservation and never write the active slot.
            let grant = &mut grants[index];
            let body = form(&[
                ("grant_type", "refresh_token"),
                ("client_id", &args.client_id),
                ("refresh_token", grant.expose_for_keychain_write()),
            ]);
            match self
                .token_into(
                    &args,
                    &body,
                    None,
                    revision,
                    0,
                    TokenDestination::Detached(grant),
                )
                .and_then(take_grant)
            {
                Ok((access, id)) if id.1 == binding.subject => {
                    selected = Ok(Some((access, id)));
                    break;
                }
                Ok(_) => index += 1,
                Err(error) if error.starts_with("oidc_refused:") => {
                    grants.remove(index);
                }
                Err(_) => {
                    selected = Err("matrix_unreachable");
                    break;
                }
            }
        }
        if !grants.is_empty() {
            self.matrix_lifecycle
                .detached
                .lock()
                .map_err(|_| "matrix_storage")?
                .insert(issuer.into(), grants);
        }
        let grant = match selected {
            Ok(Some(grant)) => grant,
            // A new sign-in can recover the same subject even after the retired grant stopped rotating.
            result => {
                match self.active_matrix_grant(origin, realm, self.epoch.load(Ordering::SeqCst)) {
                    Ok(grant) => grant,
                    Err(error) if error.starts_with("oidc_refused:") => {
                        return result.map(|_| None);
                    }
                    Err(_) => return Err("matrix_unreachable"),
                }
            }
        };
        if grant.1 .1 != binding.subject {
            return Ok(None);
        }
        let Ok(id) = checked_id(grant.1, &binding.subject) else {
            return Ok(None);
        };
        let url = core_exchange_url(tenant, realm, &binding.server, &grant.0)?;
        Ok(Some((id, url)))
    }

    fn revoke_detached(
        &self,
        issuer: &str,
        slot: &RefreshSlot,
        detached: &DetachedGrants,
        protected: Option<&DetachedGrants>,
    ) -> MatrixResult<()> {
        // A browser sign-in can reuse the same realm session. Serialize against its
        // authorization and check the new grant before logging out a retired session.
        let Ok(_transition) = slot.realm_transition.try_lock() else {
            return Ok(());
        };
        // The issuer operation serializes the queues. Release the protected lock
        // before taking the other queue or accessing the keychain.
        let retained_protected = if let Some(protected) = protected {
            protected
                .lock()
                .map_err(|_| "matrix_storage")?
                .get(issuer)
                .cloned()
                .unwrap_or_default()
        } else {
            Vec::new()
        };
        let mut grants = detached
            .lock()
            .map_err(|_| "matrix_storage")?
            .remove(issuer)
            .unwrap_or_default();
        if grants.is_empty() {
            return Ok(());
        }
        let active = (|| {
            let (origin, realm) = issuer.split_once("/realms/").ok_or("matrix_invalid_args")?;
            let (org, user) = credential_slot(origin, realm);
            self.keychain
                .lock()
                .map_err(|_| "matrix_storage")?
                .load_credential_secret(KeychainSecretKind::OidcRefresh, &org, &user)
                .map_err(|_| "matrix_storage")
        })();
        grants.retain(|grant| {
            if !retained_protected
                .iter()
                .all(|other| distinct_realm_sessions(other, grant))
            {
                return true;
            }
            if !matches!(&active, Ok(None))
                && !active.as_ref().is_ok_and(|value| {
                    value
                        .as_ref()
                        .is_some_and(|(_, active)| distinct_realm_sessions(active, grant))
                })
            {
                return true;
            }
            // Keycloak's revocation route can end every grant for this client and user.
            // Refresh-token logout addresses the single online or offline session in the grant.
            let body = form(&[
                ("client_id", "kodera-desktop"),
                ("refresh_token", grant.expose_for_keychain_write()),
            ]);
            !self
                .http
                .post_form(&format!("{issuer}/protocol/openid-connect/logout"), &body)
                .is_ok_and(|reply| {
                    reply.status == 204
                        || (reply.status == 400
                            && serde_json::from_slice::<TokenResponse>(&reply.body).is_ok_and(
                                |value| {
                                    matches!(
                                        value.error.as_deref(),
                                        Some("invalid_grant" | "invalid_token")
                                    )
                                },
                            ))
                })
        });
        if !grants.is_empty() {
            detached
                .lock()
                .map_err(|_| "matrix_storage")?
                .insert(issuer.into(), grants);
        }
        Ok(())
    }

    fn replay_issuer(&self, issuer: &str, slot: &RefreshSlot) -> MatrixResult<bool> {
        self.replay_issuer_with(issuer, slot, |intent, installation| {
            sign_out::replay(
                intent,
                installation,
                unix_time,
                || self.replay_grant(issuer, &intent.binding),
                http::post,
            )
        })
    }

    fn replay_issuer_with(
        &self,
        issuer: &str,
        slot: &RefreshSlot,
        replay: impl Fn(&MatrixSignOutIntent, &str) -> MatrixResult<Replay>,
    ) -> MatrixResult<bool> {
        // A credential sent before detachment may still rotate. Leave it readable until
        // that refresh releases its lease, then use or revoke the latest successor.
        let rotation = slot.lock.try_lock().map_err(|_| "matrix_retry_later")?;
        drop(rotation);
        let matrix = &self.matrix_lifecycle;
        let store = &matrix.store;
        let failed = matrix
            .failed_seals
            .lock()
            .map_err(|_| "matrix_storage")?
            .contains(issuer);
        let blocked = if failed {
            true
        } else {
            match store.blocked(issuer) {
                Ok(blocked) => blocked,
                Err(KeychainError::BackendUnavailable) if store.is_missing_linux_secret_tool() => {
                    self.revoke_detached(
                        issuer,
                        slot,
                        &matrix.ephemeral_detached,
                        Some(&matrix.detached),
                    )?;
                    return Ok(false);
                }
                Err(_) => return Err("matrix_storage"),
            }
        };
        if blocked {
            if failed && !store.seal_sign_out(issuer).map_err(|_| "matrix_storage")? {
                let mut keychain = self.keychain.lock().map_err(|_| "oidc_keychain")?;
                self.detach_oidc_grant(issuer, slot, false, &mut keychain, &matrix.detached)
                    .map_err(|_| "oidc_keychain")?;
            }
            self.recover_oidc_retirement(issuer, slot)?;
            store
                .resume_sign_out(issuer)
                .map_err(|_| "matrix_storage")?;
            matrix
                .failed_seals
                .lock()
                .map_err(|_| "matrix_storage")?
                .remove(issuer);
            if let Some(entry) = store.load(issuer).map_err(|_| "matrix_storage")? {
                for (installation, intent) in entry.sign_out_intents() {
                    let mut intent = intent.clone();
                    loop {
                        let previous = (intent.state, intent.retry_not_before);
                        let progress = match replay(&intent, installation) {
                            Ok(Replay::Done) => None,
                            Ok(Replay::Pending(state, retry_not_before)) => {
                                Some((state, retry_not_before))
                            }
                            Err(_) => break,
                        };
                        if progress == Some(previous) {
                            break;
                        }
                        store
                            .update_intent(issuer, installation, &intent.binding, progress)
                            .map_err(|_| "matrix_storage")?;
                        if progress != Some((ReplayState::Logout, 0))
                            || intent.state == ReplayState::Logout
                        {
                            break;
                        }
                        intent.state = ReplayState::Logout;
                        intent.retry_not_before = 0;
                    }
                }
                if store
                    .load(issuer)
                    .map_err(|_| "matrix_storage")?
                    .is_some_and(|entry| entry.sign_out_intents().next().is_some())
                {
                    return Ok(true);
                }
            }
        }
        self.revoke_detached(issuer, slot, &matrix.detached, None)?;
        self.revoke_detached(
            issuer,
            slot,
            &matrix.ephemeral_detached,
            Some(&matrix.detached),
        )?;
        if blocked {
            store
                .finish_sign_out(issuer)
                .map_err(|_| "matrix_storage")?;
        }
        Ok(false)
    }

    pub(super) fn before_matrix_exchange(
        &self,
        issuer: &str,
        slot: &RefreshSlot,
    ) -> MatrixResult<()> {
        if self.matrix_lifecycle.is_clearing(issuer) {
            return Err("matrix_sign_out_pending");
        }
        let _operation = slot
            .matrix_operation
            .try_lock()
            .map_err(|_| "matrix_retry_later")?;
        if self.replay_issuer(issuer, slot)? {
            return Err("matrix_sign_out_pending");
        }
        Ok(())
    }

    pub(super) fn matrix_fallback(
        &self,
        command: &str,
        body: &str,
        epoch: u64,
        admitted: Option<&AdmittedIssuerSlot>,
    ) -> NativeResult<Value> {
        #[derive(Deserialize)]
        #[serde(deny_unknown_fields)]
        struct Args {
            command: String,
            issuer: String,
            subject: String,
            server_name: String,
            origin: String,
            device_id: String,
            #[serde(default, deserialize_with = "secret")]
            access_token: Option<Zeroizing<String>>,
            #[serde(default, deserialize_with = "secret")]
            refresh_token: Option<Zeroizing<String>>,
        }
        let args: Args = serde_json::from_str(body).map_err(|_| "matrix_invalid_args")?;
        let issuer = canonical_exchange_issuer(&args.issuer).map_err(|_| "matrix_invalid_args")?;
        let (origin, realm) = issuer.split_once("/realms/").ok_or("matrix_invalid_args")?;
        if args.command != command
            || self.allowlist.validate_admitted_origin(origin).as_deref() != Ok(origin)
            || !valid_homeserver_origin(&args.origin, &args.server_name)
        {
            return Err("matrix_invalid_args".into());
        }
        let runtime = self.matrix_runtime(
            origin,
            realm,
            epoch,
            matrix_session_key(&issuer, &args.server_name, &args.subject),
            admitted,
        )?;
        let _operation = runtime.reserve_issuer()?;
        let store = &self.matrix_lifecycle.store;
        if self
            .matrix_lifecycle
            .failed_seals
            .lock()
            .map_err(|_| "matrix_storage")?
            .contains(&issuer)
            || store.blocked(&issuer).map_err(|_| "matrix_storage")?
        {
            return Err("matrix_sign_out_pending".into());
        }
        let binding = IntentBinding {
            subject: args.subject,
            server: args.server_name,
            origin: args.origin,
            tenant_id: None,
            fallback_device: Some(args.device_id),
        };
        if command == "desktop_matrix_remember_fallback" {
            let mut session = MatrixSignOutIntent::new(binding, ReplayState::Logout);
            session
                .set_access(&args.access_token.ok_or("matrix_protocol")?)
                .map_err(|_| "matrix_protocol")?;
            session
                .set_refresh(&args.refresh_token.ok_or("matrix_protocol")?)
                .map_err(|_| "matrix_protocol")?;
            store
                .remember_fallback(&issuer, session)
                .map_err(|_| "matrix_storage")?;
            return Ok(json!({"ok":true}));
        }
        if args.access_token.is_some() || args.refresh_token.is_some() {
            return Err("matrix_invalid_args".into());
        }
        runtime.check_cooldown()?;
        let mut session = store
            .load_fallback(&issuer, &binding)
            .map_err(|_| "matrix_storage")?
            .ok_or("matrix_refused")?;
        let refresh = session.refresh().ok_or("matrix_refused")?;
        let response = matrix_exchange::post_refresh(&runtime, &binding.origin, refresh)?;
        match response.status {
            200 => {}
            401 | 403 => return Err("matrix_refused".into()),
            429 => {
                runtime.hold(
                    response.retry_after.unwrap_or(30).max(1),
                    "matrix_rate_limited",
                )?;
                return Err("matrix_rate_limited".into());
            }
            _ => return Err("matrix_unreachable".into()),
        }
        let (access, refresh) = matrix_exchange::rotated_tokens(&response)?;
        session.set_access(&access).map_err(|_| "matrix_protocol")?;
        if let Some(refresh) = refresh {
            session
                .set_refresh(&refresh)
                .map_err(|_| "matrix_protocol")?;
        }
        store
            .remember_fallback(&issuer, session)
            .map_err(|_| "matrix_storage")?;
        if !runtime.current() {
            return Err("matrix_cancelled".into());
        }
        Ok(json!({"access_token":access.as_str()}))
    }

    fn pending_issuers(&self, include_active: bool) -> MatrixResult<BTreeSet<String>> {
        let matrix = &self.matrix_lifecycle;
        let mut issuers: BTreeSet<_> = match matrix.store.issuers() {
            Ok(issuers) => issuers
                .into_iter()
                .filter(|(_, pending)| include_active || *pending)
                .map(|(issuer, _)| issuer)
                .collect(),
            Err(KeychainError::BackendUnavailable)
                if matrix.store.is_missing_linux_secret_tool() =>
            {
                BTreeSet::new()
            }
            Err(_) => return Err("matrix_storage"),
        };
        issuers.extend(
            matrix
                .clearing
                .lock()
                .map_err(|_| "matrix_storage")?
                .keys()
                .cloned(),
        );
        issuers.extend(
            matrix
                .failed_seals
                .lock()
                .map_err(|_| "matrix_storage")?
                .iter()
                .cloned(),
        );
        if include_active {
            for detached in [&matrix.detached, &matrix.ephemeral_detached] {
                issuers.extend(
                    detached
                        .lock()
                        .map_err(|_| "matrix_storage")?
                        .keys()
                        .cloned(),
                );
            }
        }
        Ok(issuers)
    }

    pub(super) fn matrix_sign_out_status(&self, command: &str, body: &str) -> NativeResult<Value> {
        #[derive(Deserialize)]
        #[serde(deny_unknown_fields)]
        struct Args {
            command: String,
            issuer: Option<String>,
        }
        let args: Args = serde_json::from_str(body).map_err(|_| "matrix_invalid_args")?;
        if args.command != command {
            return Err("matrix_invalid_args".into());
        }
        let issuer = args
            .issuer
            .as_deref()
            .map(canonical_exchange_issuer)
            .transpose()
            .map_err(|_| "matrix_invalid_args")?;
        if let Some(issuer) = &issuer {
            let origin = issuer
                .split_once("/realms/")
                .ok_or("matrix_invalid_args")?
                .0;
            if self.allowlist.validate_admitted_origin(origin).as_deref() != Ok(origin) {
                return Err("matrix_invalid_args".into());
            }
        }
        if command == "desktop_matrix_sign_out_retry" {
            for pending in self.pending_issuers(false)? {
                if issuer.as_ref().is_none_or(|issuer| issuer == &pending) {
                    let _ = self.maintain_matrix_issuer(&pending);
                }
            }
        }
        let pending = self.pending_issuers(false)?;
        Ok(
            json!({"pending":issuer.as_ref().map_or_else(|| !pending.is_empty(), |issuer| pending.contains(issuer))}),
        )
    }

    pub(in crate::gui) fn schedule_matrix_maintenance(&self) {
        if cfg!(test) || self.matrix_lifecycle.running.swap(true, Ordering::AcqRel) {
            return;
        }
        let services = self.clone();
        let result = std::thread::Builder::new()
            .name("messaging-maintenance".into())
            .spawn(move || {
                struct Reset<'a>(&'a AtomicBool);
                impl Drop for Reset<'_> {
                    fn drop(&mut self) {
                        self.0.store(false, Ordering::Release);
                    }
                }
                let _reset = Reset(&services.matrix_lifecycle.running);
                if let Ok(issuers) = services.pending_issuers(true) {
                    for issuer in issuers {
                        let _ = services.maintain_matrix_issuer(&issuer);
                    }
                }
                services.prune_idle_refresh_slots();
            });
        if result.is_err() {
            self.matrix_lifecycle
                .running
                .store(false, Ordering::Release);
        }
    }

    fn maintain_matrix_issuer(&self, issuer: &str) -> MatrixResult<()> {
        let (origin, realm) = issuer.split_once("/realms/").ok_or("matrix_invalid_args")?;
        if self.allowlist.validate_admitted_origin(origin).as_deref() != Ok(origin)
            || !valid_realm(realm)
            || self.matrix_lifecycle.is_clearing(issuer)
        {
            return Ok(());
        }
        let slot = self
            .refresh_slot(origin, realm)
            .map_err(|_| "matrix_storage")?;
        {
            let _operation = slot
                .matrix_operation
                .try_lock()
                .map_err(|_| "matrix_retry_later")?;
            if self.replay_issuer(issuer, &slot)? {
                return Ok(());
            }
        }
        let store = &self.matrix_lifecycle.store;
        let entry = match store.load(issuer) {
            Ok(Some(entry)) => entry,
            Ok(None) => return Ok(()),
            Err(KeychainError::BackendUnavailable) if store.is_missing_linux_secret_tool() => {
                return Ok(());
            }
            Err(_) => return Err("matrix_storage"),
        };
        let epoch = self.epoch.load(Ordering::SeqCst);
        for session in entry.sessions() {
            if !renewal_due(session.exchanged_at(), unix_time()) {
                continue;
            }
            let (Some(tenant), Some(origin_url)) =
                (session.tenant_id(), session.homeserver_origin())
            else {
                continue;
            };
            let url = format!("{origin_url}/_kodera/matrix/session");
            let request = Request {
                url: Some(&url),
                server: session.server_name(),
                issuer,
                subject: session.subject(),
                tenant_id: Some(tenant),
                renewal_of: Some(entry.installation_id()),
            };
            let runtime = self.matrix_runtime(
                origin,
                realm,
                epoch,
                matrix_session_key(issuer, request.server, request.subject),
                None,
            )?;
            if let Some(_chain) = runtime.chain.try_acquire() {
                let latest = store.load(issuer).map_err(|_| "matrix_storage")?;
                if !latest
                    .as_ref()
                    .and_then(|entry| entry.session(request.server, session.user_id()))
                    .is_some_and(|current| renewal_due(current.exchanged_at(), unix_time()))
                {
                    continue;
                }
                let _ = matrix_exchange::exchange_with_gate(
                    matrix_exchange::MATRIX_SESSION_EXCHANGE_COMPILED_ON,
                    &request,
                    &runtime,
                    store,
                );
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::keychain::{
        test_exchange_store_with_faults, test_exchange_store_with_fingerprint_switch,
        test_linux_oidc_keychain, ExchangeMatrixSession,
    };
    use std::sync::mpsc;
    use std::{io::Write, net::TcpStream};

    const ORIGIN: &str = "https://auth.kodera.io";
    const ISSUER: &str = "https://auth.kodera.io/realms/example";
    const TENANT: &str = "ba360b5e-14e4-4a64-a8f2-4c070e372684";

    fn fixture_grant(sid: &str, version: &str) -> String {
        format!(
            "e30.{}.c2ln",
            base64url(json!({"sid":sid,"version":version}).to_string().as_bytes())
        )
    }

    #[derive(Default)]
    struct LogoutFixture(AtomicU64);
    impl NativeOidcHttpClient for LogoutFixture {
        fn post_form(&self, url: &str, body: &str) -> NativeResult<NativeOidcHttpResponse> {
            assert_eq!(url, format!("{ISSUER}/protocol/openid-connect/logout"));
            let expected = form(&[
                ("client_id", "kodera-desktop"),
                ("refresh_token", &fixture_grant("retiring", "first")),
            ]);
            assert_eq!(body, expected.as_str());
            self.0.fetch_add(1, Ordering::SeqCst);
            Ok(NativeOidcHttpResponse {
                status: 204,
                body: Zeroizing::default(),
            })
        }
    }

    fn admission() -> IntentBinding {
        IntentBinding {
            subject: "alice".into(),
            server: "chat.example.org".into(),
            origin: "https://api.chat.example.org".into(),
            tenant_id: Some(TENANT.into()),
            fallback_device: None,
        }
    }

    struct InteractiveFixture {
        services: NativeOidcServices,
        sid: &'static str,
        nonce: Mutex<Option<String>>,
        callback: Mutex<Option<TcpStream>>,
    }

    impl NativeBrowserLauncher for InteractiveFixture {
        fn open(&self, url: &str) -> NativeResult<Arc<AtomicBool>> {
            assert!(
                read_refresh_slot(&self.services, &credential_slot(ORIGIN, "example")).is_none()
            );
            let query: BTreeMap<_, _> = url
                .split_once('?')
                .unwrap()
                .1
                .split('&')
                .map(|pair| {
                    let (key, value) = pair.split_once('=').unwrap();
                    (key, decode_query(value).unwrap())
                })
                .collect();
            *self.nonce.lock().unwrap() = Some(query["nonce"].clone());
            let (authority, path) = query["redirect_uri"]
                .strip_prefix("http://")
                .unwrap()
                .split_once('/')
                .unwrap();
            let mut stream = TcpStream::connect(authority).unwrap();
            write!(stream, "GET /{path}?code=one-use-code&state={}&iss={} HTTP/1.1\r\nHost: {authority}\r\n\r\n",
                query["state"], encode(ISSUER)).unwrap();
            *self.callback.lock().unwrap() = Some(stream);
            Ok(Arc::default())
        }
    }

    impl NativeOidcHttpClient for InteractiveFixture {
        fn post_form(&self, url: &str, body: &str) -> NativeResult<NativeOidcHttpResponse> {
            assert_eq!(url, format!("{ISSUER}/protocol/openid-connect/token"));
            let mut claims =
                json!({"iss":ISSUER,"sub":"alice","aud":"kodera-desktop","exp":u64::MAX});
            let interactive = body.contains("grant_type=authorization_code");
            if interactive {
                assert!(body.contains("code=one-use-code"));
                claims["nonce"] = json!(self.nonce.lock().unwrap().take().unwrap());
            } else {
                assert!(body.contains(&format!(
                    "refresh_token={}",
                    fixture_grant(self.sid, "signed-in")
                )));
            }
            let payload = base64url(claims.to_string().as_bytes());
            let mut token = json!({
                "access_token":format!("e30.{payload}.YWNjZXNz"),
                "expires_in":300,
                "refresh_token":fixture_grant(self.sid, if interactive { "signed-in" } else { "refreshed" }),
            });
            if interactive {
                token["id_token"] = json!(format!("e30.{payload}.c2ln"));
            }
            Ok(NativeOidcHttpResponse {
                status: 200,
                body: Zeroizing::new(token.to_string().into_bytes()),
            })
        }
    }

    fn interactive_services(
        store: IssuerExchangeStore,
        keychain: Arc<Mutex<KeychainCredentialStore>>,
        sid: &'static str,
    ) -> NativeOidcServices {
        let mut services = NativeOidcServices {
            keychain,
            matrix_lifecycle: Arc::new(MatrixLifecycle {
                store,
                ..Default::default()
            }),
            ..Default::default()
        };
        let fixture = Arc::new(InteractiveFixture {
            services: services.clone(),
            sid,
            nonce: Mutex::default(),
            callback: Mutex::default(),
        });
        services.browser = fixture.clone();
        services.http = fixture;
        services
    }

    fn example_auth(services: &NativeOidcServices, command: &str) -> NativeResult<Value> {
        let body = json!({"issuer_origin":ORIGIN,"realm":"example","client_id":"kodera-desktop"})
            .to_string();
        let admitted = services.admit_interactive_slot(&body).unwrap();
        services.execute(
            command,
            &body,
            &DeepLinkAdmissionPolicy::default(),
            0,
            Some(&admitted),
        )
    }

    #[test]
    fn oidc_sign_in_refresh_and_clear_work_without_linux_secret_tool() {
        let store =
            crate::keychain::test_exchange_store_with_error(KeychainError::BackendUnavailable);
        assert_eq!(
            store.oidc_retire_pending(ISSUER),
            Err(KeychainError::BackendUnavailable)
        );
        let (keychain, _scratch) = test_linux_oidc_keychain(true);
        let services = interactive_services(store, keychain, "new");
        assert_eq!(
            services.recover_before_realm_auth(ORIGIN, "example"),
            Ok(())
        );
        assert_eq!(
            example_auth(&services, "desktop_oidc_exchange_loopback").unwrap()["ok"],
            true
        );
        assert_eq!(
            example_auth(&services, "desktop_oidc_refresh_session").unwrap()["ok"],
            true
        );
        let (org, user) = credential_slot(ORIGIN, "example");
        let status = services
            .keychain
            .lock()
            .unwrap()
            .load_credential_status(KeychainSecretKind::OidcRefresh, &org, &user)
            .unwrap();
        assert!(status.present && !status.native_keychain);

        services.retire_matrix_issuer(ORIGIN, "example").unwrap();
        assert!(read_refresh_slot(&services, &credential_slot(ORIGIN, "example")).is_none());
        let lifecycle = &services.matrix_lifecycle;
        let detached = lifecycle.ephemeral_detached.lock().unwrap();
        assert_eq!(
            detached[ISSUER][0].expose_for_keychain_write(),
            fixture_grant("new", "refreshed")
        );
        let mut failed = lifecycle.failed_seals.lock().unwrap();
        assert!(failed.is_empty());
        failed.insert(ISSUER.into());
        drop(failed);
        assert_eq!(
            services.oidc_retirement_pending(ISSUER, &services.keychain.lock().unwrap()),
            Err("oidc_cancelled".into())
        );

        let broken = interactive_services(
            crate::keychain::test_exchange_store_with_error(KeychainError::BackendFailure),
            Arc::default(),
            "new",
        );
        assert_eq!(
            broken.recover_before_realm_auth(ORIGIN, "example"),
            Err("matrix_storage".into())
        );
    }

    #[test]
    fn the_first_interactive_sign_in_can_recover_an_interrupted_retirement() {
        let services = interactive_services(
            crate::keychain::test_exchange_store(),
            Arc::default(),
            "new",
        );
        let coordinates = credential_slot(ORIGIN, "example");
        let stale = fixture_grant("retiring", "first");
        seed_refresh_slot(&services, &coordinates, &stale);
        let store = &services.matrix_lifecycle.store;
        store.ensure_issuer(ISSUER).unwrap();
        store.seal_sign_out(ISSUER).unwrap();
        let slot = services.refresh_slot(ORIGIN, "example").unwrap();

        assert_eq!(
            example_auth(&services, "desktop_oidc_exchange_loopback").unwrap()["ok"],
            true
        );
        assert_eq!(slot.clear_epoch.load(Ordering::SeqCst), 0);
        assert_eq!(slot.revision.load(Ordering::SeqCst), 2);
        assert_eq!(
            services.matrix_lifecycle.detached.lock().unwrap()[ISSUER][0]
                .expose_for_keychain_write(),
            stale
        );
        assert_eq!(
            read_refresh_slot(&services, &coordinates).as_deref(),
            Some(fixture_grant("new", "signed-in").as_str())
        );
        assert!(!store.oidc_retire_pending(ISSUER).unwrap());
    }

    #[test]
    fn sign_out_preserves_the_native_grant_when_the_fingerprint_is_unavailable() {
        let (reopen, fail_fingerprint) = test_exchange_store_with_fingerprint_switch();
        let store = reopen();
        let entry = store.ensure_issuer(ISSUER).unwrap();
        let session = ExchangeMatrixSession::new(
            "chat.example.org",
            "https://chat.example.org",
            "@alice:chat.example.org",
            "KDRAAAAAAAAAAAAAAAAAAAAAAAAAA",
            entry.installation_id(),
            "access_fixture_0123456789",
            "refresh_fixture_0123456789",
        )
        .unwrap();
        store.store_session(ISSUER, session).unwrap();
        let (keychain, _scratch) = test_linux_oidc_keychain(false);
        let services = NativeOidcServices {
            keychain,
            matrix_lifecycle: Arc::new(MatrixLifecycle {
                store,
                ..Default::default()
            }),
            ..Default::default()
        };
        let coordinates = credential_slot(ORIGIN, "example");
        let grant = fixture_grant("retiring", "first");
        seed_refresh_slot(&services, &coordinates, &grant);

        fail_fingerprint(true);
        assert_eq!(
            services.retire_matrix_issuer(ORIGIN, "example"),
            Err("matrix_storage".into())
        );
        assert!(services
            .matrix_lifecycle
            .failed_seals
            .lock()
            .unwrap()
            .contains(ISSUER));
        assert!(services
            .matrix_lifecycle
            .detached
            .lock()
            .unwrap()
            .is_empty());
        assert_eq!(
            read_refresh_slot(&services, &coordinates).as_deref(),
            Some(grant.as_str())
        );
        fail_fingerprint(false);
        assert_eq!(reopen().load(ISSUER).unwrap().unwrap().sessions().len(), 1);
    }

    #[test]
    fn missing_linux_secret_tool_does_not_bypass_retirement_with_a_native_grant() {
        let (keychain, _scratch) = test_linux_oidc_keychain(false);
        let services = NativeOidcServices {
            keychain,
            matrix_lifecycle: Arc::new(MatrixLifecycle {
                store: crate::keychain::test_exchange_store_with_error(
                    KeychainError::BackendUnavailable,
                ),
                ..Default::default()
            }),
            ..Default::default()
        };
        let coordinates = credential_slot(ORIGIN, "example");
        let grant = fixture_grant("retiring", "first");
        seed_refresh_slot(&services, &coordinates, &grant);

        assert_eq!(
            services.recover_before_realm_auth(ORIGIN, "example"),
            Err("matrix_storage".into())
        );
        assert_eq!(
            services.retire_matrix_issuer(ORIGIN, "example"),
            Err("matrix_storage".into())
        );
        assert!(services
            .matrix_lifecycle
            .failed_seals
            .lock()
            .unwrap()
            .contains(ISSUER));
        assert_eq!(
            read_refresh_slot(&services, &coordinates).as_deref(),
            Some(grant.as_str())
        );
    }

    #[test]
    fn restart_with_an_unavailable_fingerprint_cannot_send_a_retired_grant() {
        struct NoHttp;
        impl NativeOidcHttpClient for NoHttp {
            fn post_form(&self, _: &str, _: &str) -> NativeResult<NativeOidcHttpResponse> {
                panic!("retirement state must be readable before sending the refresh grant");
            }
        }

        let (reopen, fail_fingerprint) = test_exchange_store_with_fingerprint_switch();
        let (keychain, _scratch) = test_linux_oidc_keychain(false);
        let coordinates = credential_slot(ORIGIN, "example");
        let grant = fixture_grant("retiring", "first");
        {
            let original = NativeOidcServices {
                keychain: keychain.clone(),
                matrix_lifecycle: Arc::new(MatrixLifecycle {
                    store: reopen(),
                    ..Default::default()
                }),
                ..Default::default()
            };
            seed_refresh_slot(&original, &coordinates, &grant);
            let store = &original.matrix_lifecycle.store;
            store.ensure_issuer(ISSUER).unwrap();
            store.seal_sign_out(ISSUER).unwrap();
            assert!(store.oidc_retire_pending(ISSUER).unwrap());
        }

        fail_fingerprint(true);
        let restarted = NativeOidcServices {
            keychain,
            http: Arc::new(NoHttp),
            matrix_lifecycle: Arc::new(MatrixLifecycle {
                store: reopen(),
                ..Default::default()
            }),
            ..Default::default()
        };
        assert_eq!(
            read_refresh_slot(&restarted, &coordinates).as_deref(),
            Some(grant.as_str())
        );
        assert_eq!(
            example_auth(&restarted, "desktop_oidc_refresh_session").unwrap_err(),
            "matrix_storage"
        );
        assert_eq!(
            restarted
                .refresh(&grant_args(ORIGIN, "example"), 0)
                .unwrap_err(),
            "matrix_storage"
        );
        fail_fingerprint(false);
        assert!(reopen().oidc_retire_pending(ISSUER).unwrap());
    }

    #[test]
    fn a_seal_timeout_preserves_the_active_oidc_grant_during_interrupted_retirement() {
        let (store, fail_with) = test_exchange_store_with_faults();
        let (keychain, _scratch) = test_linux_oidc_keychain(false);
        let services = NativeOidcServices {
            keychain,
            matrix_lifecycle: Arc::new(MatrixLifecycle {
                store,
                ..Default::default()
            }),
            ..Default::default()
        };
        let coordinates = credential_slot(ORIGIN, "example");
        let grant = fixture_grant("retiring", "first");
        seed_refresh_slot(&services, &coordinates, &grant);
        let lifecycle = &services.matrix_lifecycle;
        let store = &lifecycle.store;
        store.ensure_issuer(ISSUER).unwrap();
        store.seal_sign_out(ISSUER).unwrap();

        fail_with(Some(KeychainError::BackendTimeout));
        assert_eq!(
            store.seal_sign_out(ISSUER),
            Err(KeychainError::BackendTimeout)
        );
        assert!(store.blocked(ISSUER).unwrap());
        assert!(store.oidc_retire_pending(ISSUER).unwrap());

        fail_with(Some(KeychainError::BackendTimeout));
        assert_eq!(
            services.retire_matrix_issuer(ORIGIN, "example"),
            Err("matrix_storage".into())
        );
        assert!(lifecycle.failed_seals.lock().unwrap().contains(ISSUER));
        assert!(lifecycle.detached.lock().unwrap().is_empty());
        assert!(lifecycle.ephemeral_detached.lock().unwrap().is_empty());
        assert!(store.blocked(ISSUER).unwrap());
        assert!(store.oidc_retire_pending(ISSUER).unwrap());
        assert_eq!(
            read_refresh_slot(&services, &coordinates).as_deref(),
            Some(grant.as_str())
        );
    }

    #[test]
    fn maintenance_revokes_a_detached_oidc_grant_without_linux_secret_tool() {
        let (keychain, _scratch) = test_linux_oidc_keychain(true);
        let http = Arc::new(LogoutFixture::default());
        let services = NativeOidcServices {
            http: http.clone(),
            keychain,
            matrix_lifecycle: Arc::new(MatrixLifecycle {
                store: crate::keychain::test_exchange_store_with_error(
                    KeychainError::BackendUnavailable,
                ),
                ..Default::default()
            }),
            ..Default::default()
        };
        let coordinates = credential_slot(ORIGIN, "example");
        seed_refresh_slot(&services, &coordinates, &fixture_grant("retiring", "first"));
        let body = json!({"issuer_origin":ORIGIN,"realm":"example"}).to_string();
        services
            .execute(
                "desktop_oidc_clear_session",
                &body,
                &DeepLinkAdmissionPolicy::default(),
                0,
                None,
            )
            .unwrap();
        assert!(read_refresh_slot(&services, &coordinates).is_none());
        assert!(services
            .matrix_lifecycle
            .ephemeral_detached
            .lock()
            .unwrap()
            .contains_key(ISSUER));
        assert!(services.pending_issuers(false).unwrap().is_empty());
        assert_eq!(
            services.pending_issuers(true).unwrap(),
            BTreeSet::from([ISSUER.into()])
        );
        services.maintain_matrix_issuer(ISSUER).unwrap();
        assert_eq!(http.0.load(Ordering::SeqCst), 1);
        assert!(services
            .matrix_lifecycle
            .ephemeral_detached
            .lock()
            .unwrap()
            .is_empty());
        assert!(services.pending_issuers(true).unwrap().is_empty());
    }

    #[test]
    fn maintenance_preserves_a_rate_limited_sign_out_grant_while_linux_secret_tool_is_missing() {
        #[derive(Default)]
        struct LogoutRequests(Mutex<Vec<String>>);
        impl NativeOidcHttpClient for LogoutRequests {
            fn post_form(&self, url: &str, body: &str) -> NativeResult<NativeOidcHttpResponse> {
                assert_eq!(url, format!("{ISSUER}/protocol/openid-connect/logout"));
                self.0.lock().unwrap().push(body.into());
                Ok(NativeOidcHttpResponse {
                    status: 204,
                    body: Zeroizing::default(),
                })
            }
        }

        let (store, fail_with) = test_exchange_store_with_faults();
        let (keychain, _scratch) = test_linux_oidc_keychain(true);
        let services = interactive_services(store, keychain, "shared-sid");
        let http = Arc::new(LogoutRequests::default());
        let maintenance = NativeOidcServices {
            http: http.clone(),
            ..services.clone()
        };
        let lifecycle = &services.matrix_lifecycle;
        let store = &lifecycle.store;
        let entry = store.ensure_issuer(ISSUER).unwrap();
        let binding = admission();
        assert!(store
            .admit(ISSUER, entry.installation_id(), &binding)
            .unwrap());
        let coordinates = credential_slot(ORIGIN, "example");
        let grant = fixture_grant("shared-sid", "first");
        seed_refresh_slot(&services, &coordinates, &grant);
        services.retire_matrix_issuer(ORIGIN, "example").unwrap();
        assert!(read_refresh_slot(&services, &coordinates).is_none());

        let slot = services.refresh_slot(ORIGIN, "example").unwrap();
        let replay = |now, status| {
            let _operation = slot.matrix_operation.lock().unwrap();
            let calls = std::cell::Cell::new(0);
            let logouts_before = http.0.lock().unwrap().len();
            let pending = maintenance
                .replay_issuer_with(ISSUER, &slot, |intent, installation| {
                    sign_out::replay(
                        intent,
                        installation,
                        || now,
                        || {
                            assert_eq!(
                                lifecycle.detached.lock().unwrap()[ISSUER][0]
                                    .expose_for_keychain_write(),
                                grant
                            );
                            Ok(Some((
                                Zeroizing::new("identity_fixture".into()),
                                Some(format!("{}/_kodera/matrix/session", binding.origin)),
                            )))
                        },
                        |url, _, body| {
                            assert_eq!(
                                url,
                                format!("{}/_kodera/matrix/session/sign-out", binding.origin)
                            );
                            assert_eq!(
                                serde_json::from_str::<Value>(body).unwrap()["installation_id"],
                                entry.installation_id()
                            );
                            assert_eq!(http.0.lock().unwrap().len(), logouts_before);
                            calls.set(calls.get() + 1);
                            Ok(matrix_exchange::Response {
                                status,
                                retry_after: Some(120),
                                oversized: false,
                                body: Zeroizing::default(),
                            })
                        },
                    )
                })
                .unwrap();
            assert_eq!(calls.get(), 1);
            pending
        };

        assert!(replay(100, 429));
        assert_eq!(
            store
                .load(ISSUER)
                .unwrap()
                .unwrap()
                .sign_out_intents()
                .next()
                .unwrap()
                .1
                .retry_not_before,
            220
        );
        fail_with(Some(KeychainError::BackendUnavailable));
        assert_eq!(
            store.blocked(ISSUER),
            Err(KeychainError::BackendUnavailable)
        );
        assert!(store.is_missing_linux_secret_tool());

        assert_eq!(
            example_auth(&services, "desktop_oidc_exchange_loopback").unwrap()["ok"],
            true
        );
        let shared_grant = fixture_grant("shared-sid", "signed-in");
        assert_eq!(
            read_refresh_slot(&services, &coordinates).as_deref(),
            Some(shared_grant.as_str())
        );
        let clear = || {
            let body = json!({"issuer_origin":ORIGIN,"realm":"example"}).to_string();
            services
                .execute(
                    "desktop_oidc_clear_session",
                    &body,
                    &DeepLinkAdmissionPolicy::default(),
                    0,
                    None,
                )
                .unwrap();
            assert!(read_refresh_slot(&services, &coordinates).is_none());
        };
        clear();
        assert_eq!(
            services.pending_issuers(true).unwrap(),
            BTreeSet::from([ISSUER.into()])
        );
        let assert_queued = |queue: &DetachedGrants, expected: &str| {
            let queue = queue.lock().unwrap();
            let grants = &queue[ISSUER];
            assert_eq!(grants.len(), 1);
            assert_eq!(grants[0].expose_for_keychain_write(), expected);
        };
        maintenance.maintain_matrix_issuer(ISSUER).unwrap();
        assert!(http.0.lock().unwrap().is_empty());
        assert_queued(&lifecycle.detached, &grant);
        assert_queued(&lifecycle.ephemeral_detached, &shared_grant);

        let distinct_grant = fixture_grant("distinct-sid", "signed-in");
        seed_refresh_slot(&services, &coordinates, &distinct_grant);
        clear();
        maintenance.maintain_matrix_issuer(ISSUER).unwrap();
        let logout_body = |refresh_token: &str| {
            form(&[
                ("client_id", "kodera-desktop"),
                ("refresh_token", refresh_token),
            ])
            .to_string()
        };
        assert_eq!(*http.0.lock().unwrap(), [logout_body(&distinct_grant)]);
        assert_queued(&lifecycle.detached, &grant);
        assert_queued(&lifecycle.ephemeral_detached, &shared_grant);

        fail_with(None);
        assert!(!replay(220, 204));
        assert_eq!(
            *http.0.lock().unwrap(),
            [
                logout_body(&distinct_grant),
                logout_body(&grant),
                logout_body(&shared_grant)
            ]
        );
        assert!(lifecycle.detached.lock().unwrap().is_empty());
        assert!(lifecycle.ephemeral_detached.lock().unwrap().is_empty());
        assert!(!store.blocked(ISSUER).unwrap());
    }

    #[test]
    fn a_failed_refusal_index_write_preserves_the_active_oidc_grant() {
        let (reopen, fail_writes) = crate::keychain::test_exchange_store_fixture();
        let mut services = one_shot_test_services(None);
        services.matrix_lifecycle = Arc::new(MatrixLifecycle {
            store: reopen(),
            ..Default::default()
        });
        services
            .matrix_lifecycle
            .store
            .ensure_issuer(ISSUER)
            .unwrap();
        let coordinates = credential_slot(ORIGIN, "example");
        let grant = fixture_grant("retiring", "first");
        seed_refresh_slot(&services, &coordinates, &grant);

        fail_writes(true);
        assert_eq!(
            services
                .retire_matrix_issuer(ORIGIN, "example")
                .unwrap_err(),
            "matrix_storage"
        );
        assert!(!reopen().blocked(ISSUER).unwrap());
        assert!(!reopen().oidc_retire_pending(ISSUER).unwrap());
        assert_eq!(
            read_refresh_slot(&services, &coordinates).as_deref(),
            Some(grant.as_str())
        );
        assert!(services
            .matrix_lifecycle
            .failed_seals
            .lock()
            .unwrap()
            .contains(ISSUER));
        let slot = services.refresh_slot(ORIGIN, "example").unwrap();
        assert_eq!(
            services.before_matrix_exchange(ISSUER, &slot),
            Err("matrix_storage")
        );
    }

    #[test]
    fn startup_replay_seals_a_legacy_interrupted_sign_out_and_detaches_the_grant() {
        let reopen = crate::keychain::test_exchange_legacy_retirement(ISSUER, &admission());
        let original = reopen().load(ISSUER).unwrap().unwrap();
        assert!(original.intents().is_empty());
        let coordinates = credential_slot(ORIGIN, "example");
        let original_process = one_shot_test_services(None);
        seed_refresh_slot(
            &original_process,
            &coordinates,
            &fixture_grant("retiring", "first"),
        );
        let keychain = original_process.keychain.clone();
        drop(original_process);

        let http = Arc::new(LogoutFixture::default());
        let restarted = NativeOidcServices {
            http: http.clone(),
            keychain,
            matrix_lifecycle: Arc::new(MatrixLifecycle {
                store: reopen(),
                ..Default::default()
            }),
            ..one_shot_test_services(None)
        };
        assert!(read_refresh_slot(&restarted, &coordinates).is_some());
        assert!(restarted
            .matrix_lifecycle
            .store
            .oidc_retire_pending(ISSUER)
            .unwrap());
        let slot = restarted.refresh_slot(ORIGIN, "example").unwrap();
        let _operation = slot.matrix_operation.lock().unwrap();
        assert!(!restarted
            .replay_issuer_with(ISSUER, &slot, |intent, installation| {
                assert!(read_refresh_slot(&restarted, &coordinates).is_none());
                assert!(!restarted
                    .matrix_lifecycle
                    .store
                    .oidc_retire_pending(ISSUER)
                    .unwrap());
                assert_eq!(
                    restarted.matrix_lifecycle.detached.lock().unwrap()[ISSUER].len(),
                    1
                );
                sign_out::replay(
                    intent,
                    installation,
                    || 100,
                    || {
                        Ok(Some((
                            Zeroizing::new("identity_fixture".into()),
                            Some(format!("{}/_kodera/matrix/session", intent.binding.origin)),
                        )))
                    },
                    |url, _, body| {
                        assert!(url.ends_with("/sign-out"));
                        assert_eq!(
                            serde_json::from_str::<Value>(body).unwrap()["installation_id"],
                            original.installation_id()
                        );
                        Ok(matrix_exchange::Response {
                            status: 204,
                            retry_after: None,
                            oversized: false,
                            body: Zeroizing::default(),
                        })
                    },
                )
            })
            .unwrap());
        assert_eq!(http.0.load(Ordering::SeqCst), 1);
        assert!(restarted
            .matrix_lifecycle
            .detached
            .lock()
            .unwrap()
            .is_empty());
        assert!(reopen().load(ISSUER).unwrap().is_none());
        assert!(!reopen().blocked(ISSUER).unwrap());
        drop(_operation);

        let result = restarted.execute(
            "desktop_oidc_refresh_session",
            &json!({"issuer_origin":ORIGIN,"realm":"example","client_id":"kodera-desktop"})
                .to_string(),
            &DeepLinkAdmissionPolicy::default(),
            0,
            None,
        );
        assert_eq!(result.unwrap_err(), "oidc_refused:no_refresh_credential");
    }

    #[test]
    fn refresh_recovers_pending_retirement_before_using_the_stored_grant() {
        let services = one_shot_test_services(None);
        let coordinates = credential_slot(ORIGIN, "example");
        seed_refresh_slot(&services, &coordinates, &fixture_grant("retiring", "first"));
        let store = &services.matrix_lifecycle.store;
        store.ensure_issuer(ISSUER).unwrap();
        store.seal_sign_out(ISSUER).unwrap();
        let result = services.execute(
            "desktop_oidc_refresh_session",
            &json!({"issuer_origin":ORIGIN,"realm":"example","client_id":"kodera-desktop"})
                .to_string(),
            &DeepLinkAdmissionPolicy::default(),
            0,
            None,
        );
        assert_eq!(result.unwrap_err(), "oidc_refused:no_refresh_credential");
        assert!(read_refresh_slot(&services, &coordinates).is_none());
        assert!(!store.oidc_retire_pending(ISSUER).unwrap());
        assert!(store.blocked(ISSUER).unwrap());
    }

    #[test]
    fn replay_uses_the_retired_installation_and_honors_its_persisted_retry_after() {
        let (reopen, _) = crate::keychain::test_exchange_store_fixture();
        let fixture = || NativeOidcServices {
            matrix_lifecycle: Arc::new(MatrixLifecycle {
                store: reopen(),
                ..Default::default()
            }),
            ..one_shot_test_services(None)
        };
        let store = reopen();
        let original = store.ensure_issuer(ISSUER).unwrap();
        store
            .admit(ISSUER, original.installation_id(), &admission())
            .unwrap();
        store.seal_sign_out(ISSUER).unwrap();
        let replacement = store.rotate_issuer(ISSUER).unwrap();
        for (now, status) in [(100, Some(429)), (219, None), (220, Some(204))] {
            let services = fixture();
            let slot = services.refresh_slot(ORIGIN, "example").unwrap();
            let _operation = slot.matrix_operation.lock().unwrap();
            let calls = std::cell::Cell::new(0);
            let pending = services
                .replay_issuer_with(ISSUER, &slot, |intent, installation| {
                    sign_out::replay(
                        intent,
                        installation,
                        || now,
                        || {
                            assert!(status.is_some(), "grant lookup during cooldown");
                            Ok(Some((
                                Zeroizing::new("identity_fixture".into()),
                                Some(format!("{}/_kodera/matrix/session", intent.binding.origin)),
                            )))
                        },
                        |url, _, body| {
                            assert!(url.ends_with("/sign-out"));
                            assert_eq!(
                                serde_json::from_str::<Value>(body).unwrap()["installation_id"],
                                original.installation_id()
                            );
                            calls.set(calls.get() + 1);
                            Ok(matrix_exchange::Response {
                                status: status.expect("POST during cooldown"),
                                retry_after: Some(120),
                                oversized: false,
                                body: Zeroizing::default(),
                            })
                        },
                    )
                })
                .unwrap();
            assert_eq!(calls.get(), usize::from(status.is_some()));
            assert_eq!(pending, status != Some(204));
            assert_eq!(reopen().blocked(ISSUER).unwrap(), pending);
            let latest = reopen().load(ISSUER).unwrap().unwrap();
            assert_eq!(latest.installation_id(), replacement.installation_id());
            if pending {
                assert_eq!(
                    latest.sign_out_intents().next().unwrap().1.retry_not_before,
                    220
                );
            } else {
                assert!(latest.sign_out_intents().next().is_none());
            }
        }
        assert!(store
            .admit(ISSUER, replacement.installation_id(), &admission())
            .unwrap());
    }

    #[test]
    fn near_capacity_replay_keeps_each_cooldown_and_logout_step_across_restarts() {
        let (reopen, _) = crate::keychain::test_exchange_store_fixture();
        let store = reopen();
        let original = store.ensure_issuer(ISSUER).unwrap();
        let binding = admission();
        let access = "x".repeat(1219);
        store
            .admit(ISSUER, original.installation_id(), &binding)
            .unwrap();
        store
            .finish_attempt(ISSUER, &binding, false, Some(&access))
            .unwrap();
        store.seal_sign_out(ISSUER).unwrap();
        let sign_out = "/_kodera/matrix/session/sign-out";
        let logout = "/_matrix/client/v3/logout";
        for (now, replies, expected) in [
            (
                100,
                &[(sign_out, 429)][..],
                Some((ReplayState::SignOut, 220)),
            ),
            (219, &[][..], Some((ReplayState::SignOut, 220))),
            (
                220,
                &[(sign_out, 503)][..],
                Some((ReplayState::RetryAfter(340), 0)),
            ),
            (339, &[][..], Some((ReplayState::RetryAfter(340), 0))),
            (
                340,
                &[(sign_out, 503), (logout, 429)][..],
                Some((ReplayState::Logout, 460)),
            ),
            (459, &[][..], Some((ReplayState::Logout, 460))),
            (460, &[(logout, 200)][..], None),
        ] {
            let services = NativeOidcServices {
                matrix_lifecycle: Arc::new(MatrixLifecycle {
                    store: reopen(),
                    ..Default::default()
                }),
                ..Default::default()
            };
            let slot = services.refresh_slot(ORIGIN, "example").unwrap();
            let _operation = slot.matrix_operation.lock().unwrap();
            let responses = std::cell::RefCell::new(replies.iter());
            let pending = services
                .replay_issuer_with(ISSUER, &slot, |intent, installation| {
                    assert_eq!(installation, original.installation_id());
                    sign_out::replay(
                        intent,
                        installation,
                        || now,
                        || {
                            assert_eq!(responses.borrow().as_slice().first().unwrap().0, sign_out);
                            Ok(Some((
                                Zeroizing::new("identity_fixture".into()),
                                Some(format!("{}/_kodera/matrix/session", binding.origin)),
                            )))
                        },
                        |url, bearer, _| {
                            let &(path, status) =
                                responses.borrow_mut().next().expect("unexpected replay");
                            assert_eq!(url, format!("{}{path}", binding.origin));
                            if path == logout {
                                assert_eq!(bearer, Some(access.as_str()));
                            }
                            Ok(matrix_exchange::Response {
                                status,
                                retry_after: Some(120),
                                oversized: false,
                                body: Zeroizing::default(),
                            })
                        },
                    )
                })
                .unwrap();
            assert!(responses.borrow().as_slice().is_empty());
            assert_eq!(pending, expected.is_some());
            let latest = reopen().load(ISSUER).unwrap();
            if let Some((state, deadline)) = expected {
                let latest = latest.unwrap();
                assert!(latest.intents()[0].state == state);
                assert_eq!(latest.intents()[0].retry_not_before, deadline);
            } else {
                assert!(latest.is_none());
            }
        }
    }

    #[test]
    fn scoped_clear_cancels_fallback_admitted_before_its_worker_starts() {
        use crate::gui::{DesktopWebViewBridge, INTERNAL_ASSET_ORIGIN};
        let services = one_shot_test_services(None);
        let mut bridge = DesktopWebViewBridge::new(false, None);
        bridge.native_oidc = services.clone();
        bridge.document_capability = Some("c".repeat(64));
        let sender = format!("{INTERNAL_ASSET_ORIGIN}/index.html");
        let frame = |command: &str, body: Value| {
            format!(
                "{}:0:{}:1\t{command}\n{body}",
                "a".repeat(32),
                "c".repeat(64)
            )
        };
        let command = "desktop_matrix_remember_fallback";
        let body = json!({
            "command": command, "issuer":ISSUER, "subject":"alice",
            "server_name":"chat.example.org","origin":"https://api.chat.example.org",
            "device_id":"DESKTOP","access_token":"fallback_access_fixture","refresh_token":"fallback_refresh_fixture",
        });
        let mut queued = None;
        bridge
            .handle_ipc_request_with_native_dispatch(&sender, &frame(command, body), |task| {
                queued = Some(task);
                WebViewIpcOutcome {
                    eval_scripts: vec![],
                    window_action: None,
                }
            })
            .unwrap();
        let clear = "desktop_oidc_clear_session";
        let result = bridge
            .handle_ipc_request(
                &sender,
                &frame(
                    clear,
                    json!({"command":clear,"realm":"example","issuer_origin":ORIGIN}),
                ),
            )
            .unwrap();
        assert!(result.eval_scripts[0].contains("__KODERA_IPC_RESOLVE__(1, true,"));

        let result = queued.unwrap().run();
        assert!(result.eval_scripts[0].contains("matrix_cancelled"));
        assert!(services
            .matrix_lifecycle
            .store
            .load(ISSUER)
            .unwrap()
            .is_none());
    }

    #[test]
    fn retired_grant_logout_cannot_touch_a_reused_or_unconfirmed_realm_session() {
        let grant =
            |sid, version| RedactedSessionSecret::new(&fixture_grant(sid, version)).unwrap();
        let retired = grant("shared", "old");
        assert!(!distinct_realm_sessions(&grant("shared", "new"), &retired));
        assert!(distinct_realm_sessions(&grant("separate", "new"), &retired));
        assert!(!distinct_realm_sessions(
            &RedactedSessionSecret::new("opaque_refresh_fixture").unwrap(),
            &retired
        ));
    }

    #[test]
    fn renewal_tick_becomes_due_at_twenty_hours_including_after_a_clock_rollback() {
        let exchanged_at = 3600;
        assert!(!renewal_due(exchanged_at, exchanged_at - 1));
        assert!(!renewal_due(exchanged_at, exchanged_at + 20 * 3600 - 1));
        assert!(renewal_due(exchanged_at, exchanged_at + 20 * 3600));
        assert!(renewal_due(exchanged_at, exchanged_at + 25 * 3600));
    }

    #[test]
    fn core_advertisement_is_bound_to_the_current_tenant_realm_and_exact_origin() {
        let url = "https://api.acme.example.org/_kodera/matrix/session";
        for (realm, advertised, matches) in [
            ("example", Some(url), true),
            ("different", Some(url), false),
            ("example", None, false),
            (
                "example",
                Some("https://acme.example.org.evil.test/_kodera/matrix/session"),
                false,
            ),
            (
                "example",
                Some("https://api.acme.example.org/_kodera/matrix/session?redirect=y"),
                false,
            ),
        ] {
            let response = matrix_exchange::Response {
                status: 200,
                retry_after: None,
                oversized: false,
                body: Zeroizing::new(
                    json!({
                        "id": TENANT, "slug": "acme", "realm": realm,
                        "matrix_session_exchange_url": advertised,
                    })
                    .to_string()
                    .into_bytes(),
                ),
            };
            assert_eq!(
                advertised_exchange_url(&response, TENANT, "example", "acme.example.org")
                    .unwrap()
                    .as_deref(),
                matches.then_some(url)
            );
        }
    }

    #[test]
    fn another_subjects_fresh_identity_cannot_authorize_retired_account_sign_out() {
        let id = || {
            OneShotIdToken(
                Some(Zeroizing::new("identity_fixture".into())),
                "bob".into(),
            )
        };
        assert_eq!(
            checked_id(id(), "alice").unwrap_err(),
            "matrix_other_person"
        );
        assert!(checked_id(id(), "bob").is_ok());
        let oversized = OneShotIdToken(Some(Zeroizing::new("x".repeat(8193))), "alice".into());
        assert_eq!(
            checked_id(oversized, "alice").unwrap_err(),
            "matrix_unauthenticated"
        );
    }

    #[test]
    fn a_refresh_rotated_after_local_wipe_is_revoked_without_touching_replacement_sign_in() {
        struct Http {
            entered: mpsc::Sender<()>,
            release: Mutex<mpsc::Receiver<()>>,
            revoked: AtomicBool,
        }
        impl NativeOidcHttpClient for Http {
            fn post_form(&self, url: &str, body: &str) -> NativeResult<NativeOidcHttpResponse> {
                if url.ends_with("/logout") {
                    assert!(body.contains(&format!(
                        "refresh_token={}",
                        fixture_grant("retired-sid", "successor")
                    )));
                    self.revoked.store(true, Ordering::SeqCst);
                    return Ok(NativeOidcHttpResponse {
                        status: 204,
                        body: Zeroizing::default(),
                    });
                }
                assert!(body.contains(&format!(
                    "refresh_token={}",
                    fixture_grant("retired-sid", "predecessor")
                )));
                self.entered.send(()).unwrap();
                self.release
                    .lock()
                    .unwrap()
                    .recv_timeout(Duration::from_secs(3))
                    .unwrap();
                let access = format!(
                    "e30.{}.c2ln",
                    base64url(json!({"iss":ISSUER,"sub":"alice"}).to_string().as_bytes())
                );
                Ok(NativeOidcHttpResponse {
                    status: 200,
                    body: Zeroizing::new(
                        json!({
                            "access_token":access, "expires_in":300,
                            "refresh_token":fixture_grant("retired-sid", "successor")
                        })
                        .to_string()
                        .into_bytes(),
                    ),
                })
            }
        }
        let (entered, observed) = mpsc::channel();
        let (release, proceed) = mpsc::channel();
        let http = Arc::new(Http {
            entered,
            release: Mutex::new(proceed),
            revoked: AtomicBool::new(false),
        });
        let mut services = one_shot_test_services(None);
        services.http = http.clone();
        let coordinates = credential_slot(ORIGIN, "example");
        seed_refresh_slot(
            &services,
            &coordinates,
            &fixture_grant("retired-sid", "predecessor"),
        );

        let refreshing = services.clone();
        let worker =
            std::thread::spawn(move || refreshing.force_refresh_for_exchange(ORIGIN, "example", 0));
        observed.recv_timeout(Duration::from_secs(3)).unwrap();
        let body = json!({"realm":"example","issuer_origin":ORIGIN}).to_string();
        let fence = services.fence_matrix_clear(&body).unwrap();
        services.prepare_clear_session(&body).unwrap();
        services.retire_matrix_issuer(ORIGIN, "example").unwrap();
        drop(fence);
        assert!(read_refresh_slot(&services, &coordinates).is_none());
        let slot = services.refresh_slot(ORIGIN, "example").unwrap();
        assert_eq!(
            services.before_matrix_exchange(ISSUER, &slot),
            Err("matrix_retry_later")
        );
        seed_refresh_slot(
            &services,
            &coordinates,
            &fixture_grant("replacement-sid", "initial"),
        );
        release.send(()).unwrap();
        assert_eq!(worker.join().unwrap().unwrap_err(), "oidc_cancelled");
        services.before_matrix_exchange(ISSUER, &slot).unwrap();
        assert!(http.revoked.load(Ordering::SeqCst));
        assert_eq!(
            read_refresh_slot(&services, &coordinates).as_deref(),
            Some(fixture_grant("replacement-sid", "initial").as_str())
        );
    }
}
