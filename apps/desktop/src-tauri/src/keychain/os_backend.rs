//! `unsafe`-free native OS Keychain adapter (macOS `Security.framework`, Linux `secret-tool`,
//! Windows `PasswordVault`/DPAPI) paired with an atomic `0600` non-secret metadata index and
//! headless CI fallback.

use super::{
    metadata_exposes_secret, validate_keychain_account_id, validate_keychain_service_id,
    EphemeralKeychainBackend, KeychainBackend, KeychainCredentialStatus, KeychainError,
    KeychainPersistence, KeychainSecretKind, KeychainSessionMetadata, KeychainSlotDescriptor,
    OsKeychainCommandSpec, OsKeychainPlatform, RedactedSessionSecret, MAX_KEYCHAIN_SECRET_BYTES,
    MAX_KEYCHAIN_SLOTS_PER_ORG,
};
use crate::DESKTOP_APP_IDENTIFIER;
use kodera_rs::OrganisationId;
use std::collections::BTreeMap;
use std::fs;
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use zeroize::Zeroizing;

/// Maximum byte size accepted when reading `keychain-index.json` from disk (`256 KiB`).
pub const MAX_KEYCHAIN_INDEX_BYTES: usize = 256 * 1024;

/// Default wall-clock execution deadline (`3,000 ms`) for OS keychain CLI child processes.
pub const DEFAULT_OS_KEYCHAIN_TIMEOUT_MS: u64 = 3_000;

/// Reverse-DNS Keychain service name used by [`LocalExchangeBackend`] for device-local entries.
pub const MACOS_LOCAL_EXCHANGE_SERVICE: &str = "io.kodera.desktop.exchange.local";

/// Apple `Security.framework` `errSecItemNotFound` (`OSStatus = -25300`).
pub const MACOS_ERR_SEC_ITEM_NOT_FOUND: i32 = -25300;
const MACOS_ERR_SEC_UNIMPLEMENTED: i32 = -4;
const MACOS_ERR_SEC_NOT_AVAILABLE: i32 = -25291;
const MACOS_ERR_SEC_NO_SUCH_KEYCHAIN: i32 = -25294;
const MACOS_ERR_SEC_INTERACTION_NOT_ALLOWED: i32 = -25308;

/// Maps an Apple `Security.framework` `OSStatus` error code (excluding `errSecItemNotFound`,
/// which callers handle explicitly as confirmed absence) to a closed [`KeychainError`].
pub const fn map_macos_os_status(status: i32) -> KeychainError {
    match status {
        MACOS_ERR_SEC_UNIMPLEMENTED
        | MACOS_ERR_SEC_NOT_AVAILABLE
        | MACOS_ERR_SEC_NO_SUCH_KEYCHAIN
        | MACOS_ERR_SEC_INTERACTION_NOT_ALLOWED => KeychainError::BackendUnavailable,
        _ => KeychainError::BackendFailure,
    }
}

/// Attribute policy for native macOS `Security.framework` generic-password operations.
///
/// Only non-synchronizable local-only storage (`kSecAttrSynchronizable = false`) is
/// representable, preventing desktop session tokens and device-local exchange items from
/// roaming to iCloud Keychain.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MacOsKeychainItemPolicy {
    LocalOnly,
}

impl MacOsKeychainItemPolicy {
    pub const fn local_only() -> Self {
        Self::LocalOnly
    }
}

/// Deletes any existing generic-password entry before adding a fresh one so that legacy items
/// previously written by `/usr/bin/security` never retain an ACL allowing `/usr/bin/security`
/// silent access or fail in-place updates with `errSecAuthFailed` / `errSecUserCanceled`.
#[cfg_attr(not(any(target_os = "macos", test)), allow(dead_code))]
pub(super) fn macos_delete_then_add_generic_password(
    delete_existing: impl FnOnce() -> Result<bool, KeychainError>,
    add_fresh: impl FnOnce() -> Result<(), KeychainError>,
) -> Result<(), KeychainError> {
    let _ = delete_existing()?;
    add_fresh()
}

/// Safe, `unsafe`-free seam for native macOS Apple `Security.framework` generic-password storage.
///
/// Production macOS builds wire [`SecurityFrameworkKeychainClient`] directly to `SecItemDelete`,
/// add-only `SecKeychainAddGenericPassword`, and `SecItemCopyMatching` with zero
/// `/usr/bin/security` subprocesses; cross-platform tests inject deterministic mocks without
/// touching the login keychain. Delete-then-add non-atomicity is intentional for ACL hygiene so
/// legacy `/usr/bin/security` items are replaced with a fresh app-only ACL instead of updated in
/// place.
pub trait MacOsKeychainClient: Send + Sync {
    fn set_generic_password(
        &self,
        service: &str,
        account: &str,
        secret: &[u8],
        policy: MacOsKeychainItemPolicy,
    ) -> Result<(), KeychainError>;

    fn get_generic_password(
        &self,
        service: &str,
        account: &str,
        policy: MacOsKeychainItemPolicy,
    ) -> Result<Option<Zeroizing<Vec<u8>>>, KeychainError>;

    fn delete_generic_password(
        &self,
        service: &str,
        account: &str,
        policy: MacOsKeychainItemPolicy,
    ) -> Result<bool, KeychainError>;
}

/// Native macOS `Security.framework` generic-password client (`#![forbid(unsafe_code)]`).
#[cfg(target_os = "macos")]
#[derive(Debug, Default, Clone, Copy)]
pub struct SecurityFrameworkKeychainClient;

#[cfg(target_os = "macos")]
impl SecurityFrameworkKeychainClient {
    pub const fn new() -> Self {
        Self
    }

    fn build_options(
        service: &str,
        account: &str,
        policy: MacOsKeychainItemPolicy,
    ) -> security_framework::passwords::PasswordOptions {
        let mut options =
            security_framework::passwords::PasswordOptions::new_generic_password(service, account);
        // Desktop session tokens and device-local exchange items must never roam to iCloud
        // Keychain. `set_access_synchronized(Some(false))` pins `kSecAttrSynchronizable = false`
        // across add, lookup, and delete queries.
        match policy {
            MacOsKeychainItemPolicy::LocalOnly => options.set_access_synchronized(Some(false)),
        }
        options
    }
}

#[cfg(target_os = "macos")]
impl MacOsKeychainClient for SecurityFrameworkKeychainClient {
    /// Stores a secret in the non-synchronizable local Keychain by deleting any pre-existing
    /// `(service, account)` entry first and adding a fresh item via add-only
    /// `SecKeychainAddGenericPassword` (no `SecItemUpdate` fallback; fails closed on
    /// `errSecDuplicateItem` under concurrent writes).
    ///
    /// Delete-then-add non-atomicity is intentional for ACL hygiene so legacy items written by
    /// `/usr/bin/security` are replaced with a fresh app-only ACL on the local file-based login
    /// keychain. Transient `CFData` buffers inside Apple's CoreFoundation heap are managed by the
    /// OS framework, whereas all Rust-owned buffers use `Zeroizing` / [`RedactedSessionSecret`].
    fn set_generic_password(
        &self,
        service: &str,
        account: &str,
        secret: &[u8],
        policy: MacOsKeychainItemPolicy,
    ) -> Result<(), KeychainError> {
        if service.is_empty() || account.is_empty() || secret.is_empty() {
            return Err(KeychainError::BackendFailure);
        }
        if secret.len() > MAX_KEYCHAIN_SECRET_BYTES {
            return Err(KeychainError::SecretTooLarge);
        }
        macos_delete_then_add_generic_password(
            || self.delete_generic_password(service, account, policy),
            || {
                match policy {
                    MacOsKeychainItemPolicy::LocalOnly => {}
                }
                security_framework::os::macos::keychain::SecKeychain::default()
                    .and_then(|keychain| keychain.add_generic_password(service, account, secret))
                    .map_err(|err| map_macos_os_status(err.code()))
            },
        )
    }

    /// Reads a secret from the non-synchronizable local Keychain into a [`Zeroizing`] Rust buffer.
    ///
    /// Note on memory lifetime: transient `CFData` allocations returned by `SecItemCopyMatching`
    /// inside Apple's CoreFoundation heap are released by the OS framework (`CFRelease`); the
    /// Rust-owned `Vec<u8>` is wrapped immediately in [`Zeroizing`] so it is zeroized on drop.
    fn get_generic_password(
        &self,
        service: &str,
        account: &str,
        policy: MacOsKeychainItemPolicy,
    ) -> Result<Option<Zeroizing<Vec<u8>>>, KeychainError> {
        if service.is_empty() || account.is_empty() {
            return Err(KeychainError::BackendFailure);
        }
        let options = Self::build_options(service, account, policy);
        match security_framework::passwords::generic_password(options) {
            Ok(raw_bytes) => {
                let bytes = Zeroizing::new(raw_bytes);
                if bytes.len() > MAX_KEYCHAIN_SECRET_BYTES {
                    return Err(KeychainError::SecretTooLarge);
                }
                Ok(Some(bytes))
            }
            Err(err) if err.code() == MACOS_ERR_SEC_ITEM_NOT_FOUND => Ok(None),
            Err(err) => Err(map_macos_os_status(err.code())),
        }
    }

    fn delete_generic_password(
        &self,
        service: &str,
        account: &str,
        policy: MacOsKeychainItemPolicy,
    ) -> Result<bool, KeychainError> {
        if service.is_empty() || account.is_empty() {
            return Err(KeychainError::BackendFailure);
        }
        let options = Self::build_options(service, account, policy);
        match security_framework::passwords::delete_generic_password_options(options) {
            Ok(()) => Ok(true),
            Err(err) if err.code() == MACOS_ERR_SEC_ITEM_NOT_FOUND => Ok(false),
            Err(err) => Err(map_macos_os_status(err.code())),
        }
    }
}

/// Fail-closed placeholder [`MacOsKeychainClient`] used on non-macOS hosts.
#[derive(Debug, Default, Clone, Copy)]
pub struct UnsupportedMacOsKeychainClient;

impl MacOsKeychainClient for UnsupportedMacOsKeychainClient {
    fn set_generic_password(
        &self,
        _service: &str,
        _account: &str,
        _secret: &[u8],
        _policy: MacOsKeychainItemPolicy,
    ) -> Result<(), KeychainError> {
        Err(KeychainError::BackendUnavailable)
    }

    fn get_generic_password(
        &self,
        _service: &str,
        _account: &str,
        _policy: MacOsKeychainItemPolicy,
    ) -> Result<Option<Zeroizing<Vec<u8>>>, KeychainError> {
        Err(KeychainError::BackendUnavailable)
    }

    fn delete_generic_password(
        &self,
        _service: &str,
        _account: &str,
        _policy: MacOsKeychainItemPolicy,
    ) -> Result<bool, KeychainError> {
        Err(KeychainError::BackendUnavailable)
    }
}

fn default_macos_keychain_client() -> Arc<dyn MacOsKeychainClient> {
    #[cfg(target_os = "macos")]
    {
        Arc::new(SecurityFrameworkKeychainClient::new())
    }
    #[cfg(not(target_os = "macos"))]
    {
        Arc::new(UnsupportedMacOsKeychainClient)
    }
}

