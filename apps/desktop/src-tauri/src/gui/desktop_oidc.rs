//! Native TLS token exchange and single-use browser loopbacks. Refresh credentials never cross IPC.

use super::{resolve_js_promise, GuiWindowAction, WebViewIpcOutcome};
use crate::{
    DeepLinkAdmissionPolicy, KeychainCredentialStore, KeychainSecretKind, OidcIssuerAllowlist,
    OidcLoopbackError, OidcLoopbackListener, OidcPkceSession,
};
use kodera_rs::{sha256, validate_docs_host};
use serde::Deserialize;
use serde_json::{json, Value};
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use zeroize::{Zeroize, Zeroizing};

mod matrix_lifecycle;
use matrix_lifecycle::{ClearFence, MatrixLifecycle};

const BROWSER_LAUNCH_GRACE: Duration = Duration::from_millis(300);
const INTERACTIVE_TIMEOUT_MS: u64 = 180_000;
const MAX_RESPONSE_BYTES: u64 = 128 * 1024;
type NativeResult<T> = Result<T, String>;
type RefreshLocks = Arc<Mutex<std::collections::BTreeMap<String, Arc<RefreshSlot>>>>;
enum TokenDestination<'a> {
    Active(&'a RefreshSlot, Option<&'a crate::RedactedSessionSecret>),
    Detached(&'a mut crate::RedactedSessionSecret),
}

struct TokenRevision {
    reset: u64,
    slot: u64,
    clear_epoch: u64,
}
#[derive(Default)]
struct RefreshSlot {
    lock: Mutex<()>,
    matrix_operation: Mutex<()>,
    realm_transition: Mutex<()>,
    revision: AtomicU64,
    clear_epoch: AtomicU64,
}
struct RefreshLease<'a> {
    slots: &'a RefreshLocks,
    slot: Option<Arc<RefreshSlot>>,
}
impl Drop for RefreshLease<'_> {
    fn drop(&mut self) {
        // Release our reference before pruning, under the same map lock as acquisitions.
        if let Ok(mut slots) = self.slots.lock() {
            self.slot.take();
            slots.retain(|_, slot| Arc::strong_count(slot) > 1);
        }
    }
}

pub(super) struct AdmittedIssuerSlot {
    locks: RefreshLocks,
    slot: Option<Arc<RefreshSlot>>,
    clear_epoch: u64,
}
impl Drop for AdmittedIssuerSlot {
    fn drop(&mut self) {
        if let Ok(mut slots) = self.locks.lock() {
            self.slot.take();
            slots.retain(|_, entry| Arc::strong_count(entry) > 1);
        }
    }
}

pub struct NativeOidcHttpResponse {
    pub status: u16,
    pub body: Zeroizing<Vec<u8>>,
}

/// The body is supplied on stdin, never through process arguments or diagnostics.
pub trait NativeOidcHttpClient: Send + Sync {
    fn post_form(&self, url: &str, body: &str) -> NativeResult<NativeOidcHttpResponse>;
}

pub trait NativeBrowserLauncher: Send + Sync {
    /// Returns a per-launch failure signal, including exits after the startup grace period.
    fn open(&self, url: &str) -> NativeResult<Arc<AtomicBool>>;
}

pub struct StdOidcHttpClient;
pub struct StdBrowserLauncher;

fn validate_browser_url(url: &str) -> NativeResult<()> {
    if !url.starts_with("https://")
        || url.len() > 2048
        || !url.is_ascii()
        || url
            .bytes()
            .any(|b| b <= 0x20 || b >= 0x7f || matches!(b, b'\'' | b'"' | b'\\'))
    {
        return Err("oidc_invalid_url".into());
    }
    let host = url[8..].split('/').next().unwrap_or("");
    validate_docs_host(host).map_err(|_| "oidc_invalid_url".to_string())
}

impl StdOidcHttpClient {
    fn command(url: &str) -> Command {
        let mut command = crate::system_curl::command();
        command.args([
            "--max-time",
            "15",
            "--header",
            "Content-Type: application/x-www-form-urlencoded",
            "--data-binary",
            "@-",
            "-w",
            "\\n%{http_code}",
            "--",
            url,
        ]);
        command
    }
}

#[test]
fn oidc_transport_uses_hardened_system_curl() {
    let command = StdOidcHttpClient::command("https://auth.example.org/token");
    crate::system_curl::assert_hardened(&command);
    let args: Vec<_> = command
        .get_args()
        .map(|arg| arg.to_str().unwrap())
        .collect();
    assert!(args.windows(2).any(|args| args == ["--max-time", "15"]));
    assert!(args.windows(2).any(|args| args == ["--data-binary", "@-"]));
    assert!(args
        .windows(2)
        .any(|args| args == ["-w", "\\n%{http_code}"]));
    assert!(args.iter().all(|arg| !arg.as_bytes().contains(&b'\n')));
    assert_eq!(
        &args[args.len() - 2..],
        ["--", "https://auth.example.org/token"]
    );
    let leading_dash = StdOidcHttpClient::command("-untrusted-url");
    let args: Vec<_> = leading_dash
        .get_args()
        .map(|arg| arg.to_str().unwrap())
        .collect();
    assert_eq!(&args[args.len() - 2..], ["--", "-untrusted-url"]);
}

#[test]
fn oidc_system_curl_renders_escaped_write_out_newline() {
    // A URL without a host fails locally; curl still renders the status suffix without network I/O.
    let output = StdOidcHttpClient::command("https://")
        .stdin(Stdio::null())
        .stderr(Stdio::null())
        .output()
        .unwrap();
    assert!(!output.status.success());
    assert_eq!(output.stdout, b"\n000");
}

impl NativeOidcHttpClient for StdOidcHttpClient {
    fn post_form(&self, url: &str, body: &str) -> NativeResult<NativeOidcHttpResponse> {
        validate_browser_url(url)?;
        let mut command = Self::command(url);
        let input = Zeroizing::new(body.to_owned());
        let mut child = command
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            // Discard diagnostics so error bodies or proxy details cannot reach inherited logs.
            .stderr(Stdio::null())
            .spawn()
            .map_err(|_| "oidc_transport".to_string())?;
        let write_result = child
            .stdin
            .take()
            .ok_or_else(|| "oidc_transport".to_string())
            .and_then(|mut stdin| {
                stdin
                    .write_all(input.as_bytes())
                    .map_err(|_| "oidc_transport".to_string())
            });
        if write_result.is_err() {
            let _ = child.kill();
            let _ = child.wait();
            return Err("oidc_transport".into());
        }
        let mut output = Zeroizing::new(Vec::new());
        let read_result = child
            .stdout
            .take()
            .ok_or_else(|| "oidc_transport".to_string())
            .and_then(|stdout| {
                stdout
                    .take(MAX_RESPONSE_BYTES + 1)
                    .read_to_end(&mut output)
                    .map_err(|_| "oidc_transport".to_string())
            });
        if read_result.is_err() || output.len() as u64 > MAX_RESPONSE_BYTES {
            let _ = child.kill();
            let _ = child.wait();
            return Err("oidc_transport".into());
        }
        if !child
            .wait()
            .map_err(|_| "oidc_transport".to_string())?
            .success()
        {
            return Err("oidc_transport".into());
        }
        let split = output
            .iter()
            .rposition(|b| *b == b'\n')
            .ok_or_else(|| "oidc_transport".to_string())?;
        let status = std::str::from_utf8(&output[split + 1..])
            .ok()
            .and_then(|s| s.parse().ok())
            .ok_or_else(|| "oidc_transport".to_string())?;
        output.truncate(split);
        Ok(NativeOidcHttpResponse {
            status,
            body: output,
        })
    }
}

impl NativeBrowserLauncher for StdBrowserLauncher {
    fn open(&self, url: &str) -> NativeResult<Arc<AtomicBool>> {
        validate_browser_url(url)?;
        #[cfg(target_os = "macos")]
        let mut command = {
            let mut c = Command::new("/usr/bin/open");
            c.arg(url);
            c
        };
        #[cfg(not(any(target_os = "macos", target_os = "windows")))]
        let mut command = {
            let mut c = Command::new("xdg-open");
            c.arg(url);
            c
        };
        #[cfg(target_os = "windows")]
        let mut command = {
            let mut c = Command::new("powershell.exe");
            c.args(["-NoProfile", "-NonInteractive", "-Command", "$ErrorActionPreference='Stop'; $u=[Console]::In.ReadToEnd(); Start-Process -FilePath $u"]);
            c
        };
        let mut child = command
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .map_err(|_| "oidc_browser".to_string())?;
        #[cfg(target_os = "windows")]
        if child
            .stdin
            .take()
            .ok_or_else(|| "oidc_browser".to_string())?
            .write_all(url.as_bytes())
            .is_err()
        {
            let _ = terminate_browser_launcher(child);
            return Err("oidc_browser".into());
        }
        #[cfg(not(target_os = "windows"))]
        drop(child.stdin.take());
        wait_for_browser_launcher(child, BROWSER_LAUNCH_GRACE)
    }
}

// Keep child ownership outside the fallible spawn closure until handoff succeeds.
fn reap_browser_launcher(
    child: Child,
    failed: Arc<AtomicBool>,
    terminate: bool,
    spawn: impl FnOnce(Box<dyn FnOnce() + Send>) -> std::io::Result<()>,
) -> NativeResult<()> {
    let child = Arc::new(Mutex::new(Some(child)));
    if terminate {
        if let Some(child) = child.lock().map_err(|_| "oidc_browser")?.as_mut() {
            let _ = child.kill();
        }
    }
    let owned = child.clone();
    if spawn(Box::new(move || {
        if let Ok(mut slot) = owned.lock() {
            if let Some(mut child) = slot.take() {
                drop(slot);
                if !matches!(child.wait(), Ok(status) if status.success()) {
                    failed.store(true, Ordering::SeqCst);
                }
            }
        }
    }))
    .is_err()
    {
        if let Some(mut child) = child.lock().map_err(|_| "oidc_browser")?.take() {
            let _ = child.kill();
            let _ = child.wait();
        }
        return Err("oidc_browser".into());
    }
    Ok(())
}
fn spawn_browser_reaper(work: Box<dyn FnOnce() + Send>) -> std::io::Result<()> {
    std::thread::Builder::new()
        .name("browser-launcher-reaper".into())
        .spawn(work)
        .map(|_| ())
}
fn terminate_browser_launcher(child: Child) -> NativeResult<()> {
    reap_browser_launcher(
        child,
        Arc::new(AtomicBool::new(false)),
        true,
        spawn_browser_reaper,
    )
}

fn wait_for_browser_launcher(mut child: Child, grace: Duration) -> NativeResult<Arc<AtomicBool>> {
    let failed = Arc::new(AtomicBool::new(false));
    let deadline = Instant::now() + grace;
    loop {
        match child.try_wait() {
            Ok(Some(status)) => {
                return if status.success() {
                    Ok(failed)
                } else {
                    Err("oidc_browser".into())
                }
            }
            Ok(None) if Instant::now() < deadline => std::thread::sleep(Duration::from_millis(10)),
            Ok(None) => {
                // Foreground browser helpers and cold OS launchers may stay alive.
                // Accept callbacks now, but report a later failure to the pending wait.
                reap_browser_launcher(child, failed.clone(), false, spawn_browser_reaper)?;
                return Ok(failed);
            }
            Err(_) => {
                let _ = terminate_browser_launcher(child);
                return Err("oidc_browser".into());
            }
        }
    }
}

#[cfg(all(test, unix))]
mod browser_launcher_tests {
    use super::*;

    #[test]
    fn reaper_spawn_failure_kills_and_reaps_owned_child_without_panicking() {
        for terminate in [false, true] {
            let child = Command::new("sh")
                .args(["-c", "read -r release"])
                .stdin(Stdio::piped())
                .spawn()
                .unwrap();
            let pid = child.id().to_string();
            assert_eq!(
                reap_browser_launcher(child, Arc::new(AtomicBool::new(false)), terminate, |_| Err(
                    std::io::Error::other("synthetic thread quota")
                )),
                Err("oidc_browser".into())
            );
            assert!(!Command::new("ps")
                .args(["-p", &pid, "-o", "stat="])
                .output()
                .unwrap()
                .status
                .success());
        }
    }

    #[test]
    fn matrix_wait_observes_launcher_failure_after_browser_handoff() {
        struct FailingLauncher;
        impl NativeBrowserLauncher for FailingLauncher {
            fn open(&self, _: &str) -> NativeResult<Arc<AtomicBool>> {
                let failed = Arc::new(AtomicBool::new(false));
                let signal = failed.clone();
                std::thread::Builder::new()
                    .spawn(move || signal.store(true, Ordering::SeqCst))
                    .unwrap();
                Ok(failed)
            }
        }
        let started = Instant::now();
        let services = NativeOidcServices {
            browser: Arc::new(FailingLauncher),
            ..NativeOidcServices::default()
        };
        assert_eq!(services.execute("desktop_matrix_sso_loopback",
            r#"{"homeserver_origin":"https://community.kodera.io","state":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}"#,
            &DeepLinkAdmissionPolicy::default(), 0, None), Err("oidc_browser".into()));
        assert!(started.elapsed() < Duration::from_secs(2));
    }

