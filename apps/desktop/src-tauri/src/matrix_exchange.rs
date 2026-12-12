//! Host-owned messaging sessions. The release gate precedes all credential and storage work.
use crate::keychain::{
    canonical_exchange_issuer, valid_homeserver_origin, ExchangeMatrixSession, IntentBinding,
    IssuerExchangeStore, KeychainError,
};
use std::{
    collections::{BTreeMap, BTreeSet},
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};
use zeroize::Zeroizing;

pub(crate) mod sign_out;

pub const MATRIX_SESSION_EXCHANGE_COMPILED_ON: bool = true;
const PATH: &str = "/_kodera/matrix/session";
const MAX_RESPONSE: usize = 32 * 1024;
type Result<T> = std::result::Result<T, &'static str>;

pub(crate) fn exchange_origin(url: &str, server: &str) -> Option<String> {
    kodera_rs::validate_docs_host(server).ok()?;
    let origin = url.strip_suffix(PATH)?;
    valid_homeserver_origin(origin, server).then(|| origin.to_owned())
}

pub(crate) struct Response {
    pub status: u16,
    pub retry_after: Option<u64>,
    pub body: Zeroizing<Vec<u8>>,
    pub oversized: bool,
}
/// Each call obtains and consumes a new one-shot credential; implementations check its subject.
pub(crate) trait Runtime {
    fn fresh_id(&self, subject: &str) -> Result<Zeroizing<String>>;
    fn post(&self, url: &str, bearer: Option<&str>, body: &str) -> Result<Response>;
    fn reserve_issuer(&self) -> Result<impl Drop>;