pub(crate) const DEFAULT_WINDOWS_SYSTEM_ROOT: &str = r"C:\Windows";
pub(crate) const WINDOWS_POWERSHELL_SUBPATH: &str =
    r"System32\WindowsPowerShell\v1.0\powershell.exe";

pub(crate) fn resolve_linux_secret_tool_program() -> String {
    if Path::new("/usr/bin/secret-tool").is_file() {
        "/usr/bin/secret-tool".to_owned()
    } else {
        "secret-tool".to_owned()
    }
}

pub(crate) fn resolve_windows_powershell_program_from_root(system_root: Option<&str>) -> String {
    let root = system_root
        .map(str::trim)
        .filter(|raw| {
            !raw.is_empty()
                && raw.len() <= 240
                && !raw.contains("..")
                && !raw
                    .bytes()
                    .any(|b| b.is_ascii_control() || matches!(b, b'"' | b'\'' | b';' | b'|' | b'&'))
                && {
                    let bytes = raw.as_bytes();
                    bytes.len() >= 3
                        && bytes[0].is_ascii_alphabetic()
                        && bytes[1] == b':'
                        && matches!(bytes[2], b'\\' | b'/')
                }
        })
        .unwrap_or(DEFAULT_WINDOWS_SYSTEM_ROOT)
        .trim_end_matches(['\\', '/']);
    format!(r"{root}\{WINDOWS_POWERSHELL_SUBPATH}")
}

pub(crate) fn resolve_windows_powershell_program() -> String {
    let env_root = std::env::var("SystemRoot").ok();
    resolve_windows_powershell_program_from_root(env_root.as_deref())
}

/// Static PowerShell command reading tab-delimited `(op, service, account[, secret])` from `stdin`
/// into `Windows.Security.Credentials.PasswordVault` with zero caller values on `argv`.
/// Only `HResult == -2147023728` (`0x80070490`, `ERROR_NOT_FOUND`) maps to exit `44`; genuine
/// COM or vault failures exit `1`.
pub(crate) const WINDOWS_PASSWORD_VAULT_COMMAND: &str = concat!(
    "$ErrorActionPreference = 'Stop'; ",
    "$null = [Windows.Security.Credentials.PasswordVault,Windows.Security.Credentials,ContentType=WindowsRuntime]; ",
    "$line = [Console]::In.ReadLine(); ",
    "if ([string]::IsNullOrEmpty($line)) { exit 2 }; ",
    "$parts = $line.Split([char]9, 4); ",
    "$op = $parts[0]; ",
    "$vault = New-Object Windows.Security.Credentials.PasswordVault; ",
    "if ($op -eq 'store') { ",
    "if ($parts.Length -lt 4) { exit 2 }; ",
    "try { $old = $vault.Retrieve($parts[1], $parts[2]); $vault.Remove($old) } catch { if ($_.Exception.HResult -ne -2147023728) { exit 1 } }; ",
    "$cred = New-Object Windows.Security.Credentials.PasswordCredential($parts[1], $parts[2], $parts[3]); ",
    "$vault.Add($cred); exit 0 ",
    "} elseif ($op -eq 'lookup') { ",
    "if ($parts.Length -lt 3) { exit 2 }; ",
    "try { $cred = $vault.Retrieve($parts[1], $parts[2]); $cred.RetrievePassword(); [Console]::Out.Write($cred.Password); exit 0 } catch { if ($_.Exception.HResult -eq -2147023728) { exit 44 }; exit 1 } ",
    "} elseif ($op -eq 'delete') { ",
    "if ($parts.Length -lt 3) { exit 2 }; ",
    "try { $cred = $vault.Retrieve($parts[1], $parts[2]); $vault.Remove($cred); exit 0 } catch { if ($_.Exception.HResult -eq -2147023728) { exit 44 }; exit 1 } ",
    "} else { exit 2 }"
);

/// Bounded, zeroized child-process execution outcome for OS keychain CLI helpers.
pub struct OsKeychainExecOutput {
    pub status_code: Option<i32>,
    pub stdout: Zeroizing<Vec<u8>>,
    pub stderr_has_bytes: bool,
    pub missing_program: bool,
    pub timed_out: bool,
}

/// Out-of-process execution seam for OS keychain CLI commands (`Stdio::piped()`, zero `argv` secrets).
pub trait OsKeychainProcessRunner: Send + Sync {
    fn run_piped(
        &self,
        program: &str,
        args: &[String],
        stdin_bytes: Option<&[u8]>,
    ) -> Result<OsKeychainExecOutput, KeychainError>;
}

/// Production `std::process::Command` runner enforcing concurrent `Stdio::piped()` I/O draining,
/// bounded wall-clock process timeout, and zeroized stdout/stderr buffers.
#[derive(Debug, Clone, Copy)]
pub struct StdOsKeychainProcessRunner {
    timeout: Duration,
    max_stdout: usize,
}

impl Default for StdOsKeychainProcessRunner {
    fn default() -> Self {
        Self::new()
    }
}

impl StdOsKeychainProcessRunner {
    pub const fn new() -> Self {
        Self {
            timeout: Duration::from_millis(DEFAULT_OS_KEYCHAIN_TIMEOUT_MS),
            max_stdout: MAX_KEYCHAIN_SECRET_BYTES + 16,
        }
    }

    pub const fn with_timeout(timeout: Duration) -> Self {
        Self {
            timeout,
            max_stdout: MAX_KEYCHAIN_SECRET_BYTES + 16,
        }
    }
}

impl OsKeychainProcessRunner for StdOsKeychainProcessRunner {
    fn run_piped(
        &self,
        program: &str,
        args: &[String],
        stdin_bytes: Option<&[u8]>,
    ) -> Result<OsKeychainExecOutput, KeychainError> {
        let mut child = match Command::new(program)
            .args(args)
            .stdin(if stdin_bytes.is_some() {
                Stdio::piped()
            } else {
                Stdio::null()
            })
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn()
        {
            Ok(child) => child,
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => {
                return Ok(OsKeychainExecOutput {
                    status_code: None,
                    stdout: Zeroizing::new(Vec::new()),
                    stderr_has_bytes: false,
                    missing_program: true,
                    timed_out: false,
                });
            }
            Err(_) => return Err(KeychainError::BackendFailure),
        };

        let child_stdin = child.stdin.take();
        let child_stdout = child.stdout.take();
        let child_stderr = child.stderr.take();
        let deadline = Instant::now() + self.timeout;

        let (stdin_tx, stdin_rx) = std::sync::mpsc::sync_channel::<bool>(1);
        let owned_stdin = stdin_bytes.map(|b| Zeroizing::new(b.to_vec()));
        std::thread::spawn(move || {
            let ok = match owned_stdin {
                None => true,
                Some(payload) => match child_stdin {
                    Some(mut pipe) => {
                        let written = pipe.write_all(&payload).is_ok() && pipe.flush().is_ok();
                        drop(pipe);
                        written
                    }
                    None => false,
                },
            };
            let _ = stdin_tx.send(ok);
        });

        let (stdout_tx, stdout_rx) =
            std::sync::mpsc::sync_channel::<Result<Zeroizing<Vec<u8>>, KeychainError>>(1);
        let max_stdout_bytes = self.max_stdout;
        std::thread::spawn(move || {
            let res = (|| {
                let mut buf = Zeroizing::new(Vec::with_capacity(max_stdout_bytes + 1));
                if let Some(pipe) = child_stdout {
                    pipe.take((max_stdout_bytes + 1) as u64)
                        .read_to_end(&mut buf)
                        .map_err(|_| KeychainError::BackendFailure)?;
                }
                if buf.len() > max_stdout_bytes {
                    return Err(KeychainError::SecretTooLarge);
                }
                Ok(buf)
            })();
            let _ = stdout_tx.send(res);
        });

        let (stderr_tx, stderr_rx) = std::sync::mpsc::sync_channel::<bool>(1);
        std::thread::spawn(move || {
            let mut sink = Zeroizing::new(Vec::with_capacity(512));
            if let Some(pipe) = child_stderr {
                let _ = pipe.take(512).read_to_end(&mut sink);
            }
            let _ = stderr_tx.send(!sink.is_empty());
        });

        let exit_status = loop {
            match child.try_wait() {
                Ok(Some(status)) => break status,
                Ok(None) => {
                    if Instant::now() >= deadline {
                        let _ = child.kill();
                        let _ = child.wait();
                        let stderr_has_bytes = stderr_rx.try_recv().unwrap_or(false);
                        return Ok(OsKeychainExecOutput {
                            status_code: None,
                            stdout: Zeroizing::new(Vec::new()),
                            stderr_has_bytes,
                            missing_program: false,
                            timed_out: true,
                        });
                    }
                    std::thread::sleep(Duration::from_millis(5));
                }
                Err(_) => {
                    let _ = child.kill();
                    let _ = child.wait();
                    return Err(KeychainError::BackendFailure);
                }
            }
        };

        let recv_within_deadline =
            |deadline: Instant| deadline.saturating_duration_since(Instant::now());

        let Ok(stdin_ok) = stdin_rx.recv_timeout(recv_within_deadline(deadline)) else {
            return Ok(OsKeychainExecOutput {
                status_code: None,
                stdout: Zeroizing::new(Vec::new()),
                stderr_has_bytes: stderr_rx.try_recv().unwrap_or(false),
                missing_program: false,
                timed_out: true,
            });
        };

        let Ok(stdout_res) = stdout_rx.recv_timeout(recv_within_deadline(deadline)) else {
            return Ok(OsKeychainExecOutput {
                status_code: None,
                stdout: Zeroizing::new(Vec::new()),
                stderr_has_bytes: stderr_rx.try_recv().unwrap_or(false),
                missing_program: false,
                timed_out: true,
            });
        };

        let Ok(stderr_has_bytes) = stderr_rx.recv_timeout(recv_within_deadline(deadline)) else {
            return Ok(OsKeychainExecOutput {
                status_code: None,
                stdout: Zeroizing::new(Vec::new()),
                stderr_has_bytes: false,
                missing_program: false,
                timed_out: true,
            });
        };

        if !stdin_ok && exit_status.code() == Some(0) {
            return Err(KeychainError::BackendFailure);
        }
        let stdout_buf = stdout_res?;

        Ok(OsKeychainExecOutput {
            status_code: exit_status.code(),
            stdout: stdout_buf,
            stderr_has_bytes,
            missing_program: false,
            timed_out: false,
        })
    }
}