    #[test]
    fn matrix_accepts_real_callback_after_invalid_connections() {
        struct ProbedLauncher(Mutex<Option<std::thread::JoinHandle<()>>>);
        impl NativeBrowserLauncher for ProbedLauncher {
            fn open(&self, url: &str) -> NativeResult<Arc<AtomicBool>> {
                let redirect = decode_query(url.split_once("redirectUrl=").unwrap().1).unwrap();
                let worker = std::thread::spawn(move || {
                    let authority = redirect
                        .strip_prefix("http://")
                        .unwrap()
                        .split('/')
                        .next()
                        .unwrap();
                    let state = redirect.split_once("state=").unwrap().1;
                    // A browser preconnect, invalid target, then a different login's state.
                    let preconnect = TcpStream::connect(authority).unwrap();
                    drop(preconnect);
                    for target in [
                        "/",
                        "/espace/callback?state=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb&loginToken=wrong",
                    ] {
                        let mut stream = TcpStream::connect(authority).unwrap();
                        stream
                            .set_read_timeout(Some(Duration::from_secs(3)))
                            .unwrap();
                        write!(stream, "GET {target} HTTP/1.1\r\nHost: {authority}\r\n\r\n")
                            .unwrap();
                        let mut reply = String::new();
                        stream.read_to_string(&mut reply).unwrap();
                        assert!(reply.starts_with("HTTP/1.1 400 Bad Request"));
                    }
                    let mut stream = TcpStream::connect(authority).unwrap();
                    stream
                        .set_read_timeout(Some(Duration::from_secs(3)))
                        .unwrap();
                    write!(stream, "GET /espace/callback?state={state}&loginToken=real-token HTTP/1.1\r\nHost: {authority}\r\n\r\n").unwrap();
                    let mut reply = String::new();
                    stream.read_to_string(&mut reply).unwrap();
                    assert!(reply.starts_with("HTTP/1.1 200 OK"));
                });
                *self.0.lock().unwrap() = Some(worker);
                Ok(Arc::new(AtomicBool::new(false)))
            }
        }
        let launcher = Arc::new(ProbedLauncher(Mutex::new(None)));
        let services = NativeOidcServices {
            browser: launcher.clone(),
            timeout_ms: 3_000,
            ..NativeOidcServices::default()
        };
        let reply = services.execute("desktop_matrix_sso_loopback",
            r#"{"homeserver_origin":"https://community.kodera.io","state":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}"#,
            &DeepLinkAdmissionPolicy::default(), 0, None).unwrap();
        launcher.0.lock().unwrap().take().unwrap().join().unwrap();
        assert_eq!(reply["ok"], true);
        assert!(reply["callback_uri"]
            .as_str()
            .unwrap()
            .contains("loginToken=real-token&state=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"));
    }

    #[test]
    fn immediate_launcher_success_and_failure_are_reported() {
        for (script, expected) in [
            ("exit 0", Ok(false)),
            ("exit 1", Err("oidc_browser".into())),
        ] {
            let child = Command::new("sh").args(["-c", script]).spawn().unwrap();
            let started = Instant::now();
            assert_eq!(
                wait_for_browser_launcher(child, BROWSER_LAUNCH_GRACE)
                    .map(|failed| failed.load(Ordering::SeqCst)),
                expected
            );
            assert!(started.elapsed() < Duration::from_secs(2));
        }
    }

    struct ScriptLauncher {
        script: &'static str,
        callback_delay: Option<Duration>,
    }

    impl NativeBrowserLauncher for ScriptLauncher {
        fn open(&self, url: &str) -> NativeResult<Arc<AtomicBool>> {
            let child = Command::new("sh")
                .args(["-c", self.script])
                .spawn()
                .unwrap();
            if let Some(delay) = self.callback_delay {
                let query: std::collections::BTreeMap<_, _> = url
                    .split_once('?')
                    .unwrap()
                    .1
                    .split('&')
                    .map(|pair| {
                        let (key, value) = pair.split_once('=').unwrap();
                        (key.to_owned(), decode_query(value).unwrap())
                    })
                    .collect();
                let redirect = query["redirect_uri"].clone();
                let state = query["state"].clone();
                std::thread::spawn(move || {
                    std::thread::sleep(delay);
                    let (authority, path) = redirect
                        .strip_prefix("http://")
                        .unwrap()
                        .split_once('/')
                        .unwrap();
                    let mut stream = TcpStream::connect(authority).unwrap();
                    write!(stream, "GET /{path}?code=one-use-code&state={state}&iss=https%3A%2F%2Fauth.kodera.io%2Frealms%2Fcommunity HTTP/1.1\r\nHost: {authority}\r\n\r\n").unwrap();
                    let mut reply = String::new();
                    stream.read_to_string(&mut reply).unwrap();
                    assert!(reply.starts_with("HTTP/1.1 200"));
                });
            }
            wait_for_browser_launcher(child, BROWSER_LAUNCH_GRACE)
        }
    }

    struct CallbackHttp;
    impl NativeOidcHttpClient for CallbackHttp {
        fn post_form(&self, _: &str, _: &str) -> NativeResult<NativeOidcHttpResponse> {
            // Reaching token exchange proves the callback was accepted.
            Err("test_token_exchange".into())
        }
    }

    fn sign_in(launcher: ScriptLauncher) -> NativeResult<Value> {
        NativeOidcServices {
            browser: Arc::new(launcher),
            http: Arc::new(CallbackHttp),
            ..NativeOidcServices::default()
        }
        .execute(
            "desktop_oidc_exchange_loopback",
            r#"{"issuer_origin":"https://auth.kodera.io","realm":"community","client_id":"kodera-desktop"}"#,
            &DeepLinkAdmissionPolicy::default(),
            0,
            None,
        )
    }

    #[test]
    fn sign_in_reports_delayed_launcher_failure_before_interactive_timeout() {
        let started = Instant::now();
        assert_eq!(
            sign_in(ScriptLauncher {
                script: "sleep 0.5; exit 1",
                callback_delay: None,
            }),
            Err("oidc_browser".into())
        );
        assert!(started.elapsed() < Duration::from_secs(2));
    }

    #[test]
    fn sign_in_accepts_callbacks_after_successful_exit_or_while_launcher_is_running() {
        for script in ["exit 0", "sleep 0.5; exit 0", "sleep 1; exit 0"] {
            assert_eq!(
                sign_in(ScriptLauncher {
                    script,
                    callback_delay: Some(Duration::from_millis(650)),
                }),
                Err("test_token_exchange".into())
            );
        }
    }

    #[test]
    fn long_running_launcher_is_accepted_then_reaped_after_exit() {
        let mut child = Command::new("sh")
            .args(["-c", "read -r release; exit 0"])
            .stdin(Stdio::piped())
            .spawn()
            .unwrap();
        let pid = child.id().to_string();
        let mut stdin = child.stdin.take().unwrap();
        let started = Instant::now();
        assert_eq!(
            wait_for_browser_launcher(child, BROWSER_LAUNCH_GRACE)
                .map(|failed| failed.load(Ordering::SeqCst)),
            Ok(false)
        );
        assert!(started.elapsed() < Duration::from_secs(2));

        // `ps` sees zombies too: absence proves the detached waiter reaped it.
        let is_present = || {
            Command::new("ps")
                .args(["-p", &pid, "-o", "stat="])
                .output()
                .unwrap()
                .status
                .success()
        };
        assert!(is_present(), "the foreground launcher must remain alive");
        stdin.write_all(b"release\n").unwrap();
        drop(stdin);
        let deadline = Instant::now() + Duration::from_secs(2);
        while is_present() {
            assert!(Instant::now() < deadline, "launcher was not reaped");
            std::thread::sleep(Duration::from_millis(10));
        }
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct OidcArgs {
    command: Option<String>,
    issuer_origin: String,
    realm: String,
    client_id: String,
    #[serde(default)]
    registration: bool,
    ui_locales: Option<String>,
    prompt: Option<String>,
    kc_action: Option<String>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ClearArgs {
    command: Option<String>,
    #[serde(default, deserialize_with = "present_json_value")]
    issuer_origin: Option<Value>,
    realm: String,
}
// Preserve explicit null so only an omitted field selects the legacy clear scope.
fn present_json_value<'de, D: serde::Deserializer<'de>>(d: D) -> Result<Option<Value>, D::Error> {
    Value::deserialize(d).map(Some)
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct MatrixArgs {
    command: Option<String>,
    homeserver_origin: String,
    state: String,
}

#[derive(Clone)]
pub(super) struct NativeOidcServices {
    pub http: Arc<dyn NativeOidcHttpClient>,
    pub browser: Arc<dyn NativeBrowserLauncher>,
    pub keychain: Arc<Mutex<KeychainCredentialStore>>,
    pub allowlist: OidcIssuerAllowlist,
    /// Explicitly configured Self-Host Wizard Matrix homeserver host (exact-match only, kept
    /// strictly separate from the OIDC IdP issuer allowlist).
    pub self_host_matrix_host: Option<String>,
    pub timeout_ms: u64,
    // Global reset generation; refresh rotation only advances its own slot.
    pub revision: Arc<AtomicU64>,
    pub epoch: Arc<AtomicU64>,
    refresh_locks: RefreshLocks,
    matrix_sessions: Arc<crate::matrix_exchange::SessionCoordinator>,
    matrix_lifecycle: Arc<MatrixLifecycle>,
}
impl Default for NativeOidcServices {
    fn default() -> Self {
        Self {
            http: Arc::new(StdOidcHttpClient),
            browser: Arc::new(StdBrowserLauncher),
            keychain: Arc::new(Mutex::new(KeychainCredentialStore::new())),
            allowlist: OidcIssuerAllowlist::kodera_default(),
            self_host_matrix_host: None,
            timeout_ms: INTERACTIVE_TIMEOUT_MS,
            revision: Arc::new(AtomicU64::new(0)),
            epoch: Arc::new(AtomicU64::new(0)),
            refresh_locks: Arc::default(),
            matrix_sessions: Arc::default(),
            matrix_lifecycle: Arc::default(),
        }
    }
}

pub(super) struct NativeOidcTask {
    pub services: NativeOidcServices,
    pub policy: DeepLinkAdmissionPolicy,
    pub command: String,
    pub body: Zeroizing<String>,
    pub document_id: String,
    pub request_id: u64,
    pub epoch: u64,
    pub(super) issuer_slot: Option<AdmittedIssuerSlot>,
    pub(super) clear_fence: Option<ClearFence>,
}
impl NativeOidcTask {
    pub fn run(self) -> WebViewIpcOutcome {
        let interactive = matches!(
            self.command.as_str(),
            "desktop_oidc_exchange_loopback" | "desktop_matrix_sso_loopback"
        );
        let result = self.services.execute(
            &self.command,
            &self.body,
            &self.policy,
            self.epoch,
            self.issuer_slot.as_ref(),
        );
        drop(self.clear_fence);
        if self.command == "desktop_oidc_clear_session" {
            self.services.schedule_matrix_maintenance();
        }
        let ok = result.is_ok();
        let payload = result.unwrap_or_else(|error| json!({"ok":false,"error":error}));
        WebViewIpcOutcome {
            eval_scripts: vec![resolve_js_promise(
                &self.document_id,
                self.request_id,
                ok,
                &payload.to_string(),
            )],
            window_action: interactive.then_some(GuiWindowAction::ShowAndFocus),
        }
    }
}

fn valid_realm(realm: &str) -> bool {
    (1..=63).contains(&realm.len())
        && realm
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')
        && realm.as_bytes()[0].is_ascii_alphanumeric()
        && realm.as_bytes()[realm.len() - 1].is_ascii_alphanumeric()
}
fn valid_state(state: &str) -> bool {
    (16..=128).contains(&state.len())
        && state
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-'))
}
fn constant_time_equal(a: &[u8], b: &[u8]) -> bool {
    let mut diff = a.len() ^ b.len();
    for (i, byte) in a.iter().enumerate() {
        diff |= usize::from(*byte ^ b.get(i).copied().unwrap_or(0));
    }
    diff == 0
}
fn encode(raw: &str) -> String {
    let mut result = String::new();
    for b in raw.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            result.push(char::from(b));
        } else {
            result.push_str(&format!("%{b:02X}"));
        }
    }
    result
}
fn form(pairs: &[(&str, &str)]) -> Zeroizing<String> {
    use std::fmt::Write as _;
    let capacity: usize = pairs
        .iter()
        .map(|(key, value)| key.len() + 2 + 3 * value.len())
        .sum();
    let mut result = Zeroizing::new(String::with_capacity(capacity));
    for (index, (key, value)) in pairs.iter().enumerate() {
        if index > 0 {
            result.push('&');
        }
        result.push_str(key);
        result.push('=');
        for byte in value.bytes() {
            if byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_' | b'.' | b'~') {
                result.push(char::from(byte));
            } else {
                let _ = write!(result, "%{byte:02X}");
            }
        }
    }
    result
}
pub(super) fn base64url(bytes: &[u8]) -> String {
    const TABLE: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut out = String::new();
    for chunk in bytes.chunks(3) {
        let value = (u32::from(chunk[0]) << 16)
            | (u32::from(*chunk.get(1).unwrap_or(&0)) << 8)
            | u32::from(*chunk.get(2).unwrap_or(&0));
        for shift in [18, 12, 6, 0].into_iter().take(chunk.len() + 1) {
            out.push(char::from(TABLE[((value >> shift) & 63) as usize]));
        }
    }
    out
}
fn random_secret() -> NativeResult<Zeroizing<String>> {
    let mut bytes = Zeroizing::new([0u8; 32]);
    getrandom::fill(bytes.as_mut()).map_err(|_| "oidc_entropy".to_string())?;
    Ok(Zeroizing::new(base64url(bytes.as_ref())))
}
fn decode_payload(jwt: &str) -> NativeResult<Zeroizing<Vec<u8>>> {
    let parts: Vec<_> = jwt.split('.').collect();
    if parts.len() != 3 || parts.iter().any(|s| s.is_empty()) || jwt.len() > 64 * 1024 {
        return Err("oidc_invalid_identity".into());
    }
    let mut output = Zeroizing::new(Vec::new());
    let mut bits = 0u32;
    let mut count = 0;
    for b in parts[1].bytes() {
        let v = match b {
            b'A'..=b'Z' => b - b'A',
            b'a'..=b'z' => b - b'a' + 26,
            b'0'..=b'9' => b - b'0' + 52,
            b'-' => 62,
            b'_' => 63,
            _ => return Err("oidc_invalid_identity".into()),
        };
        bits = (bits << 6) | u32::from(v);
        count += 6;
        if count >= 8 {
            count -= 8;
            output.push((bits >> count) as u8);
            bits &= (1 << count) - 1;
        }
    }
    if count >= 6 || bits != 0 {
        return Err("oidc_invalid_identity".into());
    }
    Ok(output)
}

/// Origin-and-realm-scoped deterministic version-5 UUID-shaped keychain namespace, derived from SHA-256.
pub(super) fn credential_slot(origin: &str, realm: &str) -> (String, String) {
    namespaced_credential_slot(
        &format!("kodera-desktop-oidc-issuer:{origin}/realms/{realm}"),
        realm,
    )
}
fn legacy_credential_slot(realm: &str) -> (String, String) {
    namespaced_credential_slot(&format!("kodera-desktop-oidc-realm:{realm}"), realm)
}
fn namespaced_credential_slot(namespace: &str, realm: &str) -> (String, String) {
    let mut digest = sha256(namespace.as_bytes());
    digest[6] = (digest[6] & 15) | 0x50;
    digest[8] = (digest[8] & 63) | 0x80;
    let hex = digest[..16]
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect::<String>();
    (
        format!(
            "{}-{}-{}-{}-{}",
            &hex[..8],
            &hex[8..12],
            &hex[12..16],
            &hex[16..20],
            &hex[20..]
        ),
        format!("@{realm}:auth.kodera.io"),
    )
}
fn secret<'de, D: serde::Deserializer<'de>>(d: D) -> Result<Option<Zeroizing<String>>, D::Error> {
    Option::<String>::deserialize(d).map(|v| v.map(Zeroizing::new))
}
#[derive(Deserialize)]
struct TokenResponse {
    #[serde(default, deserialize_with = "secret")]
    access_token: Option<Zeroizing<String>>,
    expires_in: Option<u64>,
    #[serde(default, deserialize_with = "secret")]
    refresh_token: Option<Zeroizing<String>>,
    #[serde(default, deserialize_with = "secret")]
    id_token: Option<Zeroizing<String>>,
    error: Option<String>,
}
#[derive(Deserialize)]
#[serde(untagged)]
enum Audience {
    Single(String),
    Multiple(Vec<String>),
}
impl Audience {
    fn trusts_only(&self, client_id: &str) -> bool {
        match self {
            Self::Single(value) => value == client_id,
            Self::Multiple(values) => {
                !values.is_empty() && values.iter().all(|value| value == client_id)
            }
        }
    }
}
#[derive(Deserialize)]
struct IdentityClaims {
    iss: String,
    sub: String,
    typ: Option<String>,
    nonce: Option<String>,
    aud: Option<Audience>,
    azp: Option<String>,
    amr: Option<Vec<String>>,
    exp: Option<u64>,
}

/// Host-only, non-cloneable response handle. No serialization or IPC representation.
pub(super) struct OneShotIdToken(Option<Zeroizing<String>>, String);
impl OneShotIdToken {
    pub(super) fn take(&mut self) -> Option<Zeroizing<String>> {
        self.0.take()
    }
}
impl std::fmt::Debug for OneShotIdToken {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("[REDACTED]")
    }
}
impl std::fmt::Display for OneShotIdToken {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("[REDACTED]")
    }
}