    fn fresh_exchange_id(&self, request: &Request<'_>) -> Result<Option<Zeroizing<String>>> {
        self.fresh_id(request.subject).map(Some)
    }
    fn post_exchange(
        &self,
        url: &str,
        bearer: &str,
        body: &str,
        before_send: impl FnOnce() -> Result<()>,
        received_access: impl FnOnce(&str),
    ) -> Result<Response> {
        let _ = received_access;
        before_send()?;
        self.post(url, Some(bearer), body)
    }
    fn wait(&self, seconds: u64, jitter: bool) -> Result<()>;
    fn current(&self) -> bool;
    fn check_cooldown(&self) -> Result<()>;
    fn hold(&self, seconds: u64, problem: &'static str) -> Result<()>;
    fn clear_cooldown(&self) -> Result<()>;
}

pub(crate) trait Store {
    fn installation(&self, issuer: &str) -> Result<Zeroizing<String>>;
    fn persist(&self, issuer: &str, session: ExchangeMatrixSession) -> Result<()>;
    fn admit(&self, _: &str, _: &str, _: &IntentBinding) -> Result<bool> {
        Ok(false)
    }
    fn finish_attempt(&self, _: &str, _: &IntentBinding, _: bool, _: Option<&str>) -> Result<()> {
        Ok(())
    }
    fn complete_exchange(
        &self,
        issuer: &str,
        _: &IntentBinding,
        session: ExchangeMatrixSession,
    ) -> Result<()> {
        self.persist(issuer, session)
    }
    fn existing_device(&self, issuer: &str, server: &str, user: &str) -> Result<Option<String>>;
    fn delete(&self, issuer: &str, server: &str, user: &str) -> Result<()>;
}
impl Store for IssuerExchangeStore {
    fn admit(&self, issuer: &str, installation: &str, binding: &IntentBinding) -> Result<bool> {
        self.admit(issuer, installation, binding)
            .map_err(|_| "matrix_storage")
    }
    fn finish_attempt(
        &self,
        issuer: &str,
        binding: &IntentBinding,
        remove: bool,
        access: Option<&str>,
    ) -> Result<()> {
        self.finish_attempt(issuer, binding, remove, access)
            .map_err(|_| "matrix_storage")
    }
    fn complete_exchange(
        &self,
        issuer: &str,
        binding: &IntentBinding,
        session: ExchangeMatrixSession,
    ) -> Result<()> {
        self.complete_exchange(issuer, binding, session)
            .map_err(|_| "matrix_storage")
    }
    fn existing_device(&self, issuer: &str, server: &str, user: &str) -> Result<Option<String>> {
        Ok(self
            .load(issuer)
            .map_err(|_| "matrix_storage")?
            .and_then(|entry| {
                entry
                    .session(server, user)
                    .map(|session| session.device_id().to_owned())
            }))
    }
    fn installation(&self, issuer: &str) -> Result<Zeroizing<String>> {
        self.ensure_issuer(issuer)
            .map(|entry| Zeroizing::new(entry.installation_id().to_owned()))
            .map_err(|_| "matrix_storage")
    }
    fn persist(&self, issuer: &str, session: ExchangeMatrixSession) -> Result<()> {
        self.store_session(issuer, session)
            .map_err(|_| "matrix_storage")
    }
    fn delete(&self, issuer: &str, server: &str, user: &str) -> Result<()> {
        self.archive_ended_session(issuer, server, user)
            .map_err(|_| "matrix_storage")
    }
}

pub(crate) enum Outcome {
    Disabled,
    Unavailable,
    Ready(Bootstrap),
}
/// Only the short-lived messaging credential crosses IPC. Refresh remains host-owned.
pub(crate) struct Bootstrap {
    pub base_url: String,
    pub user_id: String,
    pub device_id: String,
    pub access_token: Zeroizing<String>,
}
// Credentials decode directly into a single preallocated, zeroizing destination. The input
// and every decoded field remain zeroizing; no general JSON parser scratch sees secrets.
fn string_end(body: &[u8], at: &mut usize) -> Option<(usize, usize)> {
    if body.get(*at) != Some(&b'"') {
        return None;
    }
    let start = *at + 1;
    *at += 1;
    while let Some(&byte) = body.get(*at) {
        *at += 1;
        match byte {
            b'"' => return Some((start, *at - 1)),
            b'\\' => {
                body.get(*at)?;
                *at += 1;
            }
            _ => {}
        }
    }
    None
}
fn json_string(body: &[u8], at: &mut usize) -> Option<Zeroizing<String>> {
    let (start, end) = string_end(body, at)?;
    let raw = body.get(start..end)?;
    if raw.len() > MAX_RESPONSE {
        return None;
    }
    let mut out = Zeroizing::new(String::with_capacity(raw.len()));
    let mut pos = 0;
    fn hex(raw: &[u8], pos: &mut usize) -> Option<u32> {
        let mut value = 0;
        for _ in 0..4 {
            let byte = *raw.get(*pos)?;
            *pos += 1;
            value = value * 16 + (byte as char).to_digit(16)?;
        }
        Some(value)
    }
    while pos < raw.len() {
        match raw[pos] {
            0..=0x1f => return None,
            b'\\' => {
                pos += 1;
                let escape = *raw.get(pos)?;
                pos += 1;
                out.push(match escape {
                    b'"' => '"',
                    b'\\' => '\\',
                    b'/' => '/',
                    b'b' => '\x08',
                    b'f' => '\x0c',
                    b'n' => '\n',
                    b'r' => '\r',
                    b't' => '\t',
                    b'u' => {
                        let first = hex(raw, &mut pos)?;
                        let scalar = if (0xd800..=0xdbff).contains(&first) {
                            if raw.get(pos..pos + 2)? != b"\\u" {
                                return None;
                            }
                            pos += 2;
                            let second = hex(raw, &mut pos)?;
                            if !(0xdc00..=0xdfff).contains(&second) {
                                return None;
                            }
                            0x10000 + ((first - 0xd800) << 10) + second - 0xdc00
                        } else {
                            first
                        };
                        char::from_u32(scalar)?
                    }
                    _ => return None,
                });
            }
            _ => {
                let start = pos;
                while pos < raw.len() && raw[pos] != b'\\' && raw[pos] >= 0x20 {
                    pos += 1;
                }
                out.push_str(std::str::from_utf8(&raw[start..pos]).ok()?);
            }
        }
    }
    Some(out)
}
#[derive(Default)]
struct SessionFields {
    user_id: Option<Zeroizing<String>>,
    device_id: Option<Zeroizing<String>>,
    access_token: Option<Zeroizing<String>>,
    refresh_token: Option<Zeroizing<String>>,
    expires_in_ms: Option<u64>,
}
impl SessionFields {
    fn parse(body: &[u8], refresh: bool) -> Result<Self> {
        fn whitespace(body: &[u8], at: &mut usize) {
            while body
                .get(*at)
                .is_some_and(|b| matches!(b, b' ' | b'\t' | b'\n' | b'\r'))
            {
                *at += 1;
            }
        }
        fn take(body: &[u8], at: &mut usize, byte: u8) -> Result<()> {
            whitespace(body, at);
            if body.get(*at) != Some(&byte) {
                return Err("matrix_protocol");
            }
            *at += 1;
            Ok(())
        }
        if body.len() > MAX_RESPONSE {
            return Err("matrix_protocol");
        }
        let mut at = 0;
        let mut fields = Self::default();
        let mut seen = 0u8;
        take(body, &mut at, b'{')?;
        loop {
            whitespace(body, &mut at);
            let key = json_string(body, &mut at).ok_or("matrix_protocol")?;
            take(body, &mut at, b':')?;
            whitespace(body, &mut at);
            let bit = match key.as_str() {
                "user_id" if !refresh => 1,
                "device_id" if !refresh => 2,
                "access_token" => 4,
                "refresh_token" => 8,
                "expires_in_ms" => 16,
                _ => return Err("matrix_protocol"),
            };
            if seen & bit != 0 {
                return Err("matrix_protocol");
            }
            seen |= bit;
            if bit == 16 {
                let start = at;
                while body.get(at).is_some_and(u8::is_ascii_digit) {
                    at += 1;
                }
                if at == start || (at > start + 1 && body[start] == b'0') {
                    return Err("matrix_protocol");
                }
                fields.expires_in_ms = Some(
                    std::str::from_utf8(&body[start..at])
                        .ok()
                        .and_then(|s| s.parse().ok())
                        .ok_or("matrix_protocol")?,
                );
            } else if refresh && bit == 8 && body.get(at..at + 4) == Some(b"null") {
                at += 4;
            } else {
                let value = json_string(body, &mut at).ok_or("matrix_protocol")?;
                match bit {
                    1 => fields.user_id = Some(value),
                    2 => fields.device_id = Some(value),
                    4 => fields.access_token = Some(value),
                    8 => fields.refresh_token = Some(value),
                    _ => unreachable!(),
                }
            }
            whitespace(body, &mut at);
            match body.get(at) {
                Some(b',') => at += 1,
                Some(b'}') => {
                    at += 1;
                    break;
                }
                _ => return Err("matrix_protocol"),
            }
        }
        whitespace(body, &mut at);
        let required = if refresh { 20 } else { 31 };
        if at != body.len() || seen & required != required {
            return Err("matrix_protocol");
        }
        Ok(fields)
    }
}
struct Session {
    user_id: Zeroizing<String>,
    device_id: Zeroizing<String>,
    access_token: Zeroizing<String>,
    refresh_token: Zeroizing<String>,
    expires_in_ms: u64,
}
impl Session {
    fn parse(body: &[u8]) -> Result<Self> {
        let fields = SessionFields::parse(body, false)?;
        Ok(Self {
            user_id: fields.user_id.ok_or("matrix_protocol")?,
            device_id: fields.device_id.ok_or("matrix_protocol")?,
            access_token: fields.access_token.ok_or("matrix_protocol")?,
            refresh_token: fields.refresh_token.ok_or("matrix_protocol")?,
            expires_in_ms: fields.expires_in_ms.ok_or("matrix_protocol")?,
        })
    }
}

pub(crate) type SessionKey = (String, String, String);
pub(crate) type CooldownStamp = (u64, u64);
type Cooldown = (Instant, &'static str);
#[derive(Default)]
pub(crate) struct SessionSlot {
    busy: std::sync::atomic::AtomicBool,
}
pub(crate) struct SessionSlotGuard {
    slot: Arc<SessionSlot>,
}
impl SessionSlot {
    pub(crate) fn try_acquire(self: &Arc<Self>) -> Option<SessionSlotGuard> {
        self.busy
            .compare_exchange(
                false,
                true,
                std::sync::atomic::Ordering::Acquire,
                std::sync::atomic::Ordering::Relaxed,
            )
            .ok()
            .map(|_| SessionSlotGuard { slot: self.clone() })
    }
}
impl Drop for SessionSlotGuard {
    fn drop(&mut self) {
        self.slot
            .busy
            .store(false, std::sync::atomic::Ordering::Release);
    }
}
/// Locks are scoped to one account. Cooldowns belong to the coordinator across calls.
#[derive(Default)]
pub(crate) struct SessionCoordinator {
    state: Mutex<SessionState>,
}

#[derive(Default)]
struct SessionState {
    locks: BTreeMap<SessionKey, Arc<SessionSlot>>,
    holds: BTreeMap<SessionKey, Cooldown>,
    issuer_generations: BTreeMap<String, u64>,
    global_generation: u64,
}

impl SessionState {
    fn stamp(&self, issuer: &str) -> CooldownStamp {
        (
            self.global_generation,
            self.issuer_generations.get(issuer).copied().unwrap_or(0),
        )
    }

    fn expire_holds(&mut self, now: Instant) {
        self.holds.retain(|_, (until, _)| *until > now);
    }

    fn prune_idle(&mut self, now: Instant) {
        self.expire_holds(now);
        self.locks.retain(|_, slot| Arc::strong_count(slot) > 1);
        if self.issuer_generations.is_empty() {
            return;
        }
        let live_issuers: BTreeSet<_> = self
            .holds
            .keys()
            .chain(self.locks.keys())
            .map(|key| key.0.as_str())
            .collect();
        self.issuer_generations
            .retain(|issuer, _| live_issuers.contains(issuer.as_str()));
    }
}

impl SessionCoordinator {
    pub(crate) fn invalidate(&self) {
        if let Ok(mut state) = self.state.lock() {
            state.global_generation = state.global_generation.wrapping_add(1);
            state.holds.clear();
            state.issuer_generations.clear();
        }
    }

    pub(crate) fn stamp(&self, issuer: &str) -> Result<CooldownStamp> {
        Ok(self
            .state
            .lock()
            .map_err(|_| "matrix_storage")?
            .stamp(issuer))
    }

    pub(crate) fn invalidate_issuer(&self, issuer: &str) -> Result<()> {
        let mut state = self.state.lock().map_err(|_| "matrix_storage")?;
        state.prune_idle(Instant::now());
        let has_hold = state.holds.keys().any(|key| key.0 == issuer);
        let in_use = state
            .locks
            .iter()
            .any(|(key, slot)| key.0 == issuer && Arc::strong_count(slot) > 1);
        if has_hold || in_use {
            let generation = state
                .issuer_generations
                .entry(issuer.to_owned())
                .or_default();
            *generation = generation.wrapping_add(1);
            state.holds.retain(|key, _| key.0 != issuer);
        }
        Ok(())
    }

    pub(crate) fn clear(&self, key: &SessionKey, stamp: CooldownStamp) -> Result<()> {
        let mut state = self.state.lock().map_err(|_| "matrix_storage")?;
        if state.stamp(&key.0) == stamp {
            state.holds.remove(key);
        }
        Ok(())
    }

    pub(crate) fn slot(&self, key: &SessionKey) -> Result<Arc<SessionSlot>> {
        let mut state = self.state.lock().map_err(|_| "matrix_storage")?;
        state.prune_idle(Instant::now());
        Ok(state.locks.entry(key.clone()).or_default().clone())
    }

    pub(crate) fn prune_idle(&self) {
        if let Ok(mut state) = self.state.lock() {
            state.prune_idle(Instant::now());
        }
    }

    pub(crate) fn check(&self, key: &SessionKey, stamp: CooldownStamp, now: Instant) -> Result<()> {
        let mut state = self.state.lock().map_err(|_| "matrix_storage")?;
        if state.stamp(&key.0) != stamp {
            return Err("matrix_cancelled");
        }
        state.expire_holds(now);
        match state.holds.get(key) {
            Some((_, problem)) => Err(*problem),
            None => Ok(()),
        }
    }

    pub(crate) fn hold(
        &self,
        key: &SessionKey,
        stamp: CooldownStamp,
        now: Instant,
        seconds: u64,
        problem: &'static str,
    ) -> Result<()> {
        // Bound representable deadlines, never the server's ordinary day-long cooldown.
        let until = now
            .checked_add(Duration::from_secs(seconds.min(315_360_000)))
            .ok_or("matrix_retry_later")?;
        let mut state = self.state.lock().map_err(|_| "matrix_storage")?;
        if state.stamp(&key.0) != stamp {
            return Err("matrix_cancelled");
        }
        state.expire_holds(now);
        state.holds.insert(key.clone(), (until, problem));
        Ok(())
    }

    #[cfg(test)]
    pub(crate) fn issuer_generation_count(&self) -> usize {
        self.state.lock().unwrap().issuer_generations.len()
    }
}
fn retry_wait(
    runtime: &impl Runtime,
    seconds: u64,
    jitter: bool,
    spent: &mut u64,
    problem: &'static str,
) -> Result<()> {
    runtime.hold(seconds, problem)?;
    let bound = seconds.saturating_mul(if jitter { 1200 } else { 1000 });
    if spent.saturating_add(bound) > 130_000 {
        return Err(problem);
    }
    *spent += bound;
    runtime.wait(seconds, jitter)
}
fn secret_valid(raw: &str) -> bool {
    !raw.is_empty() && raw.len() <= 8192 && raw.bytes().all(|b| (0x21..=0x7e).contains(&b))
}
fn non_issuing_status(status: u16) -> bool {
    matches!(
        status,
        400 | 401 | 403 | 404 | 405 | 409 | 410 | 413 | 415 | 422 | 431
    )
}

fn device_valid(raw: &str) -> bool {
    raw.len() == 29
        && raw.starts_with("KDR")
        && raw.as_bytes()[3..]
            .iter()
            .all(|b| b.is_ascii_uppercase() || (b'2'..=b'7').contains(b))
}
// Read top-level strings from the bounded input, retaining access even if the tail is truncated.
fn issued_access(body: &[u8]) -> Option<Zeroizing<String>> {
    let (mut depth, mut at) = (0usize, 0usize);
    let mut access = None;
    while let Some(&byte) = body.get(at) {
        match byte {
            b'{' | b'[' => {
                depth += 1;
                at += 1;
            }
            b'}' | b']' => {
                depth = depth.saturating_sub(1);
                at += 1;
            }
            b'"' => {
                let Some(value) = json_string(body, &mut at) else {
                    continue;
                };
                if depth == 1 && value.as_str() == "access_token" {
                    while body.get(at).is_some_and(u8::is_ascii_whitespace) {
                        at += 1;
                    }
                    if body.get(at) != Some(&b':') {
                        continue;
                    }
                    at += 1;
                    while body.get(at).is_some_and(u8::is_ascii_whitespace) {
                        at += 1;
                    }
                    if body.get(at) != Some(&b'"') {
                        continue;
                    }
                    let Some(value) = json_string(body, &mut at) else {
                        continue;
                    };
                    if secret_valid(&value) {
                        access = Some(value);
                    }
                }
            }
            _ => at += 1,
        }
    }
    access
}

fn revoke(runtime: &impl Runtime, origin: &str, access: Option<&str>) {
    if let Some(access) = access {
        let _ = runtime.post(
            &format!("{origin}/_matrix/client/v3/logout"),
            Some(access),
            "{}",
        );
    }
}

pub(crate) fn unix_time() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

pub(crate) const REEXCHANGE_AGE: u64 = 20 * 3600;

pub(crate) struct Request<'a> {
    pub url: Option<&'a str>,
    pub server: &'a str,
    pub issuer: &'a str,
    pub subject: &'a str,
    pub tenant_id: Option<&'a str>,
    pub renewal_of: Option<&'a str>,
}

pub(crate) fn exchange_with_gate(
    enabled: bool,
    request: &Request<'_>,
    runtime: &impl Runtime,
    store: &impl Store,
) -> Result<Outcome> {
    if !enabled {
        return Ok(Outcome::Disabled);
    }
    let Some(origin) = request
        .url
        .and_then(|url| exchange_origin(url, request.server))
    else {
        return Ok(Outcome::Unavailable);
    };
    let issuer = canonical_exchange_issuer(request.issuer).map_err(|_| "matrix_invalid_args")?;
    let user = format!("@{}:{}", request.subject, request.server);
    runtime.check_cooldown()?;
    let installation = {
        let _issuer = runtime.reserve_issuer()?;
        let installation = store.installation(&issuer)?;
        if request
            .renewal_of
            .is_some_and(|expected| expected != installation.as_str())
        {
            return Err("matrix_cancelled");
        }
        installation
    };
    let binding = IntentBinding {
        subject: request.subject.into(),
        server: request.server.into(),
        origin: origin.clone(),
        tenant_id: request.tenant_id.map(str::to_owned),
        fallback_device: None,
    };
    let mut spent = 0;
    let body = Zeroizing::new(format!(
        "{{\"installation_id\":\"{}\",\"role\":\"app\",\"initial_device_display_name\":\"Kodera Desktop\"}}", installation.as_str()));
    let (mut unavailable, mut not_ready, mut unauthorized, mut limited) = (0, 0, 0, 0);
    // Also bound alternating status sequences; exhausting this budget never permits fallback.
    for _ in 0..12 {
        if !runtime.current() {
            return Err("matrix_cancelled");
        }
        let issuer_guard = runtime.reserve_issuer()?;
        let Some(id) = runtime.fresh_exchange_id(request)? else {
            return Ok(Outcome::Unavailable);
        };
        if !secret_valid(&id) {
            return Err("matrix_unauthenticated");
        }
        let mut admission = None;
        let mut sent = false;
        let response = runtime.post_exchange(
            request.url.expect("validated exchange address"),
            &id,
            &body,
            || {
                if !runtime.current() {
                    return Err("matrix_cancelled");
                }
                admission = Some(store.admit(&issuer, &installation, &binding)?);
                if !runtime.current() {
                    return Err("matrix_cancelled");
                }
                sent = true;
                Ok(())
            },
            |access| {
                // A failed transfer can still contain an issued credential.
                let _ = store.finish_attempt(&issuer, &binding, false, Some(access));
            },
        );
        drop(id);
        if let Some(created) = admission {
            let remove = created
                && (!sent
                    || response
                        .as_ref()
                        .is_ok_and(|reply| non_issuing_status(reply.status)));
            let access = response
                .as_ref()
                .ok()
                .filter(|reply| reply.status == 200)
                .and_then(|reply| issued_access(&reply.body));
            store.finish_attempt(
                &issuer,
                &binding,
                remove,
                access.as_ref().map(|secret| secret.as_str()),
            )?;
        }
        let response = response?;
        if response.status != 200 {
            drop(issuer_guard);
        }
        if let Some(seconds) = response
            .retry_after
            .filter(|seconds| response.status != 200 && *seconds > 75)
        {
            let problem = if response.status == 429 {
                "matrix_rate_limited"
            } else {
                "matrix_retry_later"
            };
            runtime.hold(seconds, problem)?;
            if matches!(response.status, 409 | 429 | 502..=504) {
                return Err(problem);
            }
        }
        if !matches!(response.status, 502..=504) {
            unavailable = 0;
        }
        if response.status != 401 {
            unauthorized = 0;
        }
        if response.status != 429 {
            limited = 0;
        }
        match response.status {
            200 => {
                let access = issued_access(&response.body);
                let validated = (|| {
                    if response.oversized || response.body.len() > MAX_RESPONSE {
                        return Err("matrix_protocol");
                    }
                    let session = Session::parse(&response.body)?;
                    if *session.user_id != user {
                        return Err("matrix_other_person");
                    }
                    if !device_valid(&session.device_id)
                        || !secret_valid(&session.access_token)
                        || !secret_valid(&session.refresh_token)
                        || session.expires_in_ms == 0
                    {
                        return Err("matrix_protocol");
                    }
                    if !runtime.current() {
                        return Err("matrix_cancelled");
                    }
                    let mut stored = ExchangeMatrixSession::new(
                        request.server,
                        &origin,
                        &session.user_id,
                        &session.device_id,
                        &installation,
                        &session.access_token,
                        &session.refresh_token,
                    )
                    .map_err(|_| "matrix_protocol")?;
                    if store
                        .existing_device(&issuer, request.server, &session.user_id)?
                        .is_some_and(|device| device != *session.device_id)
                    {
                        return Err("matrix_protocol");
                    }
                    stored.bind_exchange(request.tenant_id, unix_time());
                    store.complete_exchange(&issuer, &binding, stored)?;
                    runtime.clear_cooldown()?;
                    Ok(Outcome::Ready(Bootstrap {
                        base_url: origin.clone(),
                        user_id: user.clone(),
                        device_id: session.device_id.to_string(),
                        access_token: session.access_token,
                    }))
                })();
                if matches!(validated, Err("matrix_protocol" | "matrix_other_person")) {
                    revoke(runtime, &origin, access.as_deref().map(String::as_str));
                }
                return validated;
            }
            300..=399 | 404 | 405 => return Ok(Outcome::Unavailable),
            409 => {
                not_ready += 1;
                if not_ready == 2 {
                    return Ok(Outcome::Unavailable);
                }
                retry_wait(
                    runtime,
                    response.retry_after.unwrap_or(30).max(1),
                    false,
                    &mut spent,
                    "matrix_retry_later",
                )?;
            }
            502..=504 => {
                unavailable += 1;
                if unavailable == 4 {
                    return Ok(Outcome::Unavailable);
                }
                retry_wait(
                    runtime,
                    response
                        .retry_after
                        .unwrap_or(15)
                        .max((15u64 << (unavailable - 1)).min(60)),
                    true,
                    &mut spent,
                    "matrix_retry_later",
                )?;
            }
            429 => {
                let delay = response.retry_after.unwrap_or(30).max(1);
                runtime.hold(delay, "matrix_rate_limited")?;
                limited += 1;
                if limited == 4 {
                    return Err("matrix_rate_limited");
                }
                retry_wait(runtime, delay, false, &mut spent, "matrix_rate_limited")?;
            }
            401 => {
                unauthorized += 1;
                if unauthorized == 2 {
                    return Err("matrix_unauthenticated");
                }
            }
            403 => {
                if !runtime.current() {
                    return Err("matrix_cancelled");
                }
                store.delete(&issuer, request.server, &user)?;
                return Err("matrix_access_ended");
            }
            _ => return Err("matrix_refused"),
        }
    }
    Err("matrix_retry_later")
}

pub(crate) fn post_refresh(
    runtime: &impl Runtime,
    origin: &str,
    refresh: &str,
) -> Result<Response> {
    let mut body = Zeroizing::new(vec![0; 16384]);
    let length = {
        let mut writer = std::io::Cursor::new(body.as_mut_slice());
        serde_json::to_writer(
            &mut writer,
            &std::collections::BTreeMap::from([("refresh_token", refresh)]),
        )
        .map_err(|_| "matrix_protocol")?;
        writer.position() as usize
    };
    body.truncate(length);
    runtime.post(
        &format!("{origin}/_matrix/client/v3/refresh"),
        None,
        std::str::from_utf8(&body).map_err(|_| "matrix_protocol")?,
    )
}

pub(crate) fn rotated_tokens(
    response: &Response,
) -> Result<(Zeroizing<String>, Option<Zeroizing<String>>)> {
    if response.oversized || response.body.len() > MAX_RESPONSE {
        return Err("matrix_protocol");
    }
    let next = SessionFields::parse(&response.body, true)?;
    let access = next.access_token.ok_or("matrix_protocol")?;
    if !secret_valid(&access)
        || next
            .refresh_token
            .as_ref()
            .is_some_and(|token| !secret_valid(token))
        || next.expires_in_ms == Some(0)
    {
        return Err("matrix_protocol");
    }
    Ok((access, next.refresh_token))
}

/// The host is the sole owner of the refresh chain. A refused chain re-exchanges silently.
pub(crate) fn refresh_with_gate(
    enabled: bool,
    request: &Request<'_>,
    runtime: &impl Runtime,
    store: &IssuerExchangeStore,
) -> Result<Outcome> {
    if !enabled {
        return Ok(Outcome::Disabled);
    }
    runtime.check_cooldown()?;
    let origin = request
        .url
        .and_then(|url| exchange_origin(url, request.server))
        .ok_or("matrix_invalid_args")?;
    let issuer_guard = runtime.reserve_issuer()?;
    let user = format!("@{}:{}", request.subject, request.server);
    let Some(entry) = store.load(request.issuer).map_err(|error| {
        if error == KeychainError::InvalidHomeserverDomain {
            "matrix_protocol"
        } else {
            "matrix_storage"
        }
    })?
    else {
        drop(issuer_guard);
        return exchange_with_gate(enabled, request, runtime, store);
    };
    let Some(session) = entry.session(request.server, &user) else {
        drop(issuer_guard);
        return exchange_with_gate(enabled, request, runtime, store);
    };
    if session.homeserver_origin() != Some(origin.as_str()) {
        return Err("matrix_protocol");
    }
    let response = post_refresh(
        runtime,
        &origin,
        session.refresh_token().expose_for_keychain_write(),
    )?;
    if matches!(response.status, 401 | 403) {
        drop(issuer_guard);
        return exchange_with_gate(enabled, request, runtime, store);
    }
    if response.status == 429 {
        runtime.hold(
            response.retry_after.unwrap_or(30).max(1),
            "matrix_rate_limited",
        )?;
        return Err("matrix_rate_limited");
    }
    if response.status != 200 {
        if let Some(seconds) = response.retry_after {
            runtime.hold(seconds, "matrix_retry_later")?;
        }
        return Err("matrix_retry_later");
    }
    let access = issued_access(&response.body);
    let result = (|| {
        let (access_token, refresh_token) = rotated_tokens(&response)?;
        let refresh = refresh_token.as_ref().map_or_else(
            || session.refresh_token().expose_for_keychain_write(),
            |token| token.as_str(),
        );
        let mut next_session = ExchangeMatrixSession::new(
            request.server,
            &origin,
            &user,
            session.device_id(),
            entry.installation_id(),
            &access_token,
            refresh,
        )
        .map_err(|_| "matrix_protocol")?;
        next_session.bind_exchange(session.tenant_id(), session.exchanged_at());
        store.persist(request.issuer, next_session)?;
        if !runtime.current() {
            return Err("matrix_cancelled");
        }
        runtime.clear_cooldown()?;
        Ok(Outcome::Ready(Bootstrap {
            base_url: origin.clone(),
            user_id: user,
            device_id: session.device_id().into(),
            access_token,
        }))
    })();
    if matches!(result, Err("matrix_protocol")) {
        revoke(runtime, &origin, access.as_deref().map(String::as_str));
    }
    result
}

/// Rejection sampling gives each millisecond in the inclusive 20% interval equal weight.
pub(crate) fn jitter_delay_ms(
    seconds: u64,
    mut random: impl FnMut() -> Result<u64>,
) -> Result<u64> {
    let base = seconds.checked_mul(1000).ok_or("matrix_retry_later")?;
    let range = base / 5 + 1;
    let ceiling = u64::MAX - u64::MAX % range;
    loop {
        let sample = random()?;
        if sample < ceiling {
            return base.checked_add(sample % range).ok_or("matrix_retry_later");
        }
    }
}

pub(crate) mod http {
    use super::*;
    use std::{
        io::{Read, Write},
        process::{Command, Stdio},
    };
    const CAP: usize = MAX_RESPONSE + 16 * 1024;
    pub(super) fn command() -> Command {
        let mut command = Command::new(if cfg!(windows) { "curl.exe" } else { "curl" });
        sanitize_environment(&mut command);
        command.args([
            "--disable",
            "--silent",
            "--globoff",
            "--noproxy",
            "*",
            "--proto",
            "=https",
            "--tlsv1.2",
            "--connect-timeout",
            "5",
            "--max-time",
            "25",
            "--max-redirs",
            "0",
            "--include",
            "--config",
            "-",
        ]);
        command
    }
    pub(super) fn sanitize_environment(command: &mut Command) {
        command.env_clear();
        if let Some(path) = std::env::var_os("PATH") {
            command.env("PATH", path);
        }
        #[cfg(windows)]
        for name in ["SYSTEMROOT", "SystemDrive"] {
            if let Some(value) = std::env::var_os(name) {
                command.env(name, value);
            }
        }
    }