/// Resolves the default app-support path for the non-secret `keychain-index.json` file,
/// mirroring `default_window_state_path()` in `gui/native_runtime.rs`.
pub fn default_keychain_index_path() -> Option<PathBuf> {
    #[cfg(target_os = "macos")]
    {
        let home = std::env::var_os("HOME")?;
        if home.is_empty() {
            return None;
        }
        Some(
            PathBuf::from(home)
                .join("Library")
                .join("Application Support")
                .join(DESKTOP_APP_IDENTIFIER)
                .join("keychain-index.json"),
        )
    }
    #[cfg(target_os = "windows")]
    {
        let appdata = std::env::var_os("APPDATA")?;
        if appdata.is_empty() {
            return None;
        }
        Some(
            PathBuf::from(appdata)
                .join(DESKTOP_APP_IDENTIFIER)
                .join("keychain-index.json"),
        )
    }
    #[cfg(not(any(target_os = "macos", target_os = "windows")))]
    {
        if let Some(xdg) = std::env::var_os("XDG_CONFIG_HOME") {
            if !xdg.is_empty() {
                return Some(
                    PathBuf::from(xdg)
                        .join(DESKTOP_APP_IDENTIFIER)
                        .join("keychain-index.json"),
                );
            }
        }
        let home = std::env::var_os("HOME")?;
        if home.is_empty() {
            return None;
        }
        Some(
            PathBuf::from(home)
                .join(".config")
                .join(DESKTOP_APP_IDENTIFIER)
                .join("keychain-index.json"),
        )
    }
}

#[cfg(not(test))]
pub(crate) fn default_runtime_keychain_backend() -> Arc<dyn KeychainBackend> {
    #[cfg(debug_assertions)]
    {
        if let Some(vault_raw) = std::env::var_os("KODERA_DESKTOP_DEBUG_KEYCHAIN_VAULT") {
            if !vault_raw.is_empty() {
                return Arc::new(DebugVaultKeychainBackend::new(PathBuf::from(vault_raw)));
            }
        }
    }
    Arc::new(OsNativeKeychainBackend::default_host())
}

pub(crate) fn format_windows_vault_stdin_line(
    op: &str,
    slot: &KeychainSlotDescriptor,
    secret: Option<&RedactedSessionSecret>,
) -> Result<Zeroizing<Vec<u8>>, KeychainError> {
    validate_keychain_service_id(&slot.service_name)?;
    validate_keychain_account_id(&slot.account_name)?;
    let secret_len = secret
        .map(|s| s.expose_for_keychain_write().len())
        .unwrap_or(0);
    let mut line = Zeroizing::new(Vec::with_capacity(
        op.len() + slot.service_name.len() + slot.account_name.len() + secret_len + 16,
    ));
    line.extend_from_slice(op.as_bytes());
    line.push(b'\t');
    line.extend_from_slice(slot.service_name.as_bytes());
    line.push(b'\t');
    line.extend_from_slice(slot.account_name.as_bytes());
    if let Some(sec) = secret {
        let raw = sec.expose_for_keychain_write();
        if !raw.bytes().all(|b| (0x21..=0x7E).contains(&b)) {
            return Err(KeychainError::SecretInvalidCharacters);
        }
        line.push(b'\t');
        line.extend_from_slice(raw.as_bytes());
    }
    line.push(b'\n');
    Ok(line)
}

#[derive(serde::Serialize, serde::Deserialize, Default)]
struct PersistedMetadataIndex {
    version: u8,
    entries: Vec<PersistedMetadataRecord>,
}

#[derive(serde::Serialize, serde::Deserialize)]
struct PersistedMetadataRecord {
    secret_kind: String,
    organisation_id: String,
    matrix_user_id: String,
    device_id: String,
    issued_at_unix_secs: u64,
    expires_at_unix_secs: Option<u64>,
}

fn write_atomic_0600(path: &Path, bytes: &[u8]) -> Result<(), KeychainError> {
    let Some(parent) = path.parent() else {
        return Err(KeychainError::BackendFailure);
    };
    fs::create_dir_all(parent).map_err(|_| KeychainError::BackendFailure)?;
    match fs::symlink_metadata(path) {
        Ok(meta) if !meta.file_type().is_file() => return Err(KeychainError::BackendFailure),
        Ok(_) => {}
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => {}
        Err(_) => return Err(KeychainError::BackendFailure),
    }
    let file_name = path
        .file_name()
        .and_then(|n| n.to_str())
        .ok_or(KeychainError::BackendFailure)?;
    let tmp_path = parent.join(format!(".{file_name}.tmp.{}", std::process::id()));
    let _ = fs::remove_file(&tmp_path);

    let mut open_opts = fs::OpenOptions::new();
    open_opts.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        open_opts.mode(0o600);
    }
    let mut file = open_opts.open(&tmp_path).map_err(|_| {
        let _ = fs::remove_file(&tmp_path);
        KeychainError::BackendFailure
    })?;
    if file.write_all(bytes).is_err() || file.flush().is_err() || file.sync_all().is_err() {
        drop(file);
        let _ = fs::remove_file(&tmp_path);
        return Err(KeychainError::BackendFailure);
    }
    drop(file);
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        if fs::set_permissions(&tmp_path, fs::Permissions::from_mode(0o600)).is_err() {
            let _ = fs::remove_file(&tmp_path);
            return Err(KeychainError::BackendFailure);
        }
    }
    fs::rename(&tmp_path, path).map_err(|_| {
        let _ = fs::remove_file(&tmp_path);
        KeychainError::BackendFailure
    })
}

fn read_bounded_regular_file(
    path: &Path,
    max_bytes: usize,
) -> Result<Option<Zeroizing<String>>, KeychainError> {
    let meta = match fs::symlink_metadata(path) {
        Ok(meta) => meta,
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(_) => return Err(KeychainError::BackendFailure),
    };
    if !meta.file_type().is_file() || meta.len() > max_bytes as u64 {
        return Err(KeychainError::BackendFailure);
    }
    let mut raw_bytes = Zeroizing::new(Vec::with_capacity(max_bytes + 1));
    let file = fs::File::open(path).map_err(|_| KeychainError::BackendFailure)?;
    file.take((max_bytes + 1) as u64)
        .read_to_end(&mut raw_bytes)
        .map_err(|_| KeychainError::BackendFailure)?;
    if raw_bytes.len() > max_bytes {
        return Err(KeychainError::BackendFailure);
    }
    let text = core::str::from_utf8(&raw_bytes)
        .map_err(|_| KeychainError::BackendFailure)?
        .to_owned();
    Ok(Some(Zeroizing::new(text)))
}

enum OsStoreAttempt {
    NativeStored,
    HeadlessFallback,
}

enum OsLookupOutcome {
    Found(RedactedSessionSecret),
    ConfirmedAbsent,
    Unavailable(KeychainError),
}

enum OsDeleteOutcome {
    Deleted,
    ConfirmedAbsent,
}

type ClockFn = dyn Fn() -> u64 + Send + Sync;
type MetadataIndexMap = BTreeMap<(String, String), KeychainSessionMetadata>;

/// Persistent cross-platform OS Keychain backend (native `Security.framework` on macOS,
/// `secret-tool` on Linux, `PasswordVault` on Windows) with an atomic `0600` non-secret JSON
/// metadata index and automatic headless Linux CI fallback.
pub struct OsNativeKeychainBackend {
    platform: OsKeychainPlatform,
    index_path: Option<PathBuf>,
    runner: Arc<dyn OsKeychainProcessRunner>,
    macos_client: Arc<dyn MacOsKeychainClient>,
    clock: Arc<ClockFn>,
    linux_dbus_available: bool,
    io_lock: Mutex<()>,
    fallback: EphemeralKeychainBackend,
}

impl OsNativeKeychainBackend {
    pub fn default_host() -> Self {
        let linux_dbus_available =
            std::env::var_os("DBUS_SESSION_BUS_ADDRESS").is_some_and(|val| !val.is_empty());
        let clock: Arc<ClockFn> = Arc::new(kodera_rs::system_unix_secs);
        Self {
            platform: OsKeychainPlatform::host(),
            index_path: default_keychain_index_path(),
            runner: Arc::new(StdOsKeychainProcessRunner::new()),
            macos_client: default_macos_keychain_client(),
            fallback: EphemeralKeychainBackend::with_clock(clock.clone()),
            clock,
            linux_dbus_available,
            io_lock: Mutex::new(()),
        }
    }

    pub fn with_custom_runner(
        platform: OsKeychainPlatform,
        index_path: Option<PathBuf>,
        runner: Arc<dyn OsKeychainProcessRunner>,
        clock: Arc<ClockFn>,
        linux_dbus_available: bool,
    ) -> Self {
        Self {
            platform,
            index_path,
            runner,
            macos_client: default_macos_keychain_client(),
            fallback: EphemeralKeychainBackend::with_clock(clock.clone()),
            clock,
            linux_dbus_available,
            io_lock: Mutex::new(()),
        }
    }

    pub fn with_macos_client(
        index_path: Option<PathBuf>,
        macos_client: Arc<dyn MacOsKeychainClient>,
        clock: Arc<ClockFn>,
    ) -> Self {
        Self::with_macos_client_and_runner(
            index_path,
            macos_client,
            Arc::new(StdOsKeychainProcessRunner::new()),
            clock,
        )
    }

    pub fn with_macos_client_and_runner(
        index_path: Option<PathBuf>,
        macos_client: Arc<dyn MacOsKeychainClient>,
        runner: Arc<dyn OsKeychainProcessRunner>,
        clock: Arc<ClockFn>,
    ) -> Self {
        Self {
            platform: OsKeychainPlatform::MacOsSecurity,
            index_path,
            runner,
            macos_client,
            fallback: EphemeralKeychainBackend::with_clock(clock.clone()),
            clock,
            linux_dbus_available: false,
            io_lock: Mutex::new(()),
        }
    }

    fn now_unix_secs(&self) -> u64 {
        (self.clock)()
    }

    fn load_index_map(&self, path: &Path) -> Result<MetadataIndexMap, KeychainError> {
        let Some(raw) = read_bounded_regular_file(path, MAX_KEYCHAIN_INDEX_BYTES)? else {
            return Ok(BTreeMap::new());
        };
        let parsed: PersistedMetadataIndex =
            serde_json::from_str(&raw).map_err(|_| KeychainError::BackendFailure)?;
        if parsed.version != 1 {
            return Err(KeychainError::BackendFailure);
        }
        let mut out = BTreeMap::new();
        for item in parsed.entries {
            let kind = KeychainSecretKind::parse(&item.secret_kind)?;
            let meta = KeychainSessionMetadata::validate(
                kind,
                &item.organisation_id,
                &item.matrix_user_id,
                &item.device_id,
                item.issued_at_unix_secs,
                item.expires_at_unix_secs,
            )?;
            out.insert(
                (
                    meta.slot.service_name.clone(),
                    meta.slot.account_name.clone(),
                ),
                meta,
            );
        }
        Ok(out)
    }

    fn serialize_index_map(map: &MetadataIndexMap) -> Result<Vec<u8>, KeychainError> {
        let index = PersistedMetadataIndex {
            version: 1,
            entries: map
                .values()
                .map(|m| PersistedMetadataRecord {
                    secret_kind: m.slot.secret_kind.as_slug().to_owned(),
                    organisation_id: m.organisation_id.clone(),
                    matrix_user_id: m.matrix_user_id.clone(),
                    device_id: m.device_id.clone(),
                    issued_at_unix_secs: m.issued_at_unix_secs,
                    expires_at_unix_secs: m.expires_at_unix_secs,
                })
                .collect(),
        };
        let serialized = serde_json::to_vec(&index).map_err(|_| KeychainError::BackendFailure)?;
        if serialized.len() > MAX_KEYCHAIN_INDEX_BYTES {
            return Err(KeychainError::CapacityExceeded);
        }
        Ok(serialized)
    }