impl NativeOidcServices {
    /// Always performs a refresh-token grant. The raw ID token never enters the IPC value.
    pub(super) fn force_refresh_for_exchange(
        &self,
        origin: &str,
        realm: &str,
        epoch: u64,
    ) -> NativeResult<OneShotIdToken> {
        if !valid_realm(realm)
            || self.allowlist.validate_admitted_origin(origin).as_deref() != Ok(origin)
        {
            return Err("oidc_invalid_args".into());
        }
        let args = OidcArgs {
            command: None,
            issuer_origin: origin.into(),
            realm: realm.into(),
            client_id: "kodera-desktop".into(),
            registration: false,
            ui_locales: None,
            prompt: None,
            kc_action: None,
        };
        self.refresh(&args, epoch).map(|(mut payload, id)| {
            if let Some(Value::String(access)) = payload.get_mut("access_token") {
                access.zeroize();
            }
            id
        })
    }
    pub(super) fn prune_idle_refresh_slots(&self) {
        if let Ok(mut slots) = self.refresh_locks.lock() {
            slots.retain(|_, slot| Arc::strong_count(slot) > 1);
        }
        self.matrix_sessions.prune_idle();
    }
    fn clear_args(&self, body: &str) -> NativeResult<ClearArgs> {
        let args: ClearArgs =
            serde_json::from_str(body).map_err(|_| "oidc_invalid_args".to_string())?;
        if args
            .command
            .as_deref()
            .is_some_and(|v| v != "desktop_oidc_clear_session")
            || !valid_realm(&args.realm)
        {
            return Err("oidc_invalid_args".into());
        }
        match &args.issuer_origin {
            None => {}
            Some(Value::String(origin)) => {
                if self.allowlist.validate_admitted_origin(origin).as_deref() != Ok(origin.as_str())
                {
                    return Err("oidc_untrusted_issuer".into());
                }
            }
            Some(_) => return Err("oidc_invalid_args".into()),
        }
        Ok(args)
    }
    /// Retire only the selected grant at dispatch; return whether a global reset is needed.
    pub(super) fn prepare_clear_session(&self, body: &str) -> NativeResult<bool> {
        let args = self.clear_args(body)?;
        if let Some(Value::String(origin)) = args.issuer_origin {
            let issuer = crate::keychain::canonical_exchange_issuer(&format!(
                "{origin}/realms/{}",
                args.realm
            ))
            .map_err(|_| "oidc_invalid_args")?;
            let slots = self.refresh_locks.lock().map_err(|_| "oidc_keychain")?;
            if let Some(slot) = slots.get(&format!("{origin}/realms/{}", args.realm)) {
                slot.revision.fetch_add(1, Ordering::SeqCst);
                slot.clear_epoch.fetch_add(1, Ordering::SeqCst);
            }
            self.matrix_sessions.invalidate_issuer(&issuer)?;
            Ok(false)
        } else {
            self.matrix_sessions.invalidate();
            Ok(true)
        }
    }
    pub(super) fn admit_interactive_slot(&self, body: &str) -> Option<AdmittedIssuerSlot> {
        let args = self
            .oidc_args("desktop_oidc_exchange_loopback", body)
            .ok()?;
        self.admit_issuer_slot(&args.issuer_origin, &args.realm)
    }

    pub(super) fn admit_matrix_slot(&self, body: &str) -> Option<AdmittedIssuerSlot> {
        #[derive(Deserialize)]
        struct Target {
            issuer: String,
        }
        let target: Target = serde_json::from_str(body).ok()?;
        let issuer = crate::keychain::canonical_exchange_issuer(&target.issuer).ok()?;
        let (origin, realm) = issuer.split_once("/realms/")?;
        if self.allowlist.validate_admitted_origin(origin).as_deref() != Ok(origin) {
            return None;
        }
        self.admit_issuer_slot(origin, realm)
    }