    fn quote(out: &mut String, value: &str) {
        out.push('"');
        for c in value.chars() {
            if matches!(c, '"' | '\\') {
                out.push('\\');
            }
            out.push(c);
        }
        out.push('"');
    }
    pub(crate) fn post(url: &str, bearer: Option<&str>, body: &str) -> Result<Response> {
        transfer(
            url,
            bearer,
            Some(body),
            || Ok(()),
            |access| {
                let origin = url
                    .strip_suffix(PATH)
                    .or_else(|| url.strip_suffix("/_matrix/client/v3/refresh"));
                if let Some(origin) = origin {
                    let _ = post(
                        &format!("{origin}/_matrix/client/v3/logout"),
                        Some(access),
                        "{}",
                    );
                }
            },
        )
    }

    pub(crate) fn get(url: &str, bearer: &str) -> Result<Response> {
        transfer(url, Some(bearer), None, || Ok(()), |_| {})
    }

    pub(crate) fn transfer(
        url: &str,
        bearer: Option<&str>,
        body: Option<&str>,
        before_send: impl FnOnce() -> Result<()>,
        on_failure: impl FnOnce(&str),
    ) -> Result<Response> {
        if bearer.is_some_and(|value| !secret_valid(value))
            || body.is_some_and(|body| body.len() > 16384 || body.contains(['\n', '\r', '\0']))
        {
            return Err("matrix_protocol");
        }
        // Preallocate once, so secret-bearing config never reallocates an abandoned buffer.
        let mut config = Zeroizing::new(String::with_capacity(65536));
        config.push_str("url = ");
        quote(&mut config, url);
        config.push('\n');
        if body.is_some() {
            config.push_str("request = \"POST\"\nheader = \"Content-Type: application/json\"\n");
        }
        if let Some(bearer) = bearer {
            config.push_str("header = \"Authorization: Bearer ");
            for c in bearer.chars() {
                if matches!(c, '"' | '\\') {
                    config.push('\\');
                }
                config.push(c);
            }
            config.push_str("\"\n");
        }
        if let Some(body) = body {
            config.push_str("data-binary = ");
            quote(&mut config, body);
            config.push('\n');
        }
        let mut child = command()
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()
            .map_err(|_| "matrix_unreachable")?;
        let result = (|| {
            before_send()?;
            child
                .stdin
                .take()
                .ok_or("matrix_unreachable")?
                .write_all(config.as_bytes())
                .map_err(|_| "matrix_unreachable")?;
            // Fixed capacity and bounded read, including headers; kill before waiting on overflow.
            let mut raw = Zeroizing::new(vec![0; CAP + 1]);
            let mut reader = child
                .stdout
                .take()
                .ok_or("matrix_unreachable")?
                .take((CAP + 1) as u64);
            let mut length = 0;
            let mut read_failed = false;
            while length < raw.len() {
                let read = match reader.read(&mut raw[length..]) {
                    Ok(read) => read,
                    Err(_) => {
                        read_failed = true;
                        break;
                    }
                };
                if read == 0 {
                    break;
                }
                length += read;
            }
            raw.truncate(length);
            if length > CAP {
                let _ = child.kill();
            }
            let status = child.wait().map_err(|_| "matrix_unreachable")?;
            finish_transfer(
                &raw,
                status.success() && !read_failed,
                length > CAP,
                on_failure,
            )
        })();
        let _ = child.kill();
        let _ = child.wait();
        result
    }
    pub(super) fn finish_transfer(
        raw: &[u8],
        success: bool,
        overflow: bool,
        cleanup: impl FnOnce(&str),
    ) -> Result<Response> {
        let response = parse_response(raw, overflow);
        if !success && !overflow {
            if let Ok(response) = &response {
                // These headers still guide fallback or backoff when the body was truncated.
                // Admission retention is classified separately.
                if non_issuing_status(response.status) || matches!(response.status, 300..=399 | 429)
                {
                    return Ok(Response {
                        status: response.status,
                        retry_after: response.retry_after,
                        body: Zeroizing::new(Vec::new()),
                        oversized: true,
                    });
                }
                if response.status == 200 {
                    if let Some(access) = issued_access(&response.body) {
                        cleanup(&access);
                    }
                }
            }
            return Err("matrix_unreachable");
        }
        response
    }
    fn parse_response(raw: &[u8], overflow: bool) -> Result<Response> {
        let mut start = 0;
        loop {
            let end = raw[start..]
                .windows(4)
                .position(|w| w == b"\r\n\r\n")
                .map(|v| start + v)
                .ok_or("matrix_protocol")?;
            if end > 16 * 1024 {
                return Err("matrix_protocol");
            }
            let headers = std::str::from_utf8(&raw[start..end]).map_err(|_| "matrix_protocol")?;
            let code = headers
                .lines()
                .next()
                .and_then(|line| line.split_whitespace().nth(1))
                .and_then(|v| v.parse::<u16>().ok())
                .ok_or("matrix_protocol")?;
            start = end + 4;
            if (100..200).contains(&code) {
                continue;
            }
            let retry_after = headers
                .lines()
                .filter_map(|line| line.split_once(':'))
                .find(|(k, _)| k.eq_ignore_ascii_case("retry-after"))
                .and_then(|(_, v)| v.trim().parse().ok());
            let body = Zeroizing::new(raw[start..].to_vec());
            return Ok(Response {
                status: code,
                retry_after,
                oversized: overflow || body.len() > MAX_RESPONSE,
                body,
            });
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        cell::{Cell, RefCell},
        collections::VecDeque,
        sync::{
            atomic::{AtomicBool, Ordering},
            mpsc,
        },
    };
    const SERVER: &str = "chat.example.org";
    const URL: &str = "https://api.chat.example.org/_kodera/matrix/session";
    const ISSUER: &str = "https://auth.example.org/realms/work";
    const SUBJECT: &str = "12345678-1234-1234-1234-123456789abc";
    const INSTALLATION: &str = "_____________________w";
    const ACCESS: &str = "messaging_access_fixture";
    fn request() -> Request<'static> {
        Request {
            url: Some(URL),
            issuer: ISSUER,
            server: SERVER,
            subject: SUBJECT,
            tenant_id: None,
            renewal_of: None,
        }
    }
    fn success() -> String {
        format!(
            r#"{{"user_id":"@{SUBJECT}:{SERVER}","device_id":"KDRAAAAAAAAAAAAAAAAAAAAAAAAAA","access_token":"{ACCESS}","refresh_token":"messaging_refresh_fixture","expires_in_ms":300000}}"#
        )
    }
    fn response(status: u16) -> Response {
        Response {
            status,
            retry_after: None,
            body: Zeroizing::new(success().into_bytes()),
            oversized: false,
        }
    }
    type PostedRequest = (String, Zeroizing<String>, Zeroizing<String>);
    #[derive(Default)]
    struct Fake {
        reservation: Arc<Mutex<()>>,
        before_reserve: Option<Box<dyn Fn()>>,
        advertised: Option<Arc<AtomicBool>>,
        responses: RefCell<VecDeque<Response>>,
        issued: Cell<usize>,
        checks: Cell<usize>,
        cancel_at: Cell<Option<usize>>,
        withdraw_after: Cell<Option<usize>>,
        posts: RefCell<Vec<PostedRequest>>,
        waits: RefCell<Vec<(u64, bool)>>,
        persisted: RefCell<Vec<ExchangeMatrixSession>>,
        deleted: RefCell<Vec<(String, String, String)>>,
        installations: Cell<usize>,
        coordinator: SessionCoordinator,
        clock: Cell<u64>,
        start: RefCell<Option<Instant>>,
    }
    impl Fake {
        fn statuses(codes: &[u16]) -> Self {
            Self {
                responses: RefCell::new(codes.iter().copied().map(response).collect()),
                ..Self::default()
            }
        }
        fn now(&self) -> Instant {
            *self.start.borrow_mut().get_or_insert_with(Instant::now)
                + Duration::from_secs(self.clock.get())
        }
        fn key(&self) -> SessionKey {
            (ISSUER.into(), SERVER.into(), SUBJECT.into())
        }
        fn run(&self) -> Result<Outcome> {
            exchange_with_gate(true, &request(), self, self)
        }
        fn no_side_effects(&self) {
            assert_eq!(self.issued.get(), 0);
            assert!(self.posts.borrow().is_empty());
            assert!(self.persisted.borrow().is_empty());
            assert_eq!(self.installations.get(), 0);
        }
    }
    impl Runtime for Fake {
        fn reserve_issuer(&self) -> Result<impl Drop> {
            if let Some(before) = &self.before_reserve {
                before();
            }
            self.reservation.lock().map_err(|_| "matrix_storage")
        }