    fn save_index_map(&self, path: &Path, map: &MetadataIndexMap) -> Result<(), KeychainError> {
        let serialized = Self::serialize_index_map(map)?;
        write_atomic_0600(path, &serialized)
    }

    fn purge_expired_entries(
        &self,
        path: &Path,
        map: &mut MetadataIndexMap,
        now_secs: u64,
    ) -> Result<(), KeychainError> {
        let expired_slots: Vec<KeychainSlotDescriptor> = map
            .values()
            .filter(|m| m.is_expired(now_secs))
            .map(|m| m.slot.clone())
            .collect();
        if expired_slots.is_empty() {
            return Ok(());
        }
        let mut removed_any = false;
        for slot in &expired_slots {
            if self.delete_from_os(slot).is_ok() {
                map.remove(&(slot.service_name.clone(), slot.account_name.clone()));
                removed_any = true;
            }
        }
        if removed_any {
            self.save_index_map(path, map)?;
        }
        Ok(())
    }

    fn store_in_os(
        &self,
        slot: &KeychainSlotDescriptor,
        secret: &RedactedSessionSecret,
    ) -> Result<OsStoreAttempt, KeychainError> {
        if self.platform == OsKeychainPlatform::MacOsSecurity {
            validate_keychain_service_id(&slot.service_name)?;
            validate_keychain_account_id(&slot.account_name)?;
            self.macos_client.set_generic_password(
                &slot.service_name,
                &slot.account_name,
                secret.expose_for_keychain_write().as_bytes(),
                MacOsKeychainItemPolicy::local_only(),
            )?;
            return Ok(OsStoreAttempt::NativeStored);
        }
        if self.platform == OsKeychainPlatform::LinuxSecretTool && !self.linux_dbus_available {
            return Ok(OsStoreAttempt::HeadlessFallback);
        }
        let spec = OsKeychainCommandSpec::build_store(self.platform, slot)?;
        let stdin_buf: Zeroizing<Vec<u8>> = match self.platform {
            OsKeychainPlatform::MacOsSecurity => return Err(KeychainError::BackendUnavailable),
            OsKeychainPlatform::LinuxSecretTool => {
                Zeroizing::new(secret.expose_for_keychain_write().as_bytes().to_vec())
            }
            OsKeychainPlatform::WindowsPasswordVault => {
                format_windows_vault_stdin_line("store", slot, Some(secret))?
            }
        };
        let out = self
            .runner
            .run_piped(&spec.program, &spec.args, Some(&stdin_buf))?;
        if out.timed_out {
            return Err(KeychainError::BackendTimeout);
        }
        if out.missing_program {
            if self.platform == OsKeychainPlatform::LinuxSecretTool {
                return Ok(OsStoreAttempt::HeadlessFallback);
            }
            return Err(KeychainError::BackendUnavailable);
        }
        if out.status_code == Some(0) {
            return Ok(OsStoreAttempt::NativeStored);
        }
        if self.platform == OsKeychainPlatform::LinuxSecretTool {
            return Ok(OsStoreAttempt::HeadlessFallback);
        }
        Err(KeychainError::BackendFailure)
    }

    fn lookup_from_os(
        &self,
        slot: &KeychainSlotDescriptor,
    ) -> Result<OsLookupOutcome, KeychainError> {
        if self.platform == OsKeychainPlatform::MacOsSecurity {
            validate_keychain_service_id(&slot.service_name)?;
            validate_keychain_account_id(&slot.account_name)?;
            return match self.macos_client.get_generic_password(
                &slot.service_name,
                &slot.account_name,
                MacOsKeychainItemPolicy::local_only(),
            ) {
                Ok(Some(bytes)) => {
                    // Reserve `ConfirmedAbsent` strictly for `errSecItemNotFound` (`Ok(None)`).
                    // Empty, non-UTF-8, newline-framed, or malformed native payloads fail closed
                    // as `BackendFailure` so the metadata index is preserved rather than deleted.
                    if bytes.is_empty() {
                        return Ok(OsLookupOutcome::Unavailable(KeychainError::BackendFailure));
                    }
                    let Ok(raw_str) = core::str::from_utf8(&bytes) else {
                        return Ok(OsLookupOutcome::Unavailable(KeychainError::BackendFailure));
                    };
                    if raw_str.trim() != raw_str {
                        return Ok(OsLookupOutcome::Unavailable(KeychainError::BackendFailure));
                    }
                    match RedactedSessionSecret::new(raw_str) {
                        Ok(secret) => Ok(OsLookupOutcome::Found(secret)),
                        Err(_) => Ok(OsLookupOutcome::Unavailable(KeychainError::BackendFailure)),
                    }
                }
                Ok(None) => Ok(OsLookupOutcome::ConfirmedAbsent),
                Err(err) => Ok(OsLookupOutcome::Unavailable(err)),
            };
        }
        if self.platform == OsKeychainPlatform::LinuxSecretTool && !self.linux_dbus_available {
            return Ok(OsLookupOutcome::Unavailable(
                KeychainError::BackendUnavailable,
            ));
        }
        let spec = OsKeychainCommandSpec::build_lookup(self.platform, slot)?;
        let win_stdin = if self.platform == OsKeychainPlatform::WindowsPasswordVault {
            Some(format_windows_vault_stdin_line("lookup", slot, None)?)
        } else {
            None
        };
        let out = self.runner.run_piped(
            &spec.program,
            &spec.args,
            win_stdin.as_ref().map(|b| b.as_slice()),
        )?;
        if out.timed_out {
            return Ok(OsLookupOutcome::Unavailable(KeychainError::BackendTimeout));
        }
        if out.missing_program {
            return Ok(OsLookupOutcome::Unavailable(
                KeychainError::BackendUnavailable,
            ));
        }
        match (self.platform, out.status_code) {
            (_, Some(0)) => {
                let raw_str =
                    core::str::from_utf8(&out.stdout).map_err(|_| KeychainError::BackendFailure)?;
                let trimmed = raw_str.trim_end_matches(['\r', '\n']);
                if trimmed.is_empty() {
                    if self.platform == OsKeychainPlatform::LinuxSecretTool && out.stderr_has_bytes
                    {
                        return Ok(OsLookupOutcome::Unavailable(
                            KeychainError::BackendUnavailable,
                        ));
                    }
                    return Ok(OsLookupOutcome::ConfirmedAbsent);
                }
                RedactedSessionSecret::new(trimmed).map(OsLookupOutcome::Found)
            }
            (OsKeychainPlatform::WindowsPasswordVault, Some(44)) => {
                Ok(OsLookupOutcome::ConfirmedAbsent)
            }
            (OsKeychainPlatform::LinuxSecretTool, Some(1))
                if out.stdout.is_empty() && !out.stderr_has_bytes =>
            {
                Ok(OsLookupOutcome::ConfirmedAbsent)
            }
            (OsKeychainPlatform::LinuxSecretTool, _) => Ok(OsLookupOutcome::Unavailable(
                KeychainError::BackendUnavailable,
            )),
            _ => Ok(OsLookupOutcome::Unavailable(KeychainError::BackendFailure)),
        }
    }

    fn delete_from_os(
        &self,
        slot: &KeychainSlotDescriptor,
    ) -> Result<OsDeleteOutcome, KeychainError> {
        if self.platform == OsKeychainPlatform::MacOsSecurity {
            validate_keychain_service_id(&slot.service_name)?;
            validate_keychain_account_id(&slot.account_name)?;
            return match self.macos_client.delete_generic_password(
                &slot.service_name,
                &slot.account_name,
                MacOsKeychainItemPolicy::local_only(),
            )? {
                true => Ok(OsDeleteOutcome::Deleted),
                false => Ok(OsDeleteOutcome::ConfirmedAbsent),
            };
        }
        if self.platform == OsKeychainPlatform::LinuxSecretTool && !self.linux_dbus_available {
            return Err(KeychainError::BackendUnavailable);
        }
        let spec = OsKeychainCommandSpec::build_delete(self.platform, slot)?;
        let win_stdin = if self.platform == OsKeychainPlatform::WindowsPasswordVault {
            Some(format_windows_vault_stdin_line("delete", slot, None)?)
        } else {
            None
        };
        let out = self.runner.run_piped(
            &spec.program,
            &spec.args,
            win_stdin.as_ref().map(|b| b.as_slice()),
        )?;
        if out.timed_out {
            return Err(KeychainError::BackendTimeout);
        }
        if out.missing_program {
            return Err(KeychainError::BackendUnavailable);
        }
        match (self.platform, out.status_code) {
            (OsKeychainPlatform::LinuxSecretTool, Some(0)) if !out.stderr_has_bytes => {
                Ok(OsDeleteOutcome::Deleted)
            }
            (OsKeychainPlatform::LinuxSecretTool, Some(1))
                if out.stdout.is_empty() && !out.stderr_has_bytes =>
            {
                Ok(OsDeleteOutcome::ConfirmedAbsent)
            }
            (OsKeychainPlatform::LinuxSecretTool, _) => Err(KeychainError::BackendFailure),
            (_, Some(0)) => Ok(OsDeleteOutcome::Deleted),
            (OsKeychainPlatform::WindowsPasswordVault, Some(44)) => {
                Ok(OsDeleteOutcome::ConfirmedAbsent)
            }
            _ => Err(KeychainError::BackendFailure),
        }
    }
}

impl KeychainBackend for OsNativeKeychainBackend {
    fn store(
        &self,
        metadata: &KeychainSessionMetadata,
        secret: &RedactedSessionSecret,
    ) -> Result<KeychainPersistence, KeychainError> {
        if metadata_exposes_secret(metadata, secret.expose_for_keychain_write()) {
            return Err(KeychainError::SecretLeakedInMetadata);
        }
        let Some(ref index_path) = self.index_path else {
            return self.fallback.store(metadata, secret);
        };
        let _guard = self
            .io_lock
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let now = self.now_unix_secs();
        let mut index_map = self.load_index_map(index_path)?;

        let key = (
            metadata.slot.service_name.clone(),
            metadata.slot.account_name.clone(),
        );
        // Pre-validate post-purge index size before purging expired OS entries so an oversized
        // store never mutates the OS keychain by deleting expired entries before failing closed.
        let mut pre_purge_preview = index_map.clone();
        pre_purge_preview.retain(|_, m| !m.is_expired(now));
        pre_purge_preview.insert(key.clone(), metadata.clone());
        let _ = Self::serialize_index_map(&pre_purge_preview)?;

        self.purge_expired_entries(index_path, &mut index_map, now)?;

        let is_new_slot = !index_map.contains_key(&key);
        if is_new_slot {
            let org_count = index_map
                .values()
                .filter(|m| m.organisation_id == metadata.organisation_id)
                .count();
            if org_count >= MAX_KEYCHAIN_SLOTS_PER_ORG {
                return Err(KeychainError::CapacityExceeded);
            }
        }

        // Re-validate against the actual post-purge map (in case an expired OS delete failed)
        // before calling store_in_os.
        let mut next_index_map = index_map;
        next_index_map.insert(key, metadata.clone());
        let serialized_index = Self::serialize_index_map(&next_index_map)?;

        match self.store_in_os(&metadata.slot, secret)? {
            OsStoreAttempt::NativeStored => {
                if let Err(err) = write_atomic_0600(index_path, &serialized_index) {
                    // Best-effort compensation ONLY for a brand-new native slot; never delete an
                    // existing native credential, and leave any fallback secret intact until index
                    // persistence succeeds.
                    if is_new_slot {
                        let _ = self.delete_from_os(&metadata.slot);
                    }
                    return Err(err);
                }
                let _ = self.fallback.delete(&metadata.slot);
                Ok(KeychainPersistence::NativeOsKeychain)
            }
            OsStoreAttempt::HeadlessFallback => {
                if !is_new_slot {
                    // An existing native index entry would shadow ephemeral storage on load_secret:
                    // fail closed rather than reporting an unreadable fallback credential.
                    return Err(KeychainError::BackendUnavailable);
                }
                self.fallback.store(metadata, secret)
            }
        }
    }