    fn admit_issuer_slot(&self, origin: &str, realm: &str) -> Option<AdmittedIssuerSlot> {
        let slot = self.refresh_slot(origin, realm).ok()?;
        let clear_epoch = slot.clear_epoch.load(Ordering::SeqCst);
        Some(AdmittedIssuerSlot {
            locks: self.refresh_locks.clone(),
            slot: Some(slot),
            clear_epoch,
        })
    }
    fn refresh_slot(&self, origin: &str, realm: &str) -> NativeResult<Arc<RefreshSlot>> {
        Ok(self
            .refresh_locks
            .lock()
            .map_err(|_| "oidc_keychain")?
            .entry(format!("{origin}/realms/{realm}"))
            .or_default()
            .clone())
    }
    fn with_refresh_slot<T>(
        &self,
        args: &OidcArgs,
        serialize: bool,
        run: impl FnOnce(&RefreshSlot) -> NativeResult<T>,
    ) -> NativeResult<T> {
        let slot = self.refresh_slot(&args.issuer_origin, &args.realm)?;
        let lease = RefreshLease {
            slots: &self.refresh_locks,
            slot: Some(slot),
        };
        let slot = lease.slot.as_ref().expect("slot lease");
        let _guard = if serialize {
            Some(slot.lock.lock().map_err(|_| "oidc_keychain")?)
        } else {
            None
        };
        run(slot)
    }
    fn refresh(&self, args: &OidcArgs, epoch: u64) -> NativeResult<(Value, OneShotIdToken)> {
        self.with_refresh_slot(args, true, |slot| {
            if self.epoch.load(Ordering::SeqCst) != epoch {
                return Err("oidc_cancelled".into());
            }
            let (org, user) = credential_slot(&args.issuer_origin, &args.realm);
            let (stored, revision) = {
                let store = self
                    .keychain
                    .lock()
                    .map_err(|_| "oidc_keychain".to_string())?;
                let issuer = format!("{}/realms/{}", args.issuer_origin, args.realm);
                if self.oidc_retirement_pending(&issuer, &store)? {
                    return Err("oidc_cancelled".into());
                }
                // Read the grant and its revision together, excluding sign-in writes.
                let revision = TokenRevision {
                    reset: self.revision.load(Ordering::SeqCst),
                    slot: slot.revision.load(Ordering::SeqCst),
                    clear_epoch: slot.clear_epoch.load(Ordering::SeqCst),
                };
                let stored = store
                    .load_credential_secret(KeychainSecretKind::OidcRefresh, &org, &user)
                    .map_err(|_| "oidc_keychain".to_string())?
                    .ok_or_else(|| "oidc_refused:no_refresh_credential".to_string())?;
                (stored, revision)
            };
            let body = form(&[
                ("grant_type", "refresh_token"),
                ("client_id", &args.client_id),
                ("refresh_token", stored.1.expose_for_keychain_write()),
            ]);
            self.token_into(
                args,
                &body,
                None,
                revision,
                epoch,
                TokenDestination::Active(slot, Some(&stored.1)),
            )
        })
    }
    fn delete(
        &self,
        coordinates: (String, String),
        expected_revision: Option<(u64, &RefreshSlot, u64)>,
        slot: Option<&RefreshSlot>,
        epoch: u64,
    ) -> NativeResult<()> {
        let (org, user) = coordinates;
        let mut store = self
            .keychain
            .lock()
            .map_err(|_| "oidc_keychain".to_string())?;
        if self.epoch.load(Ordering::SeqCst) != epoch {
            return Err("oidc_cancelled".into());
        }
        if expected_revision.is_some_and(|(revision, slot, slot_revision)| {
            self.revision.load(Ordering::SeqCst) != revision
                || slot.revision.load(Ordering::SeqCst) != slot_revision
        }) {
            return Err("oidc_cancelled".into());
        }
        store
            .delete_credential(KeychainSecretKind::OidcRefresh, &org, &user)
            .map_err(|_| "oidc_keychain".to_string())?;
        if let Some(slot) = slot {
            slot.revision.fetch_add(1, Ordering::SeqCst);
            // A refused background grant must not retire an interactive replacement.
            if expected_revision.is_none() {
                slot.clear_epoch.fetch_add(1, Ordering::SeqCst);
            }
        }
        Ok(())
    }
    fn token_into(
        &self,
        args: &OidcArgs,
        body: &str,
        nonce: Option<&str>,
        revision: TokenRevision,
        epoch: u64,
        destination: TokenDestination<'_>,
    ) -> NativeResult<(Value, OneShotIdToken)> {
        let refreshing = nonce.is_none();
        let TokenRevision {
            reset: revision,
            slot: slot_revision,
            clear_epoch,
        } = revision;
        let issuer = format!("{}/realms/{}", args.issuer_origin, args.realm);
        let response = self
            .http
            .post_form(&format!("{issuer}/protocol/openid-connect/token"), body)?;
        let token: TokenResponse = serde_json::from_slice(&response.body)
            .map_err(|_| "oidc_invalid_response".to_string())?;
        if response.status != 200 {
            let refusal = token.error.as_deref().filter(|error| {
                matches!(
                    *error,
                    "invalid_grant"
                        | "unauthorized_client"
                        | "invalid_client"
                        | "access_denied"
                        | "invalid_token"
                        | "invalid_scope"
                        | "invalid_request"
                )
            });
            if let Some(error) = refusal {
                if let TokenDestination::Active(slot, _) = destination {
                    if refreshing {
                        self.delete(
                            credential_slot(&args.issuer_origin, &args.realm),
                            Some((revision, slot, slot_revision)),
                            Some(slot),
                            epoch,
                        )?;
                    }
                }
                return Err(format!("oidc_refused:{error}"));
            }
            return Err("oidc_transport".into());
        }
        let access = token
            .access_token
            .filter(|s| {
                !s.is_empty()
                    && s.len() <= 64 * 1024
                    && s.bytes().all(|b| (0x21..=0x7e).contains(&b))
            })
            .ok_or_else(|| "oidc_invalid_response".to_string())?;
        if token.id_token.as_ref().is_some_and(|id| {
            id.as_str() == access.as_str()
                || token
                    .refresh_token
                    .as_ref()
                    .is_some_and(|refresh| refresh.as_str() == id.as_str())
        }) {
            return Err("oidc_invalid_response".into());
        }
        let expires = token
            .expires_in
            .filter(|n| *n > 0 && *n <= 31_536_000)
            .ok_or_else(|| "oidc_invalid_response".to_string())?;
        // Claims are checked on tokens obtained directly from the admitted issuer over TLS.
        if token.id_token.as_ref().is_some_and(|id| {
            id.split('.').count() != 3
                || id.split('.').any(|part| {
                    part.is_empty()
                        || !part
                            .bytes()
                            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
                })
        }) {
            return Err("oidc_invalid_identity".into());
        }
        let jwt = match token.id_token.as_deref() {
            Some(id_token) => id_token.as_str(),
            None if nonce.is_none() => access.as_str(),
            None => return Err("oidc_invalid_identity".into()),
        };
        let claims: IdentityClaims = serde_json::from_slice(&decode_payload(jwt)?)
            .map_err(|_| "oidc_invalid_identity".to_string())?;
        if claims.iss != issuer
            || claims.sub.is_empty()
            || claims.sub.len() > 255
            || !claims.sub.bytes().all(|b| (0x20..=0x7e).contains(&b))
        {
            return Err("oidc_invalid_identity".into());
        }
        // Keycloak generateIDToken sets aud to client_id independently of access-token
        // audience mappers. The checked operator realm templates map kodera-server
        // only into access tokens (id.token.claim=false). azp never substitutes for
        // aud: only this client is trusted; any supplied azp must match too.
        if token.id_token.is_some()
            && (claims.typ.as_deref().is_some_and(|typ| typ != "ID")
                || !claims.exp.is_some_and(|expiry| {
                    std::time::SystemTime::now()
                        .duration_since(std::time::UNIX_EPOCH)
                        .is_ok_and(|now| expiry > now.as_secs())
                })
                || !claims
                    .aud
                    .as_ref()
                    .is_some_and(|aud| aud.trusts_only(&args.client_id))
                || claims
                    .azp
                    .as_deref()
                    .is_some_and(|azp| azp != args.client_id))
        {
            return Err("oidc_invalid_identity".into());
        }
        if token.id_token.is_some()
            && nonce.is_some_and(|expected| {
                !constant_time_equal(
                    expected.as_bytes(),
                    claims.nonce.as_deref().unwrap_or("").as_bytes(),
                )
            })
        {
            return Err("oidc_invalid_nonce".into());
        }
        if claims.amr.as_ref().is_some_and(|amr| {
            amr.len() > 32
                || amr.iter().any(|s| {
                    s.is_empty() || s.len() > 128 || !s.bytes().all(|b| (0x21..=0x7e).contains(&b))
                })
        }) {
            return Err("oidc_invalid_identity".into());
        }
        if token.refresh_token.as_ref().is_some_and(|refresh| {
            refresh.is_empty() || refresh.len() > crate::keychain::MAX_KEYCHAIN_SECRET_BYTES
        }) {
            return Err("oidc_invalid_refresh".into());
        }
        let (slot, predecessor) = match destination {
            TokenDestination::Active(slot, predecessor) => (slot, predecessor),
            TokenDestination::Detached(grant) => {
                if let Some(refresh) = token.refresh_token {
                    *grant = crate::RedactedSessionSecret::new(&refresh)
                        .map_err(|_| "oidc_invalid_refresh")?;
                }
                return Ok((
                    json!({"access_token":access.as_str()}),
                    OneShotIdToken(token.id_token, claims.sub),
                ));
            }
        };
        let (org, user) = credential_slot(&args.issuer_origin, &args.realm);
        let mut store = self
            .keychain
            .lock()
            .map_err(|_| "oidc_keychain".to_string())?;
        if !refreshing && self.oidc_retirement_pending(&issuer, &store)? {
            return Err("oidc_cancelled".into());
        }
        let current = || {
            !self.matrix_lifecycle.is_clearing(&issuer)
                && self.revision.load(Ordering::SeqCst) == revision
                && slot.clear_epoch.load(Ordering::SeqCst) == clear_epoch
                && self.epoch.load(Ordering::SeqCst) == epoch
        };
        let active_revision = slot.revision.load(Ordering::SeqCst);
        if !current() || (refreshing && active_revision != slot_revision) {
            let Some(predecessor) = predecessor else {
                return Err("oidc_cancelled".into());
            };
            let Some(successor) = &token.refresh_token else {
                return Err("oidc_cancelled".into());
            };
            if self
                .matrix_lifecycle
                .rotate_detached(&issuer, predecessor, successor)?
            {
                return Err("oidc_cancelled".into());
            }
            // Clear has been admitted but has yet to detach the grant. Finish its rotation
            // under the same keychain lock that the clear worker will use to read it.
            let still_active = self.matrix_lifecycle.is_clearing(&issuer)
                && store
                    .load_credential_secret(KeychainSecretKind::OidcRefresh, &org, &user)
                    .map_err(|_| "oidc_keychain")?
                    .is_some_and(|(_, stored)| {
                        constant_time_equal(
                            stored.expose_for_keychain_write().as_bytes(),
                            predecessor.expose_for_keychain_write().as_bytes(),
                        )
                    });
            if !still_active {
                return Err("oidc_cancelled".into());
            }
        }
        let wrote_refresh = token.refresh_token.is_some();
        if let Some(refresh) = token.refresh_token {
            store
                .store_credential(
                    KeychainSecretKind::OidcRefresh,
                    &org,
                    &user,
                    "kodera-desktop",
                    SystemTime::now()
                        .duration_since(UNIX_EPOCH)
                        .unwrap_or_default()
                        .as_secs(),
                    None,
                    &refresh,
                )
                .map_err(|_| "oidc_keychain".to_string())?;
        } else if !refreshing {
            store
                .delete_credential(KeychainSecretKind::OidcRefresh, &org, &user)
                .map_err(|_| "oidc_keychain".to_string())?;
        }
        // A clear admitted during the write will detach this successor under the keychain lock.
        // Other retired requests must release any credential they just wrote.
        if !current() && !self.matrix_lifecycle.is_clearing(&issuer) {
            if wrote_refresh {
                store
                    .delete_credential(KeychainSecretKind::OidcRefresh, &org, &user)
                    .map_err(|_| "oidc_keychain")?;
            }
            return Err("oidc_cancelled".into());
        }
        if wrote_refresh || !refreshing {
            slot.revision.fetch_add(1, Ordering::SeqCst);
        }
        if !current() {
            return Err("oidc_cancelled".into());
        }
        Ok((
            json!({"ok":true,"access_token":access.as_str(),"expires_in":expires,"realm":args.realm,"issuer":issuer,"subject":claims.sub.clone(),"amr":claims.amr.unwrap_or_default()}),
            OneShotIdToken(if refreshing { token.id_token } else { None }, claims.sub),
        ))
    }
    fn oidc_args(&self, command: &str, body: &str) -> NativeResult<OidcArgs> {
        let args: OidcArgs =
            serde_json::from_str(body).map_err(|_| "oidc_invalid_args".to_string())?;
        if args.command.as_deref().is_some_and(|v| v != command)
            || !valid_realm(&args.realm)
            || !(2..=64).contains(&args.client_id.len())
            || !args
                .client_id
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.'))
            || args.prompt.as_deref().is_some_and(|v| v != "login")
            || args
                .kc_action
                .as_deref()
                .is_some_and(|v| v != "CONFIGURE_TOTP")
            || args
                .ui_locales
                .as_deref()
                .is_some_and(|v| !matches!(v, "en" | "fr"))
        {
            return Err("oidc_invalid_args".into());
        }
        let origin = self
            .allowlist
            .validate_admitted_origin(&args.issuer_origin)
            .map_err(|_| "oidc_untrusted_issuer".to_string())?;
        if origin != args.issuer_origin {
            return Err("oidc_untrusted_issuer".into());
        }
        Ok(args)
    }
    fn execute(
        &self,
        command: &str,
        body: &str,
        policy: &DeepLinkAdmissionPolicy,
        epoch: u64,
        issuer_slot: Option<&AdmittedIssuerSlot>,
    ) -> NativeResult<Value> {
        if command != "desktop_oidc_clear_session" && self.epoch.load(Ordering::SeqCst) != epoch {
            return Err("oidc_cancelled".into());
        }
        if command == "desktop_oidc_clear_session" {
            let args = self.clear_args(body)?;
            let origins = if let Some(Value::String(origin)) = args.issuer_origin {
                vec![origin]
            } else {
                self.allowlist
                    .admitted_origins()
                    .map(str::to_owned)
                    .collect()
            };
            let mut first_error = None;
            for origin in origins.iter().map(Some).chain(std::iter::once(None)) {
                // Acquire the slot before the keychain, without waiting on the refresh mutex.
                let result = if let Some(origin) = origin {
                    self.retire_matrix_issuer(origin, &args.realm)
                } else {
                    self.delete(
                        legacy_credential_slot(&args.realm),
                        None,
                        None,
                        self.epoch.load(Ordering::SeqCst),
                    )
                };
                if let Err(error) = result {
                    first_error.get_or_insert(error);
                }
            }
            self.prune_idle_refresh_slots();
            if let Some(error) = first_error {
                return Err(error);
            }
            return Ok(json!({"ok":true}));
        }
        if command == "desktop_matrix_sign_out_status" || command == "desktop_matrix_sign_out_retry"
        {
            return self.matrix_sign_out_status(command, body);
        }
        if matches!(
            command,
            "desktop_matrix_refresh_fallback" | "desktop_matrix_remember_fallback"
        ) {
            return self.matrix_fallback(command, body, epoch, issuer_slot);
        }
        if command == "desktop_matrix_exchange_session" {
            return self.matrix_exchange(body, epoch, issuer_slot);
        }
        if command == "desktop_matrix_sso_loopback" {
            let args: MatrixArgs =
                serde_json::from_str(body).map_err(|_| "matrix_invalid_args".to_string())?;
            if args.command.as_deref().is_some_and(|v| v != command) {
                return Err("matrix_invalid_args".into());
            }
            return self.matrix(args, policy);
        }
        let revision = self.revision.load(Ordering::SeqCst);
        let args = self.oidc_args(command, body)?;
        let origin = &args.issuer_origin;
        self.recover_before_realm_auth(origin, &args.realm)?;
        if command == "desktop_oidc_refresh_session" {
            return self.refresh(&args, epoch).map(|(payload, _)| payload);
        }
        let sign_in = |slot: &RefreshSlot, clear_epoch| {
            let _transition = slot.realm_transition.lock().map_err(|_| "oidc_keychain")?;
            let retired = || {
                self.epoch.load(Ordering::SeqCst) != epoch
                    || slot.clear_epoch.load(Ordering::SeqCst) != clear_epoch
                    || self
                        .matrix_lifecycle
                        .is_clearing(&format!("{origin}/realms/{}", args.realm))
            };
            if retired() {
                return Err("oidc_cancelled".into());
            }
            let listener =
                OidcLoopbackListener::bind_ephemeral().map_err(|_| "oidc_loopback".to_string())?;
            let verifier = random_secret()?;
            let state = random_secret()?;
            let nonce = random_secret()?;
            let issuer = format!("{origin}/realms/{}", args.realm);
            let (session, ready) = OidcPkceSession::start(
                &self.allowlist,
                &issuer,
                &args.client_id,
                &verifier,
                &state,
                listener.port(),
            )
            .map_err(|_| "oidc_invalid_args".to_string())?;
            let mut pairs = vec![
                ("client_id", args.client_id.as_str()),
                ("redirect_uri", ready.redirect_uri.as_str()),
                ("response_type", "code"),
                ("scope", "openid profile email offline_access"),
                ("code_challenge", ready.code_challenge.as_str()),
                ("code_challenge_method", "S256"),
                ("state", state.as_str()),
                ("nonce", nonce.as_str()),
                ("ui_locales", args.ui_locales.as_deref().unwrap_or("en")),
            ];
            if let Some(prompt) = args.prompt.as_deref() {
                pairs.push(("prompt", prompt));
            }
            if let Some(action) = args.kc_action.as_deref() {
                pairs.push(("kc_action", action));
            }
            let endpoint = if args.registration {
                "registrations"
            } else {
                "auth"
            };
            if retired() {
                return Err("oidc_cancelled".into());
            }
            let launcher_failed = self.browser.open(&format!(
                "{issuer}/protocol/openid-connect/{endpoint}?{}",
                form(&pairs).as_str()
            ))?;
            let callback = listener
                .accept_once_interactive_until(session, policy, self.timeout_ms, || {
                    retired() || launcher_failed.load(Ordering::SeqCst)
                })
                .map_err(|error| match error {
                    _ if retired() => "oidc_cancelled".to_string(),
                    OidcLoopbackError::ListenerAborted => "oidc_browser".to_string(),
                    _ => "oidc_loopback".to_string(),
                })?;
            let body = form(&[
                ("grant_type", "authorization_code"),
                ("client_id", &args.client_id),
                ("redirect_uri", &ready.redirect_uri),
                (
                    "code",
                    callback.authorization_code.expose_for_token_exchange(),
                ),
                (
                    "code_verifier",
                    callback.code_verifier.expose_for_token_exchange(),
                ),
            ]);
            if self.matrix_lifecycle.is_clearing(&issuer) {
                return Err("oidc_cancelled".into());
            }
            self.token_into(
                &args,
                &body,
                Some(&nonce),
                TokenRevision {
                    reset: revision,
                    slot: slot.revision.load(Ordering::SeqCst),
                    clear_epoch,
                },
                epoch,
                TokenDestination::Active(slot, None),
            )
        };
        if let Some(admitted) = issuer_slot {
            sign_in(
                admitted.slot.as_ref().expect("admitted slot"),
                admitted.clear_epoch,
            )
        } else {
            self.with_refresh_slot(&args, false, |slot| {
                sign_in(slot, slot.clear_epoch.load(Ordering::SeqCst))
            })
        }
        .map(|(payload, _)| {
            self.schedule_matrix_maintenance();
            payload
        })
    }

