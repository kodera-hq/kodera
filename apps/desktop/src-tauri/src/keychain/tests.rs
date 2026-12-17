use super::os_backend::{
    resolve_windows_powershell_program_from_root, DebugVaultKeychainBackend,
    WINDOWS_PASSWORD_VAULT_COMMAND,
};
use super::*;
use std::collections::BTreeMap;
use std::fs;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::time::{Duration, Instant};
use zeroize::Zeroizing;

const ORG: &str = "019a5e62-6ca0-7303-8303-030303030303";
const OTHER_ORG: &str = "019a5e62-6ca0-7303-8303-030303030304";
const SAMPLE_OPAQUE_PAYLOAD: &str = "syt_sample_opaque_fixture_0123456789";

fn fresh_keychain_test_dir(tag: &str) -> PathBuf {
    static SEQ: AtomicU64 = AtomicU64::new(1);
    let id = SEQ.fetch_add(1, Ordering::Relaxed);
    let dir = crate::self_host_deploy::non_shared_test_scratch_root()
        .join(format!("kodera-keychain-{tag}-{}-{id}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

type RecordedMacOsCall = (&'static str, String, String, MacOsKeychainItemPolicy);

#[derive(Default)]
struct RecordedOsKeychainRunner {
    platform: Option<OsKeychainPlatform>,
    missing: AtomicBool,
    fail_all: AtomicBool,
    fail_delete: AtomicBool,
    timeout_all: AtomicBool,
    vault: Mutex<BTreeMap<(String, String), String>>,
    invocations: Mutex<Vec<(String, Vec<String>, String)>>,
    macos_calls: Mutex<Vec<RecordedMacOsCall>>,
}

impl RecordedOsKeychainRunner {
    fn for_platform(platform: OsKeychainPlatform) -> Arc<Self> {
        Arc::new(Self {
            platform: Some(platform),
            missing: AtomicBool::new(false),
            fail_all: AtomicBool::new(false),
            fail_delete: AtomicBool::new(false),
            timeout_all: AtomicBool::new(false),
            vault: Mutex::new(BTreeMap::new()),
            invocations: Mutex::new(Vec::new()),
            macos_calls: Mutex::new(Vec::new()),
        })
    }
}

impl MacOsKeychainClient for RecordedOsKeychainRunner {
    fn set_generic_password(
        &self,
        service: &str,
        account: &str,
        secret: &[u8],
        policy: MacOsKeychainItemPolicy,
    ) -> Result<(), KeychainError> {
        self.macos_calls.lock().unwrap().push((
            "store",
            service.to_owned(),
            account.to_owned(),
            policy,
        ));
        if self.timeout_all.load(Ordering::SeqCst) {
            return Err(KeychainError::BackendTimeout);
        }
        if self.missing.load(Ordering::SeqCst) {
            return Err(KeychainError::BackendUnavailable);
        }
        if self.fail_all.load(Ordering::SeqCst) {
            return Err(KeychainError::BackendFailure);
        }
        let secret_str = core::str::from_utf8(secret)
            .map_err(|_| KeychainError::BackendFailure)?
            .to_owned();
        self.vault
            .lock()
            .unwrap()
            .insert((service.to_owned(), account.to_owned()), secret_str);
        Ok(())
    }

    fn get_generic_password(
        &self,
        service: &str,
        account: &str,
        policy: MacOsKeychainItemPolicy,
    ) -> Result<Option<Zeroizing<Vec<u8>>>, KeychainError> {
        self.macos_calls.lock().unwrap().push((
            "lookup",
            service.to_owned(),
            account.to_owned(),
            policy,
        ));
        if self.timeout_all.load(Ordering::SeqCst) {
            return Err(KeychainError::BackendTimeout);
        }
        if self.missing.load(Ordering::SeqCst) {
            return Err(KeychainError::BackendUnavailable);
        }
        if self.fail_all.load(Ordering::SeqCst) {
            return Err(KeychainError::BackendFailure);
        }
        let vault = self.vault.lock().unwrap();
        Ok(vault
            .get(&(service.to_owned(), account.to_owned()))
            .map(|sec| Zeroizing::new(sec.as_bytes().to_vec())))
    }

    fn delete_generic_password(
        &self,
        service: &str,
        account: &str,
        policy: MacOsKeychainItemPolicy,
    ) -> Result<bool, KeychainError> {
        self.macos_calls.lock().unwrap().push((
            "delete",
            service.to_owned(),
            account.to_owned(),
            policy,
        ));
        if self.timeout_all.load(Ordering::SeqCst) {
            return Err(KeychainError::BackendTimeout);
        }
        if self.missing.load(Ordering::SeqCst) {
            return Err(KeychainError::BackendUnavailable);
        }
        if self.fail_all.load(Ordering::SeqCst) || self.fail_delete.load(Ordering::SeqCst) {
            return Err(KeychainError::BackendFailure);
        }
        Ok(self
            .vault
            .lock()
            .unwrap()
            .remove(&(service.to_owned(), account.to_owned()))
            .is_some())
    }
}

fn build_test_os_backend(
    platform: OsKeychainPlatform,
    index_path: Option<PathBuf>,
    runner: Arc<RecordedOsKeychainRunner>,
    clock: Arc<dyn Fn() -> u64 + Send + Sync>,
    linux_dbus_available: bool,
) -> Arc<OsNativeKeychainBackend> {
    if platform == OsKeychainPlatform::MacOsSecurity {
        Arc::new(OsNativeKeychainBackend::with_macos_client_and_runner(
            index_path,
            runner.clone(),
            runner,
            clock,
        ))
    } else {
        Arc::new(OsNativeKeychainBackend::with_custom_runner(
            platform,
            index_path,
            runner,
            clock,
            linux_dbus_available,
        ))
    }
}

impl OsKeychainProcessRunner for RecordedOsKeychainRunner {
    fn run_piped(
        &self,
        program: &str,
        args: &[String],
        stdin_bytes: Option<&[u8]>,
    ) -> Result<OsKeychainExecOutput, KeychainError> {
        let stdin_str = stdin_bytes
            .map(|b| String::from_utf8(b.to_vec()).unwrap())
            .unwrap_or_default();
        self.invocations.lock().unwrap().push((
            program.to_owned(),
            args.to_vec(),
            stdin_str.clone(),
        ));
        if self.timeout_all.load(Ordering::SeqCst) {
            return Ok(OsKeychainExecOutput {
                status_code: None,
                stdout: Zeroizing::new(Vec::new()),
                stderr_has_bytes: false,
                missing_program: false,
                timed_out: true,
            });
        }
        if self.missing.load(Ordering::SeqCst) {
            return Ok(OsKeychainExecOutput {
                status_code: None,
                stdout: Zeroizing::new(Vec::new()),
                stderr_has_bytes: false,
                missing_program: true,
                timed_out: false,
            });
        }
        if self.fail_all.load(Ordering::SeqCst) {
            return Ok(OsKeychainExecOutput {
                status_code: Some(1),
                stdout: Zeroizing::new(Vec::new()),
                stderr_has_bytes: true,
                missing_program: false,
                timed_out: false,
            });
        }
        let mut vault = self.vault.lock().unwrap();
        match self.platform.expect("platform configured") {
            OsKeychainPlatform::MacOsSecurity => {
                panic!("macOS keychain operations must use Security.framework, never subprocesses: {program} {args:?}");
            }
            OsKeychainPlatform::LinuxSecretTool => match args.first().map(String::as_str) {
                Some("store") => {
                    let key = (args[3].clone(), args[5].clone());
                    vault.insert(key, stdin_str);
                    Ok(OsKeychainExecOutput {
                        status_code: Some(0),
                        stdout: Zeroizing::new(Vec::new()),
                        stderr_has_bytes: false,
                        missing_program: false,
                        timed_out: false,
                    })
                }
                Some("lookup") => {
                    let secret = if args == ["lookup", "service", "io.kodera.desktop.probe"] {
                        None
                    } else {
                        vault.get(&(args[2].clone(), args[4].clone()))
                    };
                    if let Some(sec) = secret {
                        Ok(OsKeychainExecOutput {
                            status_code: Some(0),
                            stdout: Zeroizing::new(sec.as_bytes().to_vec()),
                            stderr_has_bytes: false,
                            missing_program: false,
                            timed_out: false,
                        })
                    } else {
                        Ok(OsKeychainExecOutput {
                            status_code: Some(1),
                            stdout: Zeroizing::new(Vec::new()),
                            stderr_has_bytes: false,
                            missing_program: false,
                            timed_out: false,
                        })
                    }
                }
                Some("clear") => {
                    if self.fail_delete.load(Ordering::SeqCst) {
                        return Ok(OsKeychainExecOutput {
                            status_code: Some(1),
                            stdout: Zeroizing::new(Vec::new()),
                            stderr_has_bytes: true,
                            missing_program: false,
                            timed_out: false,
                        });
                    }
                    let key = (args[2].clone(), args[4].clone());
                    let existed = vault.remove(&key).is_some();
                    Ok(OsKeychainExecOutput {
                        status_code: Some(if existed { 0 } else { 1 }),
                        stdout: Zeroizing::new(Vec::new()),
                        stderr_has_bytes: false,
                        missing_program: false,
                        timed_out: false,
                    })
                }
                _ => panic!("unexpected secret-tool args: {args:?}"),
            },
            OsKeychainPlatform::WindowsPasswordVault => {
                let line = stdin_str.trim_end_matches('\n');
                let parts: Vec<&str> = line.splitn(4, '\t').collect();
                match parts[0] {
                    "store" => {
                        vault.insert(
                            (parts[1].to_owned(), parts[2].to_owned()),
                            parts[3].to_owned(),
                        );
                        Ok(OsKeychainExecOutput {
                            status_code: Some(0),
                            stdout: Zeroizing::new(Vec::new()),
                            stderr_has_bytes: false,
                            missing_program: false,
                            timed_out: false,
                        })
                    }
                    "lookup" => {
                        let key = (parts[1].to_owned(), parts[2].to_owned());
                        if let Some(sec) = vault.get(&key) {
                            Ok(OsKeychainExecOutput {
                                status_code: Some(0),
                                stdout: Zeroizing::new(sec.as_bytes().to_vec()),
                                stderr_has_bytes: false,
                                missing_program: false,
                                timed_out: false,
                            })
                        } else {
                            Ok(OsKeychainExecOutput {
                                status_code: Some(44),
                                stdout: Zeroizing::new(Vec::new()),
                                stderr_has_bytes: false,
                                missing_program: false,
                                timed_out: false,
                            })
                        }
                    }
                    "delete" => {
                        if self.fail_delete.load(Ordering::SeqCst) {
                            return Ok(OsKeychainExecOutput {
                                status_code: Some(1),
                                stdout: Zeroizing::new(Vec::new()),
                                stderr_has_bytes: true,
                                missing_program: false,
                                timed_out: false,
                            });
                        }
                        let key = (parts[1].to_owned(), parts[2].to_owned());
                        let code = if vault.remove(&key).is_some() { 0 } else { 44 };
                        Ok(OsKeychainExecOutput {
                            status_code: Some(code),
                            stdout: Zeroizing::new(Vec::new()),
                            stderr_has_bytes: false,
                            missing_program: false,
                            timed_out: false,
                        })
                    }
                    other => panic!("unexpected windows vault op: {other}"),
                }
            }
        }
    }
}

#[test]
fn builds_and_validates_org_scoped_keychain_slots() {
    let slot =
        build_keychain_slot(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io").unwrap();
    assert_eq!(slot.service_name, "io.kodera.desktop.matrix-session");
    let expected_slot = format!("org:{ORG}:user:@alice:kodera.io");
    assert_eq!(slot.account_name, expected_slot);
    assert!(matches!(
        validate_keychain_service_id(&slot.service_name),
        Ok(KeychainSecretKind::MatrixSession)
    ));
    let (parsed_org, parsed_user, parsed_domain) =
        validate_keychain_account_id(&slot.account_name).unwrap();
    assert_eq!(parsed_org.as_str(), ORG);
    assert_eq!(parsed_user, "@alice:kodera.io");
    assert_eq!(parsed_domain, "kodera.io");
}

#[test]
fn rejects_invalid_service_and_account_identifiers() {
    for invalid_svc_candidate in [
        "",
        "io.kodera.desktop",
        "io.kodera.desktop.unknown",
        "com.other.app.matrix-session",
        "io.kodera.desktop.matrix-session\0",
        "io.kodera.desktop.matrix session",
    ] {
        assert!(matches!(
            validate_keychain_service_id(invalid_svc_candidate),
            Err(KeychainError::InvalidServiceIdentifier)
        ));
    }

    for invalid_slot_candidate in [
        "",
        "@alice:kodera.io",
        "org:00000000-0000-0000-0000-000000000000:user:@alice:kodera.io",
        "org:019a5e62-6ca0-7303-8303-030303030303:user:alice:kodera.io",
        "org:019a5e62-6ca0-7303-8303-030303030303:user:@alice:localhost",
        "org:019a5e62-6ca0-7303-8303-030303030303:user:@../alice:kodera.io",
        "org:019a5e62-6ca0-7303-8303-030303030303/user:@alice:kodera.io",
    ] {
        assert!(matches!(
            validate_keychain_account_id(invalid_slot_candidate),
            Err(KeychainError::InvalidAccountIdentifier)
        ));
    }
}

#[test]
fn redacts_secret_in_debug_display_errors_and_blocks_metadata_leaks() {
    let (meta, wrapped) = KeychainSessionMetadata::validate_with_secret(
        KeychainSecretKind::OidcRefresh,
        ORG,
        "@zxxma:community.kodera.io",
        "DEV_MACBOOK_01",
        1_762_520_000,
        Some(1_762_523_600),
        Some(SAMPLE_OPAQUE_PAYLOAD),
    )
    .unwrap();
    let mut redacted_box = wrapped.unwrap();
    let debug_repr = format!("{redacted_box:?}");
    let display_repr = format!("{redacted_box}");
    assert!(!debug_repr.contains(SAMPLE_OPAQUE_PAYLOAD));
    assert!(!display_repr.contains(SAMPLE_OPAQUE_PAYLOAD));
    assert!(debug_repr.contains("REDACTED"));
    assert!(!meta.device_id.contains(SAMPLE_OPAQUE_PAYLOAD));
    assert!(!meta.is_expired(1_762_523_599));
    assert!(meta.is_expired(1_762_523_600));

    redacted_box.clear();
    assert!(redacted_box.expose_for_keychain_write().is_empty());

    let leaked = KeychainSessionMetadata::validate_with_secret(
        KeychainSecretKind::MatrixSession,
        ORG,
        "@zxxma:community.kodera.io",
        &SAMPLE_OPAQUE_PAYLOAD.to_ascii_uppercase(),
        1_762_520_000,
        None,
        Some(SAMPLE_OPAQUE_PAYLOAD),
    );
    assert!(matches!(leaked, Err(KeychainError::SecretLeakedInMetadata)));

    let malformed_fixture = format!("{SAMPLE_OPAQUE_PAYLOAD}\0injected");
    let err = RedactedSessionSecret::new(&malformed_fixture).unwrap_err();
    assert!(matches!(err, KeychainError::SecretInvalidCharacters));
    assert!(!err.to_string().contains("syt_sample"));
}

#[test]
fn credential_store_isolates_organisations_redacts_debug_and_builds_os_specs() {
    let mut store = KeychainCredentialStore::new();
    let stored = store
        .store_credential(
            KeychainSecretKind::MatrixSession,
            ORG,
            "@alice:kodera.io",
            "MACBOOK_PRO_01",
            1_762_520_000,
            None,
            SAMPLE_OPAQUE_PAYLOAD,
        )
        .unwrap();
    assert_eq!(store.slot_count(), 1);
    assert!(!stored.native_keychain);
    assert_eq!(stored.persistence, KeychainPersistence::EphemeralFallback);
    assert!(!format!("{store:?}").contains(SAMPLE_OPAQUE_PAYLOAD));

    let other_status = store
        .load_credential_status(
            KeychainSecretKind::MatrixSession,
            OTHER_ORG,
            "@alice:kodera.io",
        )
        .unwrap();
    assert!(!other_status.present);
    assert!(!other_status.native_keychain);
    assert!(other_status.metadata.is_none());

    let own_status = store
        .load_credential_status(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io")
        .unwrap();
    assert!(own_status.present);
    assert_eq!(own_status.metadata.as_ref(), Some(&stored.metadata));

    let (_, loaded_secret) = store
        .load_credential_secret(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io")
        .unwrap()
        .unwrap();
    assert_eq!(
        loaded_secret.expose_for_keychain_write(),
        SAMPLE_OPAQUE_PAYLOAD
    );

    // macOS uses native Security.framework directly and refuses CLI command specs.
    assert_eq!(
        OsKeychainCommandSpec::build_store(OsKeychainPlatform::MacOsSecurity, &stored.slot),
        Err(KeychainError::BackendUnavailable)
    );
    assert_eq!(
        OsKeychainCommandSpec::build_lookup(OsKeychainPlatform::MacOsSecurity, &stored.slot),
        Err(KeychainError::BackendUnavailable)
    );
    assert_eq!(
        OsKeychainCommandSpec::build_delete(OsKeychainPlatform::MacOsSecurity, &stored.slot),
        Err(KeychainError::BackendUnavailable)
    );

    for platform in [
        OsKeychainPlatform::LinuxSecretTool,
        OsKeychainPlatform::WindowsPasswordVault,
    ] {
        let store_spec = OsKeychainCommandSpec::build_store(platform, &stored.slot).unwrap();
        let lookup = OsKeychainCommandSpec::build_lookup(platform, &stored.slot).unwrap();
        let delete = OsKeychainCommandSpec::build_delete(platform, &stored.slot).unwrap();
        assert!(store_spec.secret_via_stdin);
        assert!(!lookup.args.is_empty());
        assert!(!delete.args.is_empty());
    }

    let deleted = store
        .delete_credential(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io")
        .unwrap();
    assert!(deleted.present);
    assert_eq!(store.slot_count(), 0);
}

#[test]
fn os_native_backend_persists_across_restarts_never_leaks_argv_and_purges_expired_entries() {
    let quoted_secret = r#"syt_quote_"_slash_\_combo_\"_\\"_0123"#;
    for platform in [
        OsKeychainPlatform::MacOsSecurity,
        OsKeychainPlatform::LinuxSecretTool,
        OsKeychainPlatform::WindowsPasswordVault,
    ] {
        let dir = fresh_keychain_test_dir("os-native");
        let index_path = dir.join("keychain-index.json");
        let now_clock = Arc::new(AtomicU64::new(1_762_520_100));
        let clock_ref = now_clock.clone();
        let runner = RecordedOsKeychainRunner::for_platform(platform);

        let backend = build_test_os_backend(
            platform,
            Some(index_path.clone()),
            runner.clone(),
            Arc::new(move || clock_ref.load(Ordering::SeqCst)),
            true,
        );

        // Process 1: store credential, verify index permissions + zero secret in index & argv, then clear RAM cache.
        let mut store_one = KeychainCredentialStore::with_backend(backend.clone());
        let outcome = store_one
            .store_credential(
                KeychainSecretKind::MatrixSession,
                ORG,
                "@alice:kodera.io",
                "MACBOOK_PRO_01",
                1_762_520_000,
                Some(1_762_523_600),
                quoted_secret,
            )
            .unwrap();
        assert!(outcome.native_keychain);
        assert_eq!(outcome.persistence, KeychainPersistence::NativeOsKeychain);

        let index_disk = fs::read_to_string(&index_path).unwrap();
        assert!(!index_disk.contains(quoted_secret));
        assert!(!index_disk.contains("syt_quote"));
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = fs::metadata(&index_path).unwrap().permissions().mode() & 0o777;
            assert_eq!(mode, 0o600);
        }

        // Verify zero CLI argv element ever carried the secret, and macOS made zero CLI calls.
        if platform == OsKeychainPlatform::MacOsSecurity {
            assert!(
                runner.invocations.lock().unwrap().is_empty(),
                "macOS native keychain must never invoke /usr/bin/security or any subprocess"
            );
            let mac_calls = runner.macos_calls.lock().unwrap();
            assert!(!mac_calls.is_empty());
            assert!(mac_calls
                .iter()
                .all(|(_, _, _, policy)| *policy == MacOsKeychainItemPolicy::LocalOnly));
        }
        for (_, argv, _) in runner.invocations.lock().unwrap().iter() {
            for arg in argv {
                assert!(
                    !arg.contains("syt_quote"),
                    "CLI argv leaked secret on {platform:?}: {arg}"
                );
            }
        }

        // Window close / process exit clears RAM cache ONLY — OS keychain + index persist!
        store_one.clear_ram_cache();
        assert_eq!(store_one.slot_count(), 0);
        drop(store_one);

        // Process 2: reload status and secret from persistent OS keychain + index.
        let mut store_two = KeychainCredentialStore::with_backend(backend.clone());
        let status = store_two
            .load_credential_status(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io")
            .unwrap();
        assert!(status.present);
        assert!(status.native_keychain);
        assert_eq!(
            status.metadata.as_ref().unwrap().device_id,
            "MACBOOK_PRO_01"
        );

        let (_, reloaded_secret) = store_two
            .load_credential_secret(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io")
            .unwrap()
            .unwrap();
        assert_eq!(reloaded_secret.expose_for_keychain_write(), quoted_secret);

        // Advance clock past `expires_at_unix_secs` -> automatic purge from BOTH index and OS keychain!
        now_clock.store(1_762_523_600, Ordering::SeqCst);
        let expired_status = store_two
            .load_credential_status(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io")
            .unwrap();
        assert!(!expired_status.present);
        assert!(!expired_status.native_keychain);
        assert!(runner.vault.lock().unwrap().is_empty());
        assert!(!fs::read_to_string(&index_path)
            .unwrap()
            .contains("MACBOOK_PRO_01"));

        // Re-store, then delete externally in OS vault -> orphaned index entry is auto-cleaned!
        let _ = store_two
            .store_credential(
                KeychainSecretKind::OidcRefresh,
                ORG,
                "@alice:kodera.io",
                "MACBOOK_PRO_02",
                1_762_524_000,
                None,
                SAMPLE_OPAQUE_PAYLOAD,
            )
            .unwrap();
        runner.vault.lock().unwrap().clear();
        let orphan_status = store_two
            .load_credential_status(KeychainSecretKind::OidcRefresh, ORG, "@alice:kodera.io")
            .unwrap();
        assert!(!orphan_status.present);
        assert!(!fs::read_to_string(&index_path)
            .unwrap()
            .contains("MACBOOK_PRO_02"));

        let _ = fs::remove_dir_all(&dir);
    }
}

#[test]
fn linux_headless_falls_back_cleanly_and_debug_vault_persists_across_restarts() {
    // Headless Linux fallback when DBUS_SESSION_BUS_ADDRESS is absent or secret-tool is missing/locked.
    let dir = fresh_keychain_test_dir("linux-headless");
    let index_path = dir.join("keychain-index.json");
    for (dbus_present, missing_bin, locked_daemon) in [
        (false, false, false),
        (true, true, false),
        (true, false, true),
    ] {
        let runner = Arc::new(RecordedOsKeychainRunner {
            platform: Some(OsKeychainPlatform::LinuxSecretTool),
            missing: AtomicBool::new(missing_bin),
            fail_all: AtomicBool::new(locked_daemon),
            fail_delete: AtomicBool::new(false),
            timeout_all: AtomicBool::new(false),
            vault: Mutex::new(BTreeMap::new()),
            invocations: Mutex::new(Vec::new()),
            macos_calls: Mutex::new(Vec::new()),
        });
        let backend = Arc::new(OsNativeKeychainBackend::with_custom_runner(
            OsKeychainPlatform::LinuxSecretTool,
            Some(index_path.clone()),
            runner,
            Arc::new(|| 1_762_520_100),
            dbus_present,
        ));
        let mut store = KeychainCredentialStore::with_backend(backend);
        let stored = store
            .store_credential(
                KeychainSecretKind::MatrixSession,
                ORG,
                "@alice:kodera.io",
                "HEADLESS_CI",
                1_762_520_000,
                None,
                SAMPLE_OPAQUE_PAYLOAD,
            )
            .unwrap();
        assert!(!stored.native_keychain);
        assert_eq!(stored.persistence, KeychainPersistence::EphemeralFallback);

        let loaded = store
            .load_credential_status(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io")
            .unwrap();
        assert!(loaded.present);
        assert!(!loaded.native_keychain);

        store.clear_ram_cache();
        let after_teardown = store
            .load_credential_status(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io")
            .unwrap();
        assert!(!after_teardown.present);
    }

    // Debug vault backend persists across separate instances and enforces explicit deletion.
    let vault_path = dir.join("debug-vault.json");
    let vault_one = Arc::new(DebugVaultKeychainBackend::new(vault_path.clone()));
    let mut s1 = KeychainCredentialStore::with_backend(vault_one);
    let out1 = s1
        .store_credential(
            KeychainSecretKind::MlsStoreKey,
            ORG,
            "@alice:kodera.io",
            "DEBUG_VAULT_01",
            1_762_520_000,
            None,
            SAMPLE_OPAQUE_PAYLOAD,
        )
        .unwrap();
    assert!(out1.native_keychain);
    s1.clear_ram_cache();
    drop(s1);

    let vault_two = Arc::new(DebugVaultKeychainBackend::new(vault_path));
    let mut s2 = KeychainCredentialStore::with_backend(vault_two);
    let loaded2 = s2
        .load_credential_status(KeychainSecretKind::MlsStoreKey, ORG, "@alice:kodera.io")
        .unwrap();
    assert!(loaded2.present && loaded2.native_keychain);
    assert_eq!(s2.clear_organisation(ORG).unwrap(), 1);
    assert!(
        !s2.load_credential_status(KeychainSecretKind::MlsStoreKey, ORG, "@alice:kodera.io")
            .unwrap()
            .present
    );

    #[cfg(unix)]
    {
        let std_runner = StdOsKeychainProcessRunner::new();
        let echoed = std_runner
            .run_piped("/bin/cat", &[], Some(b"piped_fixture_payload"))
            .unwrap();
        assert_eq!(echoed.status_code, Some(0));
        assert_eq!(&*echoed.stdout, b"piped_fixture_payload");
        let missing = std_runner
            .run_piped("/nonexistent/kodera-missing-helper", &[], None)
            .unwrap();
        assert!(missing.missing_program);
    }

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn failed_os_deletion_preserves_index_entries_and_succeeds_on_retry() {
    for platform in [
        OsKeychainPlatform::MacOsSecurity,
        OsKeychainPlatform::LinuxSecretTool,
        OsKeychainPlatform::WindowsPasswordVault,
    ] {
        let dir = fresh_keychain_test_dir("delete-retry");
        let index_path = dir.join("keychain-index.json");
        let runner = RecordedOsKeychainRunner::for_platform(platform);
        let backend = build_test_os_backend(
            platform,
            Some(index_path.clone()),
            runner.clone(),
            Arc::new(|| 1_762_520_100),
            true,
        );
        let mut store = KeychainCredentialStore::with_backend(backend);

        store
            .store_credential(
                KeychainSecretKind::MatrixSession,
                ORG,
                "@alice:kodera.io",
                "DEL_RETRY_01",
                1_762_520_000,
                None,
                SAMPLE_OPAQUE_PAYLOAD,
            )
            .unwrap();
        store
            .store_credential(
                KeychainSecretKind::OidcRefresh,
                ORG,
                "@alice:kodera.io",
                "DEL_RETRY_02",
                1_762_520_000,
                None,
                SAMPLE_OPAQUE_PAYLOAD,
            )
            .unwrap();

        // Simulate OS deletion failure -> index entries MUST stay intact and errors propagate!
        runner.fail_delete.store(true, Ordering::SeqCst);
        assert!(matches!(
            store.delete_credential(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io"),
            Err(KeychainError::BackendFailure)
        ));
        let index_after_failed_delete = fs::read_to_string(&index_path).unwrap();
        assert!(index_after_failed_delete.contains("DEL_RETRY_01"));
        assert_eq!(runner.vault.lock().unwrap().len(), 2);

        assert!(matches!(
            store.clear_organisation(ORG),
            Err(KeychainError::BackendFailure)
        ));
        let index_after_failed_clear = fs::read_to_string(&index_path).unwrap();
        assert!(index_after_failed_clear.contains("DEL_RETRY_01"));
        assert!(index_after_failed_clear.contains("DEL_RETRY_02"));

        // OS recovers -> retry deletes from OS vault first, then removes index entries!
        runner.fail_delete.store(false, Ordering::SeqCst);
        let deleted = store
            .delete_credential(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io")
            .unwrap();
        assert!(deleted.present && deleted.native_keychain);
        assert!(!fs::read_to_string(&index_path)
            .unwrap()
            .contains("DEL_RETRY_01"));

        let cleared_count = store.clear_organisation(ORG).unwrap();
        assert_eq!(cleared_count, 1);
        assert!(runner.vault.lock().unwrap().is_empty());
        assert!(!fs::read_to_string(&index_path)
            .unwrap()
            .contains("DEL_RETRY_02"));

        let _ = fs::remove_dir_all(&dir);
    }
}

fn block_atomic_index_temp_file(index_dir: &std::path::Path) -> PathBuf {
    // A non-empty directory at the atomic temp path forces OpenOptions::create_new to fail on all
    // platforms and even when tests run as a privileged Unix user.
    let blocker = index_dir.join(format!(".keychain-index.json.tmp.{}", std::process::id()));
    fs::create_dir_all(&blocker).unwrap();
    fs::write(blocker.join("keep"), b"x").unwrap();
    blocker
}

fn recorded_os_ops(
    platform: OsKeychainPlatform,
    runner: &RecordedOsKeychainRunner,
) -> Vec<&'static str> {
    if platform == OsKeychainPlatform::MacOsSecurity {
        assert!(
            runner.invocations.lock().unwrap().is_empty(),
            "macOS must never invoke CLI subprocesses"
        );
        return runner
            .macos_calls
            .lock()
            .unwrap()
            .iter()
            .map(|(op, _, _, _)| *op)
            .collect();
    }
    runner
        .invocations
        .lock()
        .unwrap()
        .iter()
        .map(|(_, args, stdin)| classify_recorded_os_op(platform, args, stdin))
        .collect()
}

fn classify_recorded_os_op(
    platform: OsKeychainPlatform,
    args: &[String],
    stdin: &str,
) -> &'static str {
    match platform {
        OsKeychainPlatform::MacOsSecurity => "other",
        OsKeychainPlatform::LinuxSecretTool => {
            if args.first().is_some_and(|a| a == "store") {
                "store"
            } else if args.first().is_some_and(|a| a == "clear") {
                "delete"
            } else {
                "other"
            }
        }
        OsKeychainPlatform::WindowsPasswordVault => {
            if stdin.starts_with("store\t") {
                "store"
            } else if stdin.starts_with("delete\t") {
                "delete"
            } else {
                "other"
            }
        }
    }
}

#[test]
fn failed_index_save_compensates_new_native_slot_without_leaving_unindexed_secret() {
    for platform in [
        OsKeychainPlatform::MacOsSecurity,
        OsKeychainPlatform::LinuxSecretTool,
        OsKeychainPlatform::WindowsPasswordVault,
    ] {
        let dir = fresh_keychain_test_dir("index-save-compensate");
        let index_path = dir.join("keychain-index.json");
        let blocker = block_atomic_index_temp_file(&dir);

        let runner = RecordedOsKeychainRunner::for_platform(platform);
        let backend = build_test_os_backend(
            platform,
            Some(index_path.clone()),
            runner.clone(),
            Arc::new(|| 1_762_520_100),
            true,
        );
        let mut store = KeychainCredentialStore::with_backend(backend);

        let res = store.store_credential(
            KeychainSecretKind::MatrixSession,
            ORG,
            "@alice:kodera.io",
            "UNINDEXED_01",
            1_762_520_000,
            None,
            SAMPLE_OPAQUE_PAYLOAD,
        );
        let _ = fs::remove_dir_all(&blocker);

        assert!(matches!(res, Err(KeychainError::BackendFailure)));
        assert!(
            runner.vault.lock().unwrap().is_empty(),
            "compensating delete must remove a newly stored native secret when index save fails"
        );
        let ops = recorded_os_ops(platform, &runner);
        assert_eq!(
            ops,
            vec!["store", "delete"],
            "new-slot index save failure must invoke native store followed by compensating delete"
        );

        let _ = fs::remove_dir_all(&dir);
    }
}

#[test]
fn failed_index_save_on_existing_slot_preserves_existing_native_secret() {
    for platform in [
        OsKeychainPlatform::MacOsSecurity,
        OsKeychainPlatform::LinuxSecretTool,
        OsKeychainPlatform::WindowsPasswordVault,
    ] {
        let dir = fresh_keychain_test_dir("index-save-existing-keep");
        let index_path = dir.join("keychain-index.json");

        let runner = RecordedOsKeychainRunner::for_platform(platform);
        let backend = build_test_os_backend(
            platform,
            Some(index_path.clone()),
            runner.clone(),
            Arc::new(|| 1_762_520_100),
            true,
        );
        let mut store = KeychainCredentialStore::with_backend(backend);

        store
            .store_credential(
                KeychainSecretKind::MatrixSession,
                ORG,
                "@alice:kodera.io",
                "EXISTING_01",
                1_762_520_000,
                None,
                SAMPLE_OPAQUE_PAYLOAD,
            )
            .unwrap();
        runner.invocations.lock().unwrap().clear();
        runner.macos_calls.lock().unwrap().clear();

        // Force atomic index write failure on an existing indexed slot update (root-safe).
        let blocker = block_atomic_index_temp_file(&dir);
        let update = store.store_credential(
            KeychainSecretKind::MatrixSession,
            ORG,
            "@alice:kodera.io",
            "EXISTING_02",
            1_762_520_050,
            None,
            "{\"updated\":\"secret_payload_0123456789\"}",
        );
        let _ = fs::remove_dir_all(&blocker);

        assert!(matches!(update, Err(KeychainError::BackendFailure)));
        assert_eq!(
            runner.vault.lock().unwrap().len(),
            1,
            "failed index save on an existing slot must NOT delete the native credential"
        );
        let ops = recorded_os_ops(platform, &runner);
        assert_eq!(
            ops,
            vec!["store"],
            "existing-slot index save failure must only invoke store, never compensating delete"
        );

        let _ = fs::remove_dir_all(&dir);
    }
}

#[test]
fn store_rejects_index_exceeding_max_bytes_before_touching_os_keychain() {
    let dir = fresh_keychain_test_dir("index-size-precheck");
    let index_path = dir.join("keychain-index.json");

    // Construct a valid near-limit index (<= 262,144 bytes, <= 32 slots per org) with one short
    // expired entry so removing it frees ~205 bytes while adding a valid longer entry (~290 bytes)
    // still pushes the post-purge serialized index over MAX_KEYCHAIN_INDEX_BYTES.
    let mut entries = vec![serde_json::json!({
        "secret_kind": "matrix-session",
        "organisation_id": "019a5e62-6ca0-7303-8303-000000000000",
        "matrix_user_id": "@a:kodera.io",
        "device_id": "D1",
        "issued_at_unix_secs": 1_762_520_000u64,
        "expires_at_unix_secs": 1_762_520_050u64
    })];
    let filler = "a".repeat(50);
    'outer: for org_idx in 1u32..80 {
        let org_id = format!("019a5e62-6ca0-7303-8303-{org_idx:012}");
        for user_idx in 0u32..32 {
            let user_id = format!("@u{org_idx:02}_{user_idx:02}_{filler}:kodera.io");
            let record = serde_json::json!({
                "secret_kind": "matrix-session",
                "organisation_id": org_id,
                "matrix_user_id": user_id,
                "device_id": format!("DEV_{org_idx:02}_{user_idx:02}_PADDING"),
                "issued_at_unix_secs": 1_762_520_000u64,
                "expires_at_unix_secs": null
            });
            entries.push(record);
            let candidate_len = serde_json::to_vec(&serde_json::json!({
                "version": 1,
                "entries": entries
            }))
            .unwrap()
            .len();
            if candidate_len > MAX_KEYCHAIN_INDEX_BYTES {
                entries.pop();
                break 'outer;
            }
        }
    }
    // Top up remaining headroom with one short valid entry so seeded_bytes sits within ~60 bytes
    // of MAX_KEYCHAIN_INDEX_BYTES.
    let mut seeded_bytes = serde_json::to_vec(&serde_json::json!({
        "version": 1,
        "entries": entries
    }))
    .unwrap();
    let remaining = MAX_KEYCHAIN_INDEX_BYTES.saturating_sub(seeded_bytes.len());
    if remaining > 205 {
        let pad_len = (remaining - 205).min(60);
        entries.push(serde_json::json!({
            "secret_kind": "matrix-session",
            "organisation_id": "019a5e62-6ca0-7303-8303-000000000999",
            "matrix_user_id": format!("@p{}:kodera.io", "b".repeat(pad_len)),
            "device_id": "P1",
            "issued_at_unix_secs": 1_762_520_000u64,
            "expires_at_unix_secs": null
        }));
        seeded_bytes = serde_json::to_vec(&serde_json::json!({
            "version": 1,
            "entries": entries
        }))
        .unwrap();
    }
    assert!(seeded_bytes.len() <= MAX_KEYCHAIN_INDEX_BYTES);
    assert!(seeded_bytes.len() > MAX_KEYCHAIN_INDEX_BYTES - 210);
    fs::write(&index_path, &seeded_bytes).unwrap();

    let runner = RecordedOsKeychainRunner::for_platform(OsKeychainPlatform::MacOsSecurity);
    let backend = build_test_os_backend(
        OsKeychainPlatform::MacOsSecurity,
        Some(index_path),
        runner.clone(),
        Arc::new(|| 1_762_520_100),
        true,
    );
    let mut store = KeychainCredentialStore::with_backend(backend);

    // Valid Matrix user ID (localpart <= 64, total <= 192) + valid device ID whose serialized
    // record exceeds the headroom freed by expiring the short entry above.
    let overflow_user = format!(
        "@overflow_{}:long-homeserver-subdomain-for-size-check.kodera.io",
        "z".repeat(54)
    );
    let res = store.store_credential(
        KeychainSecretKind::MatrixSession,
        ORG,
        &overflow_user,
        "OVERFLOW_DEVICE_PADDING_0123456789_EXTRA_BYTES",
        1_762_520_000,
        None,
        SAMPLE_OPAQUE_PAYLOAD,
    );
    assert!(
        matches!(res, Err(KeychainError::CapacityExceeded)),
        "expected CapacityExceeded, got {res:?}"
    );
    assert!(
        runner.invocations.lock().unwrap().is_empty()
            && runner.macos_calls.lock().unwrap().is_empty(),
        "oversized index update must fail closed before calling OS store or purging expired slots"
    );
    assert!(runner.vault.lock().unwrap().is_empty());

    let _ = fs::remove_dir_all(&dir);
}

#[cfg(unix)]
#[test]
fn index_permission_error_fails_closed_without_deleting_existing_native_slot() {
    use std::os::unix::fs::PermissionsExt;

    for platform in [
        OsKeychainPlatform::MacOsSecurity,
        OsKeychainPlatform::LinuxSecretTool,
        OsKeychainPlatform::WindowsPasswordVault,
    ] {
        let dir = fresh_keychain_test_dir("index-perm-fail-closed");
        let index_dir = dir.join("private");
        fs::create_dir_all(&index_dir).unwrap();
        let index_path = index_dir.join("keychain-index.json");

        let runner = RecordedOsKeychainRunner::for_platform(platform);
        let backend = build_test_os_backend(
            platform,
            Some(index_path.clone()),
            runner.clone(),
            Arc::new(|| 1_762_520_100),
            true,
        );
        let mut store = KeychainCredentialStore::with_backend(backend);

        store
            .store_credential(
                KeychainSecretKind::MatrixSession,
                ORG,
                "@alice:kodera.io",
                "EXISTING_01",
                1_762_520_000,
                None,
                SAMPLE_OPAQUE_PAYLOAD,
            )
            .unwrap();
        assert_eq!(runner.vault.lock().unwrap().len(), 1);

        // Remove directory traversal permission: symlink_metadata returns PermissionDenied
        // for unprivileged processes. Guard against root/CAP_DAC_OVERRIDE runners so privileged
        // test environments do not fail spuriously on discretionary chmod semantics.
        fs::set_permissions(&index_dir, fs::Permissions::from_mode(0o000)).unwrap();
        let metadata_blocked = fs::symlink_metadata(&index_path).is_err();
        if metadata_blocked {
            let status_res = store.load_credential_status(
                KeychainSecretKind::MatrixSession,
                ORG,
                "@alice:kodera.io",
            );
            let update_res = store.store_credential(
                KeychainSecretKind::MatrixSession,
                ORG,
                "@alice:kodera.io",
                "EXISTING_02",
                1_762_520_050,
                None,
                "{\"updated\":\"secret_payload_0123456789\"}",
            );
            fs::set_permissions(&index_dir, fs::Permissions::from_mode(0o700)).unwrap();

            assert!(
                matches!(status_res, Err(KeychainError::BackendFailure)),
                "read-only status lookup must fail closed on index permission error"
            );
            assert!(matches!(update_res, Err(KeychainError::BackendFailure)));
        } else {
            fs::set_permissions(&index_dir, fs::Permissions::from_mode(0o700)).unwrap();
        }
        assert_eq!(
            runner.vault.lock().unwrap().len(),
            1,
            "existing native slot must not be deleted or overwritten when index read fails"
        );
        store.clear_ram_cache();
        let reloaded = store
            .load_credential_secret(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io")
            .unwrap()
            .unwrap();
        assert_eq!(
            reloaded.1.expose_for_keychain_write(),
            SAMPLE_OPAQUE_PAYLOAD
        );

        let _ = fs::remove_dir_all(&dir);
    }
}

#[test]
fn failed_index_save_during_fallback_to_native_promotion_preserves_fallback_secret() {
    let dir = fresh_keychain_test_dir("fallback-promote-fail");
    let index_path = dir.join("keychain-index.json");

    let runner = Arc::new(RecordedOsKeychainRunner {
        platform: Some(OsKeychainPlatform::LinuxSecretTool),
        missing: AtomicBool::new(false),
        fail_all: AtomicBool::new(true),
        fail_delete: AtomicBool::new(false),
        timeout_all: AtomicBool::new(false),
        vault: Mutex::new(BTreeMap::new()),
        invocations: Mutex::new(Vec::new()),
        macos_calls: Mutex::new(Vec::new()),
    });
    let backend = Arc::new(OsNativeKeychainBackend::with_custom_runner(
        OsKeychainPlatform::LinuxSecretTool,
        Some(index_path),
        runner.clone(),
        Arc::new(|| 1_762_520_100),
        true,
    ));
    let mut store = KeychainCredentialStore::with_backend(backend);

    // Initial write falls back to in-memory headless storage while secret-tool is unavailable.
    let stored = store
        .store_credential(
            KeychainSecretKind::MatrixSession,
            ORG,
            "@alice:kodera.io",
            "FALLBACK_01",
            1_762_520_000,
            None,
            SAMPLE_OPAQUE_PAYLOAD,
        )
        .unwrap();
    assert_eq!(stored.persistence, KeychainPersistence::EphemeralFallback);

    // Secret Service recovers, but atomic index persistence fails (root-safe temp blocker):
    // promotion fails closed, cleans up the unindexed native copy, and keeps fallback usable.
    runner.fail_all.store(false, Ordering::SeqCst);
    runner.invocations.lock().unwrap().clear();
    let blocker = block_atomic_index_temp_file(&dir);
    let promote = store.store_credential(
        KeychainSecretKind::MatrixSession,
        ORG,
        "@alice:kodera.io",
        "PROMOTED_02",
        1_762_520_050,
        None,
        "{\"promoted\":\"secret_payload_0123456789\"}",
    );
    let _ = fs::remove_dir_all(&blocker);

    assert!(matches!(promote, Err(KeychainError::BackendFailure)));
    let ops: Vec<&'static str> = runner
        .invocations
        .lock()
        .unwrap()
        .iter()
        .map(|(_, args, stdin)| {
            classify_recorded_os_op(OsKeychainPlatform::LinuxSecretTool, args, stdin)
        })
        .collect();
    assert_eq!(
        ops,
        vec!["store", "delete"],
        "failed fallback-to-native promotion must record native store followed by compensating delete"
    );
    assert!(runner.vault.lock().unwrap().is_empty());
    let preserved = store
        .load_credential_secret(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io")
        .unwrap()
        .unwrap();
    assert_eq!(
        preserved.1.expose_for_keychain_write(),
        SAMPLE_OPAQUE_PAYLOAD
    );

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn headless_fallback_fails_closed_when_native_slot_already_indexed() {
    let dir = fresh_keychain_test_dir("linux-indexed-shadow");
    let index_path = dir.join("keychain-index.json");
    let runner = RecordedOsKeychainRunner::for_platform(OsKeychainPlatform::LinuxSecretTool);
    let backend = Arc::new(OsNativeKeychainBackend::with_custom_runner(
        OsKeychainPlatform::LinuxSecretTool,
        Some(index_path),
        runner.clone(),
        Arc::new(|| 1_762_520_100),
        true,
    ));
    let mut store = KeychainCredentialStore::with_backend(backend);

    store
        .store_credential(
            KeychainSecretKind::MatrixSession,
            ORG,
            "@alice:kodera.io",
            "NATIVE_01",
            1_762_520_000,
            None,
            SAMPLE_OPAQUE_PAYLOAD,
        )
        .unwrap();

    // Helper disappears while slot is already indexed natively: store must fail closed rather
    // than reporting EphemeralFallback that load_credential_secret cannot read.
    runner.missing.store(true, Ordering::SeqCst);
    let update = store.store_credential(
        KeychainSecretKind::MatrixSession,
        ORG,
        "@alice:kodera.io",
        "NATIVE_02",
        1_762_520_050,
        None,
        SAMPLE_OPAQUE_PAYLOAD,
    );
    assert!(matches!(update, Err(KeychainError::BackendUnavailable)));
    let loaded =
        store.load_credential_secret(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io");
    assert!(matches!(loaded, Err(KeychainError::BackendUnavailable)));

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn linux_temporary_outage_retains_index_entries_unlike_confirmed_absence() {
    let dir = fresh_keychain_test_dir("linux-outage");
    let index_path = dir.join("keychain-index.json");
    let runner = RecordedOsKeychainRunner::for_platform(OsKeychainPlatform::LinuxSecretTool);
    let backend_ok = Arc::new(OsNativeKeychainBackend::with_custom_runner(
        OsKeychainPlatform::LinuxSecretTool,
        Some(index_path.clone()),
        runner.clone(),
        Arc::new(|| 1_762_520_100),
        true,
    ));
    let mut store = KeychainCredentialStore::with_backend(backend_ok.clone());
    store
        .store_credential(
            KeychainSecretKind::MatrixSession,
            ORG,
            "@alice:kodera.io",
            "LINUX_DESKTOP_01",
            1_762_520_000,
            None,
            SAMPLE_OPAQUE_PAYLOAD,
        )
        .unwrap();
    store.clear_ram_cache();

    // 1. D-Bus error output on stderr (exit 1 + stderr_has_bytes) -> BackendUnavailable, index retained!
    runner.fail_all.store(true, Ordering::SeqCst);
    assert!(matches!(
        store.load_credential_status(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io"),
        Err(KeychainError::BackendUnavailable)
    ));
    assert!(matches!(
        store.load_credential_secret(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io"),
        Err(KeychainError::BackendUnavailable)
    ));
    assert!(fs::read_to_string(&index_path)
        .unwrap()
        .contains("LINUX_DESKTOP_01"));
    runner.fail_all.store(false, Ordering::SeqCst);

    // 2. Missing binary -> BackendUnavailable, index retained!
    runner.missing.store(true, Ordering::SeqCst);
    assert!(matches!(
        store.load_credential_status(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io"),
        Err(KeychainError::BackendUnavailable)
    ));
    assert!(fs::read_to_string(&index_path)
        .unwrap()
        .contains("LINUX_DESKTOP_01"));
    runner.missing.store(false, Ordering::SeqCst);

    // 3. Unset DBUS_SESSION_BUS_ADDRESS on restart -> BackendUnavailable, index retained!
    let backend_no_dbus = Arc::new(OsNativeKeychainBackend::with_custom_runner(
        OsKeychainPlatform::LinuxSecretTool,
        Some(index_path.clone()),
        runner.clone(),
        Arc::new(|| 1_762_520_100),
        false,
    ));
    let store_no_dbus = KeychainCredentialStore::with_backend(backend_no_dbus);
    assert!(matches!(
        store_no_dbus.load_credential_status(
            KeychainSecretKind::MatrixSession,
            ORG,
            "@alice:kodera.io"
        ),
        Err(KeychainError::BackendUnavailable)
    ));
    assert!(fs::read_to_string(&index_path)
        .unwrap()
        .contains("LINUX_DESKTOP_01"));

    // 4. Timeout -> BackendTimeout, index retained!
    runner.timeout_all.store(true, Ordering::SeqCst);
    assert!(matches!(
        store.load_credential_status(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io"),
        Err(KeychainError::BackendTimeout)
    ));
    assert!(fs::read_to_string(&index_path)
        .unwrap()
        .contains("LINUX_DESKTOP_01"));
    runner.timeout_all.store(false, Ordering::SeqCst);

    // 5. Outage resolved -> original secret & metadata load intact!
    let recovered = store
        .load_credential_status(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io")
        .unwrap();
    assert!(recovered.present && recovered.native_keychain);

    // 6. Confirmed absence (`exit == 1` with empty stdout & empty stderr) removes orphaned index entry.
    runner.vault.lock().unwrap().clear();
    let absent = store
        .load_credential_status(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io")
        .unwrap();
    assert!(!absent.present);
    assert!(!fs::read_to_string(&index_path)
        .unwrap()
        .contains("LINUX_DESKTOP_01"));

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn macos_native_security_framework_maps_errors_zeroizes_and_never_spawns_security_cli() {
    // 1. OSStatus error mapping covers item-not-found, unavailable keychain states, and failures.
    assert_eq!(MACOS_ERR_SEC_ITEM_NOT_FOUND, -25300);
    for unavailable in [-4, -25291, -25294, -25308] {
        assert_eq!(
            map_macos_os_status(unavailable),
            KeychainError::BackendUnavailable,
            "OSStatus {unavailable} must map to BackendUnavailable"
        );
    }
    for failure in [-128, -36, -50, -25293, -25299, -2070] {
        assert_eq!(
            map_macos_os_status(failure),
            KeychainError::BackendFailure,
            "OSStatus {failure} must map to BackendFailure"
        );
    }

    // 2. UnsupportedMacOsKeychainClient always fails closed as BackendUnavailable.
    let unsupported = UnsupportedMacOsKeychainClient;
    let policy = MacOsKeychainItemPolicy::local_only();
    assert_eq!(
        unsupported.set_generic_password("svc", "acct", b"secret_0123456789", policy),
        Err(KeychainError::BackendUnavailable)
    );
    assert_eq!(
        unsupported.get_generic_password("svc", "acct", policy),
        Err(KeychainError::BackendUnavailable)
    );
    assert_eq!(
        unsupported.delete_generic_password("svc", "acct", policy),
        Err(KeychainError::BackendUnavailable)
    );

    // 3. Full MAX_KEYCHAIN_SECRET_BYTES secret with quotes and backslashes round-trips natively
    //    via Security.framework seam with ZERO subprocess invocations and local_only = true.
    let dir = fresh_keychain_test_dir("macos-native-secfw");
    let index_path = dir.join("keychain-index.json");
    let runner = RecordedOsKeychainRunner::for_platform(OsKeychainPlatform::MacOsSecurity);
    let backend = Arc::new(OsNativeKeychainBackend::with_macos_client_and_runner(
        Some(index_path),
        runner.clone(),
        runner.clone(),
        Arc::new(|| 1_762_520_100),
    ));
    let mut store = KeychainCredentialStore::with_backend(backend);

    let max_quoted_secret = format!(
        "{}{}",
        "\\\"".repeat(1_000),
        "A".repeat(MAX_KEYCHAIN_SECRET_BYTES - 2_000)
    );
    assert_eq!(max_quoted_secret.len(), MAX_KEYCHAIN_SECRET_BYTES);
    let stored = store
        .store_credential(
            KeychainSecretKind::MatrixSession,
            ORG,
            "@alice:kodera.io",
            "MAC_SECFW_01",
            1_762_520_000,
            None,
            &max_quoted_secret,
        )
        .unwrap();
    assert!(stored.native_keychain);
    store.clear_ram_cache();

    let (_, mut loaded) = store
        .load_credential_secret(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io")
        .unwrap()
        .unwrap();
    assert_eq!(loaded.expose_for_keychain_write(), max_quoted_secret);
    loaded.clear();
    assert!(loaded.expose_for_keychain_write().is_empty());

    // Error propagation from macOS Security.framework client preserves index and fails closed.
    runner.missing.store(true, Ordering::SeqCst);
    assert_eq!(
        store.load_credential_status(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io"),
        Err(KeychainError::BackendUnavailable)
    );
    runner.missing.store(false, Ordering::SeqCst);

    // Delete removes native item and confirms absence on second delete.
    let first_del = store
        .delete_credential(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io")
        .unwrap();
    assert!(first_del.present && first_del.native_keychain);
    let second_del = store
        .delete_credential(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io")
        .unwrap();
    assert!(!second_del.present && !second_del.native_keychain);

    // Zero CLI subprocesses ever spawned on macOS.
    assert!(runner.invocations.lock().unwrap().is_empty());
    let mac_calls = runner.macos_calls.lock().unwrap();
    assert!(mac_calls.len() >= 5);
    assert!(mac_calls
        .iter()
        .all(|(_, _, _, p)| *p == MacOsKeychainItemPolicy::LocalOnly));

    // 4. Delete-before-add ACL migration helper deletes pre-existing entries before adding fresh
    //    items and aborts before adding if deletion returns a non-not-found error.
    let seq = std::cell::RefCell::new(Vec::new());
    os_backend::macos_delete_then_add_generic_password(
        || {
            seq.borrow_mut().push("delete_absent");
            Ok(false)
        },
        || {
            seq.borrow_mut().push("add");
            Ok(())
        },
    )
    .unwrap();
    assert_eq!(*seq.borrow(), vec!["delete_absent", "add"]);

    let overwrite_seq = std::cell::RefCell::new(Vec::new());
    os_backend::macos_delete_then_add_generic_password(
        || {
            overwrite_seq.borrow_mut().push("delete_existing");
            Ok(true)
        },
        || {
            overwrite_seq.borrow_mut().push("add_fresh_acl");
            Ok(())
        },
    )
    .unwrap();
    assert_eq!(
        *overwrite_seq.borrow(),
        vec!["delete_existing", "add_fresh_acl"]
    );

    let failed_delete_seq = std::cell::RefCell::new(Vec::new());
    assert_eq!(
        os_backend::macos_delete_then_add_generic_password(
            || {
                failed_delete_seq.borrow_mut().push("delete_err");
                Err(KeychainError::BackendUnavailable)
            },
            || {
                failed_delete_seq.borrow_mut().push("must_not_run");
                Ok(())
            },
        ),
        Err(KeychainError::BackendUnavailable)
    );
    assert_eq!(*failed_delete_seq.borrow(), vec!["delete_err"]);

    // Concurrent-write duplicate on add-only path fails closed as BackendFailure.
    assert_eq!(
        os_backend::macos_delete_then_add_generic_password(
            || Ok(false),
            || Err(map_macos_os_status(-25299)),
        ),
        Err(KeychainError::BackendFailure)
    );

    // 5. Malformed, empty, invalid-UTF-8, or newline-framed native macOS lookup payloads fail
    //    closed with BackendFailure and preserve the metadata index (never treated as ConfirmedAbsent).
    struct RawBytesMacOsClient {
        payload: Mutex<Option<Vec<u8>>>,
    }
    impl MacOsKeychainClient for RawBytesMacOsClient {
        fn set_generic_password(
            &self,
            _service: &str,
            _account: &str,
            secret: &[u8],
            _policy: MacOsKeychainItemPolicy,
        ) -> Result<(), KeychainError> {
            *self.payload.lock().unwrap() = Some(secret.to_vec());
            Ok(())
        }
        fn get_generic_password(
            &self,
            _service: &str,
            _account: &str,
            _policy: MacOsKeychainItemPolicy,
        ) -> Result<Option<Zeroizing<Vec<u8>>>, KeychainError> {
            Ok(self
                .payload
                .lock()
                .unwrap()
                .as_ref()
                .map(|b| Zeroizing::new(b.clone())))
        }
        fn delete_generic_password(
            &self,
            _service: &str,
            _account: &str,
            _policy: MacOsKeychainItemPolicy,
        ) -> Result<bool, KeychainError> {
            Ok(self.payload.lock().unwrap().take().is_some())
        }
    }

    let malformed_dir = fresh_keychain_test_dir("macos-native-malformed");
    let malformed_index = malformed_dir.join("keychain-index.json");
    let raw_client = Arc::new(RawBytesMacOsClient {
        payload: Mutex::new(None),
    });
    let malformed_backend = Arc::new(OsNativeKeychainBackend::with_macos_client(
        Some(malformed_index.clone()),
        raw_client.clone(),
        Arc::new(|| 1_762_520_100),
    ));
    let mut malformed_store = KeychainCredentialStore::with_backend(malformed_backend);
    malformed_store
        .store_credential(
            KeychainSecretKind::MatrixSession,
            ORG,
            "@alice:kodera.io",
            "MAC_MALFORMED_01",
            1_762_520_000,
            None,
            SAMPLE_OPAQUE_PAYLOAD,
        )
        .unwrap();
    malformed_store.clear_ram_cache();

    for bad_bytes in [
        Vec::new(),
        vec![0xff, 0xfe, 0xfd],
        format!("{SAMPLE_OPAQUE_PAYLOAD}\n").into_bytes(),
        format!(" {SAMPLE_OPAQUE_PAYLOAD}").into_bytes(),
        b"short".to_vec(),
    ] {
        *raw_client.payload.lock().unwrap() = Some(bad_bytes);
        assert_eq!(
            malformed_store.load_credential_status(
                KeychainSecretKind::MatrixSession,
                ORG,
                "@alice:kodera.io"
            ),
            Err(KeychainError::BackendFailure)
        );
        assert!(matches!(
            malformed_store.load_credential_secret(
                KeychainSecretKind::MatrixSession,
                ORG,
                "@alice:kodera.io"
            ),
            Err(KeychainError::BackendFailure)
        ));
        assert!(
            fs::read_to_string(&malformed_index)
                .unwrap()
                .contains("MAC_MALFORMED_01"),
            "malformed native payload must NOT delete metadata index entry"
        );
    }

    // Genuine errSecItemNotFound (`Ok(None)`) still removes orphaned index entry cleanly.
    *raw_client.payload.lock().unwrap() = None;
    let absent = malformed_store
        .load_credential_status(KeychainSecretKind::MatrixSession, ORG, "@alice:kodera.io")
        .unwrap();
    assert!(!absent.present);
    assert!(!fs::read_to_string(&malformed_index)
        .unwrap()
        .contains("MAC_MALFORMED_01"));
    let _ = fs::remove_dir_all(&malformed_dir);

    #[cfg(target_os = "macos")]
    {
        let native = SecurityFrameworkKeychainClient::new();
        let unique_svc = format!("io.kodera.desktop.test.absent.{}", std::process::id());
        let unique_acct = "nonexistent-slot-unit-test";
        assert_eq!(
            native.get_generic_password(&unique_svc, unique_acct, policy),
            Ok(None)
        );
        assert_eq!(
            native.delete_generic_password(&unique_svc, unique_acct, policy),
            Ok(false)
        );
        let oversized = vec![b'x'; MAX_KEYCHAIN_SECRET_BYTES + 1];
        assert_eq!(
            native.set_generic_password(&unique_svc, unique_acct, &oversized, policy),
            Err(KeychainError::SecretTooLarge)
        );
    }

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn ephemeral_fallback_enforces_clock_based_expiration() {
    let clock = Arc::new(AtomicU64::new(1_762_520_100));
    let clock_for_backend = clock.clone();
    let backend = Arc::new(EphemeralKeychainBackend::with_clock(Arc::new(move || {
        clock_for_backend.load(Ordering::SeqCst)
    })));
    let mut store = KeychainCredentialStore::with_backend(backend);

    store
        .store_credential(
            KeychainSecretKind::OidcRefresh,
            ORG,
            "@alice:kodera.io",
            "EPHEMERAL_EXP_01",
            1_762_520_000,
            Some(1_762_523_600),
            SAMPLE_OPAQUE_PAYLOAD,
        )
        .unwrap();

    assert!(
        store
            .load_credential_status(KeychainSecretKind::OidcRefresh, ORG, "@alice:kodera.io")
            .unwrap()
            .present
    );
    assert!(store
        .load_credential_secret(KeychainSecretKind::OidcRefresh, ORG, "@alice:kodera.io")
        .unwrap()
        .is_some());

    // Advance clock to expiration boundary -> status and secret both purge and return absent!
    clock.store(1_762_523_600, Ordering::SeqCst);
    let expired_status = store
        .load_credential_status(KeychainSecretKind::OidcRefresh, ORG, "@alice:kodera.io")
        .unwrap();
    assert!(!expired_status.present);
    assert!(expired_status.metadata.is_none());
    assert!(store
        .load_credential_secret(KeychainSecretKind::OidcRefresh, ORG, "@alice:kodera.io")
        .unwrap()
        .is_none());
}

#[test]
fn process_runner_enforces_timeout_drains_concurrent_pipes_and_pins_windows_powershell() {
    assert_eq!(
        resolve_windows_powershell_program_from_root(Some(r"D:\Windows\")),
        r"D:\Windows\System32\WindowsPowerShell\v1.0\powershell.exe"
    );
    for unsafe_root in [
        None,
        Some(""),
        Some(r"..\..\bad"),
        Some("relative\\dir"),
        Some("C:\\Win;bad"),
    ] {
        assert_eq!(
            resolve_windows_powershell_program_from_root(unsafe_root),
            r"C:\Windows\System32\WindowsPowerShell\v1.0\powershell.exe"
        );
    }
    assert!(WINDOWS_PASSWORD_VAULT_COMMAND.contains("-2147023728"));

    #[cfg(unix)]
    {
        // 1. Hanging child AND inherited-pipe grandchild (`sleep 2 & wait`) both return within < 500 ms.
        let fast_timeout_runner =
            StdOsKeychainProcessRunner::with_timeout(Duration::from_millis(80));
        let started = Instant::now();
        let timed_out = fast_timeout_runner
            .run_piped(
                "/bin/sh",
                &["-c".to_owned(), "sleep 2 & wait".to_owned()],
                None,
            )
            .unwrap();
        assert!(timed_out.timed_out);
        assert!(
            started.elapsed() < Duration::from_millis(500),
            "inherited-pipe grandchild blocked past timeout: {:?}",
            started.elapsed()
        );

        // 2. Concurrent stderr flood (> 64 KiB pipe capacity) + stdout payload completes cleanly without deadlock.
        let std_runner = StdOsKeychainProcessRunner::new();
        let flood = std_runner
            .run_piped(
                "/bin/sh",
                &[
                    "-c".to_owned(),
                    "dd if=/dev/zero bs=1024 count=96 >&2 2>/dev/null; printf 'concurrent_ok'"
                        .to_owned(),
                ],
                None,
            )
            .unwrap();
        assert_eq!(flood.status_code, Some(0));
        assert!(flood.stderr_has_bytes);
        assert_eq!(&*flood.stdout, b"concurrent_ok");

        // 3. Oversized stdout exceeding `MAX_KEYCHAIN_SECRET_BYTES + 16` triggers `SecretTooLarge` sentinel!
        let oversized = std_runner.run_piped(
            "/bin/sh",
            &[
                "-c".to_owned(),
                "dd if=/dev/zero bs=1024 count=8 2>/dev/null".to_owned(),
            ],
            None,
        );
        assert!(matches!(oversized, Err(KeychainError::SecretTooLarge)));
    }
}

type LocalExchangeCall = (String, Vec<String>, Zeroizing<Vec<u8>>);
#[derive(Default)]
struct LocalExchangeRunner {
    values: Mutex<BTreeMap<String, Zeroizing<Vec<u8>>>>,
    calls: Mutex<Vec<LocalExchangeCall>>,
    macos_calls: Mutex<Vec<RecordedMacOsCall>>,
    fail_write: AtomicBool,
    corrupt_readback: AtomicBool,
    fail_account: Mutex<Option<String>>,
    unseal_error: Mutex<Option<KeychainError>>,
}
impl MacOsKeychainClient for LocalExchangeRunner {
    fn set_generic_password(
        &self,
        service: &str,
        account: &str,
        secret: &[u8],
        policy: MacOsKeychainItemPolicy,
    ) -> Result<(), KeychainError> {
        self.macos_calls.lock().unwrap().push((
            "store",
            service.to_owned(),
            account.to_owned(),
            policy,
        ));
        if self.fail_write.load(Ordering::SeqCst)
            || self.fail_account.lock().unwrap().as_deref() == Some(account)
        {
            return Err(KeychainError::BackendFailure);
        }
        let stored = if self.corrupt_readback.load(Ordering::SeqCst) {
            Zeroizing::new(b"corrupted".to_vec())
        } else {
            Zeroizing::new(secret.to_vec())
        };
        self.values
            .lock()
            .unwrap()
            .insert(account.to_owned(), stored);
        Ok(())
    }

    fn get_generic_password(
        &self,
        service: &str,
        account: &str,
        policy: MacOsKeychainItemPolicy,
    ) -> Result<Option<Zeroizing<Vec<u8>>>, KeychainError> {
        self.macos_calls.lock().unwrap().push((
            "lookup",
            service.to_owned(),
            account.to_owned(),
            policy,
        ));
        Ok(self.values.lock().unwrap().get(account).cloned())
    }

    fn delete_generic_password(
        &self,
        service: &str,
        account: &str,
        policy: MacOsKeychainItemPolicy,
    ) -> Result<bool, KeychainError> {
        self.macos_calls.lock().unwrap().push((
            "delete",
            service.to_owned(),
            account.to_owned(),
            policy,
        ));
        Ok(self.values.lock().unwrap().remove(account).is_some())
    }
}
impl OsKeychainProcessRunner for LocalExchangeRunner {
    fn run_piped(
        &self,
        program: &str,
        args: &[String],
        input: Option<&[u8]>,
    ) -> Result<OsKeychainExecOutput, KeychainError> {
        assert_ne!(
            program, "/usr/bin/security",
            "LocalExchangeBackend must use native Security.framework on macOS, never /usr/bin/security"
        );
        let input = input.unwrap_or_default();
        self.calls.lock().unwrap().push((
            program.into(),
            args.into(),
            Zeroizing::new(input.to_vec()),
        ));
        let mut output = Zeroizing::new(Vec::new());
        let mut status = 0;
        let mut stderr_has_bytes = false;
        let mut values = self.values.lock().unwrap();
        if args == ["lookup", "service", "io.kodera.desktop.probe"] {
            status = 1;
        } else if args
            .last()
            .is_some_and(|s| s == os_backend::WINDOWS_LOCAL_DPAPI)
        {
            let (op, rest) = input.split_at(6);
            let (entropy, payload) = rest.split_at(64);
            if op == b"seal  " {
                if self.fail_write.load(Ordering::SeqCst) {
                    return Err(KeychainError::BackendFailure);
                }
                output.extend_from_slice(mock_seal_encoding(rest).as_bytes());
            } else {
                if let Some(error) = *self.unseal_error.lock().unwrap() {
                    return match error {
                        KeychainError::BackendTimeout | KeychainError::BackendUnavailable => {
                            Ok(OsKeychainExecOutput {
                                status_code: None,
                                stdout: Zeroizing::new(Vec::new()),
                                stderr_has_bytes: false,
                                missing_program: error == KeychainError::BackendUnavailable,
                                timed_out: error == KeychainError::BackendTimeout,
                            })
                        }
                        _ => Err(error),
                    };
                }
                let decoded = mock_unseal_encoding(payload);
                if decoded.get(..64) != Some(entropy) {
                    return Err(KeychainError::BackendFailure);
                }
                output.extend_from_slice(&decoded[64..]);
                output.extend_from_slice(b"\r\n");
            }
            stderr_has_bytes = true; // Harmless progress output must not turn success into failure.
        } else {
            let attribute = |name| &args[args.iter().position(|v| v == name).unwrap() + 1];
            let account = format!("{}:{}", attribute("account"), attribute("machine"));
            match args[0].as_str() {
                "store" => {
                    if self.fail_write.load(Ordering::SeqCst)
                        || self.fail_account.lock().unwrap().as_ref() == Some(&account)
                    {
                        return Err(KeychainError::BackendFailure);
                    }
                    values.insert(account, Zeroizing::new(input.into()));
                }
                "clear" => {
                    values.remove(&account);
                }
                _ => match values.get(&account) {
                    Some(v) => {
                        output.extend_from_slice(v);
                    }
                    None => status = 1,
                },
            }
        }
        Ok(OsKeychainExecOutput {
            status_code: Some(status),
            stdout: output,
            stderr_has_bytes,
            missing_program: false,
            timed_out: false,
        })
    }
}
const EXCHANGE_ISSUER: &str = "https://auth.example.org/realms/alpha";
struct TestMachine(&'static str);
impl os_backend::MachineIdentityProvider for TestMachine {
    fn admit_fixed_volume(&self) -> Result<(), KeychainError> {
        Ok(())
    }
    fn machine_fingerprint(&self) -> Result<String, KeychainError> {
        Ok(kodera_rs::sha256(self.0.as_bytes())
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect())
    }
}
fn local_exchange_test_root(
    platform: OsKeychainPlatform,
    root: Option<PathBuf>,
) -> Option<PathBuf> {
    // Resolve the host's temporary-directory alias without creating any mock keychain files.
    #[cfg(unix)]
    if platform == OsKeychainPlatform::MacOsSecurity {
        return root.map(|path| {
            path.parent()
                .unwrap()
                .canonicalize()
                .unwrap()
                .join(path.file_name().unwrap())
        });
    }
    let _ = platform;
    root
}
fn local_exchange_store(
    platform: OsKeychainPlatform,
    root: Option<PathBuf>,
    runner: Arc<LocalExchangeRunner>,
) -> IssuerExchangeStore {
    let backend = if platform == OsKeychainPlatform::MacOsSecurity {
        LocalExchangeBackend::with_macos_client(
            local_exchange_test_root(platform, root),
            runner.clone(),
            Arc::new(TestMachine("M1")),
            runner,
        )
    } else {
        local_exchange_backend(platform, root, runner)
    };
    IssuerExchangeStore::with_backend(backend)
}
fn local_exchange_backend(
    platform: OsKeychainPlatform,
    root: Option<PathBuf>,
    runner: Arc<dyn OsKeychainProcessRunner>,
) -> LocalExchangeBackend {
    LocalExchangeBackend::with_machine_identity(
        platform,
        local_exchange_test_root(platform, root),
        runner,
        Arc::new(TestMachine("M1")),
    )
}
pub(crate) fn test_exchange_store() -> IssuerExchangeStore {
    local_exchange_store(OsKeychainPlatform::LinuxSecretTool, None, Arc::default())
}
pub(crate) fn test_exchange_store_fixture() -> (impl Fn() -> IssuerExchangeStore, impl Fn(bool)) {
    let runner = Arc::new(LocalExchangeRunner::default());
    let backend = runner.clone();
    (
        move || local_exchange_store(OsKeychainPlatform::LinuxSecretTool, None, backend.clone()),
        move |fail| runner.fail_write.store(fail, Ordering::SeqCst),
    )
}

pub(crate) fn test_exchange_store_with_faults(
) -> (IssuerExchangeStore, impl Fn(Option<KeychainError>)) {
    #[derive(Default)]
    struct FaultRunner {
        fault: Mutex<Option<KeychainError>>,
        inner: LocalExchangeRunner,
    }

    impl OsKeychainProcessRunner for FaultRunner {
        fn run_piped(
            &self,
            program: &str,
            args: &[String],
            input: Option<&[u8]>,
        ) -> Result<OsKeychainExecOutput, KeychainError> {
            let mut fault = self.fault.lock().unwrap();
            match *fault {
                Some(KeychainError::BackendUnavailable) => Ok(OsKeychainExecOutput {
                    status_code: None,
                    stdout: Zeroizing::default(),
                    stderr_has_bytes: false,
                    missing_program: true,
                    timed_out: false,
                }),
                Some(KeychainError::BackendTimeout)
                    if args.first().is_some_and(|arg| arg == "store") =>
                {
                    *fault = None;
                    Err(KeychainError::BackendTimeout)
                }
                _ => self.inner.run_piped(program, args, input),
            }
        }
    }

    let runner = Arc::new(FaultRunner::default());
    let store = IssuerExchangeStore::with_backend(local_exchange_backend(
        OsKeychainPlatform::LinuxSecretTool,
        None,
        runner.clone(),
    ));
    (store, move |fault| *runner.fault.lock().unwrap() = fault)
}

pub(crate) fn test_exchange_store_with_fingerprint_switch(
) -> (impl Fn() -> IssuerExchangeStore, impl Fn(bool)) {
    #[derive(Default)]
    struct SwitchableIdentity(AtomicBool);
    impl MachineIdentityProvider for SwitchableIdentity {
        fn admit_fixed_volume(&self) -> Result<(), KeychainError> {
            Ok(())
        }

        fn machine_fingerprint(&self) -> Result<String, KeychainError> {
            if self.0.load(Ordering::SeqCst) {
                return Err(KeychainError::BackendUnavailable);
            }
            TestMachine("M1").machine_fingerprint()
        }
    }

    let runner = Arc::new(LocalExchangeRunner::default());
    let identity = Arc::new(SwitchableIdentity::default());
    let reopened_identity = identity.clone();
    (
        move || {
            IssuerExchangeStore::with_backend(LocalExchangeBackend::with_machine_identity(
                OsKeychainPlatform::LinuxSecretTool,
                None,
                runner.clone(),
                reopened_identity.clone(),
            ))
        },
        move |fail| identity.0.store(fail, Ordering::SeqCst),
    )
}

pub(crate) fn test_linux_oidc_keychain(
    missing_program: bool,
) -> (Arc<Mutex<KeychainCredentialStore>>, impl Drop) {
    struct Scratch(PathBuf);
    impl Drop for Scratch {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    let platform = OsKeychainPlatform::LinuxSecretTool;
    let runner = RecordedOsKeychainRunner::for_platform(platform);
    runner.missing.store(missing_program, Ordering::SeqCst);
    let scratch = Scratch(fresh_keychain_test_dir("oidc-retirement"));
    let backend = OsNativeKeychainBackend::with_custom_runner(
        platform,
        Some(scratch.0.join("index.json")),
        runner,
        Arc::new(kodera_rs::system_unix_secs),
        true,
    );
    (
        Arc::new(Mutex::new(KeychainCredentialStore::with_backend(Arc::new(
            backend,
        )))),
        scratch,
    )
}

#[test]
fn missing_secret_tool_requires_a_linux_program_missing_result() {
    let platform = OsKeychainPlatform::LinuxSecretTool;
    let runner = RecordedOsKeychainRunner::for_platform(platform);
    let store =
        IssuerExchangeStore::with_backend(local_exchange_backend(platform, None, runner.clone()));
    assert!(!store.is_missing_linux_secret_tool());
    assert_eq!(
        runner.invocations.lock().unwrap().as_slice(),
        &[(
            os_backend::resolve_linux_secret_tool_program(),
            vec![
                "lookup".into(),
                "service".into(),
                "io.kodera.desktop.probe".into()
            ],
            String::new(),
        )]
    );
    runner.fail_all.store(true, Ordering::SeqCst);
    assert!(!store.is_missing_linux_secret_tool());
    runner.timeout_all.store(true, Ordering::SeqCst);
    assert!(!store.is_missing_linux_secret_tool());
    runner.timeout_all.store(false, Ordering::SeqCst);
    runner.missing.store(true, Ordering::SeqCst);
    assert!(store.is_missing_linux_secret_tool());
    runner.invocations.lock().unwrap().clear();
    for platform in [
        OsKeychainPlatform::MacOsSecurity,
        OsKeychainPlatform::WindowsPasswordVault,
    ] {
        assert!(
            !local_exchange_backend(platform, None, runner.clone()).is_missing_linux_secret_tool()
        );
    }
    assert!(runner.invocations.lock().unwrap().is_empty());
}

pub(crate) fn test_exchange_store_with_error(error: KeychainError) -> IssuerExchangeStore {
    struct FailingRunner(KeychainError);
    impl OsKeychainProcessRunner for FailingRunner {
        fn run_piped(
            &self,
            _: &str,
            _: &[String],
            _: Option<&[u8]>,
        ) -> Result<OsKeychainExecOutput, KeychainError> {
            if self.0 != KeychainError::BackendUnavailable {
                return Err(self.0);
            }
            Ok(OsKeychainExecOutput {
                status_code: None,
                stdout: Zeroizing::default(),
                stderr_has_bytes: false,
                missing_program: true,
                timed_out: false,
            })
        }
    }
    IssuerExchangeStore::with_backend(local_exchange_backend(
        OsKeychainPlatform::LinuxSecretTool,
        None,
        Arc::new(FailingRunner(error)),
    ))
}

const EXCHANGE_INDEX_KEY: &str = "kodera:desktop:exchange-issuer-index:v1";

pub(crate) fn test_exchange_legacy_retirement(
    issuer: &str,
    binding: &IntentBinding,
) -> impl Fn() -> IssuerExchangeStore {
    let runner = Arc::new(LocalExchangeRunner::default());
    let backend =
        move || local_exchange_backend(OsKeychainPlatform::LinuxSecretTool, None, runner.clone());
    let local = backend();
    let reopen = move || IssuerExchangeStore::with_backend(backend());
    let store = reopen();
    let entry = store.ensure_issuer(issuer).unwrap();
    store
        .admit(issuer, entry.installation_id(), binding)
        .unwrap();
    let owner = local.machine_fingerprint().unwrap();
    let raw = serde_json::json!({"owner":owner, "issuers":{(issuer):true}});
    local
        .write(EXCHANGE_INDEX_KEY, &owner, raw.to_string().as_bytes())
        .unwrap();
    reopen
}
fn exchange_session(id: &str, user: &str) -> ExchangeMatrixSession {
    ExchangeMatrixSession::new(
        "chat.example.org",
        "https://chat.example.org",
        user,
        "KDRAAAAAAAAAAAAAAAAAAAAAAAAAA",
        id,
        "access_fixture_0123456789",
        "refresh_fixture_0123456789",
    )
    .unwrap()
}

#[test]
fn issuer_entries_bind_sessions_rotate_atomically_and_separate_accounts() {
    let runner = Arc::new(LocalExchangeRunner::default());
    let store = local_exchange_store(OsKeychainPlatform::LinuxSecretTool, None, runner.clone());
    let entry = store
        .ensure_issuer("https://AUTH.example.org/realms/alpha/")
        .unwrap();
    let id = Zeroizing::new(entry.installation_id().to_owned());
    assert_eq!(id.len(), 22);
    store
        .store_session(
            EXCHANGE_ISSUER,
            exchange_session(&id, "@alice:chat.example.org"),
        )
        .unwrap();
    store
        .store_session(
            EXCHANGE_ISSUER,
            exchange_session(&id, "@bob:chat.example.org"),
        )
        .unwrap();
    assert_ne!(
        store
            .ensure_issuer("https://auth.example.org/realms/beta")
            .unwrap()
            .installation_id(),
        id.as_str()
    );
    store.clear_ram_cache();
    let loaded = store.load(EXCHANGE_ISSUER).unwrap().unwrap();
    assert_eq!(loaded.installation_id(), id.as_str());
    assert_eq!(
        loaded
            .session("chat.example.org", "@bob:chat.example.org")
            .unwrap()
            .device_id(),
        "KDRAAAAAAAAAAAAAAAAAAAAAAAAAA"
    );
    assert!(loaded
        .session("other.example.org", "@bob:chat.example.org")
        .is_none());
    assert_eq!(format!("{loaded:?} {loaded}"), "[REDACTED] [REDACTED]");
    store
        .delete_session(
            EXCHANGE_ISSUER,
            "chat.example.org",
            "@alice:chat.example.org",
        )
        .unwrap();
    assert!(store
        .load(EXCHANGE_ISSUER)
        .unwrap()
        .unwrap()
        .session("chat.example.org", "@alice:chat.example.org")
        .is_none());
    runner.fail_write.store(true, Ordering::SeqCst);
    assert!(store.rotate_issuer(EXCHANGE_ISSUER).is_err());
    assert_eq!(
        store
            .load(EXCHANGE_ISSUER)
            .unwrap()
            .unwrap()
            .installation_id(),
        id.as_str()
    );
    runner.fail_write.store(false, Ordering::SeqCst);
    let rotated = store.rotate_issuer(EXCHANGE_ISSUER).unwrap();
    assert_ne!(rotated.installation_id(), id.as_str());
    assert!(rotated
        .session("chat.example.org", "@bob:chat.example.org")
        .is_none());
    assert!(matches!(
        store.store_session(
            EXCHANGE_ISSUER,
            exchange_session(&id, "@alice:chat.example.org")
        ),
        Err(KeychainError::InvalidInstallation)
    ));
    store.delete_issuer(EXCHANGE_ISSUER).unwrap();
    assert!(store.load(EXCHANGE_ISSUER).unwrap().is_none());
    assert_ne!(
        store
            .ensure_issuer(EXCHANGE_ISSUER)
            .unwrap()
            .installation_id(),
        rotated.installation_id()
    );
}

#[test]
fn exchange_validation_refuses_metadata_leaks_and_malformed_coordinates() {
    for issuer in [
        "",
        "http://auth.example.org",
        "https://a@example.org",
        "https://example.org:443",
        "https://example.org/path",
        "https://example.org?secret",
        "https://example.org#secret",
        "https:// example.org",
        "https://auth.example.org",
        "https://auth.example.org:443/realms/alpha",
        "https://user@auth.example.org/realms/alpha",
        "https://auth.example.org/realms/alpha?query",
        "https://auth.example.org/realms/alpha#fragment",
        "https://auth.example.org/realms/../alpha",
        "https://auth.example.org/realms/alpha/extra",
        "https://auth.example.org/realms/alpha//",
        "https://auth.example.org/realms/Alpha",
        "https://auth.example.org/realms/-alpha",
        "https://auth.example.org/realms/alpha-",
    ] {
        assert_eq!(
            canonical_exchange_issuer(issuer),
            Err(KeychainError::InvalidIssuer)
        );
    }
    let id = "AAAAAAAAAAAAAAAAAAAAAA";
    for (server, user, device) in [
        ("", "@alice:chat.example.org", "DEVICE"),
        ("chat.example.org", "alice:chat.example.org", "DEVICE"),
        ("chat.example.org", "@alice:other.example.org", "DEVICE"),
        ("chat.example.org", "@alice:chat.example.org", ""),
        ("chat.example.org", "@alice:chat.example.org", "bad/device"),
        ("chat.example.org", "@alice:chat.example.org", "KDRDEVICE"),
    ] {
        assert!(ExchangeMatrixSession::new(
            server,
            "https://chat.example.org",
            user,
            device,
            id,
            SAMPLE_OPAQUE_PAYLOAD,
            SAMPLE_OPAQUE_PAYLOAD
        )
        .is_err());
    }
    for origin in [
        "",
        "http://chat.example.org",
        "https://CHAT.example.org",
        "https://chat.example.org:443",
        "https://chat.example.org/",
        "https://chat.example.org?",
        "https://chat.example.org#",
        "https://user@chat.example.org",
        "https://other.example.org",
        "https://evilchat.example.org",
    ] {
        assert_eq!(
            ExchangeMatrixSession::new(
                "chat.example.org",
                origin,
                "@alice:chat.example.org",
                "KDRAAAAAAAAAAAAAAAAAAAAAAAAAA",
                id,
                SAMPLE_OPAQUE_PAYLOAD,
                SAMPLE_OPAQUE_PAYLOAD,
            )
            .unwrap_err(),
            KeychainError::InvalidHomeserverDomain
        );
    }
    let leak = ExchangeMatrixSession::new(
        "chat.example.org",
        "https://chat.example.org",
        "@alice:chat.example.org",
        "KDRAAAAAAAAAAAAAAAAAAAAAAAAAA",
        id,
        "aaaaaaaaaaaaaaaa",
        SAMPLE_OPAQUE_PAYLOAD,
    )
    .unwrap_err();
    assert_eq!(leak, KeychainError::SecretLeakedInMetadata);
    assert!(!format!("{leak:?} {leak}").contains("access_fixture"));
}

#[test]
fn exchange_updates_serialize_without_lost_sessions_or_cached_credentials() {
    let runner = Arc::new(LocalExchangeRunner::default());
    let store = Arc::new(local_exchange_store(
        OsKeychainPlatform::LinuxSecretTool,
        None,
        runner.clone(),
    ));
    let id = Zeroizing::new(
        store
            .ensure_issuer(EXCHANGE_ISSUER)
            .unwrap()
            .installation_id()
            .to_owned(),
    );
    let threads: Vec<_> = (0..4)
        .map(|i| {
            let store = store.clone();
            let id = id.clone();
            std::thread::spawn(move || {
                store
                    .store_session(
                        EXCHANGE_ISSUER,
                        exchange_session(&id, &format!("@user{i}:chat.example.org")),
                    )
                    .unwrap()
            })
        })
        .collect();
    for thread in threads {
        thread.join().unwrap();
    }
    let loaded = store.load(EXCHANGE_ISSUER).unwrap().unwrap();
    for i in 0..4 {
        assert!(loaded
            .session("chat.example.org", &format!("@user{i}:chat.example.org"))
            .is_some());
    }
    drop(loaded);
    drop(store);
    let restarted = local_exchange_store(OsKeychainPlatform::LinuxSecretTool, None, runner);
    assert_eq!(
        restarted
            .load(EXCHANGE_ISSUER)
            .unwrap()
            .unwrap()
            .installation_id(),
        id.as_str()
    );
}

#[test]
fn exchange_commands_are_local_and_never_put_credentials_on_argv() {
    for platform in [
        OsKeychainPlatform::LinuxSecretTool,
        OsKeychainPlatform::MacOsSecurity,
    ] {
        let runner = Arc::new(LocalExchangeRunner::default());
        let root = (platform == OsKeychainPlatform::MacOsSecurity)
            .then(|| PathBuf::from("/tmp/kodera-test-login.keychain-db"));
        let store = local_exchange_store(platform, root, runner.clone());
        let entry = store.ensure_issuer(EXCHANGE_ISSUER).unwrap();
        store
            .store_session(
                EXCHANGE_ISSUER,
                exchange_session(entry.installation_id(), "@alice:chat.example.org"),
            )
            .unwrap();
        store.load(EXCHANGE_ISSUER).unwrap();
        store.delete_issuer(EXCHANGE_ISSUER).unwrap();
        if platform == OsKeychainPlatform::MacOsSecurity {
            assert!(
                runner.calls.lock().unwrap().is_empty(),
                "macOS LocalExchangeBackend must never spawn /usr/bin/security or any subprocess"
            );
            let mac_calls = runner.macos_calls.lock().unwrap();
            assert!(!mac_calls.is_empty());
            for (_, service, account, policy) in mac_calls.iter() {
                assert_eq!(service, MACOS_LOCAL_EXCHANGE_SERVICE);
                assert_eq!(*policy, MacOsKeychainItemPolicy::LocalOnly);
                for forbidden in [
                    entry.installation_id(),
                    "access_fixture_0123456789",
                    "refresh_fixture_0123456789",
                ] {
                    assert!(!account.contains(forbidden));
                }
            }
        } else {
            for (_, args, _) in runner.calls.lock().unwrap().iter() {
                let argv = args.join(" ");
                for forbidden in [
                    entry.installation_id(),
                    "access_fixture_0123456789",
                    "refresh_fixture_0123456789",
                ] {
                    assert!(!argv.contains(forbidden));
                }
                assert!(args.windows(2).any(|p| p == ["local", "true"]));
                assert!(args.windows(2).any(|p| p == ["synchronizable", "false"]));
                assert!(args
                    .windows(2)
                    .any(|p| p == ["xdg:schema", MACOS_LOCAL_EXCHANGE_SERVICE]));
            }
        }
    }
}

#[test]
fn windows_exchange_dpapi_roundtrip_and_empty_directory_restore() {
    let runner = Arc::new(LocalExchangeRunner::default());
    let scratch = fresh_keychain_test_dir("exchange-dpapi");
    let root = scratch.join("AppData/Local");
    let store = local_exchange_store(
        OsKeychainPlatform::WindowsPasswordVault,
        Some(root.clone()),
        runner.clone(),
    );
    let entry = store.ensure_issuer(EXCHANGE_ISSUER).unwrap();
    store
        .store_session(
            EXCHANGE_ISSUER,
            exchange_session(entry.installation_id(), "@alice:chat.example.org"),
        )
        .unwrap();
    let restarted = local_exchange_store(
        OsKeychainPlatform::WindowsPasswordVault,
        Some(root.clone()),
        runner.clone(),
    );
    assert_eq!(
        restarted
            .load(EXCHANGE_ISSUER)
            .unwrap()
            .unwrap()
            .installation_id(),
        entry.installation_id()
    );
    for file in fs::read_dir(root.join("Kodera/exchange-local")).unwrap() {
        let raw = fs::read(file.unwrap().path()).unwrap();
        assert!(!core::str::from_utf8(&raw)
            .unwrap()
            .contains(entry.installation_id()));
    }
    for (_, args, input) in runner.calls.lock().unwrap().iter() {
        let argv = args.join(" ");
        assert!(argv.contains("ProtectedData]::Protect("));
        assert!(argv.contains("ProtectedData]::Unprotect("));
        assert!(argv.contains("DataProtectionScope]::CurrentUser"));
        for forbidden in [
            "PasswordVault",
            "LocalMachine",
            "%APPDATA%",
            "Roaming",
            entry.installation_id(),
            "access_fixture_0123456789",
        ] {
            assert!(!argv.contains(forbidden));
        }
        assert!(input.starts_with(b"seal  ") || input.starts_with(b"unseal"));
    }
    // A restore into an empty local destination cannot recover the old installation or session.
    let restored = local_exchange_store(
        OsKeychainPlatform::WindowsPasswordVault,
        Some(scratch.join("restored/AppData/Local")),
        runner,
    );
    assert!(restored.load(EXCHANGE_ISSUER).unwrap().is_none());
    assert_ne!(
        restored
            .ensure_issuer(EXCHANGE_ISSUER)
            .unwrap()
            .installation_id(),
        entry.installation_id()
    );
    store.delete_issuer(EXCHANGE_ISSUER).unwrap();
    assert!(store.load(EXCHANGE_ISSUER).unwrap().is_none());
    fs::remove_dir_all(scratch).unwrap();
}

#[test]
fn windows_exchange_refuses_roaming_traversal_and_linked_destinations() {
    let scratch = fresh_keychain_test_dir("exchange-path");
    for root in [
        scratch.join("AppData/Roaming"),
        scratch.join("Roaming/AppData/Local"),
        scratch.join("AppData/Roaming/../Local"),
        PathBuf::from("relative/AppData/Local"),
    ] {
        let runner = Arc::new(LocalExchangeRunner::default());
        let store = local_exchange_store(
            OsKeychainPlatform::WindowsPasswordVault,
            Some(root),
            runner.clone(),
        );
        assert!(store.ensure_issuer(EXCHANGE_ISSUER).is_err());
        assert!(runner.calls.lock().unwrap().is_empty());
    }
    #[cfg(unix)]
    {
        let root = scratch.join("AppData/Local");
        fs::create_dir_all(&root).unwrap();
        let outside = scratch.join("outside");
        fs::create_dir_all(&outside).unwrap();
        std::os::unix::fs::symlink(&outside, root.join("Kodera")).unwrap();
        let runner = Arc::new(LocalExchangeRunner::default());
        let store = local_exchange_store(
            OsKeychainPlatform::WindowsPasswordVault,
            Some(root),
            runner.clone(),
        );
        assert!(store.ensure_issuer(EXCHANGE_ISSUER).is_err());
        assert!(store.delete_issuer(EXCHANGE_ISSUER).is_err());
        assert!(runner.calls.lock().unwrap().is_empty());
        assert_eq!(fs::read_dir(&outside).unwrap().count(), 0);
        let root = scratch.join("AppData/Local");
        fs::remove_file(root.join("Kodera")).unwrap();
        let runner = Arc::new(LocalExchangeRunner::default());
        let store = local_exchange_store(
            OsKeychainPlatform::WindowsPasswordVault,
            Some(root.clone()),
            runner.clone(),
        );
        store.ensure_issuer(EXCHANGE_ISSUER).unwrap();
        let target = fs::read_dir(root.join("Kodera/exchange-local"))
            .unwrap()
            .next()
            .unwrap()
            .unwrap()
            .path();
        fs::remove_file(&target).unwrap();
        let outside_file = outside.join("untouched");
        fs::write(&outside_file, b"unchanged").unwrap();
        std::os::unix::fs::symlink(&outside_file, &target).unwrap();
        let calls = runner.calls.lock().unwrap().len();
        assert!(store.load(EXCHANGE_ISSUER).is_err());
        assert!(store.rotate_issuer(EXCHANGE_ISSUER).is_err());
        assert!(store.delete_issuer(EXCHANGE_ISSUER).is_err());
        assert_eq!(runner.calls.lock().unwrap().len(), calls);
        assert_eq!(fs::read(&outside_file).unwrap(), b"unchanged");
    }
    fs::remove_dir_all(scratch).unwrap();
}

#[test]
fn exchange_corruption_and_oversized_updates_preserve_the_stored_entry() {
    let runner = Arc::new(LocalExchangeRunner::default());
    let store = local_exchange_store(OsKeychainPlatform::LinuxSecretTool, None, runner.clone());
    let id = Zeroizing::new(
        store
            .ensure_issuer(EXCHANGE_ISSUER)
            .unwrap()
            .installation_id()
            .to_owned(),
    );
    store
        .store_session(
            EXCHANGE_ISSUER,
            exchange_session(&id, "@alice:chat.example.org"),
        )
        .unwrap();
    // Refuse the new oversized value before invoking a write, keeping the previous chain.
    let large = "x".repeat(MAX_KEYCHAIN_SECRET_BYTES);
    let oversized = ExchangeMatrixSession::new(
        "chat.example.org",
        "https://chat.example.org",
        "@bob:chat.example.org",
        "KDRAAAAAAAAAAAAAAAAAAAAAAAAAA",
        &id,
        &large,
        &large,
    )
    .unwrap();
    assert_eq!(
        store.store_session(EXCHANGE_ISSUER, oversized),
        Err(KeychainError::SecretTooLarge)
    );
    assert!(store
        .load(EXCHANGE_ISSUER)
        .unwrap()
        .unwrap()
        .session("chat.example.org", "@alice:chat.example.org")
        .is_some());
    let (key, original) = {
        let values = runner.values.lock().unwrap();
        let (k, v) = values.first_key_value().unwrap();
        (k.clone(), v.clone())
    };
    for corrupt in [b"{\"private_fixture\":".as_slice(), b"{}".as_slice()] {
        runner
            .values
            .lock()
            .unwrap()
            .insert(key.clone(), Zeroizing::new(corrupt.to_vec()));
        let error = store.load(EXCHANGE_ISSUER).unwrap_err();
        assert_eq!(error, KeychainError::BackendFailure);
        assert!(!format!("{error:?} {error}").contains("private_fixture"));
        assert!(store.ensure_issuer(EXCHANGE_ISSUER).is_err());
    }
    let mut unbound: serde_json::Value = serde_json::from_slice(&original).unwrap();
    unbound["sessions"][0]["installation_id"] =
        serde_json::json!("ffffffffffffffffffffffffffffffff");
    runner.values.lock().unwrap().insert(
        key.clone(),
        Zeroizing::new(unbound.to_string().into_bytes()),
    );
    assert_eq!(
        store.load(EXCHANGE_ISSUER).unwrap_err(),
        KeychainError::InvalidInstallation
    );
    runner.values.lock().unwrap().clear();
    store.clear_ram_cache();
    assert!(store.load(EXCHANGE_ISSUER).unwrap().is_none());
}

#[test]
fn realm_issuers_have_independent_installations_budgets_and_lifecycles() {
    let runner = Arc::new(LocalExchangeRunner::default());
    let store = local_exchange_store(OsKeychainPlatform::LinuxSecretTool, None, runner.clone());
    let alpha = "https://auth.kodera.io/realms/alpha";
    let beta = "https://auth.kodera.io/realms/beta";
    let a = store.ensure_issuer(alpha).unwrap();
    let b = store.ensure_issuer(beta).unwrap();
    assert_ne!(a.installation_id(), b.installation_id());
    for (issuer, entry) in [(alpha, &a), (beta, &b)] {
        store
            .store_session(
                issuer,
                exchange_session(entry.installation_id(), "@alice:chat.example.org"),
            )
            .unwrap();
    }
    let oversized = ExchangeMatrixSession::new(
        "chat.example.org",
        "https://chat.example.org",
        "@bob:chat.example.org",
        "KDRAAAAAAAAAAAAAAAAAAAAAAAAAA",
        a.installation_id(),
        &"x".repeat(1600),
        SAMPLE_OPAQUE_PAYLOAD,
    )
    .unwrap();
    assert_eq!(
        store.store_session(alpha, oversized),
        Err(KeychainError::SecretTooLarge)
    );
    store.rotate_issuer(alpha).unwrap();
    store.delete_issuer(alpha).unwrap();
    let loaded = store.load(beta).unwrap().unwrap();
    assert_eq!(loaded.installation_id(), b.installation_id());
    assert!(loaded
        .session("chat.example.org", "@alice:chat.example.org")
        .is_some());
    assert_eq!(runner.values.lock().unwrap().len(), 1);
}

fn assert_copied_entry_is_absent_on_another_machine(platform: OsKeychainPlatform) {
    let scratch = fresh_keychain_test_dir("exchange-machine");
    let first = Arc::new(LocalExchangeRunner::default());
    let root = match platform {
        OsKeychainPlatform::LinuxSecretTool => None,
        OsKeychainPlatform::MacOsSecurity => {
            Some(PathBuf::from("/tmp/kodera-test-login.keychain-db"))
        }
        OsKeychainPlatform::WindowsPasswordVault => Some(scratch.join("first/AppData/Local")),
    };
    let store = local_exchange_store(platform, root.clone(), first.clone());
    let entry = store.ensure_issuer(EXCHANGE_ISSUER).unwrap();
    store
        .store_session(
            EXCHANGE_ISSUER,
            exchange_session(entry.installation_id(), "@alice:chat.example.org"),
        )
        .unwrap();
    let copied = Arc::new(LocalExchangeRunner::default());
    *copied.values.lock().unwrap() = first.values.lock().unwrap().clone();
    let restored_root = match platform {
        OsKeychainPlatform::LinuxSecretTool => None,
        OsKeychainPlatform::MacOsSecurity => {
            Some(PathBuf::from("/tmp/kodera-test-restored.keychain-db"))
        }
        OsKeychainPlatform::WindowsPasswordVault => Some(scratch.join("restored/AppData/Local")),
    };
    if platform == OsKeychainPlatform::WindowsPasswordVault {
        let destination = restored_root
            .as_ref()
            .unwrap()
            .join("Kodera/exchange-local");
        fs::create_dir_all(&destination).unwrap();
        for file in fs::read_dir(root.as_ref().unwrap().join("Kodera/exchange-local")).unwrap() {
            let file = file.unwrap();
            // Copy the actual persisted sealed file, not just an empty directory.
            fs::copy(file.path(), destination.join(file.file_name())).unwrap();
        }
    }
    let restored_backend = if platform == OsKeychainPlatform::MacOsSecurity {
        LocalExchangeBackend::with_macos_client(
            local_exchange_test_root(platform, restored_root),
            copied.clone(),
            Arc::new(TestMachine("M2")),
            copied,
        )
    } else {
        LocalExchangeBackend::with_machine_identity(
            platform,
            local_exchange_test_root(platform, restored_root),
            copied,
            Arc::new(TestMachine("M2")),
        )
    };
    let restored = IssuerExchangeStore::with_backend(restored_backend);
    assert!(restored.load(EXCHANGE_ISSUER).unwrap().is_none());
    assert_eq!(
        restored.store_session(
            EXCHANGE_ISSUER,
            exchange_session(entry.installation_id(), "@alice:chat.example.org")
        ),
        Err(KeychainError::InvalidInstallation)
    );
    restored
        .delete_session(
            EXCHANGE_ISSUER,
            "chat.example.org",
            "@alice:chat.example.org",
        )
        .unwrap();
    assert!(restored.load(EXCHANGE_ISSUER).unwrap().is_none());
    assert_eq!(
        store
            .load(EXCHANGE_ISSUER)
            .unwrap()
            .unwrap()
            .installation_id(),
        entry.installation_id()
    );
    fs::remove_dir_all(scratch).unwrap();
}
#[test]
fn macos_copied_keychain_entry_is_absent_on_another_machine() {
    assert_copied_entry_is_absent_on_another_machine(OsKeychainPlatform::MacOsSecurity);
}
#[test]
fn linux_copied_keyring_entry_is_absent_on_another_machine() {
    assert_copied_entry_is_absent_on_another_machine(OsKeychainPlatform::LinuxSecretTool);
}
#[test]
fn windows_copied_sealed_file_is_absent_on_another_machine() {
    assert_copied_entry_is_absent_on_another_machine(OsKeychainPlatform::WindowsPasswordVault);
}
#[test]
fn unreadable_machine_identity_never_falls_back() {
    struct Missing;
    impl MachineIdentityProvider for Missing {
        fn machine_fingerprint(&self) -> Result<String, KeychainError> {
            Err(KeychainError::BackendUnavailable)
        }
    }
    let runner = Arc::new(LocalExchangeRunner::default());
    let store = IssuerExchangeStore::with_backend(LocalExchangeBackend::with_machine_identity(
        OsKeychainPlatform::LinuxSecretTool,
        None,
        runner.clone(),
        Arc::new(Missing),
    ));
    assert_eq!(
        store.load(EXCHANGE_ISSUER).unwrap_err(),
        KeychainError::BackendUnavailable
    );
    assert_eq!(
        store.ensure_issuer(EXCHANGE_ISSUER).unwrap_err(),
        KeychainError::BackendUnavailable
    );
    assert!(runner.calls.lock().unwrap().is_empty());
}
#[test]
fn macos_maximum_payload_roundtrips_with_framing_and_delete_confirmation() {
    let runner = Arc::new(LocalExchangeRunner::default());
    let store = local_exchange_store(
        OsKeychainPlatform::MacOsSecurity,
        Some(PathBuf::from("/tmp/kodera-test-login.keychain-db")),
        runner.clone(),
    );
    let entry = store.ensure_issuer(EXCHANGE_ISSUER).unwrap();
    let user = "@alice:chat.example.org";
    store
        .store_session(
            EXCHANGE_ISSUER,
            exchange_session(entry.installation_id(), user),
        )
        .unwrap();
    let initial_size = runner.values.lock().unwrap().values().next().unwrap().len();
    let size =
        "access_fixture_0123456789".len() + exchange::MAX_EXCHANGE_ENTRY_BYTES - initial_size;
    // Quotes exercise the worst-case CLI escaping expansion.
    let access = "\"".repeat(size);
    store
        .store_session(
            EXCHANGE_ISSUER,
            ExchangeMatrixSession::new(
                "chat.example.org",
                "https://chat.example.org",
                user,
                "KDRAAAAAAAAAAAAAAAAAAAAAAAAAA",
                entry.installation_id(),
                &access,
                "refresh_fixture_0123456789",
            )
            .unwrap(),
        )
        .unwrap_err();
    // Each quote costs two JSON bytes. Fill the remaining budget precisely with ASCII.
    let access = "x".repeat(size);
    store
        .store_session(
            EXCHANGE_ISSUER,
            ExchangeMatrixSession::new(
                "chat.example.org",
                "https://chat.example.org",
                user,
                "KDRAAAAAAAAAAAAAAAAAAAAAAAAAA",
                entry.installation_id(),
                &access,
                "refresh_fixture_0123456789",
            )
            .unwrap(),
        )
        .unwrap();
    assert_eq!(
        runner.values.lock().unwrap().values().next().unwrap().len(),
        exchange::MAX_EXCHANGE_ENTRY_BYTES
    );
    assert_eq!(
        store
            .load(EXCHANGE_ISSUER)
            .unwrap()
            .unwrap()
            .session("chat.example.org", user)
            .unwrap()
            .access_token()
            .expose_for_keychain_write(),
        access
    );
    assert!(
        runner.calls.lock().unwrap().is_empty(),
        "macOS LocalExchangeBackend must never spawn subprocesses"
    );
    assert!(runner
        .macos_calls
        .lock()
        .unwrap()
        .iter()
        .all(|(_, svc, _, policy)| {
            svc == MACOS_LOCAL_EXCHANGE_SERVICE && *policy == MacOsKeychainItemPolicy::LocalOnly
        }));
    // Read-back mismatch fails closed rather than claiming durable storage.
    runner.corrupt_readback.store(true, Ordering::SeqCst);
    assert_eq!(
        store.rotate_issuer(EXCHANGE_ISSUER).unwrap_err(),
        KeychainError::BackendFailure
    );
    runner.corrupt_readback.store(false, Ordering::SeqCst);
    store.delete_issuer(EXCHANGE_ISSUER).unwrap();
    assert!(store.load(EXCHANGE_ISSUER).unwrap().is_none());
}
#[test]
fn windows_local_path_validation_is_lexical_on_every_host() {
    for path in [
        r"C:\Users\member\AppData\Local",
        "D:/Users/member/AppData/Local",
    ] {
        assert_eq!(os_backend::validate_windows_local_root(path), Ok(()));
    }
    for path in [
        r"\\server\share\AppData\Local",
        r"\\?\C:\Users\member\AppData\Local",
        r"\\.\C:\AppData\Local",
        r"C:\Users\member\AppData\Roaming\..\Local",
        r"C:\Users\member\AppData\.\Local",
        r"C:\Roaming\AppData\Local",
        r"C:Users\member\AppData\Local",
        r"relative\AppData\Local",
        r"C:\Users\member\AppData\Local\",
        r"C:\Users\member\AppData\Local:other",
    ] {
        assert!(
            os_backend::validate_windows_local_root(path).is_err(),
            "{path}"
        );
    }
}
#[test]
fn windows_delete_sweeps_only_the_selected_issuers_abandoned_files() {
    let scratch = fresh_keychain_test_dir("exchange-temp");
    let root = scratch.join("AppData/Local");
    let runner = Arc::new(LocalExchangeRunner::default());
    let store = local_exchange_store(
        OsKeychainPlatform::WindowsPasswordVault,
        Some(root.clone()),
        runner,
    );
    store.ensure_issuer(EXCHANGE_ISSUER).unwrap();
    let dir = root.join("Kodera/exchange-local");
    let path = fs::read_dir(&dir).unwrap().next().unwrap().unwrap().path();
    let name = path.file_name().unwrap().to_str().unwrap();
    let temp = dir.join(format!(".{name}.tmp-abandoned"));
    let atomic_temp = dir.join(format!(".{name}.tmp.123"));
    let other = dir.join(".unrelated.dpapi.tmp-abandoned");
    for path in [&temp, &atomic_temp, &other] {
        fs::write(path, b"sealed").unwrap();
    }
    store.delete_issuer(EXCHANGE_ISSUER).unwrap();
    assert!(!temp.exists());
    assert!(!atomic_temp.exists());
    assert!(other.exists());
    fs::remove_dir_all(scratch).unwrap();
}
#[test]
fn duplicate_session_coordinates_have_a_validation_error() {
    let runner = Arc::new(LocalExchangeRunner::default());
    let store = local_exchange_store(OsKeychainPlatform::LinuxSecretTool, None, runner.clone());
    let entry = store.ensure_issuer(EXCHANGE_ISSUER).unwrap();
    store
        .store_session(
            EXCHANGE_ISSUER,
            exchange_session(entry.installation_id(), "@alice:chat.example.org"),
        )
        .unwrap();
    let mut values = runner.values.lock().unwrap();
    let raw = values.values_mut().next().unwrap();
    let mut json: serde_json::Value = serde_json::from_slice(raw).unwrap();
    let session = json["sessions"][0].clone();
    json["sessions"].as_array_mut().unwrap().push(session);
    **raw = json.to_string().into_bytes();
    drop(values);
    assert_eq!(
        store.load(EXCHANGE_ISSUER).unwrap_err(),
        KeychainError::InvalidMatrixUserId
    );
}

// A reversible command-runner fixture, not an OS encryption implementation.
fn mock_seal_encoding(raw: &[u8]) -> Zeroizing<String> {
    const TABLE: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut output = Zeroizing::new(String::new());
    for chunk in raw.chunks(3) {
        let bits = (u32::from(chunk[0]) << 16)
            | (u32::from(*chunk.get(1).unwrap_or(&0)) << 8)
            | u32::from(*chunk.get(2).unwrap_or(&0));
        for (i, shift) in [18, 12, 6, 0].into_iter().enumerate() {
            output.push(if i <= chunk.len() {
                TABLE[((bits >> shift) & 63) as usize] as char
            } else {
                '='
            });
        }
    }
    output
}
fn mock_unseal_encoding(raw: &[u8]) -> Zeroizing<Vec<u8>> {
    const TABLE: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut output = Zeroizing::new(Vec::new());
    let mut bits = 0u32;
    let mut count = 0;
    for b in raw.iter().take_while(|b| **b != b'=') {
        bits = (bits << 6) | TABLE.iter().position(|v| v == b).unwrap() as u32;
        count += 6;
        if count >= 8 {
            count -= 8;
            output.push((bits >> count) as u8);
        }
    }
    output
}

#[test]
fn shared_linux_collection_keeps_each_machines_entry_independent() {
    let runner = Arc::new(LocalExchangeRunner::default());
    let first = local_exchange_store(OsKeychainPlatform::LinuxSecretTool, None, runner.clone());
    let original = first.ensure_issuer(EXCHANGE_ISSUER).unwrap();
    let original_bytes = runner
        .values
        .lock()
        .unwrap()
        .values()
        .next()
        .unwrap()
        .clone();
    let second = IssuerExchangeStore::with_backend(LocalExchangeBackend::with_machine_identity(
        OsKeychainPlatform::LinuxSecretTool,
        None,
        runner.clone(),
        Arc::new(TestMachine("M2")),
    ));
    assert!(second.load(EXCHANGE_ISSUER).unwrap().is_none());
    let other = second.ensure_issuer(EXCHANGE_ISSUER).unwrap();
    assert_ne!(original.installation_id(), other.installation_id());
    assert_eq!(runner.values.lock().unwrap().len(), 2);
    assert!(runner
        .values
        .lock()
        .unwrap()
        .values()
        .any(|v| **v == *original_bytes));
    second.delete_issuer(EXCHANGE_ISSUER).unwrap();
    assert!(second.load(EXCHANGE_ISSUER).unwrap().is_none());
    assert_eq!(runner.values.lock().unwrap().len(), 1);
    assert_eq!(
        runner
            .values
            .lock()
            .unwrap()
            .values()
            .next()
            .unwrap()
            .as_slice(),
        original_bytes.as_slice()
    );
    assert_eq!(
        first
            .load(EXCHANGE_ISSUER)
            .unwrap()
            .unwrap()
            .installation_id(),
        original.installation_id()
    );
    let fingerprint = TestMachine("M1").machine_fingerprint().unwrap();
    for (_, args, _) in runner.calls.lock().unwrap().iter() {
        assert!(args.windows(2).any(|p| p[0] == "machine"
            && (p[1] == fingerprint || p[1] == TestMachine("M2").machine_fingerprint().unwrap())));
    }
}

#[test]
fn each_exchange_operation_reads_machine_identity_once() {
    struct CountingMachine(AtomicU64);
    impl MachineIdentityProvider for CountingMachine {
        fn admit_fixed_volume(&self) -> Result<(), KeychainError> {
            Ok(())
        }
        fn machine_fingerprint(&self) -> Result<String, KeychainError> {
            self.0.fetch_add(1, Ordering::SeqCst);
            TestMachine("M1").machine_fingerprint()
        }
    }
    for platform in [
        OsKeychainPlatform::LinuxSecretTool,
        OsKeychainPlatform::MacOsSecurity,
        OsKeychainPlatform::WindowsPasswordVault,
    ] {
        let scratch = fresh_keychain_test_dir("exchange-count");
        let root = match platform {
            OsKeychainPlatform::LinuxSecretTool => None,
            OsKeychainPlatform::MacOsSecurity => {
                Some(PathBuf::from("/tmp/kodera-test-login.keychain-db"))
            }
            OsKeychainPlatform::WindowsPasswordVault => Some(scratch.join("AppData/Local")),
        };
        let identity = Arc::new(CountingMachine(AtomicU64::new(0)));
        let runner = Arc::new(LocalExchangeRunner::default());
        let backend = if platform == OsKeychainPlatform::MacOsSecurity {
            LocalExchangeBackend::with_macos_client(
                local_exchange_test_root(platform, root),
                runner.clone(),
                identity.clone(),
                runner,
            )
        } else {
            LocalExchangeBackend::with_machine_identity(
                platform,
                local_exchange_test_root(platform, root),
                runner,
                identity.clone(),
            )
        };
        let store = IssuerExchangeStore::with_backend(backend);
        let entry = store.ensure_issuer(EXCHANGE_ISSUER).unwrap();
        assert_eq!(identity.0.swap(0, Ordering::SeqCst), 1);
        store.load(EXCHANGE_ISSUER).unwrap();
        assert_eq!(identity.0.swap(0, Ordering::SeqCst), 1);
        store
            .store_session(
                EXCHANGE_ISSUER,
                exchange_session(entry.installation_id(), "@alice:chat.example.org"),
            )
            .unwrap();
        assert_eq!(identity.0.swap(0, Ordering::SeqCst), 1);
        store
            .delete_session(
                EXCHANGE_ISSUER,
                "chat.example.org",
                "@alice:chat.example.org",
            )
            .unwrap();
        assert_eq!(identity.0.swap(0, Ordering::SeqCst), 1);
        store.rotate_issuer(EXCHANGE_ISSUER).unwrap();
        assert_eq!(identity.0.swap(0, Ordering::SeqCst), 1);
        store.delete_issuer(EXCHANGE_ISSUER).unwrap();
        assert_eq!(identity.0.swap(0, Ordering::SeqCst), 1);
        fs::remove_dir_all(scratch).unwrap();
    }
}

#[test]
fn windows_envelope_distinguishes_foreign_machine_from_local_corruption() {
    let scratch = fresh_keychain_test_dir("exchange-envelope");
    let root = scratch.join("AppData/Local");
    let runner = Arc::new(LocalExchangeRunner::default());
    let store = local_exchange_store(
        OsKeychainPlatform::WindowsPasswordVault,
        Some(root.clone()),
        runner.clone(),
    );
    store.ensure_issuer(EXCHANGE_ISSUER).unwrap();
    let path = fs::read_dir(root.join("Kodera/exchange-local"))
        .unwrap()
        .next()
        .unwrap()
        .unwrap()
        .path();
    let original = fs::read(&path).unwrap();
    let mut envelope: serde_json::Value = serde_json::from_slice(&original).unwrap();
    assert_eq!(envelope["v"], 1);
    assert_eq!(
        envelope["machine"],
        TestMachine("M1").machine_fingerprint().unwrap()
    );
    let other = IssuerExchangeStore::with_backend(LocalExchangeBackend::with_machine_identity(
        OsKeychainPlatform::WindowsPasswordVault,
        Some(root),
        runner.clone(),
        Arc::new(TestMachine("M2")),
    ));
    let calls = runner.calls.lock().unwrap().len();
    assert!(other.load(EXCHANGE_ISSUER).unwrap().is_none());
    assert_eq!(runner.calls.lock().unwrap().len(), calls);
    for malformed in [
        b"not json".as_slice(),
        br#"{"v":2,"machine":"bad","dpapi":"!!!!"}"#,
    ] {
        fs::write(&path, malformed).unwrap();
        assert_eq!(
            store.load(EXCHANGE_ISSUER).unwrap_err(),
            KeychainError::BackendFailure
        );
        assert_eq!(runner.calls.lock().unwrap().len(), calls);
    }
    for (field, invalid) in [
        ("v", serde_json::json!(2)),
        ("machine", serde_json::json!("G".repeat(64))),
        ("dpapi", serde_json::json!("!!!!")),
        ("digest", serde_json::json!("")),
        ("digest", serde_json::json!("A".repeat(64))),
        ("digest", serde_json::json!("0".repeat(64))),
    ] {
        let mut malformed = envelope.clone();
        malformed[field] = invalid;
        fs::write(&path, malformed.to_string()).unwrap();
        assert_eq!(
            store.load(EXCHANGE_ISSUER).unwrap_err(),
            KeychainError::BackendFailure
        );
        assert_eq!(
            other.load(EXCHANGE_ISSUER).unwrap_err(),
            KeychainError::BackendFailure
        );
        assert_eq!(runner.calls.lock().unwrap().len(), calls);
    }
    // A one-bit machine-field change remains valid hex but invalidates the digest.
    let machine = envelope["machine"].as_str().unwrap();
    let first = u8::from_str_radix(&machine[..1], 16).unwrap() ^ 1;
    envelope["machine"] = serde_json::json!(format!("{first:x}{}", &machine[1..]));
    let corrupted = envelope.to_string();
    fs::write(&path, &corrupted).unwrap();
    assert_eq!(
        store.load(EXCHANGE_ISSUER).unwrap_err(),
        KeychainError::BackendFailure
    );
    assert_eq!(
        store.ensure_issuer(EXCHANGE_ISSUER).unwrap_err(),
        KeychainError::BackendFailure
    );
    assert_eq!(fs::read(&path).unwrap(), corrupted.as_bytes());
    assert_eq!(runner.calls.lock().unwrap().len(), calls);

    // Valid digest and framing, but ciphertext bound to different DPAPI entropy.
    envelope = serde_json::from_slice(&original).unwrap();
    envelope["dpapi"] = serde_json::json!(mock_seal_encoding(&[b'f'; 80]).as_str());
    let digest_input = format!(
        "kodera-win-exchange-v1:{}:{}",
        envelope["machine"].as_str().unwrap(),
        envelope["dpapi"].as_str().unwrap()
    );
    envelope["digest"] = serde_json::json!(kodera_rs::sha256(digest_input.as_bytes())
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect::<String>());
    fs::write(&path, envelope.to_string()).unwrap();
    assert_eq!(
        store.load(EXCHANGE_ISSUER).unwrap_err(),
        KeychainError::BackendFailure
    );
    assert_eq!(runner.calls.lock().unwrap().len(), calls + 1);
    fs::write(&path, &original).unwrap();
    for error in [
        KeychainError::BackendTimeout,
        KeychainError::BackendUnavailable,
        KeychainError::BackendFailure,
    ] {
        *runner.unseal_error.lock().unwrap() = Some(error);
        assert_eq!(store.load(EXCHANGE_ISSUER).unwrap_err(), error);
        assert_eq!(store.ensure_issuer(EXCHANGE_ISSUER).unwrap_err(), error);
        assert_eq!(fs::read(&path).unwrap(), original);
    }
    *runner.unseal_error.lock().unwrap() = None;
    assert!(store.load(EXCHANGE_ISSUER).unwrap().is_some());
    fs::remove_dir_all(scratch).unwrap();
}

#[test]
fn windows_delete_requires_fixed_volume_before_removing_files_or_temporaries() {
    struct Removable;
    impl MachineIdentityProvider for Removable {
        fn machine_fingerprint(&self) -> Result<String, KeychainError> {
            TestMachine("M1").machine_fingerprint()
        }
        fn admit_fixed_volume(&self) -> Result<(), KeychainError> {
            Err(KeychainError::BackendUnavailable)
        }
    }
    let scratch = fresh_keychain_test_dir("exchange-delete-volume");
    let root = scratch.join("AppData/Local");
    let runner = Arc::new(LocalExchangeRunner::default());
    let store = local_exchange_store(
        OsKeychainPlatform::WindowsPasswordVault,
        Some(root.clone()),
        runner.clone(),
    );
    store.ensure_issuer(EXCHANGE_ISSUER).unwrap();
    let path = fs::read_dir(root.join("Kodera/exchange-local"))
        .unwrap()
        .next()
        .unwrap()
        .unwrap()
        .path();
    let original = fs::read(&path).unwrap();
    let temp = path.with_file_name(format!(
        ".{}.tmp.123",
        path.file_name().unwrap().to_str().unwrap()
    ));
    fs::write(&temp, b"untouched").unwrap();
    let backend = LocalExchangeBackend::with_machine_identity(
        OsKeychainPlatform::WindowsPasswordVault,
        Some(root),
        runner.clone(),
        Arc::new(Removable),
    );
    let calls = runner.calls.lock().unwrap().len();
    assert_eq!(
        backend.delete(
            EXCHANGE_ISSUER,
            &TestMachine("M1").machine_fingerprint().unwrap()
        ),
        Err(KeychainError::BackendUnavailable)
    );
    assert_eq!(fs::read(path).unwrap(), original);
    assert_eq!(fs::read(temp).unwrap(), b"untouched");
    assert_eq!(runner.calls.lock().unwrap().len(), calls);
    fs::remove_dir_all(scratch).unwrap();
}

#[test]
fn ended_messaging_access_clears_only_the_refused_subject_on_the_same_server() {
    use crate::matrix_exchange::{exchange_with_gate, Request, Response, Runtime};
    struct Refused;
    impl Runtime for Refused {
        fn reserve_issuer(&self) -> Result<impl Drop, &'static str> {
            static LOCK: Mutex<()> = Mutex::new(());
            LOCK.lock().map_err(|_| "matrix_storage")
        }

        fn clear_cooldown(&self) -> Result<(), &'static str> {
            Ok(())
        }
        fn check_cooldown(&self) -> Result<(), &'static str> {
            Ok(())
        }
        fn hold(&self, _: u64, _: &'static str) -> Result<(), &'static str> {
            panic!("no cooldown")
        }
        fn current(&self) -> bool {
            true
        }
        fn fresh_id(&self, sub: &str) -> Result<Zeroizing<String>, &'static str> {
            assert_eq!(sub, "bob");
            Ok(Zeroizing::new("id_fixture".into()))
        }
        fn wait(&self, _: u64, _: bool) -> Result<(), &'static str> {
            panic!("no wait")
        }
        fn post(&self, _: &str, _: Option<&str>, _: &str) -> Result<Response, &'static str> {
            Ok(Response {
                status: 403,
                retry_after: None,
                body: Zeroizing::new(vec![]),
                oversized: false,
            })
        }
    }
    let store = local_exchange_store(OsKeychainPlatform::LinuxSecretTool, None, Arc::default());
    let entry = store.ensure_issuer(EXCHANGE_ISSUER).unwrap();
    for user in ["@alice:chat.example.org", "@bob:chat.example.org"] {
        store
            .store_session(
                EXCHANGE_ISSUER,
                exchange_session(entry.installation_id(), user),
            )
            .unwrap();
    }
    let before = store.load(EXCHANGE_ISSUER).unwrap().unwrap();
    let request = Request {
        url: Some("https://chat.example.org/_kodera/matrix/session"),
        issuer: EXCHANGE_ISSUER,
        server: "chat.example.org",
        subject: "bob",
        tenant_id: None,
        renewal_of: None,
    };
    assert!(matches!(
        exchange_with_gate(true, &request, &Refused, &store),
        Err("matrix_access_ended")
    ));
    let loaded = store.load(EXCHANGE_ISSUER).unwrap().unwrap();
    assert!(loaded
        .session("chat.example.org", "@bob:chat.example.org")
        .is_none());
    let alice = loaded
        .session("chat.example.org", "@alice:chat.example.org")
        .unwrap();
    let original = before
        .session("chat.example.org", "@alice:chat.example.org")
        .unwrap();
    assert_eq!(
        alice.access_token().expose_for_keychain_write(),
        original.access_token().expose_for_keychain_write()
    );
    assert_eq!(
        alice.refresh_token().expose_for_keychain_write(),
        original.refresh_token().expose_for_keychain_write()
    );
    assert_eq!(loaded.installation_id(), entry.installation_id());
}

#[test]
fn host_exchange_and_refresh_persist_the_chain_in_the_issuer_store() {
    use crate::matrix_exchange::{self, Outcome, Request, Response, Runtime};
    use std::cell::{Cell, RefCell};
    struct Replies {
        installation: Zeroizing<String>,
        bodies: RefCell<Vec<String>>,
        statuses: RefCell<Vec<u16>>,
        ids: Cell<u8>,
        posts: Cell<u8>,
    }
    impl Runtime for Replies {
        fn reserve_issuer(&self) -> Result<impl Drop, &'static str> {
            static LOCK: Mutex<()> = Mutex::new(());
            LOCK.lock().map_err(|_| "matrix_storage")
        }

        fn clear_cooldown(&self) -> Result<(), &'static str> {
            Ok(())
        }
        fn check_cooldown(&self) -> Result<(), &'static str> {
            Ok(())
        }
        fn hold(&self, _: u64, _: &'static str) -> Result<(), &'static str> {
            panic!("no cooldown")
        }
        fn current(&self) -> bool {
            true
        }
        fn fresh_id(&self, subject: &str) -> Result<Zeroizing<String>, &'static str> {
            assert_eq!(subject, "alice");
            self.ids.set(self.ids.get() + 1);
            Ok(Zeroizing::new(format!(
                "fresh_id_fixture_{}",
                self.ids.get()
            )))
        }
        fn wait(&self, _: u64, _: bool) -> Result<(), &'static str> {
            panic!("unexpected wait")
        }
        fn post(
            &self,
            url: &str,
            bearer: Option<&str>,
            body: &str,
        ) -> Result<Response, &'static str> {
            self.posts.set(self.posts.get() + 1);
            if url.ends_with("/session") {
                assert!(body.contains(self.installation.as_str()));
            } else {
                assert!(url.ends_with("/refresh"));
                assert!(bearer.is_none());
                assert!(body.contains("refresh_fixture_0123456789"));
            }
            Ok(Response {
                status: self.statuses.borrow_mut().remove(0),
                retry_after: Some(3600),
                body: Zeroizing::new(self.bodies.borrow_mut().remove(0).into_bytes()),
                oversized: false,
            })
        }
    }
    let runner = Arc::new(LocalExchangeRunner::default());
    let store = local_exchange_store(OsKeychainPlatform::LinuxSecretTool, None, runner.clone());
    let entry = store.ensure_issuer(EXCHANGE_ISSUER).unwrap();
    let mut runtime = Replies { installation: Zeroizing::new(entry.installation_id().to_owned()), ids: Cell::new(0), posts: Cell::new(0), statuses: RefCell::new(vec![200, 200]),
        bodies: RefCell::new(vec![r#"{"user_id":"@alice:chat.example.org","device_id":"KDRAAAAAAAAAAAAAAAAAAAAAAAAAA","access_token":"access_fixture_0123456789","refresh_token":"refresh_fixture_0123456789","expires_in_ms":300000}"#.into(),
        r#"{"access_token":"rotated_\u0061ccess_fixture_0123456789","refresh_token":"rotated_refresh_fixture_0123456789","expires_in_ms":300000}"#.into()]) };
    let request = Request {
        url: Some("https://matrix-a.chat.example.org/_kodera/matrix/session"),
        issuer: EXCHANGE_ISSUER,
        server: "chat.example.org",
        subject: "alice",
        tenant_id: None,
        renewal_of: None,
    };
    assert!(matches!(
        matrix_exchange::exchange_with_gate(true, &request, &runtime, &store),
        Ok(Outcome::Ready(_))
    ));
    let key = runner
        .values
        .lock()
        .unwrap()
        .iter()
        .find_map(|(key, value)| value.starts_with(b"{\"version\":").then(|| key.clone()))
        .unwrap();
    let raw = runner.values.lock().unwrap()[&key].clone();
    let other_origin = Request {
        url: Some("https://matrix-b.chat.example.org/_kodera/matrix/session"),
        ..request
    };
    let posts_before = runtime.posts.get();
    assert!(matches!(
        matrix_exchange::refresh_with_gate(true, &other_origin, &runtime, &store),
        Err("matrix_protocol")
    ));
    assert_eq!(runtime.posts.get() - posts_before, 0);
    assert_eq!(runner.values.lock().unwrap()[&key], raw);

    // Prior entries without an origin and entries with an invalid origin cannot be renewed.
    let origin_field = r#""origin":"https://matrix-a.chat.example.org","#;
    for replacement in [
        "",
        r#""origin":"https://matrix-a.chat.example.org:443","#,
        r#""origin":null,"#,
        r#""origin":42,"#,
    ] {
        let stored = Zeroizing::new(
            std::str::from_utf8(&raw)
                .unwrap()
                .replace(origin_field, replacement)
                .into_bytes(),
        );
        runner
            .values
            .lock()
            .unwrap()
            .insert(key.clone(), stored.clone());
        assert!(matches!(
            matrix_exchange::refresh_with_gate(true, &request, &runtime, &store),
            Err("matrix_protocol")
        ));
        assert_eq!(runtime.posts.get() - posts_before, 0);
        assert_eq!(runner.values.lock().unwrap()[&key], stored);
    }
    runner.values.lock().unwrap().insert(key, raw);
    assert!(matches!(
        matrix_exchange::refresh_with_gate(true, &request, &runtime, &store),
        Ok(Outcome::Ready(_))
    ));
    assert_eq!(runtime.ids.get(), 1);
    let loaded = store.load(EXCHANGE_ISSUER).unwrap().unwrap();
    let session = loaded
        .session("chat.example.org", "@alice:chat.example.org")
        .unwrap();
    assert_eq!(
        session.homeserver_origin(),
        Some("https://matrix-a.chat.example.org")
    );
    assert_eq!(
        session.access_token().expose_for_keychain_write(),
        "rotated_access_fixture_0123456789"
    );
    assert_eq!(
        session.refresh_token().expose_for_keychain_write(),
        "rotated_refresh_fixture_0123456789"
    );
    assert_eq!(loaded.installation_id(), entry.installation_id());
    for status in [401, 403] {
        runtime.statuses.borrow_mut().extend([status, 200]);
        runtime.bodies.borrow_mut().extend(["{}".into(), r#"{"user_id":"@alice:chat.example.org","device_id":"KDRAAAAAAAAAAAAAAAAAAAAAAAAAA","access_token":"access_fixture_0123456789","refresh_token":"refresh_fixture_0123456789","expires_in_ms":300000}"#.into()]);
        assert!(matches!(
            matrix_exchange::refresh_with_gate(true, &request, &runtime, &store),
            Ok(Outcome::Ready(_))
        ));
    }
    assert_eq!(runtime.ids.get(), 3);
    for missing_issuer in [false, true] {
        if missing_issuer {
            store.delete_issuer(EXCHANGE_ISSUER).unwrap();
            // No old installation should be required by the fixture when a new one is created.
            runtime.installation.clear();
        } else {
            store
                .delete_session(
                    EXCHANGE_ISSUER,
                    "chat.example.org",
                    "@alice:chat.example.org",
                )
                .unwrap();
        }
        runtime.statuses.borrow_mut().push(200);
        runtime.bodies.borrow_mut().push(r#"{"user_id":"@alice:chat.example.org","device_id":"KDRAAAAAAAAAAAAAAAAAAAAAAAAAA","access_token":"access_fixture_0123456789","refresh_token":"refresh_fixture_0123456789","expires_in_ms":300000}"#.into());
        assert!(matches!(
            matrix_exchange::refresh_with_gate(true, &request, &runtime, &store),
            Ok(Outcome::Ready(_))
        ));
    }
    assert_eq!(runtime.ids.get(), 5);
}

#[test]
fn issuer_refusal_survives_a_failed_seal_and_restart_without_blocking_another_realm() {
    use crate::keychain::IntentBinding;
    const OTHER: &str = "https://auth.example.org/realms/beta";
    let runner = Arc::new(LocalExchangeRunner::default());
    let reopen = || local_exchange_store(OsKeychainPlatform::LinuxSecretTool, None, runner.clone());
    let store = reopen();
    let original = store.ensure_issuer(EXCHANGE_ISSUER).unwrap();
    let other = store.ensure_issuer(OTHER).unwrap();
    store
        .store_session(
            EXCHANGE_ISSUER,
            exchange_session(original.installation_id(), "@alice:chat.example.org"),
        )
        .unwrap();
    store
        .store_session(
            OTHER,
            exchange_session(other.installation_id(), "@bob:chat.example.org"),
        )
        .unwrap();
    let binding = IntentBinding {
        subject: "bob".into(),
        server: "chat.example.org".into(),
        origin: "https://chat.example.org".into(),
        tenant_id: None,
        fallback_device: None,
    };
    let failed_account = runner
        .values
        .lock()
        .unwrap()
        .iter()
        .find_map(|(key, value)| {
            std::str::from_utf8(value)
                .unwrap()
                .contains(EXCHANGE_ISSUER)
                .then(|| key.clone())
        })
        .unwrap();
    *runner.fail_account.lock().unwrap() = Some(failed_account);
    assert_eq!(
        store.seal_sign_out(EXCHANGE_ISSUER).unwrap_err(),
        KeychainError::BackendFailure
    );
    assert!(reopen().blocked(EXCHANGE_ISSUER).unwrap());
    assert!(!reopen().blocked(OTHER).unwrap());
    assert!(reopen()
        .admit(OTHER, other.installation_id(), &binding)
        .unwrap());
    assert!(reopen()
        .admit(EXCHANGE_ISSUER, original.installation_id(), &binding)
        .is_err());
    *runner.fail_account.lock().unwrap() = None;

    let resumed = reopen();
    assert!(resumed.seal_sign_out(EXCHANGE_ISSUER).unwrap());
    let sealed = resumed.load(EXCHANGE_ISSUER).unwrap().unwrap();
    assert!(sealed.sessions().is_empty());
    assert_eq!(sealed.installation_id(), original.installation_id());
    assert_eq!(sealed.intents().len(), 1);
    assert_eq!(sealed.intents()[0].binding.subject, "alice");
    assert!(sealed.intents()[0].access().is_some());
    assert!(sealed.intents()[0].refresh().is_none());
    assert!(resumed.finish_sign_out(EXCHANGE_ISSUER).is_err());
    assert!(resumed.blocked(EXCHANGE_ISSUER).unwrap());

    resumed
        .update_intent(
            EXCHANGE_ISSUER,
            sealed.installation_id(),
            &sealed.intents()[0].binding,
            None,
        )
        .unwrap();
    assert!(resumed.finish_sign_out(EXCHANGE_ISSUER).is_err());
    resumed.finish_oidc_retirement(EXCHANGE_ISSUER).unwrap();
    resumed.finish_sign_out(EXCHANGE_ISSUER).unwrap();
    let replacement = reopen().ensure_issuer(EXCHANGE_ISSUER).unwrap();
    assert_ne!(replacement.installation_id(), original.installation_id());
    assert_eq!(
        reopen().load(OTHER).unwrap().unwrap().installation_id(),
        other.installation_id()
    );
}

#[test]
fn a_full_legacy_issuer_index_can_seal_without_growing() {
    let runner = Arc::new(LocalExchangeRunner::default());
    let local = local_exchange_backend(OsKeychainPlatform::LinuxSecretTool, None, runner.clone());
    let store = local_exchange_store(OsKeychainPlatform::LinuxSecretTool, None, runner);
    let owner = local.machine_fingerprint().unwrap();
    let issuers: BTreeMap<_, _> = (0..32)
        .map(|team| {
            (
                format!("https://auth.kodera.io/realms/team-{team:02}"),
                false,
            )
        })
        .collect();
    let issuer = issuers.first_key_value().unwrap().0;
    store.ensure_issuer(issuer).unwrap();
    let legacy =
        serde_json::to_vec(&serde_json::json!({"owner":owner, "issuers":issuers})).unwrap();
    assert!(legacy.len() > 1540);
    local.write(EXCHANGE_INDEX_KEY, &owner, &legacy).unwrap();

    assert!(store.seal_sign_out(issuer).unwrap());
    assert!(store.oidc_retire_pending(issuer).unwrap());
    let compact = local.read(EXCHANGE_INDEX_KEY, &owner).unwrap().unwrap();
    assert_eq!(compact.len(), legacy.len() - 4 * issuers.len());
    let index: serde_json::Value = serde_json::from_slice(&compact).unwrap();
    for realm in issuers.keys() {
        assert_eq!(index["issuers"][realm], if realm == issuer { 7 } else { 0 });
    }
}

#[test]
fn issuer_index_reads_legacy_statuses_and_rejects_noncanonical_bits() {
    let runner = Arc::new(LocalExchangeRunner::default());
    let local = local_exchange_backend(OsKeychainPlatform::LinuxSecretTool, None, runner.clone());
    let store = local_exchange_store(OsKeychainPlatform::LinuxSecretTool, None, runner);
    let owner = local.machine_fingerprint().unwrap();
    let write = |status| {
        let raw = serde_json::json!({"owner":owner, "issuers":{(EXCHANGE_ISSUER):status}});
        local
            .write(EXCHANGE_INDEX_KEY, &owner, raw.to_string().as_bytes())
            .unwrap();
    };
    for (status, blocked, retire_pending) in [
        (serde_json::json!(false), false, false),
        (serde_json::json!(true), true, true),
        (serde_json::json!(0), false, false),
        (serde_json::json!(1), true, false),
        (serde_json::json!(3), true, false),
        (serde_json::json!(5), true, true),
        (serde_json::json!(7), true, true),
        (
            serde_json::json!({"seal_required":false, "oidc_retire_pending":true}),
            true,
            true,
        ),
    ] {
        write(status);
        assert_eq!(store.blocked(EXCHANGE_ISSUER).unwrap(), blocked);
        assert_eq!(
            store.oidc_retire_pending(EXCHANGE_ISSUER).unwrap(),
            retire_pending
        );
    }
    for status in [2, 4, 6, 8, 255, 256, -1] {
        write(serde_json::json!(status));
        assert_eq!(
            store.oidc_retire_pending(EXCHANGE_ISSUER),
            Err(KeychainError::BackendFailure)
        );
    }
}

#[test]
fn sign_out_progress_leaves_near_capacity_sealed_entries_byte_for_byte_unchanged() {
    let runner = Arc::new(LocalExchangeRunner::default());
    let local = local_exchange_backend(OsKeychainPlatform::LinuxSecretTool, None, runner.clone());
    let reopen = || local_exchange_store(OsKeychainPlatform::LinuxSecretTool, None, runner.clone());
    let fingerprint = local.machine_fingerprint().unwrap();
    let sidecar = format!("kodera:desktop:exchange-signout-cooldown:v1:{EXCHANGE_ISSUER}");
    let binding = IntentBinding {
        subject: "alice".into(),
        server: "chat.example.org".into(),
        origin: "https://api.chat.example.org".into(),
        tenant_id: Some(ORG.into()),
        fallback_device: None,
    };
    for (access_len, entry_len) in [(1219, 1585), (1229, 1595)] {
        let store = reopen();
        let entry = store.ensure_issuer(EXCHANGE_ISSUER).unwrap();
        let id = entry.installation_id();
        let access = "x".repeat(access_len);
        store.admit(EXCHANGE_ISSUER, id, &binding).unwrap();
        store
            .finish_attempt(EXCHANGE_ISSUER, &binding, false, Some(&access))
            .unwrap();
        store.seal_sign_out(EXCHANGE_ISSUER).unwrap();
        let sealed = local.read(EXCHANGE_ISSUER, &fingerprint).unwrap().unwrap();
        assert_eq!(sealed.len(), entry_len);
        for (state, deadline) in [
            (ReplayState::SignOut, u64::MAX - 2),
            (ReplayState::RetryAfter(u64::MAX - 1), 0),
            (ReplayState::Logout, 0),
            (ReplayState::Logout, u64::MAX),
        ] {
            reopen()
                .update_intent(EXCHANGE_ISSUER, id, &binding, Some((state, deadline)))
                .unwrap();
            let latest = reopen().load(EXCHANGE_ISSUER).unwrap().unwrap();
            let intent = &latest.intents()[0];
            assert!(intent.state == state);
            assert_eq!(intent.retry_not_before, deadline);
            assert_eq!(intent.access(), Some(access.as_str()));
            let raw = local.read(EXCHANGE_ISSUER, &fingerprint).unwrap().unwrap();
            assert!(raw.as_slice() == sealed.as_slice());
        }
        assert!(local.read(&sidecar, &fingerprint).unwrap().is_some());
        reopen()
            .update_intent(EXCHANGE_ISSUER, id, &binding, None)
            .unwrap();
        assert!(local.read(&sidecar, &fingerprint).unwrap().is_none());
        reopen().finish_oidc_retirement(EXCHANGE_ISSUER).unwrap();
        reopen().finish_sign_out(EXCHANGE_ISSUER).unwrap();
        assert!(reopen().load(EXCHANGE_ISSUER).unwrap().is_none());
    }
}

#[test]
fn sign_out_progress_merges_legacy_deadlines_and_finishes_after_interrupted_cleanup() {
    let runner = Arc::new(LocalExchangeRunner::default());
    let local = local_exchange_backend(OsKeychainPlatform::LinuxSecretTool, None, runner.clone());
    let reopen = || local_exchange_store(OsKeychainPlatform::LinuxSecretTool, None, runner.clone());
    let fingerprint = local.machine_fingerprint().unwrap();
    let sidecar = format!("kodera:desktop:exchange-signout-cooldown:v1:{EXCHANGE_ISSUER}");
    let binding = IntentBinding {
        subject: "alice".into(),
        server: "chat.example.org".into(),
        origin: "https://api.chat.example.org".into(),
        tenant_id: None,
        fallback_device: None,
    };
    let store = reopen();
    let entry = store.ensure_issuer(EXCHANGE_ISSUER).unwrap();
    let id = entry.installation_id();
    store.admit(EXCHANGE_ISSUER, id, &binding).unwrap();
    store.seal_sign_out(EXCHANGE_ISSUER).unwrap();
    let raw = local.read(EXCHANGE_ISSUER, &fingerprint).unwrap().unwrap();
    let mut legacy: serde_json::Value = serde_json::from_slice(&raw).unwrap();
    legacy["admissions"][0]["r"] = serde_json::json!({"retry_after":340});
    legacy["admissions"][0]["retry_not_before"] = serde_json::json!(220);
    local
        .write(EXCHANGE_ISSUER, &fingerprint, legacy.to_string().as_bytes())
        .unwrap();

    for (step, cooldown, expected_step, expected_cooldown) in
        [(300, 240, 340, 240), (360, 200, 360, 220)]
    {
        store
            .update_intent(
                EXCHANGE_ISSUER,
                id,
                &binding,
                Some((ReplayState::RetryAfter(step), cooldown)),
            )
            .unwrap();
        let reopened = reopen().load(EXCHANGE_ISSUER).unwrap().unwrap();
        assert!(reopened.intents()[0].state == ReplayState::RetryAfter(expected_step));
        assert_eq!(reopened.intents()[0].retry_not_before, expected_cooldown);
    }

    let orphan = local.read(&sidecar, &fingerprint).unwrap().unwrap();
    store
        .update_intent(EXCHANGE_ISSUER, id, &binding, None)
        .unwrap();
    local.write(&sidecar, &fingerprint, &orphan).unwrap();
    store.finish_oidc_retirement(EXCHANGE_ISSUER).unwrap();
    reopen().finish_sign_out(EXCHANGE_ISSUER).unwrap();
    assert!(local.read(&sidecar, &fingerprint).unwrap().is_none());
}

#[test]
fn rotation_keeps_retired_admissions_bound_to_their_installations() {
    let (reopen, _) = test_exchange_store_fixture();
    let store = reopen();
    let original = store.ensure_issuer(EXCHANGE_ISSUER).unwrap();
    let binding = IntentBinding {
        subject: "alice".into(),
        server: "chat.example.org".into(),
        origin: "https://api.chat.example.org".into(),
        tenant_id: None,
        fallback_device: None,
    };
    assert!(store
        .admit(EXCHANGE_ISSUER, original.installation_id(), &binding)
        .unwrap());
    assert!(store.seal_sign_out(EXCHANGE_ISSUER).unwrap());
    let second = store.rotate_issuer(EXCHANGE_ISSUER).unwrap();
    let latest = store.rotate_issuer(EXCHANGE_ISSUER).unwrap();
    assert_ne!(original.installation_id(), second.installation_id());
    assert_ne!(second.installation_id(), latest.installation_id());
    assert!(reopen().blocked(EXCHANGE_ISSUER).unwrap());
    assert!(store
        .admit(EXCHANGE_ISSUER, latest.installation_id(), &binding)
        .is_err());
    assert!(store.oidc_retire_pending(EXCHANGE_ISSUER).unwrap());
    let intents: Vec<_> = latest.sign_out_intents().collect();
    assert_eq!(intents.len(), 1);
    assert_eq!(intents[0].0, original.installation_id());

    store.resume_sign_out(EXCHANGE_ISSUER).unwrap();
    store.finish_oidc_retirement(EXCHANGE_ISSUER).unwrap();
    store
        .update_intent(EXCHANGE_ISSUER, original.installation_id(), &binding, None)
        .unwrap();
    store.finish_sign_out(EXCHANGE_ISSUER).unwrap();
    let reopened = reopen();
    assert!(!reopened.blocked(EXCHANGE_ISSUER).unwrap());
    assert_eq!(
        reopened
            .load(EXCHANGE_ISSUER)
            .unwrap()
            .unwrap()
            .installation_id(),
        latest.installation_id()
    );
    assert!(reopened
        .admit(EXCHANGE_ISSUER, latest.installation_id(), &binding)
        .unwrap());
}

#[test]
fn fallback_refresh_rotates_the_durable_access_used_for_offline_sign_out() {
    let store = test_exchange_store();
    let binding = IntentBinding {
        subject: "alice".into(),
        server: "chat.example.org".into(),
        origin: "https://api.chat.example.org".into(),
        tenant_id: None,
        fallback_device: Some("DESKTOP".into()),
    };
    let mut record = MatrixSignOutIntent::new(binding.clone(), ReplayState::Logout);
    record.set_access("fallback_access_fixture").unwrap();
    record.set_refresh("fallback_refresh_fixture").unwrap();
    store.remember_fallback(EXCHANGE_ISSUER, record).unwrap();

    let mut record = store
        .load_fallback(EXCHANGE_ISSUER, &binding)
        .unwrap()
        .unwrap();
    record.set_access("fallback_access_successor").unwrap();
    store.remember_fallback(EXCHANGE_ISSUER, record).unwrap();
    store.seal_sign_out(EXCHANGE_ISSUER).unwrap();
    assert!(store
        .load_fallback(EXCHANGE_ISSUER, &binding)
        .unwrap()
        .is_none());
    let sealed = store.load(EXCHANGE_ISSUER).unwrap().unwrap();
    assert!(sealed.intents()[0].state == ReplayState::Logout);
    assert_eq!(
        sealed.intents()[0].access(),
        Some("fallback_access_successor")
    );
    assert!(sealed.intents()[0].refresh().is_none());
}