    fn load_status(
        &self,
        slot: &KeychainSlotDescriptor,
    ) -> Result<KeychainCredentialStatus, KeychainError> {
        validate_keychain_service_id(&slot.service_name)?;
        validate_keychain_account_id(&slot.account_name)?;
        let Some(ref index_path) = self.index_path else {
            return self.fallback.load_status(slot);
        };
        let _guard = self
            .io_lock
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let now = self.now_unix_secs();
        let mut index_map = self.load_index_map(index_path)?;
        self.purge_expired_entries(index_path, &mut index_map, now)?;

        let key = (slot.service_name.clone(), slot.account_name.clone());
        if let Some(meta) = index_map.get(&key).cloned() {
            if meta.is_expired(now) {
                return Ok(KeychainCredentialStatus {
                    slot: slot.clone(),
                    present: false,
                    native_keychain: false,
                    metadata: None,
                });
            }
            match self.lookup_from_os(slot)? {
                OsLookupOutcome::Found(secret) => {
                    if metadata_exposes_secret(&meta, secret.expose_for_keychain_write()) {
                        if self.delete_from_os(slot).is_ok() {
                            index_map.remove(&key);
                            self.save_index_map(index_path, &index_map)?;
                        }
                        return Err(KeychainError::SecretLeakedInMetadata);
                    }
                    return Ok(KeychainCredentialStatus {
                        slot: slot.clone(),
                        present: true,
                        native_keychain: true,
                        metadata: Some(meta),
                    });
                }
                OsLookupOutcome::ConfirmedAbsent => {
                    index_map.remove(&key);
                    self.save_index_map(index_path, &index_map)?;
                }
                OsLookupOutcome::Unavailable(err) => {
                    return Err(err);
                }
            }
        }
        self.fallback.load_status(slot)
    }

    fn load_secret(
        &self,
        slot: &KeychainSlotDescriptor,
    ) -> Result<Option<(KeychainSessionMetadata, RedactedSessionSecret)>, KeychainError> {
        validate_keychain_service_id(&slot.service_name)?;
        validate_keychain_account_id(&slot.account_name)?;
        let Some(ref index_path) = self.index_path else {
            return self.fallback.load_secret(slot);
        };
        let _guard = self
            .io_lock
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let now = self.now_unix_secs();
        let mut index_map = self.load_index_map(index_path)?;
        self.purge_expired_entries(index_path, &mut index_map, now)?;

        let key = (slot.service_name.clone(), slot.account_name.clone());
        if let Some(meta) = index_map.get(&key).cloned() {
            if meta.is_expired(now) {
                return Ok(None);
            }
            match self.lookup_from_os(slot)? {
                OsLookupOutcome::Found(secret) => {
                    if metadata_exposes_secret(&meta, secret.expose_for_keychain_write()) {
                        if self.delete_from_os(slot).is_ok() {
                            index_map.remove(&key);
                            self.save_index_map(index_path, &index_map)?;
                        }
                        return Err(KeychainError::SecretLeakedInMetadata);
                    }
                    return Ok(Some((meta, secret)));
                }
                OsLookupOutcome::ConfirmedAbsent => {
                    index_map.remove(&key);
                    self.save_index_map(index_path, &index_map)?;
                }
                OsLookupOutcome::Unavailable(err) => {
                    return Err(err);
                }
            }
        }
        self.fallback.load_secret(slot)
    }

    fn delete(
        &self,
        slot: &KeychainSlotDescriptor,
    ) -> Result<KeychainCredentialStatus, KeychainError> {
        validate_keychain_service_id(&slot.service_name)?;
        validate_keychain_account_id(&slot.account_name)?;
        let fallback_deleted = self.fallback.delete(slot)?;
        let Some(ref index_path) = self.index_path else {
            return Ok(fallback_deleted);
        };
        let _guard = self
            .io_lock
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let mut index_map = self.load_index_map(index_path)?;
        let key = (slot.service_name.clone(), slot.account_name.clone());
        let in_index = index_map.contains_key(&key);

        match self.delete_from_os(slot) {
            Ok(outcome) => {
                let had_os = matches!(outcome, OsDeleteOutcome::Deleted);
                if in_index {
                    index_map.remove(&key);
                    self.save_index_map(index_path, &index_map)?;
                }
                let native_existed = in_index || had_os;
                Ok(KeychainCredentialStatus {
                    slot: slot.clone(),
                    present: native_existed || fallback_deleted.present,
                    native_keychain: native_existed,
                    metadata: None,
                })
            }
            Err(err) => {
                if !in_index
                    && self.platform == OsKeychainPlatform::LinuxSecretTool
                    && matches!(err, KeychainError::BackendUnavailable)
                {
                    return Ok(fallback_deleted);
                }
                Err(err)
            }
        }
    }

    fn clear_organisation(&self, organisation_id: &str) -> Result<usize, KeychainError> {
        let org = OrganisationId::parse(organisation_id)
            .map_err(|_| KeychainError::InvalidOrganisation)?;
        let target = org.as_str();
        let fallback_count = self.fallback.clear_organisation(target)?;
        let Some(ref index_path) = self.index_path else {
            return Ok(fallback_count);
        };
        let _guard = self
            .io_lock
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let mut index_map = self.load_index_map(index_path)?;
        let matching_slots: Vec<KeychainSlotDescriptor> = index_map
            .values()
            .filter(|m| m.organisation_id == target)
            .map(|m| m.slot.clone())
            .collect();
        if matching_slots.is_empty() {
            return Ok(fallback_count);
        }
        let mut removed_count = 0usize;
        let mut first_err: Option<KeychainError> = None;
        for slot in &matching_slots {
            match self.delete_from_os(slot) {
                Ok(_) => {
                    index_map.remove(&(slot.service_name.clone(), slot.account_name.clone()));
                    removed_count += 1;
                }
                Err(err) => {
                    if first_err.is_none() {
                        first_err = Some(err);
                    }
                }
            }
        }
        if removed_count > 0 {
            self.save_index_map(index_path, &index_map)?;
        }
        if let Some(err) = first_err {
            return Err(err);
        }
        Ok(removed_count.max(fallback_count))
    }

    fn clear_ephemeral_cache(&self) {
        self.fallback.clear_ephemeral_cache();
    }
}

/// Debug-only file-backed test vault (`KODERA_DESKTOP_DEBUG_KEYCHAIN_VAULT`) used strictly for
/// cross-process `--ipc-stdio` integration verification without touching the host OS login keychain.
/// Compiled completely out of `--release` builds.
#[cfg(any(debug_assertions, test))]
pub(crate) struct DebugVaultKeychainBackend {
    vault_path: PathBuf,
    io_lock: Mutex<()>,
}

#[cfg(any(debug_assertions, test))]
#[derive(serde::Serialize, serde::Deserialize, Default)]
struct DebugVaultFile {
    version: u8,
    entries: Vec<DebugVaultEntry>,
}

#[cfg(any(debug_assertions, test))]
#[derive(serde::Serialize, serde::Deserialize)]
struct DebugVaultEntry {
    secret_kind: String,
    organisation_id: String,
    matrix_user_id: String,
    device_id: String,
    issued_at_unix_secs: u64,
    expires_at_unix_secs: Option<u64>,
    secret: String,
}

#[cfg(any(debug_assertions, test))]
impl Drop for DebugVaultEntry {
    fn drop(&mut self) {
        zeroize::Zeroize::zeroize(&mut self.secret);
    }
}

#[cfg(any(debug_assertions, test))]
type DebugVaultMap = BTreeMap<(String, String), (KeychainSessionMetadata, RedactedSessionSecret)>;

#[cfg(any(debug_assertions, test))]
impl DebugVaultKeychainBackend {
    pub(crate) fn new(vault_path: PathBuf) -> Self {
        Self {
            vault_path,
            io_lock: Mutex::new(()),
        }
    }

    fn load_entries(&self) -> Result<DebugVaultMap, KeychainError> {
        let Some(raw) = read_bounded_regular_file(&self.vault_path, MAX_KEYCHAIN_INDEX_BYTES)?
        else {
            return Ok(BTreeMap::new());
        };
        let parsed: DebugVaultFile =
            serde_json::from_str(&raw).map_err(|_| KeychainError::BackendFailure)?;
        if parsed.version != 1 {
            return Err(KeychainError::BackendFailure);
        }
        let mut out = BTreeMap::new();
        for item in parsed.entries {
            let kind = KeychainSecretKind::parse(&item.secret_kind)?;
            let (meta, wrapped) = KeychainSessionMetadata::validate_with_secret(
                kind,
                &item.organisation_id,
                &item.matrix_user_id,
                &item.device_id,
                item.issued_at_unix_secs,
                item.expires_at_unix_secs,
                Some(&item.secret),
            )?;
            if let Some(secret) = wrapped {
                out.insert(
                    (
                        meta.slot.service_name.clone(),
                        meta.slot.account_name.clone(),
                    ),
                    (meta, secret),
                );
            }
        }
        Ok(out)
    }

    fn save_entries(&self, map: &DebugVaultMap) -> Result<(), KeychainError> {
        let vault = DebugVaultFile {
            version: 1,
            entries: map
                .values()
                .map(|(m, s)| DebugVaultEntry {
                    secret_kind: m.slot.secret_kind.as_slug().to_owned(),
                    organisation_id: m.organisation_id.clone(),
                    matrix_user_id: m.matrix_user_id.clone(),
                    device_id: m.device_id.clone(),
                    issued_at_unix_secs: m.issued_at_unix_secs,
                    expires_at_unix_secs: m.expires_at_unix_secs,
                    secret: s.expose_for_keychain_write().to_owned(),
                })
                .collect(),
        };
        let serialized =
            Zeroizing::new(serde_json::to_vec(&vault).map_err(|_| KeychainError::BackendFailure)?);
        write_atomic_0600(&self.vault_path, &serialized)
    }
}