        fn clear_cooldown(&self) -> Result<()> {
            self.coordinator.clear(&self.key(), (0, 0))
        }
        fn check_cooldown(&self) -> Result<()> {
            self.coordinator.check(&self.key(), (0, 0), self.now())
        }
        fn hold(&self, seconds: u64, problem: &'static str) -> Result<()> {
            self.coordinator
                .hold(&self.key(), (0, 0), self.now(), seconds, problem)
        }
        fn fresh_id(&self, sub: &str) -> Result<Zeroizing<String>> {
            assert_eq!(sub, SUBJECT);
            let n = self.issued.get() + 1;
            self.issued.set(n);
            Ok(Zeroizing::new(format!("one_shot_id_fixture_{n}")))
        }
        fn fresh_exchange_id(&self, request: &Request<'_>) -> Result<Option<Zeroizing<String>>> {
            let id = self.fresh_id(request.subject)?;
            Ok((self.withdraw_after.get() != Some(self.issued.get())
                && self
                    .advertised
                    .as_ref()
                    .is_none_or(|value| value.load(Ordering::SeqCst)))
            .then_some(id))
        }
        fn post(&self, url: &str, bearer: Option<&str>, body: &str) -> Result<Response> {
            self.posts.borrow_mut().push((
                url.into(),
                Zeroizing::new(bearer.unwrap_or("").into()),
                Zeroizing::new(body.into()),
            ));
            if url.ends_with("/logout") {
                return Ok(response(200));
            }
            self.responses
                .borrow_mut()
                .pop_front()
                .ok_or("unexpected_request")
        }
        fn wait(&self, seconds: u64, jitter: bool) -> Result<()> {
            self.waits.borrow_mut().push((seconds, jitter));
            self.clock.set(self.clock.get() + seconds);
            Ok(())
        }
        fn current(&self) -> bool {
            let check = self.checks.get() + 1;
            self.checks.set(check);
            self.cancel_at
                .get()
                .is_none_or(|cancelled| check < cancelled)
        }
    }
    impl Store for Fake {
        fn existing_device(&self, _: &str, server: &str, user: &str) -> Result<Option<String>> {
            Ok(self
                .persisted
                .borrow()
                .iter()
                .rev()
                .find(|session| session.server_name() == server && session.user_id() == user)
                .map(|session| session.device_id().to_owned()))
        }
        fn installation(&self, issuer: &str) -> Result<Zeroizing<String>> {
            assert_eq!(issuer, ISSUER);
            self.installations.set(self.installations.get() + 1);
            Ok(Zeroizing::new(INSTALLATION.into()))
        }
        fn persist(&self, issuer: &str, session: ExchangeMatrixSession) -> Result<()> {
            assert_eq!(issuer, ISSUER);
            self.persisted.borrow_mut().push(session);
            Ok(())
        }
        fn delete(&self, issuer: &str, server: &str, user: &str) -> Result<()> {
            self.deleted
                .borrow_mut()
                .push((issuer.into(), server.into(), user.into()));
            Ok(())
        }
    }
    #[test]
    fn only_a_send_with_an_unknown_outcome_survives_definite_refusals() {
        for status in [400, 401, 403, 404, 405, 409, 410, 413, 415, 422, 431] {
            let store = crate::keychain::test_exchange_store();
            let fake = Fake::statuses(&[status, status]);
            let _ = exchange_with_gate(true, &request(), &fake, &store);
            assert!(store.seal_sign_out(ISSUER).unwrap(), "{status}");
            assert!(
                store.load(ISSUER).unwrap().unwrap().intents().is_empty(),
                "{status}"
            );
        }
        for status in [302, 429] {
            let store = crate::keychain::test_exchange_store();
            let fake = Fake::statuses(&[status]);
            if status == 429 {
                fake.responses.borrow_mut()[0].retry_after = Some(120);
            }
            let result = exchange_with_gate(true, &request(), &fake, &store);
            if status == 429 {
                assert!(matches!(result, Err("matrix_rate_limited")));
            }
            assert_eq!(fake.posts.borrow().len(), 1);
            assert!(store.seal_sign_out(ISSUER).unwrap(), "{status}");
            assert_eq!(
                store.load(ISSUER).unwrap().unwrap().intents().len(),
                1,
                "{status}"
            );
        }
        let store = crate::keychain::test_exchange_store();
        let fake = Fake::statuses(&[503, 401, 401]);
        assert!(matches!(
            exchange_with_gate(true, &request(), &fake, &store),
            Err("matrix_unauthenticated")
        ));
        assert!(store.seal_sign_out(ISSUER).unwrap());
        let sealed = store.load(ISSUER).unwrap().unwrap();
        assert_eq!(sealed.intents().len(), 1);
        assert_eq!(sealed.intents()[0].binding.subject, SUBJECT);
        assert_eq!(
            sealed.intents()[0].binding.origin,
            "https://api.chat.example.org"
        );
        assert!(sealed.intents()[0].access().is_none());
    }