    fn matrix(&self, args: MatrixArgs, policy: &DeepLinkAdmissionPolicy) -> NativeResult<Value> {
        validate_browser_url(&args.homeserver_origin)?;
        let host = args
            .homeserver_origin
            .strip_prefix("https://")
            .ok_or_else(|| "matrix_invalid_origin".to_string())?;
        validate_docs_host(host).map_err(|_| "matrix_invalid_origin".to_string())?;
        let admitted = self.self_host_matrix_host.as_deref() == Some(host)
            || policy.is_domain_admitted(host)
            || policy.admitted_domains().iter().any(|root| {
                root == "kodera.io"
                    && host
                        .strip_suffix(root.as_str())
                        .is_some_and(|prefix| prefix.ends_with('.'))
            });
        if !admitted || !valid_state(&args.state) {
            return Err("matrix_invalid_args".into());
        }
        let listener =
            TcpListener::bind(("127.0.0.1", 0)).map_err(|_| "matrix_loopback".to_string())?;
        let port = listener
            .local_addr()
            .map_err(|_| "matrix_loopback".to_string())?
            .port();
        let redirect = format!(
            "http://127.0.0.1:{port}/espace/callback?state={}",
            args.state
        );
        let launcher_failed = self.browser.open(&format!(
            "{}/_matrix/client/v3/login/sso/redirect?redirectUrl={}",
            args.homeserver_origin,
            encode(&redirect)
        ))?;
        listener
            .set_nonblocking(true)
            .map_err(|_| "matrix_loopback".to_string())?;
        let deadline = Instant::now()
            + Duration::from_millis(self.timeout_ms.clamp(50, INTERACTIVE_TIMEOUT_MS));
        let mut last_invalid: Option<String> = None;
        loop {
            if launcher_failed.load(Ordering::SeqCst) {
                return Err("oidc_browser".into());
            }
            if Instant::now() >= deadline {
                return Err(last_invalid.unwrap_or_else(|| "matrix_loopback".into()));
            }
            let (mut stream, peer) = match listener.accept() {
                Ok(conn) => conn,
                Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                    std::thread::sleep(Duration::from_millis(10));
                    continue;
                }
                _ => return Err("matrix_loopback".into()),
            };
            let callback = if peer.ip().is_loopback() {
                read_matrix_callback(&mut stream, port, &args.state, deadline)
            } else {
                Err("matrix_invalid_callback".into())
            };
            let (status, text) = if callback.is_ok() {
                (
                    "200 OK",
                    "Authentication complete. You may return to Kodera.",
                )
            } else {
                ("400 Bad Request", "Authentication could not be completed.")
            };
            let _ = stream.set_write_timeout(Some(
                deadline
                    .saturating_duration_since(Instant::now())
                    .max(Duration::from_millis(1))
                    .min(Duration::from_secs(1)),
            ));
            let _ = stream.write_all(format!("HTTP/1.1 {status}\r\nContent-Type: text/plain; charset=utf-8\r\nCache-Control: no-store\r\nContent-Security-Policy: default-src 'none'\r\nConnection: close\r\nContent-Length: {}\r\n\r\n{text}", text.len()).as_bytes());
            match callback {
                Ok(callback) => return Ok(json!({"ok":true,"callback_uri":callback})),
                Err(err) => last_invalid = Some(err),
            }
        }
    }
}

fn decode_query(value: &str) -> NativeResult<String> {
    let mut bytes = Vec::new();
    let mut iter = value.bytes();
    while let Some(b) = iter.next() {
        if b == b'%' {
            let hi = iter
                .next()
                .and_then(|b| char::from(b).to_digit(16))
                .ok_or_else(|| "matrix_invalid_callback".to_string())?;
            let lo = iter
                .next()
                .and_then(|b| char::from(b).to_digit(16))
                .ok_or_else(|| "matrix_invalid_callback".to_string())?;
            bytes.push((hi * 16 + lo) as u8);
        } else {
            bytes.push(if b == b'+' { b' ' } else { b });
        }
    }
    String::from_utf8(bytes).map_err(|_| "matrix_invalid_callback".to_string())
}
fn read_matrix_callback(
    stream: &mut TcpStream,
    port: u16,
    expected_state: &str,
    login_deadline: Instant,
) -> NativeResult<String> {
    let invalid = || "matrix_invalid_callback".to_string();
    stream.set_nonblocking(false).map_err(|_| invalid())?;
    stream
        .set_read_timeout(Some(Duration::from_secs(1)))
        .map_err(|_| invalid())?;
    stream
        .set_write_timeout(Some(Duration::from_secs(1)))
        .map_err(|_| invalid())?;
    let mut request = Zeroizing::new(Vec::new());
    let mut byte = [0u8; 1];
    let deadline = login_deadline.min(Instant::now() + Duration::from_secs(1));
    while !request.ends_with(b"\r\n\r\n") {
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            return Err(invalid());
        }
        stream
            .set_read_timeout(Some(remaining))
            .map_err(|_| invalid())?;
        if request.len() >= 4096 || stream.read(&mut byte).map_err(|_| invalid())? == 0 {
            return Err(invalid());
        }
        request.push(byte[0]);
    }
    let text = std::str::from_utf8(&request).map_err(|_| invalid())?;
    let mut lines = text.split("\r\n");
    let mut parts = lines.next().ok_or_else(invalid)?.split(' ');
    if parts.next() != Some("GET") {
        return Err(invalid());
    }
    let target = parts.next().ok_or_else(invalid)?;
    if !matches!(parts.next(), Some("HTTP/1.1" | "HTTP/1.0")) || parts.next().is_some() {
        return Err(invalid());
    }
    let mut host_seen = false;
    for line in lines.take_while(|l| !l.is_empty()) {
        let (name, value) = line.split_once(':').ok_or_else(invalid)?;
        if name.trim() != name {
            return Err(invalid());
        }
        if name.eq_ignore_ascii_case("host") {
            if host_seen || value.trim() != format!("127.0.0.1:{port}") {
                return Err(invalid());
            }
            host_seen = true;
        }
    }
    if !host_seen {
        return Err(invalid());
    }
    let query = target
        .strip_prefix("/espace/callback?")
        .ok_or_else(invalid)?;
    let mut token = None;
    let mut state = None;
    for pair in query.split('&') {
        let (key, value) = pair.split_once('=').ok_or_else(invalid)?;
        let value = decode_query(value)?;
        match key {
            "loginToken"
                if token.is_none()
                    && (1..=1024).contains(&value.len())
                    && value.bytes().all(|b| (0x21..=0x7e).contains(&b)) =>
            {
                token = Some(value)
            }
            "state" if state.is_none() && valid_state(&value) => state = Some(value),
            _ => return Err(invalid()),
        }
    }
    let state = state.ok_or_else(invalid)?;
    if !constant_time_equal(state.as_bytes(), expected_state.as_bytes()) {
        return Err(invalid());
    }
    Ok(format!(
        "http://127.0.0.1:{port}/espace/callback?loginToken={}&state={}",
        encode(&token.ok_or_else(invalid)?),
        encode(&state)
    ))
}

#[cfg(test)]
fn one_shot_test_services(id_token: Option<Value>) -> NativeOidcServices {
    let mut response =
        json!({"access_token":one_shot_test_jwt().replace(".c2ln", ".YWNjZXNz"),"expires_in":300});
    if let Some(id) = id_token {
        response["id_token"] = id;
    }
    token_response_test_services(response)
}

#[cfg(test)]
fn token_response_test_services(response: Value) -> NativeOidcServices {
    struct RefreshResponse(Zeroizing<Vec<u8>>);
    impl NativeOidcHttpClient for RefreshResponse {
        fn post_form(&self, url: &str, body: &str) -> NativeResult<NativeOidcHttpResponse> {
            assert_eq!(
                url,
                "https://auth.kodera.io/realms/community/protocol/openid-connect/token"
            );
            assert!(body.contains("grant_type=refresh_token"));
            assert!(body.contains("client_id=kodera-desktop"));
            Ok(NativeOidcHttpResponse {
                status: 200,
                body: self.0.clone(),
            })
        }
    }
    let services = NativeOidcServices {
        http: Arc::new(RefreshResponse(Zeroizing::new(
            response.to_string().into_bytes(),
        ))),
        ..NativeOidcServices::default()
    };
    let (org, user) = credential_slot("https://auth.kodera.io", "community");
    services
        .keychain
        .lock()
        .unwrap()
        .store_credential(
            KeychainSecretKind::OidcRefresh,
            &org,
            &user,
            "desktop",
            1,
            None,
            "refresh_fixture_0123456789",
        )
        .unwrap();
    services
}
#[cfg(test)]
fn one_shot_test_jwt() -> String {
    format!("e30.{}.c2ln", base64url(json!({"iss":"https://auth.kodera.io/realms/community","sub":"member","aud":"kodera-desktop","azp":"kodera-desktop","exp":SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_secs()+300}).to_string().as_bytes()))
}
#[test]
fn forced_refresh_id_token_is_exact_and_consumed_once() {
    let id = one_shot_test_jwt();
    let services = one_shot_test_services(Some(json!(id)));
    let mut response = services
        .force_refresh_for_exchange("https://auth.kodera.io", "community", 0)
        .unwrap();
    assert_eq!(format!("{response:?}"), "[REDACTED]");
    let consumed = response.take().unwrap();
    assert_eq!(consumed.as_str(), id);
    drop(consumed);
    assert!(response.take().is_none());
}

#[test]
fn forced_refresh_rejects_non_id_typ_claim_and_accepts_id_typ() {
    let exp = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs()
        + 300;
    let bearer_jwt = format!(
        "e30.{}.c2ln",
        base64url(
            json!({
                "iss": "https://auth.kodera.io/realms/community",
                "sub": "member",
                "typ": "Bearer",
                "aud": "kodera-desktop",
                "azp": "kodera-desktop",
                "exp": exp
            })
            .to_string()
            .as_bytes()
        )
    );
    let err = one_shot_test_services(Some(json!(bearer_jwt)))
        .force_refresh_for_exchange("https://auth.kodera.io", "community", 0)
        .unwrap_err();
    assert_eq!(err, "oidc_invalid_identity");

    let id_jwt = format!(
        "e30.{}.c2ln",
        base64url(
            json!({
                "iss": "https://auth.kodera.io/realms/community",
                "sub": "member",
                "typ": "ID",
                "aud": "kodera-desktop",
                "azp": "kodera-desktop",
                "exp": exp
            })
            .to_string()
            .as_bytes()
        )
    );
    let mut ok = one_shot_test_services(Some(json!(id_jwt)))
        .force_refresh_for_exchange("https://auth.kodera.io", "community", 0)
        .unwrap();
    assert_eq!(ok.take().unwrap().as_str(), id_jwt);
}
#[test]
fn forced_refresh_missing_and_malformed_id_tokens_are_safe() {
    let mut response = one_shot_test_services(None)
        .force_refresh_for_exchange("https://auth.kodera.io", "community", 0)
        .unwrap();
    assert!(response.take().is_none());
    for id in [
        json!(""),
        json!("private_fixture_not_a_jwt"),
        json!("bad.!.signature"),
        json!(42),
        json!({"private":"fixture"}),
    ] {
        let error = one_shot_test_services(Some(id))
            .force_refresh_for_exchange("https://auth.kodera.io", "community", 0)
            .unwrap_err();
        assert!(matches!(
            error.as_str(),
            "oidc_invalid_identity" | "oidc_invalid_response"
        ));
        assert!(!error.contains("private"));
    }
}
#[test]
fn refresh_ipc_payload_never_contains_raw_id_token() {
    let id = one_shot_test_jwt();
    let services = one_shot_test_services(Some(json!(id)));
    let args: OidcArgs = serde_json::from_value(json!({"issuer_origin":"https://auth.kodera.io","realm":"community","client_id":"kodera-desktop"})).unwrap();
    let (payload, mut once) = services.refresh(&args, 0).unwrap();
    assert!(payload.get("id_token").is_none());
    assert!(!payload.to_string().contains(&id));
    assert_eq!(once.take().unwrap().as_str(), id);
    assert!(once.take().is_none());
    assert!(services
        .force_refresh_for_exchange("https://other.example.org", "community", 0)
        .is_err());
}