#[cfg(any(debug_assertions, test))]
impl KeychainBackend for DebugVaultKeychainBackend {
    fn store(
        &self,
        metadata: &KeychainSessionMetadata,
        secret: &RedactedSessionSecret,
    ) -> Result<KeychainPersistence, KeychainError> {
        if metadata_exposes_secret(metadata, secret.expose_for_keychain_write()) {
            return Err(KeychainError::SecretLeakedInMetadata);
        }
        let _guard = self
            .io_lock
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let now = kodera_rs::system_unix_secs();
        let mut entries = self.load_entries()?;
        entries.retain(|_, (m, s)| {
            if m.is_expired(now) {
                s.clear();
                false
            } else {
                true
            }
        });
        let key = (
            metadata.slot.service_name.clone(),
            metadata.slot.account_name.clone(),
        );
        if !entries.contains_key(&key) {
            let org_count = entries
                .values()
                .filter(|(m, _)| m.organisation_id == metadata.organisation_id)
                .count();
            if org_count >= MAX_KEYCHAIN_SLOTS_PER_ORG {
                return Err(KeychainError::CapacityExceeded);
            }
        }
        if let Some((_, mut prev)) = entries.insert(key, (metadata.clone(), secret.clone())) {
            prev.clear();
        }
        self.save_entries(&entries)?;
        Ok(KeychainPersistence::NativeOsKeychain)
    }

    fn load_status(
        &self,
        slot: &KeychainSlotDescriptor,
    ) -> Result<KeychainCredentialStatus, KeychainError> {
        validate_keychain_service_id(&slot.service_name)?;
        validate_keychain_account_id(&slot.account_name)?;
        let _guard = self
            .io_lock
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let now = kodera_rs::system_unix_secs();
        let mut entries = self.load_entries()?;
        let before_len = entries.len();
        entries.retain(|_, (m, s)| {
            if m.is_expired(now) {
                s.clear();
                false
            } else {
                true
            }
        });
        if entries.len() != before_len {
            self.save_entries(&entries)?;
        }
        let key = (slot.service_name.clone(), slot.account_name.clone());
        let metadata = entries.get(&key).map(|(m, _)| m.clone());
        let present = metadata.is_some();
        Ok(KeychainCredentialStatus {
            slot: slot.clone(),
            present,
            native_keychain: present,
            metadata,
        })
    }

    fn load_secret(
        &self,
        slot: &KeychainSlotDescriptor,
    ) -> Result<Option<(KeychainSessionMetadata, RedactedSessionSecret)>, KeychainError> {
        validate_keychain_service_id(&slot.service_name)?;
        validate_keychain_account_id(&slot.account_name)?;
        let _guard = self
            .io_lock
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let now = kodera_rs::system_unix_secs();
        let mut entries = self.load_entries()?;
        let before_len = entries.len();
        entries.retain(|_, (m, s)| {
            if m.is_expired(now) {
                s.clear();
                false
            } else {
                true
            }
        });
        if entries.len() != before_len {
            self.save_entries(&entries)?;
        }
        let key = (slot.service_name.clone(), slot.account_name.clone());
        Ok(entries.get(&key).cloned())
    }

    fn delete(
        &self,
        slot: &KeychainSlotDescriptor,
    ) -> Result<KeychainCredentialStatus, KeychainError> {
        validate_keychain_service_id(&slot.service_name)?;
        validate_keychain_account_id(&slot.account_name)?;
        let _guard = self
            .io_lock
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let mut entries = self.load_entries()?;
        let key = (slot.service_name.clone(), slot.account_name.clone());
        let existed = if let Some((_, mut s)) = entries.remove(&key) {
            s.clear();
            self.save_entries(&entries)?;
            true
        } else {
            false
        };
        Ok(KeychainCredentialStatus {
            slot: slot.clone(),
            present: existed,
            native_keychain: existed,
            metadata: None,
        })
    }

    fn clear_organisation(&self, organisation_id: &str) -> Result<usize, KeychainError> {
        let org = OrganisationId::parse(organisation_id)
            .map_err(|_| KeychainError::InvalidOrganisation)?;
        let target = org.as_str();
        let _guard = self
            .io_lock
            .lock()
            .map_err(|_| KeychainError::BackendFailure)?;
        let mut entries = self.load_entries()?;
        let keys: Vec<(String, String)> = entries
            .iter()
            .filter(|(_, (m, _))| m.organisation_id == target)
            .map(|(k, _)| k.clone())
            .collect();
        let count = keys.len();
        if count > 0 {
            for key in keys {
                if let Some((_, mut s)) = entries.remove(&key) {
                    s.clear();
                }
            }
            self.save_entries(&entries)?;
        }
        Ok(count)
    }
}

/// Supplies a digest of a machine-local identity; unavailable identities never fall back.
pub trait MachineIdentityProvider: Send + Sync {
    fn machine_fingerprint(&self) -> Result<String, KeychainError>;
    /// Independently admits destructive filesystem operations on a fixed local volume.
    fn admit_fixed_volume(&self) -> Result<(), KeychainError> {
        Err(KeychainError::BackendUnavailable)
    }
}
struct HostMachineIdentityProvider {
    platform: OsKeychainPlatform,
    root: Option<PathBuf>,
    runner: Arc<dyn OsKeychainProcessRunner>,
}
impl MachineIdentityProvider for HostMachineIdentityProvider {
    fn machine_fingerprint(&self) -> Result<String, KeychainError> {
        let identity = match self.platform {
            OsKeychainPlatform::LinuxSecretTool => ["/etc/machine-id", "/var/lib/dbus/machine-id"]
                .into_iter()
                .find_map(|path| {
                    fs::read_to_string(path)
                        .ok()
                        .filter(|v| valid_machine_id(v.trim()))
                })
                .ok_or(KeychainError::BackendUnavailable)?,
            OsKeychainPlatform::MacOsSecurity => {
                let out = self
                    .runner
                    .run_piped(
                        "/usr/sbin/ioreg",
                        &["-rd1".into(), "-c".into(), "IOPlatformExpertDevice".into()],
                        None,
                    )
                    .map_err(|_| KeychainError::BackendUnavailable)?;
                if out.status_code != Some(0) || out.timed_out || out.missing_program {
                    return Err(KeychainError::BackendUnavailable);
                }
                let raw = core::str::from_utf8(&out.stdout)
                    .map_err(|_| KeychainError::BackendUnavailable)?;
                raw.lines()
                    .find_map(|line| {
                        line.trim()
                            .strip_prefix("\"IOPlatformUUID\" = \"")
                            .and_then(|v| v.strip_suffix('"'))
                    })
                    .filter(|v| valid_machine_id(v))
                    .ok_or(KeychainError::BackendUnavailable)?
                    .into()
            }
            OsKeychainPlatform::WindowsPasswordVault => {
                let root = self
                    .root
                    .as_ref()
                    .and_then(|p| p.to_str())
                    .ok_or(KeychainError::BackendUnavailable)?;
                validate_windows_local_root(root)?;
                let out = self.runner.run_piped(&resolve_windows_powershell_program(),
                    &["-NoProfile".into(), "-NonInteractive".into(), "-Command".into(),
                    "$ErrorActionPreference='Stop'; $ProgressPreference='SilentlyContinue'; $p=[Console]::In.ReadToEnd(); $d=Get-CimInstance Win32_LogicalDisk -Filter (\"DeviceID='\"+$p.Substring(0,2)+\"'\"); if ($d.DriveType -ne 3) { exit 1 }; [Console]::Out.Write((Get-ItemProperty 'HKLM:\\SOFTWARE\\Microsoft\\Cryptography').MachineGuid)".into()], Some(root.as_bytes()))
                    .map_err(|_| KeychainError::BackendUnavailable)?;
                if out.status_code != Some(0) || out.timed_out || out.missing_program {
                    return Err(KeychainError::BackendUnavailable);
                }
                let raw = core::str::from_utf8(&out.stdout)
                    .map_err(|_| KeychainError::BackendUnavailable)?
                    .trim();
                if !valid_machine_id(raw) {
                    return Err(KeychainError::BackendUnavailable);
                }
                raw.into()
            }
        };
        Ok(hex_digest(identity.trim().to_ascii_lowercase().as_bytes()))
    }
    fn admit_fixed_volume(&self) -> Result<(), KeychainError> {
        let root = self
            .root
            .as_ref()
            .and_then(|p| p.to_str())
            .ok_or(KeychainError::BackendUnavailable)?;
        validate_windows_local_root(root)?;
        let out = self.runner.run_piped(&resolve_windows_powershell_program(),
            &["-NoProfile".into(), "-NonInteractive".into(), "-Command".into(),
              "$ErrorActionPreference='Stop'; $p=[Console]::In.ReadToEnd(); $d=Get-CimInstance Win32_LogicalDisk -Filter (\"DeviceID='\"+$p.Substring(0,2)+\"'\"); if ($d.DriveType -ne 3) { exit 1 }".into()],
            Some(root.as_bytes())).map_err(|_| KeychainError::BackendUnavailable)?;
        if out.status_code != Some(0) || out.timed_out || out.missing_program {
            return Err(KeychainError::BackendUnavailable);
        }
        Ok(())
    }
}