    #[test]
    fn waiting_exchange_checks_core_after_reserving_its_issuer() {
        let reservation = Arc::new(Mutex::new(()));
        let advertised = Arc::new(AtomicBool::new(true));
        let (ready, waiting) = mpsc::channel();
        let (start, proceed) = mpsc::channel();
        let (contended, observed) = mpsc::channel();
        let worker_reservation = reservation.clone();
        let worker_advertised = advertised.clone();
        let worker = std::thread::spawn(move || {
            let calls = Cell::new(0);
            let observed_reservation = worker_reservation.clone();
            let fake = Fake {
                reservation: worker_reservation,
                advertised: Some(worker_advertised),
                before_reserve: Some(Box::new(move || {
                    if calls.replace(calls.get() + 1) == 1 {
                        ready.send(()).unwrap();
                        proceed.recv_timeout(Duration::from_secs(3)).unwrap();
                        assert!(matches!(
                            observed_reservation.try_lock(),
                            Err(std::sync::TryLockError::WouldBlock)
                        ));
                        contended.send(()).unwrap();
                    }
                })),
                ..Fake::statuses(&[200])
            };
            assert!(matches!(fake.run(), Ok(Outcome::Unavailable)));
            assert!(fake.posts.borrow().is_empty());
        });
        waiting.recv_timeout(Duration::from_secs(3)).unwrap();
        let held = reservation.lock().unwrap();
        start.send(()).unwrap();
        observed.recv_timeout(Duration::from_secs(3)).unwrap();
        advertised.store(false, Ordering::SeqCst);
        drop(held);
        worker.join().unwrap();
    }

