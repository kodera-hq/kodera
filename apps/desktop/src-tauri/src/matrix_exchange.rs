//! Host-owned messaging sessions. The release gate precedes all credential and storage work.
use crate::keychain::{canonical_exchange_issuer, ExchangeMatrixSession, IssuerExchangeStore};
use serde::Deserialize;
use std::{
    collections::BTreeMap,
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};
use zeroize::Zeroizing;

pub const MATRIX_SESSION_EXCHANGE_COMPILED_ON: bool = false;
const PATH: &str = "/_kodera/matrix/session";
const MAX_RESPONSE: usize = 32 * 1024;
type Result<T> = std::result::Result<T, &'static str>;

pub(crate) fn exchange_origin(url: &str, server: &str) -> Option<String> {
    kodera_rs::validate_docs_host(server).ok()?;
    let host = url.strip_prefix("https://")?.strip_suffix(PATH)?;
    kodera_rs::validate_docs_host(host).ok()?;
    (host == server || host.ends_with(&format!(".{server}"))).then(|| format!("https://{host}"))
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
    fn wait(&self, seconds: u64, jitter: bool) -> Result<()>;
    fn current(&self) -> bool;
    fn check_cooldown(&self) -> Result<()>;
    fn hold(&self, seconds: u64, problem: &'static str) -> Result<()>;
}

pub(crate) trait Store {
    fn installation(&self, issuer: &str) -> Result<Zeroizing<String>>;
    fn persist(&self, issuer: &str, session: ExchangeMatrixSession) -> Result<()>;
    fn delete(&self, issuer: &str, server: &str, user: &str) -> Result<()>;
}
impl Store for IssuerExchangeStore {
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
        self.delete_session(issuer, server, user)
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
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Session {
    user_id: OwnedString,
    device_id: OwnedString,
    access_token: OwnedString,
    refresh_token: OwnedString,
    expires_in_ms: u64,
}
#[derive(Deserialize)]
#[serde(transparent)]
struct OwnedString(#[serde(deserialize_with = "decode_string")] Zeroizing<String>);
fn decode_string<'de, D: serde::Deserializer<'de>>(
    d: D,
) -> std::result::Result<Zeroizing<String>, D::Error> {
    String::deserialize(d).map(Zeroizing::new)
}
impl std::ops::Deref for OwnedString {
    type Target = str;
    fn deref(&self) -> &str {
        self.0.as_str()
    }
}

pub(crate) type SessionKey = (String, String, String);
type Cooldown = (Instant, (u64, u64), &'static str);
/// Locks are scoped to one account; cooldowns survive calls but never a retired epoch.
#[derive(Default)]
pub(crate) struct SessionCoordinator {
    locks: Mutex<BTreeMap<SessionKey, Arc<Mutex<()>>>>,
    cooldowns: Mutex<BTreeMap<SessionKey, Cooldown>>,
    pub(crate) generation: std::sync::atomic::AtomicU64,
}
impl SessionCoordinator {
    pub(crate) fn invalidate(&self) {
        self.generation
            .fetch_add(1, std::sync::atomic::Ordering::SeqCst);
        if let Ok(mut holds) = self.cooldowns.lock() {
            holds.clear();
        }
    }
    pub(crate) fn slot(&self, key: &SessionKey) -> Result<Arc<Mutex<()>>> {
        let mut locks = self.locks.lock().map_err(|_| "matrix_storage")?;
        locks.retain(|_, slot| Arc::strong_count(slot) > 1);
        Ok(locks.entry(key.clone()).or_default().clone())
    }
    pub(crate) fn check(&self, key: &SessionKey, epoch: (u64, u64), now: Instant) -> Result<()> {
        let mut holds = self.cooldowns.lock().map_err(|_| "matrix_storage")?;
        holds.retain(|_, (until, _, _)| *until > now);
        match holds.get(key) {
            Some((_, stamp, problem)) if *stamp == epoch => Err(*problem),
            _ => {
                holds.remove(key);
                Ok(())
            }
        }
    }
    pub(crate) fn hold(
        &self,
        key: &SessionKey,
        epoch: (u64, u64),
        now: Instant,
        seconds: u64,
        problem: &'static str,
    ) -> Result<()> {
        // Bound representable deadlines, never the server's ordinary day-long cooldown.
        let until = now
            .checked_add(Duration::from_secs(seconds.min(315_360_000)))
            .ok_or("matrix_retry_later")?;
        let mut holds = self.cooldowns.lock().map_err(|_| "matrix_storage")?;
        holds.retain(|_, (until, _, _)| *until > now);
        holds.insert(key.clone(), (until, epoch, problem));
        Ok(())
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
    if spent.saturating_add(bound) > 75_000 {
        return Err(problem);
    }
    *spent += bound;
    runtime.wait(seconds, jitter)
}
fn secret_valid(raw: &str) -> bool {
    !raw.is_empty() && raw.len() <= 8192 && raw.bytes().all(|b| (0x21..=0x7e).contains(&b))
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
    fn string(body: &[u8], at: &mut usize) -> Option<Zeroizing<String>> {
        let start = *at;
        *at += 1;
        while let Some(&byte) = body.get(*at) {
            *at += 1;
            match byte {
                b'"' => {
                    return serde_json::from_slice::<String>(&body[start..*at])
                        .ok()
                        .map(Zeroizing::new)
                }
                b'\\' => {
                    body.get(*at)?;
                    *at += 1;
                }
                _ => {}
            }
        }
        None
    }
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
                let Some(value) = string(body, &mut at) else {
                    break;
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
                    let Some(value) = string(body, &mut at) else {
                        break;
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

pub(crate) struct Request<'a> {
    pub url: Option<&'a str>,
    pub server: &'a str,
    pub issuer: &'a str,
    pub subject: &'a str,
}

pub(crate) fn exchange(
    request: &Request<'_>,
    runtime: &impl Runtime,
    store: &impl Store,
) -> Result<Outcome> {
    exchange_with_gate(MATRIX_SESSION_EXCHANGE_COMPILED_ON, request, runtime, store)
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
    let installation = store.installation(&issuer)?;
    let mut spent = 0;
    let body = Zeroizing::new(format!(
        "{{\"installation_id\":\"{}\",\"role\":\"app\",\"initial_device_display_name\":\"Kodera Desktop\"}}", installation.as_str()));
    let (mut unavailable, mut not_ready, mut unauthorized, mut limited) = (0, 0, 0, 0);
    // Also bound alternating status sequences; exhausting this budget never permits fallback.
    for _ in 0..12 {
        if !runtime.current() {
            return Err("matrix_cancelled");
        }
        let id = runtime.fresh_id(request.subject)?;
        if !secret_valid(&id) {
            return Err("matrix_unauthenticated");
        }
        let response = runtime.post(request.url.unwrap(), Some(&id), &body);
        drop(id);
        let response = response?;
        if let Some(seconds) = response.retry_after.filter(|seconds| *seconds > 75) {
            runtime.hold(
                seconds,
                if response.status == 429 {
                    "matrix_rate_limited"
                } else {
                    "matrix_retry_later"
                },
            )?;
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
                    let session: Session =
                        serde_json::from_slice(&response.body).map_err(|_| "matrix_protocol")?;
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
                    let stored = ExchangeMatrixSession::new(
                        request.server,
                        &session.user_id,
                        &session.device_id,
                        &installation,
                        &session.access_token,
                        &session.refresh_token,
                    )
                    .map_err(|_| "matrix_protocol")?;
                    store.persist(&issuer, stored)?;
                    Ok(Outcome::Ready(Bootstrap {
                        base_url: origin.clone(),
                        user_id: user.clone(),
                        device_id: session.device_id.to_string(),
                        access_token: session.access_token.0,
                    }))
                })();
                if validated.is_err() {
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
                        .max(15 << (unavailable - 1)),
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

/// The host is the sole owner of the refresh chain. A refused chain re-exchanges silently.
pub(crate) fn refresh(
    request: &Request<'_>,
    runtime: &impl Runtime,
    store: &IssuerExchangeStore,
) -> Result<Outcome> {
    refresh_with_gate(MATRIX_SESSION_EXCHANGE_COMPILED_ON, request, runtime, store)
}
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
    if !runtime.current() {
        return Err("matrix_cancelled");
    }
    let user = format!("@{}:{}", request.subject, request.server);
    let Some(entry) = store.load(request.issuer).map_err(|_| "matrix_storage")? else {
        return exchange_with_gate(enabled, request, runtime, store);
    };
    let Some(session) = entry.session(request.server, &user) else {
        return exchange_with_gate(enabled, request, runtime, store);
    };
    let mut body = Zeroizing::new(vec![0; 16384]);
    let length = {
        let mut writer = std::io::Cursor::new(body.as_mut_slice());
        serde_json::to_writer(
            &mut writer,
            &std::collections::BTreeMap::from([(
                "refresh_token",
                session.refresh_token().expose_for_keychain_write(),
            )]),
        )
        .map_err(|_| "matrix_protocol")?;
        writer.position() as usize
    };
    body.truncate(length);
    let response = runtime.post(
        &format!("{origin}/_matrix/client/v3/refresh"),
        None,
        std::str::from_utf8(&body).map_err(|_| "matrix_protocol")?,
    )?;
    if matches!(response.status, 401 | 403) {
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
        #[derive(Deserialize)]
        #[serde(deny_unknown_fields)]
        struct Refreshed {
            access_token: OwnedString,
            refresh_token: Option<OwnedString>,
            expires_in_ms: u64,
        }
        if response.oversized || response.body.len() > MAX_RESPONSE {
            return Err("matrix_protocol");
        }
        let next: Refreshed =
            serde_json::from_slice(&response.body).map_err(|_| "matrix_protocol")?;
        let refresh = next
            .refresh_token
            .as_deref()
            .unwrap_or(session.refresh_token().expose_for_keychain_write());
        if !secret_valid(&next.access_token) || !secret_valid(refresh) || next.expires_in_ms == 0 {
            return Err("matrix_protocol");
        }
        if !runtime.current() {
            return Err("matrix_cancelled");
        }
        let next_session = ExchangeMatrixSession::new(
            request.server,
            &user,
            session.device_id(),
            entry.installation_id(),
            &next.access_token,
            refresh,
        )
        .map_err(|_| "matrix_protocol")?;
        store.persist(request.issuer, next_session)?;
        Ok(Outcome::Ready(Bootstrap {
            base_url: origin.clone(),
            user_id: user,
            device_id: session.device_id().into(),
            access_token: next.access_token.0,
        }))
    })();
    if result.is_err() {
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
        if bearer.is_some_and(|value| !secret_valid(value))
            || body.len() > 16384
            || body.contains(['\n', '\r', '\0'])
        {
            return Err("matrix_protocol");
        }
        // Preallocate once, so secret-bearing config never reallocates an abandoned buffer.
        let mut config = Zeroizing::new(String::with_capacity(65536));
        config.push_str("url = ");
        quote(&mut config, url);
        config.push_str("\nrequest = \"POST\"\nheader = \"Content-Type: application/json\"\n");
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
        config.push_str("data-binary = ");
        quote(&mut config, body);
        config.push('\n');
        let mut child = command()
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()
            .map_err(|_| "matrix_unreachable")?;
        let result = (|| {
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
        responses: RefCell<VecDeque<Response>>,
        issued: Cell<usize>,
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
            true
        }
    }
    impl Store for Fake {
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
    fn release_gate_and_unadvertised_or_invalid_urls_precede_every_side_effect() {
        let fake = Fake::default();
        const { assert!(!MATRIX_SESSION_EXCHANGE_COMPILED_ON) };
        assert!(matches!(
            exchange_with_gate(
                MATRIX_SESSION_EXCHANGE_COMPILED_ON,
                &request(),
                &fake,
                &fake
            ),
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
    fn direct_production_entry_points_are_dark() {
        let fake = Fake::default();
        let store = IssuerExchangeStore::new();
        assert!(matches!(
            exchange(&request(), &fake, &fake),
            Ok(Outcome::Disabled)
        ));
        assert!(matches!(
            refresh(&request(), &fake, &store),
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
            assert!(matches!(fake.run(), Err("matrix_retry_later")));
            assert_eq!(*fake.waits.borrow(), [(15, true), (30, true)]);
            assert_eq!(fake.issued.get(), 3);
            assert!(matches!(fake.run(), Err("matrix_retry_later")));
            assert_eq!(fake.issued.get(), 3);
        }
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
            fake.responses.borrow_mut()[0].retry_after = Some(86400);
            assert!(matches!(fake.run(), Err(e) if e == error));
            assert!(fake.waits.borrow().is_empty());
            assert!(matches!(fake.run(), Err(e) if e == error));
            assert_eq!(fake.posts.borrow().len(), 1);
            fake.clock.set(86400);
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
        assert!(state.check(&key, (1, 0), now).is_ok());
        state
            .hold(&key, (1, 0), now, 86400, "matrix_retry_later")
            .unwrap();
        state.invalidate();
        assert!(state.check(&key, (1, 0), now).is_ok());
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
            let _guard = chain.lock().unwrap();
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
            .try_lock()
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
        assert_eq!(sessions.locks.lock().unwrap().len(), 1);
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