fn valid_machine_id(raw: &str) -> bool {
    let shape = match raw.len() {
        32 => raw.bytes().all(|b| b.is_ascii_hexdigit()),
        36 => raw.bytes().enumerate().all(|(i, b)| {
            if [8, 13, 18, 23].contains(&i) {
                b == b'-'
            } else {
                b.is_ascii_hexdigit()
            }
        }),
        _ => false,
    };
    shape && raw.bytes().any(|b| b != b'0' && b != b'-')
}
fn hex_digest(raw: &[u8]) -> String {
    kodera_rs::sha256(raw)
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}
/// Lexical Windows validation runs identically on every host, before filesystem normalization.
pub(crate) fn validate_windows_local_root(raw: &str) -> Result<(), KeychainError> {
    let bytes = raw.as_bytes();
    let parts: Vec<_> = raw.split(['\\', '/']).collect();
    if bytes.len() < 3
        || !bytes[0].is_ascii_alphabetic()
        || bytes[1] != b':'
        || !matches!(bytes[2], b'\\' | b'/')
        || raw.len() > 240
        || parts.len() < 4
        || !parts[parts.len() - 1].eq_ignore_ascii_case("Local")
        || !parts[parts.len() - 2].eq_ignore_ascii_case("AppData")
        || parts.iter().skip(1).any(|p| {
            p.is_empty()
                || *p == "."
                || *p == ".."
                || p.eq_ignore_ascii_case("Roaming")
                || p.ends_with(['.', ' '])
                || windows_device_component(p)
                || p.bytes().any(|b| {
                    b.is_ascii_control()
                        || matches!(b, b':' | b'"' | b'<' | b'>' | b'|' | b'?' | b'*')
                })
        })
    {
        return Err(KeychainError::BackendFailure);
    }
    Ok(())
}
// Raw framing: six operation bytes (seal padded with spaces), 64 entropy bytes, payload.
pub(crate) const WINDOWS_LOCAL_DPAPI: &str = concat!(
    "$ErrorActionPreference='Stop'; $ProgressPreference='SilentlyContinue'; Add-Type -AssemblyName System.Security; ",
    "$inputBuffer=New-Object byte[] 8263; $entropy=New-Object byte[] 64; $bytes=$null; $result=$null; $encoded=$null; $op=$null; $exitCode=0; ",
    "try { $stream=[Console]::OpenStandardInput(); $count=0; ",
    "while ($count -lt $inputBuffer.Length) { $n=$stream.Read($inputBuffer,$count,$inputBuffer.Length-$count); if ($n -eq 0) { break }; $count+=$n }; ",
    "if ($count -lt 71 -or $count -gt 8262) { throw 'invalid' }; ",
    "$op=[Text.Encoding]::ASCII.GetString($inputBuffer,0,6); [Array]::Copy($inputBuffer,6,$entropy,0,64); ",
    "foreach ($b in $entropy) { if (!(($b -ge 48 -and $b -le 57) -or ($b -ge 97 -and $b -le 102))) { throw 'invalid' } }; ",
    "$length=$count-70; for ($i=70; $i -lt $count; $i++) { if ($inputBuffer[$i] -lt 32 -or $inputBuffer[$i] -gt 126) { throw 'invalid' } }; ",
    "if ($op -eq 'seal  ') { $bytes=New-Object byte[] $length; [Array]::Copy($inputBuffer,70,$bytes,0,$length); ",
    "$result=[System.Security.Cryptography.ProtectedData]::Protect($bytes,$entropy,[System.Security.Cryptography.DataProtectionScope]::CurrentUser); ",
    "$encoded=New-Object byte[] (4*[Math]::Ceiling($result.Length/3)); $chars=New-Object char[] $encoded.Length; ",
    "try { $n=[Convert]::ToBase64CharArray($result,0,$result.Length,$chars,0); for ($i=0; $i -lt $n; $i++) { $encoded[$i]=[byte]$chars[$i] }; $output=[Console]::OpenStandardOutput(); $output.Write($encoded,0,$n) } finally { [Array]::Clear($chars,0,$chars.Length) } ",
    "} elseif ($op -eq 'unseal') { $chars=New-Object char[] $length; try { for ($i=0; $i -lt $length; $i++) { $chars[$i]=[char]$inputBuffer[$i+70] }; $bytes=[Convert]::FromBase64CharArray($chars,0,$length) } finally { [Array]::Clear($chars,0,$chars.Length) }; ",
    "$result=[System.Security.Cryptography.ProtectedData]::Unprotect($bytes,$entropy,[System.Security.Cryptography.DataProtectionScope]::CurrentUser); ",
    "if ($result.Length -eq 0) { throw 'invalid' }; $output=[Console]::OpenStandardOutput(); $output.Write($result,0,$result.Length) ",
    "} else { throw 'invalid' } ",
    "} catch { $exitCode=1 } finally { foreach ($buffer in @($inputBuffer,$entropy,$bytes,$result,$encoded)) { if ($null -ne $buffer) { [Array]::Clear($buffer,0,$buffer.Length) } } }; exit $exitCode"
);

#[derive(serde::Serialize, serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct WindowsExchangeEnvelope {
    v: u8,
    machine: String,
    dpapi: String,
    digest: String,
}

/// Separate backend for issuer entries. No metadata index, RAM fallback or roaming vault.
pub struct LocalExchangeBackend {
    platform: OsKeychainPlatform,
    runner: Arc<dyn OsKeychainProcessRunner>,
    macos_client: Arc<dyn MacOsKeychainClient>,
    identity: Arc<dyn MachineIdentityProvider>,
    // Windows: LOCALAPPDATA; Unix: HOME. Never the legacy APPDATA index directory.
    root: Option<PathBuf>,
}
impl LocalExchangeBackend {
    pub fn host() -> Self {
        let platform = OsKeychainPlatform::host();
        let root = std::env::var_os(if platform == OsKeychainPlatform::WindowsPasswordVault {
            "LOCALAPPDATA"
        } else {
            "HOME"
        })
        .map(PathBuf::from);
        Self::with_runner(
            platform,
            root,
            Arc::new(StdOsKeychainProcessRunner {
                timeout: Duration::from_millis(DEFAULT_OS_KEYCHAIN_TIMEOUT_MS),
                max_stdout: 8192,
            }),
        )
    }
    pub fn with_runner(
        platform: OsKeychainPlatform,
        root: Option<PathBuf>,
        runner: Arc<dyn OsKeychainProcessRunner>,
    ) -> Self {
        let identity = Arc::new(HostMachineIdentityProvider {
            platform,
            root: root.clone(),
            runner: runner.clone(),
        });
        Self::with_machine_identity(platform, root, runner, identity)
    }
    pub fn with_machine_identity(
        platform: OsKeychainPlatform,
        root: Option<PathBuf>,
        runner: Arc<dyn OsKeychainProcessRunner>,
        identity: Arc<dyn MachineIdentityProvider>,
    ) -> Self {
        Self {
            platform,
            root,
            runner,
            macos_client: default_macos_keychain_client(),
            identity,
        }
    }
    pub fn with_macos_client(
        root: Option<PathBuf>,
        runner: Arc<dyn OsKeychainProcessRunner>,
        identity: Arc<dyn MachineIdentityProvider>,
        macos_client: Arc<dyn MacOsKeychainClient>,
    ) -> Self {
        Self {
            platform: OsKeychainPlatform::MacOsSecurity,
            root,
            runner,
            macos_client,
            identity,
        }
    }
    pub(super) fn is_missing_linux_secret_tool(&self) -> bool {
        self.platform == OsKeychainPlatform::LinuxSecretTool
            && self
                .runner
                .run_piped(
                    &resolve_linux_secret_tool_program(),
                    &[
                        "lookup".into(),
                        "service".into(),
                        "io.kodera.desktop.probe".into(),
                    ],
                    None,
                )
                .is_ok_and(|out| out.missing_program)
    }