    #[test]
    fn pre_send_cancellation_rolls_back_the_admission() {
        let store = crate::keychain::test_exchange_store();
        let fake = Fake::statuses(&[200]);
        fake.cancel_at.set(Some(3)); // After the durable admission and before transport.
        assert!(matches!(
            exchange_with_gate(true, &request(), &fake, &store),
            Err("matrix_cancelled")
        ));
        assert!(fake.posts.borrow().is_empty());
        store.seal_sign_out(ISSUER).unwrap();
        assert!(store.load(ISSUER).unwrap().unwrap().intents().is_empty());
    }

    #[test]
    fn revalidates_core_after_rate_limit_and_never_renews_a_retired_installation() {
        let fake = Fake::statuses(&[429, 200]);
        fake.responses.borrow_mut()[0].retry_after = Some(3);
        fake.withdraw_after.set(Some(2));
        assert!(matches!(fake.run(), Ok(Outcome::Unavailable)));
        assert_eq!(&*fake.waits.borrow(), &[(3, false)]);
        assert_eq!(fake.issued.get(), 2);
        assert_eq!(fake.posts.borrow().len(), 1);
        let fake = Fake::statuses(&[200]);
        let request = Request {
            renewal_of: Some("retired_installation_fixture"),
            ..request()
        };
        assert!(matches!(
            exchange_with_gate(true, &request, &fake, &fake),
            Err("matrix_cancelled")
        ));
        assert_eq!(fake.issued.get(), 0);
        assert!(fake.posts.borrow().is_empty());
    }

    #[test]
    fn deleted_device_recovers_once_with_current_core_address_and_keeps_installation_and_device() {
        let store = crate::keychain::test_exchange_store();
        let initial = Fake::statuses(&[200]);
        assert!(matches!(
            exchange_with_gate(true, &request(), &initial, &store),
            Ok(Outcome::Ready(_))
        ));
        let before = store.load(ISSUER).unwrap().unwrap();
        let user = format!("@{SUBJECT}:{SERVER}");
        let session = before.session(SERVER, &user).unwrap();

        let withdrawn = Fake::statuses(&[401, 200]);
        withdrawn.withdraw_after.set(Some(1));
        assert!(matches!(
            refresh_with_gate(true, &request(), &withdrawn, &store),
            Ok(Outcome::Unavailable)
        ));
        assert_eq!(withdrawn.posts.borrow().len(), 1);
        assert!(withdrawn.posts.borrow()[0].0.ends_with("/refresh"));

        let recovery = Fake::statuses(&[401, 200]);
        assert!(matches!(
            refresh_with_gate(true, &request(), &recovery, &store),
            Ok(Outcome::Ready(_))
        ));
        assert_eq!(recovery.issued.get(), 1);
        assert_eq!(recovery.posts.borrow().len(), 2);
        let after = store.load(ISSUER).unwrap().unwrap();
        assert_eq!(after.installation_id(), before.installation_id());
        assert_eq!(
            after.session(SERVER, &user).unwrap().device_id(),
            session.device_id()
        );
    }