#[test]
fn admitted_origins_with_the_same_realm_cannot_share_refresh_credentials() {
    let mut services = one_shot_test_services(None);
    let origin = "https://alternate.example.org";
    services.allowlist.add_issuer_origin(origin).unwrap();
    assert_ne!(
        credential_slot(origin, "community"),
        credential_slot("https://auth.kodera.io", "community")
    );
    assert_eq!(
        services
            .force_refresh_for_exchange(origin, "community", 0)
            .unwrap_err(),
        "oidc_refused:no_refresh_credential"
    );
    // The alternate origin neither sent nor retired the first origin's grant.
    services
        .force_refresh_for_exchange("https://auth.kodera.io", "community", 0)
        .unwrap();
}
#[test]
fn equal_access_and_identity_tokens_are_rejected() {
    let id = one_shot_test_jwt();
    let response = json!({"access_token":id,"id_token":id,"expires_in":300});
    assert_eq!(
        token_response_test_services(response)
            .force_refresh_for_exchange("https://auth.kodera.io", "community", 0)
            .unwrap_err(),
        "oidc_invalid_response"
    );
}
#[test]
fn equal_refresh_and_identity_tokens_are_rejected() {
    let id = one_shot_test_jwt();
    let response = json!({"access_token":"access_fixture_0123456789","id_token":id,"refresh_token":id,"expires_in":300});
    assert_eq!(
        token_response_test_services(response)
            .force_refresh_for_exchange("https://auth.kodera.io", "community", 0)
            .unwrap_err(),
        "oidc_invalid_response"
    );
}
#[test]
fn concurrent_forced_and_ipc_refreshes_use_successive_rotated_credentials() {
    use std::sync::{mpsc, Condvar};
    struct Rotating {
        next: Mutex<usize>,
        entered: mpsc::Sender<usize>,
        release: Arc<(Mutex<bool>, Condvar)>,
    }
    impl NativeOidcHttpClient for Rotating {
        fn post_form(&self, _: &str, body: &str) -> NativeResult<NativeOidcHttpResponse> {
            let index = {
                let mut next = self.next.lock().unwrap();
                let index = *next;
                *next += 1;
                index
            };
            self.entered.send(index).unwrap();
            if index == 0 {
                let (lock, signal) = &*self.release;
                let mut released = lock.lock().unwrap();
                while !*released {
                    released = signal.wait(released).unwrap();
                }
            }
            let expected = if index == 0 {
                "refresh_fixture_0123456789".to_owned()
            } else {
                format!("rotated_refresh_{index:016}")
            };
            let valid = body.contains(&format!("refresh_token={expected}"));
            let body = if valid {
                json!({"access_token":one_shot_test_jwt().replace(".c2ln", ".YWNjZXNz"),"id_token":one_shot_test_jwt(),"expires_in":300,"refresh_token":format!("rotated_refresh_{:016}",index+1)})
            } else {
                json!({"error":"invalid_grant"})
            };
            Ok(NativeOidcHttpResponse {
                status: if valid { 200 } else { 400 },
                body: Zeroizing::new(body.to_string().into_bytes()),
            })
        }
    }
    let (entered, observed) = mpsc::channel();
    let release = Arc::new((Mutex::new(false), Condvar::new()));
    let mut services = one_shot_test_services(None);
    services.http = Arc::new(Rotating {
        next: Mutex::new(0),
        entered,
        release: release.clone(),
    });
    let forced = services.clone();
    let first = std::thread::spawn(move || {
        forced.force_refresh_for_exchange("https://auth.kodera.io", "community", 0)
    });
    assert_eq!(observed.recv_timeout(Duration::from_secs(2)).unwrap(), 0);
    let ipc = services.clone();
    let second = std::thread::spawn(move || {
        ipc.execute("desktop_oidc_refresh_session",
        r#"{"issuer_origin":"https://auth.kodera.io","realm":"community","client_id":"kodera-desktop"}"#,
        &DeepLinkAdmissionPolicy::default(), 0, None)
    });
    let early = observed.recv_timeout(Duration::from_millis(100));
    *release.0.lock().unwrap() = true;
    release.1.notify_all();
    assert!(matches!(early, Err(mpsc::RecvTimeoutError::Timeout)));
    assert!(first.join().unwrap().is_ok());
    assert!(second.join().unwrap().is_ok());
    assert_eq!(observed.recv_timeout(Duration::from_secs(2)).unwrap(), 1);
    assert_eq!(services.revision.load(Ordering::SeqCst), 0);
    assert!(services.refresh_locks.lock().unwrap().is_empty());
    let (org, user) = credential_slot("https://auth.kodera.io", "community");
    let stored = services
        .keychain
        .lock()
        .unwrap()
        .load_credential_secret(KeychainSecretKind::OidcRefresh, &org, &user)
        .unwrap()
        .unwrap();
    assert_eq!(
        stored.1.expose_for_keychain_write(),
        "rotated_refresh_0000000000000002"
    );
}

#[cfg(test)]
fn seed_refresh_slot(services: &NativeOidcServices, coordinates: &(String, String), value: &str) {
    services
        .keychain
        .lock()
        .unwrap()
        .store_credential(
            KeychainSecretKind::OidcRefresh,
            &coordinates.0,
            &coordinates.1,
            "desktop",
            1,
            None,
            value,
        )
        .unwrap();
}
#[cfg(test)]
fn read_refresh_slot(
    services: &NativeOidcServices,
    coordinates: &(String, String),
) -> Option<String> {
    services
        .keychain
        .lock()
        .unwrap()
        .load_credential_secret(
            KeychainSecretKind::OidcRefresh,
            &coordinates.0,
            &coordinates.1,
        )
        .unwrap()
        .map(|(_, secret)| secret.expose_for_keychain_write().to_owned())
}

#[test]
fn concurrent_distinct_slots_both_persist_rotated_credentials() {
    struct Parallel(std::sync::Barrier);
    impl NativeOidcHttpClient for Parallel {
        fn post_form(&self, url: &str, body: &str) -> NativeResult<NativeOidcHttpResponse> {
            let issuer = url.strip_suffix("/protocol/openid-connect/token").unwrap();
            let realm = issuer.rsplit('/').next().unwrap();
            assert!(body.contains(&format!("refresh_token=original_refresh_{realm}")));
            self.0.wait();
            let access = format!(
                "e30.{}.c2ln",
                base64url(json!({"iss":issuer,"sub":"member"}).to_string().as_bytes())
            );
            Ok(NativeOidcHttpResponse { status: 200, body: Zeroizing::new(json!({
                "access_token":access, "expires_in":300, "refresh_token":format!("rotated_refresh_{realm}")
            }).to_string().into_bytes()) })
        }
    }
    let mut services = one_shot_test_services(None);
    services.http = Arc::new(Parallel(std::sync::Barrier::new(2)));
    for realm in ["alpha", "beta"] {
        seed_refresh_slot(
            &services,
            &credential_slot("https://auth.kodera.io", realm),
            &format!("original_refresh_{realm}"),
        );
    }
    let threads: Vec<_> = ["alpha", "beta"].into_iter().map(|realm| {
        let services = services.clone();
        std::thread::spawn(move || {
            let args = serde_json::from_value(json!({"issuer_origin":"https://auth.kodera.io","realm":realm,"client_id":"kodera-desktop"})).unwrap();
            assert_eq!(services.refresh(&args, 0).unwrap().0["ok"], true);
        })
    }).collect();
    for thread in threads {
        thread.join().unwrap();
    }
    for realm in ["alpha", "beta"] {
        assert_eq!(
            read_refresh_slot(&services, &credential_slot("https://auth.kodera.io", realm)),
            Some(format!("rotated_refresh_{realm}"))
        );
    }
    assert!(services.refresh_locks.lock().unwrap().is_empty());
}

#[test]
fn absent_grants_and_global_reset_prune_idle_slots() {
    let services = one_shot_test_services(None);
    for index in 0..256 {
        assert_eq!(
            services
                .force_refresh_for_exchange("https://auth.kodera.io", &format!("absent-{index}"), 0)
                .unwrap_err(),
            "oidc_refused:no_refresh_credential"
        );
        assert!(services.refresh_locks.lock().unwrap().is_empty());
    }
    let active = Arc::new(RefreshSlot::default());
    {
        let mut slots = services.refresh_locks.lock().unwrap();
        slots.insert("idle".into(), Arc::default());
        slots.insert("active".into(), active.clone());
    }
    services.epoch.fetch_add(1, Ordering::SeqCst);
    services.prune_idle_refresh_slots();
    assert_eq!(services.refresh_locks.lock().unwrap().len(), 1);
    drop(active);
    services.prune_idle_refresh_slots();
    assert!(services.refresh_locks.lock().unwrap().is_empty());
}

#[test]
fn scoped_clear_dispatch_does_not_allocate_idle_slots() {
    let services = one_shot_test_services(None);
    for index in 0..256 {
        let body =
            json!({"realm":format!("idle-{index}"),"issuer_origin":"https://auth.kodera.io"});
        assert!(!services.prepare_clear_session(&body.to_string()).unwrap());
        // Dispatch can fail to spawn its worker: no worker cleanup is needed.
        assert!(services.refresh_locks.lock().unwrap().is_empty());
    }
    let args = serde_json::from_value(json!({"issuer_origin":"https://auth.kodera.io","realm":"community","client_id":"kodera-desktop"})).unwrap();
    services
        .with_refresh_slot(&args, false, |slot| {
            let body = json!({"realm":"community","issuer_origin":"https://auth.kodera.io"});
            assert!(!services.prepare_clear_session(&body.to_string()).unwrap());
            assert_eq!(slot.revision.load(Ordering::SeqCst), 1);
            assert_eq!(slot.clear_epoch.load(Ordering::SeqCst), 1);
            assert_eq!(services.refresh_locks.lock().unwrap().len(), 1);
            Ok(())
        })
        .unwrap();
    assert!(services.refresh_locks.lock().unwrap().is_empty());
}

#[test]
fn dropping_unstarted_interactive_task_prunes_its_admitted_slot() {
    let services = one_shot_test_services(None);
    let body = json!({"issuer_origin":"https://auth.kodera.io","realm":"community","client_id":"kodera-desktop"}).to_string();
    let task = NativeOidcTask {
        services: services.clone(),
        policy: DeepLinkAdmissionPolicy::default(),
        command: "desktop_oidc_exchange_loopback".into(),
        issuer_slot: services.admit_interactive_slot(&body),
        clear_fence: None,
        body: Zeroizing::new(body),
        document_id: "a".repeat(32),
        request_id: 1,
        epoch: 0,
    };
    assert!(task.issuer_slot.is_some());
    assert_eq!(services.refresh_locks.lock().unwrap().len(), 1);
    drop(task);
    assert_eq!(services.refresh_locks.lock().unwrap().len(), 0);
}

#[test]
fn invalid_interactive_admission_never_allocates_slots() {
    let services = one_shot_test_services(None);
    let valid = json!({"issuer_origin":"https://auth.kodera.io","realm":"community","client_id":"kodera-desktop"});
    assert!(services.admit_interactive_slot("{").is_none());
    for (field, value) in [
        ("command", "desktop_oidc_refresh_session"),
        ("realm", "../community"),
        ("client_id", "bad client"),
        ("client_id", "x"),
        ("issuer_origin", "https://untrusted.example.org"),
        ("issuer_origin", "https://auth.kodera.io/"),
        ("prompt", "invalid"),
        ("kc_action", "invalid"),
        ("ui_locales", "invalid"),
    ] {
        let mut body = valid.clone();
        body[field] = json!(value);
        assert!(services.admit_interactive_slot(&body.to_string()).is_none());
        assert_eq!(services.refresh_locks.lock().unwrap().len(), 0);
    }
}

#[test]
fn concurrent_clear_dispatch_and_refresh_lease_drop_prune_active_slots() {
    let services = one_shot_test_services(None);
    let body = json!({"realm":"community","issuer_origin":"https://auth.kodera.io"}).to_string();
    for _ in 0..256 {
        let lease = RefreshLease {
            slots: &services.refresh_locks,
            slot: Some(
                services
                    .refresh_slot("https://auth.kodera.io", "community")
                    .unwrap(),
            ),
        };
        let start = std::sync::Barrier::new(2);
        std::thread::scope(|scope| {
            let clear = scope.spawn(|| {
                start.wait();
                assert!(!services.prepare_clear_session(&body).unwrap());
            });
            start.wait();
            drop(lease);
            clear.join().unwrap();
        });
        // No clear worker or extra pruning runs after dispatch.
        assert_eq!(services.refresh_locks.lock().unwrap().len(), 0);
    }
}

#[test]
fn clear_session_scopes_origin_and_always_removes_legacy_credentials() {
    let mut services = one_shot_test_services(None);
    let origin_a = "https://auth.kodera.io";
    let origin_b = "https://alternate.example.org";
    services.allowlist.add_issuer_origin(origin_b).unwrap();
    let a = credential_slot(origin_a, "community");
    let b = credential_slot(origin_b, "community");
    let legacy = legacy_credential_slot("community");
    for coordinates in [&a, &b, &legacy] {
        seed_refresh_slot(&services, coordinates, "refresh_fixture_0123456789");
    }
    let clear = |body: Value| {
        services.execute(
            "desktop_oidc_clear_session",
            &body.to_string(),
            &DeepLinkAdmissionPolicy::default(),
            0,
            None,
        )
    };
    assert_eq!(
        clear(json!({"realm":"community","issuer_origin":"https://untrusted.example.org"}))
            .unwrap_err(),
        "oidc_untrusted_issuer"
    );
    for value in [Value::Null, json!(42), json!(false), json!([]), json!({})] {
        let body = json!({"realm":"community","issuer_origin":value});
        assert_eq!(
            services
                .prepare_clear_session(&body.to_string())
                .unwrap_err(),
            "oidc_invalid_args"
        );
        assert_eq!(clear(body).unwrap_err(), "oidc_invalid_args");
        for coordinates in [&a, &b, &legacy] {
            assert_eq!(
                read_refresh_slot(&services, coordinates).as_deref(),
                Some("refresh_fixture_0123456789")
            );
        }
        assert!(services.refresh_locks.lock().unwrap().is_empty());
        assert_eq!(services.epoch.load(Ordering::SeqCst), 0);
        assert_eq!(services.revision.load(Ordering::SeqCst), 0);
    }
    assert!(read_refresh_slot(&services, &a).is_some());
    clear(json!({"realm":"community","issuer_origin":origin_a})).unwrap();
    assert!(read_refresh_slot(&services, &a).is_none());
    assert!(read_refresh_slot(&services, &legacy).is_none());
    assert!(read_refresh_slot(&services, &b).is_some());
    for coordinates in [&a, &legacy] {
        seed_refresh_slot(&services, coordinates, "refresh_fixture_0123456789");
    }
    clear(json!({"realm":"community"})).unwrap();
    assert!(services.refresh_locks.lock().unwrap().is_empty());
    for coordinates in [&a, &b, &legacy] {
        assert!(read_refresh_slot(&services, coordinates).is_none());
    }
}