    pub(super) fn machine_fingerprint(&self) -> Result<String, KeychainError> {
        let value = self
            .identity
            .machine_fingerprint()
            .map_err(|_| KeychainError::BackendUnavailable)?;
        if value.len() != 64
            || !value
                .bytes()
                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
        {
            return Err(KeychainError::BackendUnavailable);
        }
        Ok(value)
    }
    fn account(issuer: &str) -> String {
        kodera_rs::sha256(issuer.as_bytes())
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect()
    }
    fn run(
        &self,
        program: &str,
        args: &[String],
        stdin: Option<&[u8]>,
    ) -> Result<Option<Zeroizing<Vec<u8>>>, KeychainError> {
        let out = self.runner.run_piped(program, args, stdin)?;
        if out.timed_out {
            return Err(KeychainError::BackendTimeout);
        }
        if out.missing_program {
            return Err(KeychainError::BackendUnavailable);
        }
        match out.status_code {
            Some(0)
                if !out.stderr_has_bytes
                    || self.platform == OsKeychainPlatform::WindowsPasswordVault =>
            {
                Ok(Some(out.stdout))
            }
            Some(1)
                if self.platform == OsKeychainPlatform::LinuxSecretTool
                    && !out.stderr_has_bytes
                    && out.stdout.is_empty() =>
            {
                Ok(None)
            }
            _ => Err(KeychainError::BackendFailure),
        }
    }
    fn windows_path(&self, issuer: &str) -> Result<PathBuf, KeychainError> {
        let root = self
            .root
            .as_ref()
            .ok_or(KeychainError::BackendUnavailable)?;
        let raw = root.to_str().ok_or(KeychainError::BackendFailure)?;
        // Tests use native scratch paths; production always enforces Windows disk syntax.
        #[cfg(not(windows))]
        if !(cfg!(test) && root.is_absolute()) {
            validate_windows_local_root(raw)?;
        }
        #[cfg(windows)]
        validate_windows_local_root(raw)?;
        if raw
            .split(['\\', '/'])
            .any(|p| p == ".." || p == "." || p.eq_ignore_ascii_case("Roaming"))
            || root
                .file_name()
                .is_none_or(|v| !v.eq_ignore_ascii_case("Local"))
            || root
                .parent()
                .and_then(Path::file_name)
                .is_none_or(|v| !v.eq_ignore_ascii_case("AppData"))
        {
            return Err(KeychainError::BackendFailure);
        }
        let path = root
            .join("Kodera/exchange-local")
            .join(format!("{}.dpapi", Self::account(issuer)));
        reject_link_components(&path)?;
        Ok(path)
    }
    fn dpapi(
        &self,
        seal: bool,
        fingerprint: &str,
        bytes: &[u8],
    ) -> Result<Zeroizing<Vec<u8>>, KeychainError> {
        let mut input = Zeroizing::new(Vec::with_capacity(bytes.len() + 70));
        input.extend_from_slice(if seal { b"seal  " } else { b"unseal" });
        input.extend_from_slice(fingerprint.as_bytes());
        input.extend_from_slice(bytes);
        let mut output = self
            .run(
                &resolve_windows_powershell_program(),
                &[
                    "-NoProfile".into(),
                    "-NonInteractive".into(),
                    "-Command".into(),
                    WINDOWS_LOCAL_DPAPI.into(),
                ],
                Some(&input),
            )?
            .ok_or(KeychainError::BackendFailure)?;
        if !seal {
            trim_framing(&mut output);
        }
        if !seal && output.len() > super::exchange::MAX_EXCHANGE_ENTRY_BYTES {
            return Err(KeychainError::SecretTooLarge);
        }
        if output.is_empty() || (seal && !valid_dpapi_base64(&output)) {
            return Err(KeychainError::BackendFailure);
        }
        Ok(output)
    }
    fn native(
        &self,
        issuer: &str,
        fingerprint: &str,
        op: &str,
        bytes: Option<&[u8]>,
    ) -> Result<Option<Zeroizing<Vec<u8>>>, KeychainError> {
        let account = Self::account(issuer);
        match self.platform {
            OsKeychainPlatform::MacOsSecurity => {
                // Native Apple Security.framework call bound strictly to the non-synchronizable
                // local-only Keychain store (`kSecAttrSynchronizable = false`, zero iCloud sync,
                // zero `/usr/bin/security` subprocess spawning).
                let policy = MacOsKeychainItemPolicy::local_only();
                if let Some(bytes) = bytes {
                    self.macos_client.set_generic_password(
                        MACOS_LOCAL_EXCHANGE_SERVICE,
                        &account,
                        bytes,
                        policy,
                    )?;
                    Ok(Some(Zeroizing::new(Vec::new())))
                } else if op == "find" {
                    let found = self.macos_client.get_generic_password(
                        MACOS_LOCAL_EXCHANGE_SERVICE,
                        &account,
                        policy,
                    )?;
                    if let Some(ref raw) = found {
                        if raw.len() > super::exchange::MAX_EXCHANGE_ENTRY_BYTES {
                            return Err(KeychainError::SecretTooLarge);
                        }
                    }
                    Ok(found)
                } else if op == "delete" {
                    let _ = self.macos_client.delete_generic_password(
                        MACOS_LOCAL_EXCHANGE_SERVICE,
                        &account,
                        policy,
                    )?;
                    Ok(None)
                } else {
                    Err(KeychainError::BackendFailure)
                }
            }
            OsKeychainPlatform::LinuxSecretTool => {
                let mut args = vec![op.into()];
                if bytes.is_some() {
                    args.push("--label=Kodera local sessions".into());
                }
                args.extend([
                    "xdg:schema".into(),
                    MACOS_LOCAL_EXCHANGE_SERVICE.into(),
                    "local".into(),
                    "true".into(),
                    "synchronizable".into(),
                    "false".into(),
                    "account".into(),
                    account,
                    "machine".into(),
                    fingerprint.into(),
                ]);
                self.run(&resolve_linux_secret_tool_program(), &args, bytes)
            }
            OsKeychainPlatform::WindowsPasswordVault => Err(KeychainError::BackendFailure),
        }
    }
    pub(super) fn read(
        &self,
        issuer: &str,
        fingerprint: &str,
    ) -> Result<Option<Zeroizing<Vec<u8>>>, KeychainError> {
        if self.platform == OsKeychainPlatform::WindowsPasswordVault {
            let path = self.windows_path(issuer)?;
            let Some(sealed) = read_bounded_regular_file(&path, 8192)? else {
                return Ok(None);
            };
            let envelope: WindowsExchangeEnvelope = serde_json::from_slice(sealed.as_bytes())
                .map_err(|_| KeychainError::BackendFailure)?;
            if envelope.v != 1
                || envelope.machine.len() != 64
                || !envelope
                    .machine
                    .bytes()
                    .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
                || !valid_dpapi_base64(envelope.dpapi.as_bytes())
                || envelope.digest.len() != 64
                || !envelope
                    .digest
                    .bytes()
                    .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
                || envelope.digest
                    != hex_digest(
                        format!(
                            "kodera-win-exchange-v1:{}:{}",
                            envelope.machine, envelope.dpapi
                        )
                        .as_bytes(),
                    )
            {
                return Err(KeychainError::BackendFailure);
            }
            if envelope.machine != fingerprint {
                return Ok(None);
            }
            return self
                .dpapi(false, fingerprint, envelope.dpapi.as_bytes())
                .map(Some);
        }
        self.native(
            issuer,
            fingerprint,
            if self.platform == OsKeychainPlatform::MacOsSecurity {
                "find"
            } else {
                "lookup"
            },
            None,
        )
    }
    pub(super) fn write(
        &self,
        issuer: &str,
        fingerprint: &str,
        bytes: &[u8],
    ) -> Result<(), KeychainError> {
        if bytes.len() > super::exchange::MAX_EXCHANGE_ENTRY_BYTES {
            return Err(KeychainError::SecretTooLarge);
        }
        if self.platform == OsKeychainPlatform::WindowsPasswordVault {
            let path = self.windows_path(issuer)?;
            fs::create_dir_all(path.parent().ok_or(KeychainError::BackendFailure)?)
                .map_err(|_| KeychainError::BackendFailure)?;
            reject_link_components(&path)?;
            let sealed = self.dpapi(true, fingerprint, bytes)?;
            let dpapi =
                String::from_utf8(sealed.to_vec()).map_err(|_| KeychainError::BackendFailure)?;
            let envelope = WindowsExchangeEnvelope {
                v: 1,
                machine: fingerprint.into(),
                digest: hex_digest(
                    format!("kodera-win-exchange-v1:{fingerprint}:{dpapi}").as_bytes(),
                ),
                dpapi,
            };
            let encoded =
                serde_json::to_vec(&envelope).map_err(|_| KeychainError::BackendFailure)?;
            return write_atomic_0600(&path, &encoded);
        }
        self.native(
            issuer,
            fingerprint,
            if self.platform == OsKeychainPlatform::MacOsSecurity {
                "add"
            } else {
                "store"
            },
            Some(bytes),
        )?
        .ok_or(KeychainError::BackendFailure)
        .map(|_| ())?;
        // Confirm read-back equality before a caller relies on durable admission or seal on macOS.
        if self.platform == OsKeychainPlatform::MacOsSecurity
            && self
                .read(issuer, fingerprint)?
                .as_deref()
                .map(Vec::as_slice)
                != Some(bytes)
        {
            return Err(KeychainError::BackendFailure);
        }
        Ok(())
    }
    pub(super) fn delete(&self, issuer: &str, fingerprint: &str) -> Result<(), KeychainError> {
        if self.platform == OsKeychainPlatform::WindowsPasswordVault {
            let path = self.windows_path(issuer)?;
            self.identity.admit_fixed_volume()?;
            match fs::remove_file(&path) {
                Ok(()) => (),
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => (),
                Err(_) => return Err(KeychainError::BackendFailure),
            }
            let parent = path.parent().ok_or(KeychainError::BackendFailure)?;
            let account = Self::account(issuer);
            let prefixes = [format!(".{account}.dpapi.tmp"), format!(".{account}.tmp")];
            match fs::read_dir(parent) {
                Ok(files) => {
                    for file in files {
                        let file = file.map_err(|_| KeychainError::BackendFailure)?;
                        if file.file_name().to_str().is_some_and(|v| {
                            prefixes.iter().any(|prefix| {
                                v.starts_with(&format!("{prefix}."))
                                    || v.starts_with(&format!("{prefix}-"))
                            })
                        }) {
                            // Unlink only; never follow temporary symlinks.
                            fs::remove_file(file.path())
                                .map_err(|_| KeychainError::BackendFailure)?;
                        }
                    }
                }
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => (),
                Err(_) => return Err(KeychainError::BackendFailure),
            }
            return Ok(());
        }
        self.native(
            issuer,
            fingerprint,
            if self.platform == OsKeychainPlatform::MacOsSecurity {
                "delete"
            } else {
                "clear"
            },
            None,
        )
        .map(|_| ())
    }
}
fn reject_link_components(path: &Path) -> Result<(), KeychainError> {
    for component in path.components() {
        if matches!(
            component,
            std::path::Component::ParentDir | std::path::Component::CurDir
        ) {
            return Err(KeychainError::BackendFailure);
        }
    }
    for ancestor in path.ancestors() {
        match fs::symlink_metadata(ancestor) {
            Ok(meta) => {
                if meta.file_type().is_symlink() {
                    return Err(KeychainError::BackendFailure);
                }
                #[cfg(windows)]
                {
                    use std::os::windows::fs::MetadataExt;
                    if meta.file_attributes() & 0x400 != 0 {
                        return Err(KeychainError::BackendFailure);
                    }
                }
            }
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => (),
            Err(_) => return Err(KeychainError::BackendFailure),
        }
    }
    Ok(())
}

fn trim_framing(raw: &mut Zeroizing<Vec<u8>>) {
    while raw.last().is_some_and(|b| matches!(b, b'\r' | b'\n')) {
        raw.pop();
    }
}

fn valid_dpapi_base64(raw: &[u8]) -> bool {
    if raw.is_empty() || raw.len() % 4 != 0 {
        return false;
    }
    let padding = raw.iter().rev().take_while(|b| **b == b'=').count();
    if padding > 2 {
        return false;
    }
    let data = &raw[..raw.len() - padding];
    if !data
        .iter()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'+' | b'/'))
    {
        return false;
    }
    let last = *data.last().unwrap_or(&0);
    let index = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        .iter()
        .position(|v| *v == last)
        .unwrap_or(0);
    match padding {
        2 => index & 15 == 0,
        1 => index & 3 == 0,
        _ => true,
    }
}

fn windows_device_component(raw: &str) -> bool {
    let name = raw.split('.').next().unwrap_or("").to_ascii_uppercase();
    matches!(name.as_str(), "CON" | "PRN" | "AUX" | "NUL")
        || (name.len() == 4
            && (name.starts_with("COM") || name.starts_with("LPT"))
            && matches!(name.as_bytes()[3], b'1'..=b'9'))
}

#[cfg(test)]
mod machine_identity_tests {
    use super::*;
    struct Probe {
        platform: OsKeychainPlatform,
        allowed: bool,
    }
    impl OsKeychainProcessRunner for Probe {
        fn run_piped(
            &self,
            program: &str,
            args: &[String],
            input: Option<&[u8]>,
        ) -> Result<OsKeychainExecOutput, KeychainError> {
            let raw = if self.platform == OsKeychainPlatform::MacOsSecurity {
                assert_eq!(program, "/usr/sbin/ioreg");
                assert_eq!(args, ["-rd1", "-c", "IOPlatformExpertDevice"]);
                "    \"IOPlatformUUID\" = \"12345678-1234-1234-1234-123456789abc\"\n"
            } else {
                assert_eq!(input, Some(r"C:\Users\member\AppData\Local".as_bytes()));
                let script = args.last().unwrap();
                assert!(script.contains("$d.DriveType -ne 3"));
                assert!(script.contains(r"HKLM:\SOFTWARE\Microsoft\Cryptography"));
                assert!(script.contains("MachineGuid"));
                "12345678-1234-1234-1234-123456789abc"
            };
            Ok(OsKeychainExecOutput {
                status_code: Some(if self.allowed { 0 } else { 1 }),
                stdout: Zeroizing::new(raw.as_bytes().to_vec()),
                stderr_has_bytes: false,
                timed_out: false,
                missing_program: false,
            })
        }
    }
    #[test]
    fn hardware_and_registry_identity_commands_hash_only_admitted_results() {
        for platform in [
            OsKeychainPlatform::MacOsSecurity,
            OsKeychainPlatform::WindowsPasswordVault,
        ] {
            for allowed in [true, false] {
                let provider = HostMachineIdentityProvider {
                    platform,
                    root: Some(PathBuf::from(r"C:\Users\member\AppData\Local")),
                    runner: Arc::new(Probe { platform, allowed }),
                };
                if allowed {
                    assert_eq!(
                        provider.machine_fingerprint().unwrap(),
                        hex_digest(b"12345678-1234-1234-1234-123456789abc")
                    );
                } else {
                    assert_eq!(
                        provider.machine_fingerprint(),
                        Err(KeychainError::BackendUnavailable)
                    );
                }
            }
        }
    }
    #[test]
    fn malformed_seal_stdout_and_machine_identifiers_fail_closed() {
        for raw in [
            "",
            "00000000000000000000000000000000",
            "-----------------------------------a",
            "not-a-machine",
        ] {
            assert!(!valid_machine_id(raw));
        }
        for raw in [
            b"".as_slice(),
            b"x",
            b"YWJj!===",
            b"YWJj\n",
            b"YR==",
            b"YWJ=",
            b"YWJj====",
        ] {
            assert!(!valid_dpapi_base64(raw));
        }
        for raw in [b"YQ==".as_slice(), b"YWI=", b"YWJj"] {
            assert!(valid_dpapi_base64(raw));
        }
        assert!(WINDOWS_LOCAL_DPAPI.contains("[Console]::OpenStandardInput()"));
        assert!(!WINDOWS_LOCAL_DPAPI.contains("ReadToEnd"));
        assert!(WINDOWS_LOCAL_DPAPI.contains("Protect($bytes,$entropy"));
        assert!(WINDOWS_LOCAL_DPAPI.contains("Unprotect($bytes,$entropy"));
    }
}