    #[test]
    fn release_gate_and_unadvertised_or_invalid_urls_precede_every_side_effect() {
        let fake = Fake::default();
        const { assert!(MATRIX_SESSION_EXCHANGE_COMPILED_ON) };
        assert!(matches!(
            exchange_with_gate(false, &request(), &fake, &fake),
            Ok(Outcome::Disabled)
        ));
        for url in [
            None,
            Some("https://evil.example/_kodera/matrix/session"),
            Some("https://evilchat.example.org/_kodera/matrix/session"),
            Some("https://chat.example.org.evil.example/_kodera/matrix/session"),
            Some("http://chat.example.org/_kodera/matrix/session"),
            Some("https://chat.example.org:443/_kodera/matrix/session"),
            Some("https://user@chat.example.org/_kodera/matrix/session"),
            Some("https://chat.example.org/_kodera/matrix/session?"),
            Some("https://chat.example.org/_kodera/matrix/session#"),
            Some("https://chat.example.org/_kodera/matrix/session/"),
            Some("https://chat.example.org/x/../_kodera/matrix/session"),
            Some("https://chat.example.org/_kodera/matrix/%73ession"),
        ] {
            let request = Request { url, ..request() };
            assert!(matches!(
                exchange_with_gate(true, &request, &fake, &fake),
                Ok(Outcome::Unavailable)
            ));
        }
        fake.no_side_effects();
        assert!(exchange_origin(URL, SERVER).is_some());
        assert!(
            exchange_origin("https://chat.example.org/_kodera/matrix/session", SERVER).is_some()
        );
    }
    #[test]
    fn runtime_off_precedes_store_and_refresh_work() {
        let fake = Fake::default();
        let store = IssuerExchangeStore::new();
        const { assert!(MATRIX_SESSION_EXCHANGE_COMPILED_ON) };
        assert!(matches!(
            exchange_with_gate(false, &request(), &fake, &fake),
            Ok(Outcome::Disabled)
        ));
        assert!(matches!(
            refresh_with_gate(false, &request(), &fake, &store),
            Ok(Outcome::Disabled)
        ));
        fake.no_side_effects();
    }
    #[test]
    fn fresh_credential_per_attempt_app_role_and_issuer_installation_are_persisted() {
        let fake = Fake::statuses(&[409, 200]);
        assert!(matches!(fake.run(), Ok(Outcome::Ready(_))));
        assert_eq!(*fake.waits.borrow(), [(30, false)]);
        assert_eq!(fake.issued.get(), 2);
        let posts = fake.posts.borrow();
        assert_ne!(posts[0].1.as_str(), posts[1].1.as_str());
        for (index, (url, bearer, body)) in posts.iter().enumerate() {
            assert_eq!(url, URL);
            assert_eq!(
                bearer.as_str(),
                format!("one_shot_id_fixture_{}", index + 1)
            );
            let body: serde_json::Value = serde_json::from_str(body).unwrap();
            assert_eq!(
                body,
                serde_json::json!({"installation_id":INSTALLATION,"role":"app","initial_device_display_name":"Kodera Desktop"})
            );
        }
        let sessions = fake.persisted.borrow();
        assert_eq!(sessions.len(), 1);
        assert_eq!(
            sessions[0].homeserver_origin(),
            Some("https://api.chat.example.org")
        );
        assert_eq!(
            sessions[0].access_token().expose_for_keychain_write(),
            ACCESS
        );
        assert_eq!(format!("{:?}", sessions[0]), "[REDACTED]");
    }
    #[test]
    fn answer_table_fallback_is_bounded_and_never_used_for_refusals() {
        for status in [300, 301, 302, 307, 308, 399, 404, 405] {
            let fake = Fake::statuses(&[status]);
            assert!(matches!(fake.run(), Ok(Outcome::Unavailable)));
            assert_eq!(fake.posts.borrow().len(), 1);
        }
        for (codes, error) in [
            (&[401, 401][..], "matrix_unauthenticated"),
            (&[403][..], "matrix_access_ended"),
            (&[400][..], "matrix_refused"),
            (&[413][..], "matrix_refused"),
            (&[415][..], "matrix_refused"),
            (&[431][..], "matrix_refused"),
            (&[429, 429, 429, 429][..], "matrix_rate_limited"),
        ] {
            let fake = Fake::statuses(codes);
            assert!(matches!(fake.run(), Err(e) if e == error));
            assert!(fake.persisted.borrow().is_empty());
            if codes[0] == 403 {
                assert_eq!(
                    *fake.deleted.borrow(),
                    [(ISSUER.into(), SERVER.into(), format!("@{SUBJECT}:{SERVER}"))]
                );
            } else {
                assert!(fake.deleted.borrow().is_empty());
            }
        }
        let fake = Fake::statuses(&[409, 409]);
        assert!(matches!(fake.run(), Ok(Outcome::Unavailable)));
        assert_eq!(*fake.waits.borrow(), [(30, false)]);
    }
    #[test]
    fn unavailable_backoff_is_bounded_and_account_not_ready_budget_is_cumulative() {
        for status in [502, 503, 504] {
            let fake = Fake::statuses(&[status, status, status, status]);
            assert!(matches!(fake.run(), Ok(Outcome::Unavailable)));
            assert_eq!(*fake.waits.borrow(), [(15, true), (30, true), (60, true)]);
            assert_eq!(fake.posts.borrow().len(), 4);
            assert_eq!(fake.issued.get(), 4);
        }
        let fake = Fake::statuses(&[503, 503, 503, 503]);
        fake.responses.borrow_mut()[0].retry_after = Some(75);
        assert!(matches!(fake.run(), Err("matrix_retry_later")));
        assert_eq!(*fake.waits.borrow(), [(75, true), (30, true)]);
        assert_eq!(fake.posts.borrow().len(), 3);
        let fake = Fake::statuses(&[503, 409, 503, 200]);
        fake.responses.borrow_mut()[1].retry_after = Some(9);
        assert!(matches!(fake.run(), Ok(Outcome::Ready(_))));
        assert_eq!(*fake.waits.borrow(), [(15, true), (9, false), (15, true)]);
        let fake = Fake::statuses(&[409, 503, 409, 200]);
        fake.responses.borrow_mut()[0].retry_after = Some(0);
        assert!(matches!(fake.run(), Ok(Outcome::Unavailable)));
        assert_eq!(fake.posts.borrow().len(), 3);
        assert_eq!(*fake.waits.borrow(), [(1, false), (15, true)]);
    }
    #[test]
    fn long_headers_and_fourth_rate_limit_survive_the_next_call_until_deadline() {
        for (status, error) in [
            (409, "matrix_retry_later"),
            (503, "matrix_retry_later"),
            (429, "matrix_rate_limited"),
        ] {
            let fake = Fake::statuses(&[status, 200]);
            fake.responses.borrow_mut()[0].retry_after = Some(76);
            assert!(matches!(fake.run(), Err(e) if e == error));
            assert!(fake.waits.borrow().is_empty());
            assert!(matches!(fake.run(), Err(e) if e == error));
            assert_eq!(fake.posts.borrow().len(), 1);
            fake.clock.set(76);
            assert!(matches!(fake.run(), Ok(Outcome::Ready(_))));
            assert_eq!(fake.posts.borrow().len(), 2);
        }
        let fake = Fake::statuses(&[429, 429, 429, 429, 200]);
        for reply in fake.responses.borrow_mut().iter_mut().take(3) {
            reply.retry_after = Some(1);
        }
        fake.responses.borrow_mut()[3].retry_after = Some(42);
        assert!(matches!(fake.run(), Err("matrix_rate_limited")));
        assert_eq!(fake.posts.borrow().len(), 4);
        assert!(matches!(fake.run(), Err("matrix_rate_limited")));
        assert_eq!(fake.posts.borrow().len(), 4);
        fake.clock.set(fake.clock.get() + 42);
        assert!(matches!(fake.run(), Ok(Outcome::Ready(_))));
    }
    #[test]
    fn cooldowns_expire_on_epoch_change_and_sign_out() {
        let state = SessionCoordinator::default();
        let key = (ISSUER.into(), SERVER.into(), SUBJECT.into());
        let now = Instant::now();
        state
            .hold(&key, (0, 0), now, 86400, "matrix_rate_limited")
            .unwrap();
        assert_eq!(state.check(&key, (0, 0), now), Err("matrix_rate_limited"));
        state.invalidate();
        assert_eq!(state.check(&key, (0, 0), now), Err("matrix_cancelled"));
        assert!(state.check(&key, (1, 0), now).is_ok());
        state
            .hold(&key, (1, 0), now, 86400, "matrix_rate_limited")
            .unwrap();
        assert_eq!(
            state.hold(&key, (0, 0), now, 3600, "matrix_retry_later"),
            Err("matrix_cancelled")
        );
        assert_eq!(state.check(&key, (0, 0), now), Err("matrix_cancelled"));
        assert_eq!(state.check(&key, (1, 0), now), Err("matrix_rate_limited"));
        state.invalidate_issuer(ISSUER).unwrap();
        assert_eq!(state.check(&key, (1, 0), now), Err("matrix_cancelled"));
        assert!(state.check(&key, (1, 1), now).is_ok());
        state
            .hold(&key, (1, 1), now, 86400, "matrix_rate_limited")
            .unwrap();
        assert_eq!(
            state.hold(&key, (1, 0), now, 3600, "matrix_retry_later"),
            Err("matrix_cancelled")
        );
        assert_eq!(state.check(&key, (1, 0), now), Err("matrix_cancelled"));
        assert_eq!(state.check(&key, (1, 1), now), Err("matrix_rate_limited"));
    }
    #[test]
    fn expired_holds_and_idle_slots_do_not_create_issuer_generations() {
        let coordinator = SessionCoordinator::default();
        let key = (ISSUER.into(), SERVER.into(), SUBJECT.into());
        let stamp = coordinator.stamp(ISSUER).unwrap();
        let slot = coordinator.slot(&key).unwrap();
        coordinator
            .hold(&key, stamp, Instant::now(), 0, "matrix_rate_limited")
            .unwrap();
        drop(slot);
        coordinator.invalidate_issuer(ISSUER).unwrap();
        assert_eq!(coordinator.issuer_generation_count(), 0);
        assert_eq!(coordinator.check(&key, stamp, Instant::now()), Ok(()));

        let _active = coordinator.slot(&key).unwrap();
        coordinator.invalidate_issuer(ISSUER).unwrap();
        assert_eq!(coordinator.issuer_generation_count(), 1);
        assert_eq!(
            coordinator.check(&key, stamp, Instant::now()),
            Err("matrix_cancelled")
        );
        coordinator.invalidate();
        assert_eq!(coordinator.issuer_generation_count(), 0);
        assert_eq!(coordinator.stamp(ISSUER).unwrap(), (1, 0));
    }
    #[test]
    fn valid_json_escapes_are_decoded_before_validation() {
        let fake = Fake::statuses(&[200]);
        fake.responses.borrow_mut()[0].body = Zeroizing::new(
            success()
                .replace(ACCESS, "messaging_\\u0061ccess_fixture\\/suffix")
                .replace(
                    "messaging_refresh_fixture",
                    "messaging_\\u0072efresh_fixture",
                )
                .replace("KDRA", "KDR\\u0041")
                .into_bytes(),
        );
        let Ok(Outcome::Ready(session)) = fake.run() else {
            panic!("valid escaped session refused");
        };
        assert_eq!(
            session.access_token.as_str(),
            "messaging_access_fixture/suffix"
        );
        assert_eq!(fake.posts.borrow().len(), 1);
        assert_eq!(
            fake.persisted.borrow()[0]
                .refresh_token()
                .expose_for_keychain_write(),
            "messaging_refresh_fixture"
        );
    }
    #[test]
    fn direct_string_decoder_handles_unicode_and_rejects_malformed_literals() {
        let raw = br#""a\"\\\/\b\f\n\r\t\u0061\uD83D\uDE00""#;
        let mut at = 0;
        let decoded: Zeroizing<String> = json_string(raw, &mut at).unwrap();
        assert_eq!(decoded.as_str(), "a\"\\/\x08\x0c\n\r\ta😀");
        assert_eq!(at, raw.len());
        for raw in [
            br#""\uD800""#.as_slice(),
            br#""\uDC00""#,
            br#""\uD800\u0041""#,
            br#""\uZZZZ""#,
            br#""\q""#,
            b"\"bad\ncontrol\"",
            b"\"\xff\"",
        ] {
            let mut at = 0;
            assert!(json_string(raw, &mut at).is_none());
            assert_eq!(at, raw.len(), "malformed closed literals must advance");
        }
        let body = success()
            .replace(ACCESS, r"messaging_\u0061ccess\/\uD83D\uDE00")
            .replace("messaging_refresh_fixture", r"refresh_\uD83D\uDE00");
        let decoded = Session::parse(body.as_bytes()).unwrap();
        assert_eq!(decoded.access_token.as_str(), "messaging_access/😀");
        assert_eq!(decoded.refresh_token.as_str(), "refresh_😀");
        // Unicode is valid JSON, while the credential policy still requires printable ASCII.
        assert!(!secret_valid(&decoded.access_token));
        for body in [
            success().replace(ACCESS, r"\uD800"),
            success().replace("messaging_refresh_fixture", r"\uDC00"),
            success().replace("300000", "0300000"),
            success().replace("300000", "18446744073709551616"),
            success().replace("300000", "3e5"),
            success().replace("300000", "300000,"),
            success().replace("300000", "300000,\"access_token\":\"duplicate\""),
            format!("{} trailing", success()),
        ] {
            assert!(Session::parse(body.as_bytes()).is_err());
        }
    }
    #[test]
    fn malformed_string_before_access_does_not_prevent_best_effort_revocation() {
        for prefix in [
            br#"{"x":"\uD800","access_token":"#.as_slice(),
            b"{\"x\":\"\xff\",\"access_token\":",
        ] {
            let fake = Fake::statuses(&[200]);
            let mut body = Zeroizing::new(prefix.to_vec());
            body.extend_from_slice(format!("\"{ACCESS}\"}}").as_bytes());
            fake.responses.borrow_mut()[0].body = body;
            assert!(matches!(fake.run(), Err("matrix_protocol")));
            let posts = fake.posts.borrow();
            assert_eq!(posts.len(), 2);
            assert!(posts[1].0.ends_with("/logout"));
            assert_eq!(posts[1].1.as_str(), ACCESS);
            assert!(fake.persisted.borrow().is_empty());
        }
    }
    #[test]
    fn reexchange_refuses_and_revokes_a_different_device_without_replacing_the_old_one() {
        let fake = Fake::statuses(&[200, 200]);
        assert!(matches!(fake.run(), Ok(Outcome::Ready(_))));
        fake.responses.borrow_mut()[0].body = Zeroizing::new(
            success()
                .replace(
                    "KDRAAAAAAAAAAAAAAAAAAAAAAAAAA",
                    "KDRBBBBBBBBBBBBBBBBBBBBBBBBBB",
                )
                .replace(ACCESS, "new_issued_access_fixture")
                .into_bytes(),
        );
        assert!(matches!(fake.run(), Err("matrix_protocol")));
        let sessions = fake.persisted.borrow();
        assert_eq!(sessions.len(), 1);
        assert_eq!(sessions[0].device_id(), "KDRAAAAAAAAAAAAAAAAAAAAAAAAAA");
        assert_eq!(
            sessions[0].access_token().expose_for_keychain_write(),
            ACCESS
        );
        let posts = fake.posts.borrow();
        assert_eq!(posts.len(), 3);
        assert!(posts[2].0.ends_with("/logout"));
        assert_eq!(posts[2].1.as_str(), "new_issued_access_fixture");
    }
    #[test]
    fn partial_rate_limit_preserves_headers_and_blocks_the_next_exchange() {
        let response = http::finish_transfer(
            b"HTTP/1.1 429 Too Many Requests\r\nRetry-After: 3600\r\nContent-Length: 9999\r\n\r\n{",
            false,
            false,
            |_| panic!("no success credential"),
        )
        .unwrap();
        assert_eq!(response.status, 429);
        assert!(response.body.is_empty());
        let fake = Fake::statuses(&[200]);
        fake.responses.borrow_mut().push_front(response);
        assert!(matches!(fake.run(), Err("matrix_rate_limited")));
        assert!(matches!(fake.run(), Err("matrix_rate_limited")));
        assert_eq!(fake.issued.get(), 1);
        assert_eq!(fake.posts.borrow().len(), 1);
    }
    #[test]
    fn successful_exchange_ignores_retry_after_and_clears_previous_holds() {
        let fake = Fake::statuses(&[429, 200, 200]);
        fake.responses.borrow_mut()[0].retry_after = Some(1);
        fake.responses.borrow_mut()[1].retry_after = Some(3600);
        assert!(matches!(fake.run(), Ok(Outcome::Ready(_))));
        assert!(fake.coordinator.state.lock().unwrap().holds.is_empty());
        assert!(matches!(fake.run(), Ok(Outcome::Ready(_))));
        assert_eq!(fake.issued.get(), 3);
    }
    #[test]
    fn partial_success_transport_failure_revokes_captured_access() {
        let raw = Zeroizing::new(b"HTTP/1.1 200 OK\r\nContent-Length: 9999\r\n\r\n{\"access_token\":\"messaging_\\u0061ccess_fixture\",\"refresh_token\":".to_vec());
        let fake = Fake::default();
        assert!(matches!(
            http::finish_transfer(&raw, false, false, |access| {
                revoke(&fake, "https://api.chat.example.org", Some(access));
            }),
            Err("matrix_unreachable")
        ));
        let posts = fake.posts.borrow();
        assert_eq!(posts.len(), 1);
        assert_eq!(
            posts[0].0,
            "https://api.chat.example.org/_matrix/client/v3/logout"
        );
        assert_eq!(posts[0].1.as_str(), ACCESS);
        for raw in [
            b"HTTP/1.1 503 Unavailable\r\n\r\n{}".as_slice(),
            b"invalid headers",
        ] {
            assert!(matches!(
                http::finish_transfer(raw, false, false, |_| panic!("no issued credential")),
                Err("matrix_unreachable")
            ));
        }
    }
    #[test]
    fn a_waiting_workspace_does_not_block_another_exchange() {
        use std::sync::mpsc;
        struct Waiting {
            fake: Fake,
            entered: mpsc::Sender<()>,
            resume: mpsc::Receiver<()>,
        }
        impl Runtime for Waiting {
            fn reserve_issuer(&self) -> Result<impl Drop> {
                self.fake.reserve_issuer()
            }

            fn clear_cooldown(&self) -> Result<()> {
                self.fake.clear_cooldown()
            }
            fn check_cooldown(&self) -> Result<()> {
                self.fake.check_cooldown()
            }
            fn hold(&self, seconds: u64, problem: &'static str) -> Result<()> {
                self.fake.hold(seconds, problem)
            }
            fn current(&self) -> bool {
                true
            }
            fn fresh_id(&self, sub: &str) -> Result<Zeroizing<String>> {
                self.fake.fresh_id(sub)
            }
            fn post(&self, url: &str, bearer: Option<&str>, body: &str) -> Result<Response> {
                self.fake.post(url, bearer, body)
            }
            fn wait(&self, seconds: u64, jitter: bool) -> Result<()> {
                self.entered.send(()).unwrap();
                self.resume.recv_timeout(Duration::from_secs(3)).unwrap();
                self.fake.wait(seconds, jitter)
            }
        }
        let sessions = Arc::new(SessionCoordinator::default());
        let a = (ISSUER.into(), SERVER.into(), SUBJECT.into());
        let b = (ISSUER.into(), "other.example.org".into(), SUBJECT.into());
        let (entered, observed) = mpsc::channel();
        let (resume, resumed) = mpsc::channel();
        let shared = sessions.clone();
        let worker = std::thread::spawn(move || {
            let chain = shared.slot(&a).unwrap();
            let _guard = chain.try_acquire().unwrap();
            let fake = Fake::statuses(&[429, 200]);
            fake.responses.borrow_mut()[0].retry_after = Some(1);
            let runtime = Waiting {
                fake,
                entered,
                resume: resumed,
            };
            assert!(matches!(
                exchange_with_gate(true, &request(), &runtime, &runtime.fake),
                Ok(Outcome::Ready(_))
            ));
        });
        observed.recv_timeout(Duration::from_secs(3)).unwrap();
        let chain = sessions.slot(&b).unwrap();
        let guard = chain
            .try_acquire()
            .expect("another workspace owns an independent lock");
        let fake = Fake::statuses(&[200]);
        fake.responses.borrow_mut()[0].body =
            Zeroizing::new(success().replace(SERVER, "other.example.org").into_bytes());
        let other = Request {
            url: Some("https://other.example.org/_kodera/matrix/session"),
            server: "other.example.org",
            ..request()
        };
        assert!(matches!(
            exchange_with_gate(true, &other, &fake, &fake),
            Ok(Outcome::Ready(_))
        ));
        assert_eq!(fake.issued.get(), 1);
        assert!(fake.waits.borrow().is_empty());
        drop(guard);
        drop(chain);
        resume.send(()).unwrap();
        worker.join().unwrap();
        let remaining = sessions.slot(&b).unwrap();
        assert_eq!(Arc::strong_count(&remaining), 2);
        assert_eq!(sessions.state.lock().unwrap().locks.len(), 1);
    }
    #[test]
    fn invalid_or_oversized_success_revokes_issued_access_before_refusal() {
        for body in [
            success().replace(SUBJECT, "another-person"),
            success().replace(SUBJECT, "another-pérson"),
            success().replace(SERVER, "elsewhere.example.org"),
            success().replace("KDRAAAAAAAAAAAAAAAAAAAAAAAAAA", "invalid"),
            success().replace("\"refresh_token\":\"messaging_refresh_fixture\",", ""),
            success().replace("300000", "0"),
            success().replace("300000", "1.5"),
            success().replace("300000", "-1"),
            success().replace("messaging_refresh_fixture", ""),
            success().trim_end_matches('}').to_owned(),
            success().replace("300000", "\"truncated"),
        ] {
            let fake = Fake::statuses(&[200]);
            fake.responses.borrow_mut()[0].body = Zeroizing::new(body.into_bytes());
            assert!(fake.run().is_err());
            assert!(fake.persisted.borrow().is_empty());
            let posts = fake.posts.borrow();
            assert_eq!(posts.len(), 2);
            assert_eq!(
                posts[1].0,
                "https://api.chat.example.org/_matrix/client/v3/logout"
            );
            assert_eq!(posts[1].1.as_str(), ACCESS);
        }
        let fake = Fake::statuses(&[200]);
        fake.responses.borrow_mut()[0].oversized = true;
        assert!(matches!(fake.run(), Err("matrix_protocol")));
        assert_eq!(fake.posts.borrow().len(), 2);
        let fake = Fake::statuses(&[200]);
        fake.responses.borrow_mut()[0]
            .body
            .extend(std::iter::repeat_n(b' ', MAX_RESPONSE));
        assert!(matches!(fake.run(), Err("matrix_protocol")));
        assert_eq!(fake.posts.borrow().len(), 2);
    }
    #[test]
    fn transport_ignores_ambient_configuration_and_keeps_secrets_off_arguments() {
        let command = http::command();
        let args: Vec<_> = command.get_args().map(|v| v.to_string_lossy()).collect();
        assert_eq!(args[0], "--disable");
        assert!(args.windows(2).any(|p| p == ["--noproxy", "*"]));
        assert!(args.windows(2).any(|p| p == ["--max-redirs", "0"]));
        assert!(args.windows(2).any(|p| p == ["--config", "-"]));
        assert!(!args.iter().any(|v| v.contains("Bearer")
            || v.contains(INSTALLATION)
            || v.contains(ACCESS)
            || *v == "-L"
            || *v == "--location"));
        let keys: Vec<_> = command
            .get_envs()
            .filter(|(_, v)| v.is_some())
            .map(|(k, _)| k.to_string_lossy())
            .collect();
        assert!(keys
            .iter()
            .all(|k| ["PATH", "SYSTEMROOT", "SystemDrive"].contains(&k.as_ref())));
        assert!(keys
            .iter()
            .all(|k| !k.to_ascii_lowercase().contains("proxy")));
    }
    #[test]
    fn jitter_is_uniform_with_inclusive_zero_to_twenty_percent_bounds() {
        for seconds in [15, 30, 60, 120] {
            let base = seconds * 1000;
            assert_eq!(jitter_delay_ms(seconds, || Ok(0)), Ok(base));
            assert_eq!(
                jitter_delay_ms(seconds, || Ok(base / 5)),
                Ok(base + base / 5)
            );
            for sample in 0..=base / 5 {
                assert_eq!(jitter_delay_ms(seconds, || Ok(sample)), Ok(base + sample));
            }
            let mut values = [u64::MAX, 0].into_iter();
            assert_eq!(
                jitter_delay_ms(seconds, || Ok(values.next().unwrap())),
                Ok(base)
            );
        }
        assert_eq!(
            jitter_delay_ms(u64::MAX, || Ok(0)),
            Err("matrix_retry_later")
        );
    }
    #[test]
    #[cfg(unix)]
    fn child_environment_has_no_inherited_proxy_or_configuration() {
        let mut command = std::process::Command::new("env");
        http::sanitize_environment(&mut command);
        let output = command.output().unwrap();
        assert!(output.status.success());
        let environment = String::from_utf8(output.stdout).unwrap();
        assert!(environment.lines().all(|line| line.starts_with("PATH=")));
    }
}