#[test]
fn clear_session_attempts_remaining_origins_and_legacy_after_delete_failure() {
    use crate::keychain::{
        EphemeralKeychainBackend, KeychainBackend, KeychainCredentialStatus, KeychainError,
        KeychainPersistence, KeychainSessionMetadata, KeychainSlotDescriptor,
        RedactedSessionSecret,
    };
    struct FailingDelete {
        backend: EphemeralKeychainBackend,
        calls: Mutex<Vec<String>>,
    }
    impl KeychainBackend for FailingDelete {
        fn store(
            &self,
            metadata: &KeychainSessionMetadata,
            secret: &RedactedSessionSecret,
        ) -> Result<KeychainPersistence, KeychainError> {
            self.backend.store(metadata, secret)
        }
        fn load_status(
            &self,
            slot: &KeychainSlotDescriptor,
        ) -> Result<KeychainCredentialStatus, KeychainError> {
            self.backend.load_status(slot)
        }
        fn load_secret(
            &self,
            slot: &KeychainSlotDescriptor,
        ) -> Result<Option<(KeychainSessionMetadata, RedactedSessionSecret)>, KeychainError>
        {
            self.backend.load_secret(slot)
        }
        fn delete(
            &self,
            slot: &KeychainSlotDescriptor,
        ) -> Result<KeychainCredentialStatus, KeychainError> {
            let mut calls = self.calls.lock().unwrap();
            calls.push(slot.service_name.clone());
            if calls.len() == 1 {
                return Err(KeychainError::BackendFailure);
            }
            self.backend.delete(slot)
        }
        fn clear_organisation(&self, org: &str) -> Result<usize, KeychainError> {
            self.backend.clear_organisation(org)
        }
    }
    let backend = Arc::new(FailingDelete {
        backend: EphemeralKeychainBackend::new(),
        calls: Mutex::default(),
    });
    let mut services = NativeOidcServices {
        keychain: Arc::new(Mutex::new(KeychainCredentialStore::with_backend(
            backend.clone(),
        ))),
        ..NativeOidcServices::default()
    };
    services
        .allowlist
        .add_issuer_origin("https://alternate.example.org")
        .unwrap();
    let slots: Vec<_> = services
        .allowlist
        .admitted_origins()
        .map(|origin| credential_slot(origin, "community"))
        .chain(std::iter::once(legacy_credential_slot("community")))
        .collect();
    for coordinates in &slots {
        seed_refresh_slot(&services, coordinates, "refresh_fixture_0123456789");
    }
    assert_eq!(
        services
            .execute(
                "desktop_oidc_clear_session",
                r#"{"realm":"community"}"#,
                &DeepLinkAdmissionPolicy::default(),
                0,
                None,
            )
            .unwrap_err(),
        "oidc_keychain"
    );
    assert_eq!(backend.calls.lock().unwrap().len(), slots.len());
    assert!(read_refresh_slot(&services, &slots[0]).is_some());
    for coordinates in &slots[1..] {
        assert!(read_refresh_slot(&services, coordinates).is_none());
    }
}

#[test]
fn stale_refresh_refusal_preserves_a_replacement_interactive_credential() {
    use std::sync::mpsc;
    struct PendingRefusal {
        entered: mpsc::Sender<()>,
        release: Mutex<mpsc::Receiver<()>>,
    }
    impl NativeOidcHttpClient for PendingRefusal {
        fn post_form(&self, _: &str, body: &str) -> NativeResult<NativeOidcHttpResponse> {
            let response = if body == "interactive" {
                let id = format!("e30.{}.c2ln", base64url(json!({"iss":"https://auth.kodera.io/realms/community","sub":"member","aud":"kodera-desktop","exp":4102444800u64,"nonce":"fixture-nonce"}).to_string().as_bytes()));
                json!({"access_token":"interactive-access","id_token":id,"expires_in":300,"refresh_token":"interactive_refresh_0123456789"})
            } else {
                self.entered.send(()).unwrap();
                self.release
                    .lock()
                    .unwrap()
                    .recv_timeout(Duration::from_secs(2))
                    .unwrap();
                return Ok(NativeOidcHttpResponse {
                    status: 400,
                    body: Zeroizing::new(json!({"error":"invalid_grant"}).to_string().into_bytes()),
                });
            };
            Ok(NativeOidcHttpResponse {
                status: 200,
                body: Zeroizing::new(response.to_string().into_bytes()),
            })
        }
    }
    let (entered, observed) = mpsc::channel();
    let (release, released) = mpsc::channel();
    let mut services = one_shot_test_services(None);
    services.http = Arc::new(PendingRefusal {
        entered,
        release: Mutex::new(released),
    });
    let refreshing = services.clone();
    let worker = std::thread::spawn(move || {
        refreshing.force_refresh_for_exchange("https://auth.kodera.io", "community", 0)
    });
    observed.recv_timeout(Duration::from_secs(2)).unwrap();
    let args = serde_json::from_value(json!({"issuer_origin":"https://auth.kodera.io","realm":"community","client_id":"kodera-desktop"})).unwrap();
    services
        .with_refresh_slot(&args, false, |slot| {
            services.token_into(
                &args,
                "interactive",
                Some("fixture-nonce"),
                TokenRevision {
                    reset: 0,
                    slot: slot.revision.load(Ordering::SeqCst),
                    clear_epoch: slot.clear_epoch.load(Ordering::SeqCst),
                },
                0,
                TokenDestination::Active(slot, None),
            )
        })
        .unwrap();
    release.send(()).unwrap();
    assert_eq!(worker.join().unwrap().unwrap_err(), "oidc_cancelled");
    assert_eq!(
        read_refresh_slot(
            &services,
            &credential_slot("https://auth.kodera.io", "community")
        )
        .as_deref(),
        Some("interactive_refresh_0123456789")
    );
    assert!(services.refresh_locks.lock().unwrap().is_empty());
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct MatrixExchangeArgs {
    command: Option<String>,
    issuer: String,
    server_name: String,
    subject: String,
    exchange_url: Option<String>,
    #[serde(default)]
    refresh: bool,
    tenant_id: Option<String>,
}
fn matrix_session_key(
    issuer: &str,
    server: &str,
    subject: &str,
) -> crate::matrix_exchange::SessionKey {
    (
        issuer.to_owned(),
        server.trim().to_ascii_lowercase(),
        subject.to_owned(),
    )
}
fn matrix_realm_problem(problem: &str) -> &'static str {
    if problem.starts_with("oidc_refused:") {
        "matrix_realm_sign_in_required"
    } else if problem == "oidc_cancelled" {
        "matrix_cancelled"
    } else {
        "matrix_unreachable"
    }
}
struct MatrixExchangeRuntime<'a> {
    services: &'a NativeOidcServices,
    origin: &'a str,
    realm: &'a str,
    epoch: u64,
    slot: Arc<RefreshSlot>,
    clear_epoch: u64,
    cooldown_stamp: crate::matrix_exchange::CooldownStamp,
    chain: Arc<crate::matrix_exchange::SessionSlot>,
    key: crate::matrix_exchange::SessionKey,
}
impl crate::matrix_exchange::Runtime for MatrixExchangeRuntime<'_> {
    fn reserve_issuer(&self) -> Result<impl Drop, &'static str> {
        if !self.current() {
            return Err("matrix_cancelled");
        }
        let guard = self
            .slot
            .matrix_operation
            .lock()
            .map_err(|_| "matrix_storage")?;
        if !self.current() {
            return Err("matrix_cancelled");
        }
        Ok(guard)
    }
    fn fresh_exchange_id(
        &self,
        request: &crate::matrix_exchange::Request<'_>,
    ) -> Result<Option<Zeroizing<String>>, &'static str> {
        let tenant = request.tenant_id.ok_or("matrix_invalid_args")?;
        let (access, id) = self
            .services
            .active_matrix_grant(self.origin, self.realm, self.epoch)
            .map_err(|problem| matrix_realm_problem(&problem))?;
        let id = matrix_lifecycle::checked_id(id, request.subject)?;
        let url = matrix_lifecycle::core_exchange_url(tenant, self.realm, request.server, &access)?;
        Ok((url.as_deref() == request.url).then_some(id))
    }
    fn post_exchange(
        &self,
        url: &str,
        bearer: &str,
        body: &str,
        before_send: impl FnOnce() -> Result<(), &'static str>,
        received_access: impl FnOnce(&str),
    ) -> Result<crate::matrix_exchange::Response, &'static str> {
        crate::matrix_exchange::http::transfer(
            url,
            Some(bearer),
            Some(body),
            before_send,
            received_access,
        )
    }
    fn clear_cooldown(&self) -> Result<(), &'static str> {
        self.services
            .matrix_sessions
            .clear(&self.key, self.cooldown_stamp)
    }
    fn current(&self) -> bool {
        !self.services.matrix_lifecycle.is_clearing(&self.key.0)
            && self.services.epoch.load(Ordering::SeqCst) == self.epoch
            && self.slot.clear_epoch.load(Ordering::SeqCst) == self.clear_epoch
            && self.services.matrix_sessions.stamp(&self.key.0).ok() == Some(self.cooldown_stamp)
    }
    fn check_cooldown(&self) -> Result<(), &'static str> {
        self.services
            .matrix_sessions
            .check(&self.key, self.cooldown_stamp, Instant::now())
    }
    fn hold(&self, seconds: u64, problem: &'static str) -> Result<(), &'static str> {
        self.services.matrix_sessions.hold(
            &self.key,
            self.cooldown_stamp,
            Instant::now(),
            seconds,
            problem,
        )
    }
    fn fresh_id(&self, subject: &str) -> Result<Zeroizing<String>, &'static str> {
        let mut id = self
            .services
            .force_refresh_for_exchange(self.origin, self.realm, self.epoch)
            .map_err(|problem| matrix_realm_problem(&problem))?;
        if id.1 != subject {
            return Err("matrix_other_person");
        }
        id.take().ok_or("matrix_unauthenticated")
    }
    fn post(
        &self,
        url: &str,
        bearer: Option<&str>,
        body: &str,
    ) -> Result<crate::matrix_exchange::Response, &'static str> {
        crate::matrix_exchange::http::post(url, bearer, body)
    }
    fn wait(&self, seconds: u64, jitter: bool) -> Result<(), &'static str> {
        let milliseconds = if jitter {
            crate::matrix_exchange::jitter_delay_ms(seconds, || {
                let mut random = [0; 8];
                getrandom::fill(&mut random).map_err(|_| "matrix_unreachable")?;
                Ok(u64::from_be_bytes(random))
            })?
        } else {
            seconds.checked_mul(1000).ok_or("matrix_retry_later")?
        };
        let end = std::time::Instant::now()
            .checked_add(Duration::from_millis(milliseconds))
            .ok_or("matrix_retry_later")?;
        while std::time::Instant::now() < end {
            if !self.current() {
                return Err("matrix_cancelled");
            }
            std::thread::sleep(
                end.saturating_duration_since(std::time::Instant::now())
                    .min(Duration::from_millis(100)),
            );
        }
        Ok(())
    }
}
impl NativeOidcServices {
    fn matrix_runtime<'a>(
        &'a self,
        origin: &'a str,
        realm: &'a str,
        epoch: u64,
        key: crate::matrix_exchange::SessionKey,
        admitted: Option<&AdmittedIssuerSlot>,
    ) -> Result<MatrixExchangeRuntime<'a>, &'static str> {
        let (slot, clear_epoch) = if let Some(admitted) = admitted {
            (
                admitted.slot.as_ref().expect("admitted slot").clone(),
                admitted.clear_epoch,
            )
        } else {
            let slot = self
                .refresh_slot(origin, realm)
                .map_err(|_| "matrix_storage")?;
            let clear_epoch = slot.clear_epoch.load(Ordering::SeqCst);
            (slot, clear_epoch)
        };
        let chain = self.matrix_sessions.slot(&key)?;
        let cooldown_stamp = self.matrix_sessions.stamp(&key.0)?;
        Ok(MatrixExchangeRuntime {
            services: self,
            origin,
            realm,
            epoch,
            slot,
            clear_epoch,
            cooldown_stamp,
            chain,
            key,
        })
    }

    fn acquire_session_slot(
        runtime: &MatrixExchangeRuntime<'_>,
        timeout: Duration,
    ) -> Result<crate::matrix_exchange::SessionSlotGuard, &'static str> {
        let until = Instant::now()
            .checked_add(timeout)
            .ok_or("matrix_retry_later")?;
        loop {
            if !crate::matrix_exchange::Runtime::current(runtime) {
                return Err("matrix_cancelled");
            }
            if let Some(guard) = runtime.chain.try_acquire() {
                return Ok(guard);
            }
            if Instant::now() >= until {
                return Err("matrix_retry_later");
            }
            std::thread::sleep(Duration::from_millis(10));
        }
    }
    fn matrix_exchange(
        &self,
        body: &str,
        epoch: u64,
        admitted: Option<&AdmittedIssuerSlot>,
    ) -> NativeResult<Value> {
        self.matrix_exchange_with_gate(
            body,
            epoch,
            crate::matrix_exchange::MATRIX_SESSION_EXCHANGE_COMPILED_ON,
            Duration::from_secs(5),
            admitted,
        )
    }

    fn matrix_exchange_with_gate(
        &self,
        body: &str,
        epoch: u64,
        enabled: bool,
        queue_timeout: Duration,
        admitted: Option<&AdmittedIssuerSlot>,
    ) -> NativeResult<Value> {
        use crate::matrix_exchange::{self, Outcome};
        // This precedes argument decoding, issuer storage and forced refresh, including refresh IPC.
        if !enabled {
            return Ok(json!({"outcome":"disabled"}));
        }
        let args: MatrixExchangeArgs =
            serde_json::from_str(body).map_err(|_| "matrix_invalid_args")?;
        if args
            .command
            .as_deref()
            .is_some_and(|v| v != "desktop_matrix_exchange_session")
        {
            return Err("matrix_invalid_args".into());
        }
        let issuer = crate::keychain::canonical_exchange_issuer(&args.issuer)
            .map_err(|_| "matrix_invalid_args")?;
        let (origin, realm) = issuer.split_once("/realms/").ok_or("matrix_invalid_args")?;
        if self.allowlist.validate_admitted_origin(origin).as_deref() != Ok(origin) {
            return Err("matrix_invalid_args".into());
        }
        let server_name = args.server_name.trim().to_ascii_lowercase();
        let request = matrix_exchange::Request {
            issuer: &issuer,
            subject: &args.subject,
            server: &server_name,
            url: args.exchange_url.as_deref(),
            tenant_id: args.tenant_id.as_deref(),
            renewal_of: None,
        };
        let result = (|| {
            let key = matrix_session_key(&issuer, &server_name, &args.subject);
            let runtime = self.matrix_runtime(origin, realm, epoch, key, admitted)?;
            // A slow account never holds another account's refresh chain; queued calls are bounded.
            let _chain = Self::acquire_session_slot(&runtime, queue_timeout)?;
            let store = &self.matrix_lifecycle.store;
            self.before_matrix_exchange(&issuer, &runtime.slot)?;
            if args.refresh {
                matrix_exchange::refresh_with_gate(enabled, &request, &runtime, store)
            } else {
                matrix_exchange::exchange_with_gate(enabled, &request, &runtime, store)
            }
        })();
        match result {
            Ok(Outcome::Disabled) => Ok(json!({"outcome":"disabled"})),
            Ok(Outcome::Unavailable) => Ok(json!({"outcome":"unavailable"})),
            Ok(Outcome::Ready(session)) => {
                Ok(json!({"outcome":"ready", "base_url":session.base_url,
                "user_id":session.user_id, "device_id":session.device_id, "access_token":session.access_token.as_str()}))
            }
            Err(problem) => Ok(json!({"outcome":"refused", "problem":problem})),
        }
    }
}

