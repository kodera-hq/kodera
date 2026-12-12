use super::*;
use crate::{
    keychain::{
        canonical_exchange_issuer, valid_homeserver_origin, valid_tenant_id, IntentBinding,
        IssuerExchangeStore, MatrixSignOutIntent, ReplayState,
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

pub(super) struct MatrixLifecycle {
    pub(super) store: IssuerExchangeStore,
    clearing: Arc<Mutex<BTreeMap<String, usize>>>,
    failed_seals: Mutex<BTreeSet<String>>,
    detached: Mutex<BTreeMap<String, Vec<RedactedSessionSecret>>>,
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
        let mut detached = self.detached.lock().map_err(|_| "oidc_keychain")?;
        if let Some(grant) = detached.get_mut(issuer).and_then(|grants| {
            grants.iter_mut().find(|grant| {
                constant_time_equal(
                    grant.expose_for_keychain_write().as_bytes(),
                    predecessor.expose_for_keychain_write().as_bytes(),
                )
            })
        }) {
            *grant = RedactedSessionSecret::new(successor).map_err(|_| "oidc_invalid_refresh")?;
            return Ok(true);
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
        let mut failed = matrix.failed_seals.lock().map_err(|_| "matrix_storage")?;
        if sealed.is_err() {
            failed.insert(issuer.clone());
        } else {
            failed.remove(&issuer);
        }
        drop(failed);

        let (org, user) = credential_slot(origin, realm);
        let mut store = self.keychain.lock().map_err(|_| "oidc_keychain")?;
        let grant = store.load_credential_secret(KeychainSecretKind::OidcRefresh, &org, &user);
        if let Ok(Some((_, grant))) = &grant {
            let mut detached = matrix.detached.lock().map_err(|_| "oidc_keychain")?;
            detached.entry(issuer).or_default().push(grant.clone());
        }
        let deleted = store.delete_credential(KeychainSecretKind::OidcRefresh, &org, &user);
        slot.revision.fetch_add(1, Ordering::SeqCst);
        slot.clear_epoch.fetch_add(1, Ordering::SeqCst);
        drop(store);
        if grant.is_err() || deleted.is_err() {
            return Err("oidc_keychain".into());
        }
        sealed.map(|_| ()).map_err(|_| "matrix_storage".into())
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

    fn revoke_detached(&self, issuer: &str, slot: &RefreshSlot) -> MatrixResult<()> {
        let matrix = &self.matrix_lifecycle;
        // A browser sign-in can reuse the same realm session. Serialize against its
        // authorization and check the new grant before logging out a retired session.
        let Ok(_transition) = slot.realm_transition.try_lock() else {
            return Ok(());
        };
        let mut grants = matrix
            .detached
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
            matrix
                .detached
                .lock()
                .map_err(|_| "matrix_storage")?
                .insert(issuer.into(), grants);
        }
        Ok(())
    }

    fn replay_issuer(&self, issuer: &str, slot: &RefreshSlot) -> MatrixResult<bool> {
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
        if failed || store.blocked(issuer).map_err(|_| "matrix_storage")? {
            store.seal_sign_out(issuer).map_err(|_| "matrix_storage")?;
            matrix
                .failed_seals
                .lock()
                .map_err(|_| "matrix_storage")?
                .remove(issuer);
            if let Some(entry) = store.load(issuer).map_err(|_| "matrix_storage")? {
                for intent in entry.intents() {
                    let evaluate = |intent| {
                        sign_out::replay(
                            intent,
                            entry.installation_id(),
                            unix_time,
                            || self.replay_grant(issuer, &intent.binding),
                            http::post,
                        )
                    };
                    let state = match evaluate(intent) {
                        Ok(Replay::Done) => None,
                        Ok(Replay::Pending(state)) => Some(state),
                        Err(_) => continue,
                    };
                    if state == Some(intent.state) {
                        continue;
                    }
                    store
                        .update_intent(issuer, &intent.binding, state)
                        .map_err(|_| "matrix_storage")?;
                    if state == Some(ReplayState::Logout) {
                        let mut downgraded = intent.clone();
                        downgraded.state = ReplayState::Logout;
                        if matches!(evaluate(&downgraded), Ok(Replay::Done)) {
                            store
                                .update_intent(issuer, &intent.binding, None)
                                .map_err(|_| "matrix_storage")?;
                        }
                    }
                }
                if store
                    .load(issuer)
                    .map_err(|_| "matrix_storage")?
                    .is_some_and(|entry| !entry.intents().is_empty())
                {
                    return Ok(true);
                }
            }
            self.revoke_detached(issuer, slot)?;
            store
                .finish_sign_out(issuer)
                .map_err(|_| "matrix_storage")?;
        } else {
            self.revoke_detached(issuer, slot)?;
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
        )?;
        let _operation = runtime.reserve_issuer()?;
        let store = &self.matrix_lifecycle.store;
        if store.blocked(&issuer).map_err(|_| "matrix_storage")? {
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
        let mut issuers: BTreeSet<_> = matrix
            .store
            .issuers()
            .map_err(|_| "matrix_storage")?
            .into_iter()
            .filter(|(_, pending)| include_active || *pending)
            .map(|(issuer, _)| issuer)
            .collect();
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
            issuers.extend(
                matrix
                    .detached
                    .lock()
                    .map_err(|_| "matrix_storage")?
                    .keys()
                    .cloned(),
            );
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
        let Some(entry) = store.load(issuer).map_err(|_| "matrix_storage")? else {
            return Ok(());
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
    use std::sync::mpsc;

    const ORIGIN: &str = "https://auth.kodera.io";
    const ISSUER: &str = "https://auth.kodera.io/realms/example";
    const TENANT: &str = "ba360b5e-14e4-4a64-a8f2-4c070e372684";

    fn fixture_grant(sid: &str, version: &str) -> String {
        format!(
            "e30.{}.c2ln",
            base64url(json!({"sid":sid,"version":version}).to_string().as_bytes())
        )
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