#[test]
fn dark_messaging_command_never_refreshes_even_with_an_advertised_address() {
    struct NoRequest;
    impl NativeOidcHttpClient for NoRequest {
        fn post_form(&self, _: &str, _: &str) -> NativeResult<NativeOidcHttpResponse> {
            panic!("a dark command must not request credentials")
        }
    }
    let services = NativeOidcServices {
        http: Arc::new(NoRequest),
        ..NativeOidcServices::default()
    };
    for refresh in [false, true] {
        let reply = services.matrix_exchange_with_gate(&json!({"issuer":"https://auth.kodera.io/realms/work",
            "server_name":"chat.example.org", "subject":"member", "exchange_url":"https://chat.example.org/_kodera/matrix/session", "refresh":refresh}).to_string(), 0, false, Duration::ZERO, None).unwrap();
        assert_eq!(reply, json!({"outcome":"disabled"}));
    }
    assert!(services.refresh_locks.lock().unwrap().is_empty());
}

#[test]
fn realm_grant_refusal_is_distinct_from_exchange_refusal() {
    assert_eq!(
        matrix_realm_problem("oidc_refused:invalid_grant"),
        "matrix_realm_sign_in_required"
    );
    assert_eq!(
        matrix_realm_problem("oidc_refused:no_refresh_credential"),
        "matrix_realm_sign_in_required"
    );
    assert_eq!(matrix_realm_problem("oidc_cancelled"), "matrix_cancelled");
    assert_eq!(
        matrix_realm_problem("oidc_unreachable"),
        "matrix_unreachable"
    );
}

#[cfg(test)]
fn matrix_test_runtime<'a>(
    services: &'a NativeOidcServices,
    issuer: &'a str,
    server: &str,
) -> MatrixExchangeRuntime<'a> {
    let (origin, realm) = issuer.split_once("/realms/").unwrap();
    services
        .matrix_runtime(
            origin,
            realm,
            services.epoch.load(Ordering::SeqCst),
            matrix_session_key(issuer, server, "account-fixture"),
            None,
        )
        .unwrap()
}

#[test]
fn scoped_clear_preserves_another_issuers_rate_limit() {
    use crate::matrix_exchange::Runtime;
    let mut services = one_shot_test_services(None);
    services
        .allowlist
        .add_issuer_origin("https://alternate.example.org")
        .unwrap();
    let issuer_a = "https://auth.kodera.io/realms/community";
    let issuer_b = "https://alternate.example.org/realms/community";
    let a = matrix_test_runtime(&services, issuer_a, "example.test");
    let b = matrix_test_runtime(&services, issuer_b, "example.test");
    a.hold(3600, "matrix_rate_limited").unwrap();
    b.hold(3600, "matrix_rate_limited").unwrap();
    let before_b = b.cooldown_stamp;
    let body = json!({"realm":"community", "issuer_origin":"https://auth.kodera.io"});
    assert!(!services.prepare_clear_session(&body.to_string()).unwrap());
    assert!(!a.current());
    assert!(b.current());
    let renewed_a = matrix_test_runtime(&services, issuer_a, "example.test");
    let renewed_b = matrix_test_runtime(&services, issuer_b, "example.test");
    assert_ne!(renewed_a.cooldown_stamp, a.cooldown_stamp);
    assert_eq!(renewed_b.cooldown_stamp, before_b);
    assert_eq!(renewed_a.check_cooldown(), Ok(()));
    assert_eq!(renewed_b.check_cooldown(), Err("matrix_rate_limited"));
    // An issuer hold is enough to invalidate its stamp without using that account’s slot.
    let key = matrix_session_key(issuer_a, "other.test", "other-account");
    let stamp = services.matrix_sessions.stamp(issuer_a).unwrap();
    services
        .matrix_sessions
        .hold(&key, stamp, Instant::now(), 3600, "matrix_rate_limited")
        .unwrap();
    services.prepare_clear_session(&body.to_string()).unwrap();
    assert_eq!(
        services.matrix_sessions.check(&key, stamp, Instant::now()),
        Err("matrix_cancelled")
    );
    assert_eq!(renewed_b.check_cooldown(), Err("matrix_rate_limited"));
    assert!(services
        .prepare_clear_session(&json!({"realm":"community"}).to_string())
        .unwrap());
    assert!(!b.current());
    assert_eq!(
        matrix_test_runtime(&services, issuer_b, "example.test").check_cooldown(),
        Ok(())
    );
}

#[test]
fn scoped_clear_cooldown_survives_pruning_the_oidc_slot() {
    use crate::matrix_exchange::Runtime;
    let services = one_shot_test_services(None);
    let issuer = "https://auth.kodera.io/realms/community";
    let before = matrix_test_runtime(&services, issuer, "example.test");
    let body = json!({"realm":"community", "issuer_origin":"https://auth.kodera.io"});
    assert!(!services.prepare_clear_session(&body.to_string()).unwrap());
    assert!(!before.current());
    let after = matrix_test_runtime(&services, issuer, "example.test");
    assert_ne!(before.cooldown_stamp, after.cooldown_stamp);
    assert_ne!(before.clear_epoch, after.clear_epoch);
    after.hold(3600, "matrix_rate_limited").unwrap();
    let stamp = after.cooldown_stamp;
    drop(before);
    drop(after);
    services.prune_idle_refresh_slots();
    assert!(services.refresh_locks.lock().unwrap().is_empty());

    let next = matrix_test_runtime(&services, issuer, "example.test");
    assert_eq!(next.clear_epoch, 0);
    assert_eq!(next.cooldown_stamp, stamp);
    assert_eq!(next.check_cooldown(), Err("matrix_rate_limited"));
}

#[test]
fn clearing_unused_realms_does_not_allocate_slots_or_generations() {
    let services = one_shot_test_services(None);
    for realm in 0..256 {
        let body =
            json!({"realm":format!("unused-{realm}"), "issuer_origin":"https://auth.kodera.io"});
        assert!(!services.prepare_clear_session(&body.to_string()).unwrap());
    }
    assert!(services.refresh_locks.lock().unwrap().is_empty());
    assert_eq!(services.matrix_sessions.issuer_generation_count(), 0);
}

#[test]
fn pruning_cleared_realms_releases_slots_and_generations() {
    let services = one_shot_test_services(None);
    let issuers: Vec<_> = (0..256)
        .map(|realm| format!("https://auth.kodera.io/realms/active-{realm}"))
        .collect();
    let mut runtimes = Vec::new();
    for issuer in &issuers {
        let runtime = matrix_test_runtime(&services, issuer, "example.test");
        let (origin, realm) = issuer.split_once("/realms/").unwrap();
        let body = json!({"realm":realm, "issuer_origin":origin});
        assert!(!services.prepare_clear_session(&body.to_string()).unwrap());
        runtimes.push(runtime);
    }
    assert_eq!(services.refresh_locks.lock().unwrap().len(), 256);
    assert_eq!(services.matrix_sessions.issuer_generation_count(), 256);

    drop(runtimes);
    services.prune_idle_refresh_slots();
    assert!(services.refresh_locks.lock().unwrap().is_empty());
    assert_eq!(services.matrix_sessions.issuer_generation_count(), 0);
}

#[test]
fn session_dispatch_timeout_returns_a_typed_ipc_refusal() {
    let services = one_shot_test_services(None);
    let issuer = "https://auth.kodera.io/realms/community";
    let first = matrix_test_runtime(&services, issuer, "example.test");
    let _held = NativeOidcServices::acquire_session_slot(&first, Duration::ZERO).unwrap();
    let body = json!({
        "issuer":issuer, "server_name":"example.test", "subject":"account-fixture",
        "exchange_url":"https://example.test/_kodera/matrix/session", "refresh":true,
    });
    let reply = services
        .matrix_exchange_with_gate(
            &body.to_string(),
            first.epoch,
            true,
            Duration::from_millis(20),
            None,
        )
        .unwrap();
    assert_eq!(
        reply,
        json!({"outcome":"refused", "problem":"matrix_retry_later"})
    );
}

#[test]
fn session_dispatch_normalizes_keys_and_bounds_only_the_matching_queue() {
    use std::sync::mpsc;
    let services = one_shot_test_services(None);
    let issuer = "https://auth.kodera.io/realms/community";
    let first = matrix_test_runtime(&services, issuer, " Example.TEST ");
    let same = matrix_test_runtime(&services, issuer, "example.test");
    assert_eq!(first.key, same.key);
    let held = NativeOidcServices::acquire_session_slot(&first, Duration::ZERO).unwrap();
    let until = Instant::now();
    assert!(matches!(
        NativeOidcServices::acquire_session_slot(&same, Duration::from_millis(30)),
        Err("matrix_retry_later")
    ));
    assert!(until.elapsed() < Duration::from_secs(2));
    let independent = services.clone();
    let (done, observed) = mpsc::channel();
    let worker = std::thread::spawn(move || {
        let runtime = matrix_test_runtime(&independent, issuer, "other.test");
        let _guard = NativeOidcServices::acquire_session_slot(&runtime, Duration::ZERO).unwrap();
        done.send(()).unwrap();
    });
    observed.recv_timeout(Duration::from_secs(2)).unwrap();
    worker.join().unwrap();
    // The queued account proceeds after its original holder releases the slot.
    let queued = services.clone();
    let (entered, observed) = mpsc::channel();
    let (done, completed) = mpsc::channel();
    let worker = std::thread::spawn(move || {
        let runtime = matrix_test_runtime(&queued, issuer, "EXAMPLE.TEST");
        entered.send(()).unwrap();
        let _guard =
            NativeOidcServices::acquire_session_slot(&runtime, Duration::from_secs(2)).unwrap();
        done.send(()).unwrap();
    });
    observed.recv_timeout(Duration::from_secs(2)).unwrap();
    assert!(completed.try_recv().is_err());
    drop(held);
    completed.recv_timeout(Duration::from_secs(2)).unwrap();
    worker.join().unwrap();
    let _next = NativeOidcServices::acquire_session_slot(&same, Duration::ZERO).unwrap();
}
