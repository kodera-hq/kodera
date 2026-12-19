//! Signed macOS updates. Trust configuration is fixed at build time; WebView input never
//! selects a feed, key, archive, destination or helper command. Unconfigured builds fail closed.
use ed25519_dalek::{Signature, VerifyingKey};
#[cfg(target_os = "macos")]
use std::path::Path;
use std::path::PathBuf;

const MAX_MANIFEST_BYTES: usize = 16 * 1024;
#[cfg(target_os = "macos")]
const MAX_ARCHIVE_BYTES: u64 = 512 * 1024 * 1024;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Manifest {
    pub version: String,
    pub url: String,
    pub digest: [u8; 32],
}

fn hex<const N: usize>(raw: &str) -> Result<[u8; N], &'static str> {
    if raw.len() != N * 2
        || !raw
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
    {
        return Err("update_invalid_hex");
    }
    let mut out = [0; N];
    for (i, byte) in out.iter_mut().enumerate() {
        *byte = u8::from_str_radix(&raw[i * 2..i * 2 + 2], 16).map_err(|_| "update_invalid_hex")?;
    }
    Ok(out)
}

fn version(raw: &str) -> Result<[u32; 3], &'static str> {
    let pieces: Vec<_> = raw.split('.').collect();
    if pieces.len() != 3 {
        return Err("update_invalid_version");
    }
    let mut out = [0; 3];
    for (i, piece) in pieces.iter().enumerate() {
        if piece.is_empty()
            || (piece.len() > 1 && piece.starts_with('0'))
            || !piece.bytes().all(|c| c.is_ascii_digit())
        {
            return Err("update_invalid_version");
        }
        out[i] = piece.parse().map_err(|_| "update_invalid_version")?;
    }
    Ok(out)
}

#[cfg(any(target_os = "macos", test))]
const APPLE_TEAM_DESIGNATED_REQUIREMENT: &str =
    r#"=anchor apple generic and certificate leaf[subject.OU] = "UF5852SF57""#;

fn url_host(raw: &str) -> Option<&str> {
    let rest = raw.strip_prefix("https://")?;
    let (host, path) = rest.split_once('/')?;
    if host.is_empty()
        || !host
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'.' || b == b'-')
        || host.starts_with('.')
        || host.ends_with('.')
        || host.contains("..")
        || !host.contains('.')
        || host.parse::<std::net::IpAddr>().is_ok()
        || path.is_empty()
        || raw.contains("..")
        || !raw
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"-._~/".contains(&b) || b == b':')
    {
        return None;
    }
    let labels: Vec<&str> = host.split('.').collect();
    if labels
        .iter()
        .any(|label| label.is_empty() || label.starts_with('-') || label.ends_with('-'))
    {
        return None;
    }
    // Require the final DNS label to contain an ASCII letter so numeric/hex/octal IPv4 literals
    // (such as 127.0.0.1, 0177.0.0.1, or 0x7f.0.0.1) are never admitted as update hosts.
    let tld = labels.last().copied()?;
    if !tld.bytes().any(|b| b.is_ascii_alphabetic()) {
        return None;
    }
    Some(host)
}

fn admitted_url(raw: &str) -> bool {
    url_host(raw).is_some()
}

#[cfg(any(target_os = "macos", test))]
fn same_update_origin(feed_url: &str, archive_url: &str) -> bool {
    match (url_host(feed_url), url_host(archive_url)) {
        (Some(feed_host), Some(archive_host)) => feed_host.eq_ignore_ascii_case(archive_host),
        _ => false,
    }
}

#[cfg(any(target_os = "macos", test))]
fn codesign_verify_args(path: &std::path::Path) -> [&std::ffi::OsStr; 6] {
    [
        "--verify".as_ref(),
        "--deep".as_ref(),
        "--strict".as_ref(),
        "-R".as_ref(),
        APPLE_TEAM_DESIGNATED_REQUIREMENT.as_ref(),
        path.as_os_str(),
    ]
}

/// Verify exact manifest bytes before parsing any field. Detached signature and trust key
/// are lowercase hex. No unsigned, checksum-only, downgrade or platform-mismatched update.
pub fn verify_manifest(
    raw: &[u8],
    signature_hex: &str,
    public_key_hex: &str,
    current: &str,
    now: u64,
) -> Result<Manifest, &'static str> {
    if raw.is_empty() || raw.len() > MAX_MANIFEST_BYTES {
        return Err("update_manifest_bounds");
    }
    let key = VerifyingKey::from_bytes(&hex(public_key_hex)?).map_err(|_| "update_invalid_key")?;
    let signature = Signature::from_bytes(&hex(signature_hex.trim())?);
    key.verify_strict(raw, &signature)
        .map_err(|_| "update_invalid_signature")?;
    let doc: serde_json::Value =
        serde_json::from_slice(raw).map_err(|_| "update_invalid_manifest")?;
    let obj = doc.as_object().ok_or("update_invalid_manifest")?;
    let expected = ["version", "platform", "url", "sha256", "expires_at"];
    if obj.len() != expected.len() || expected.iter().any(|k| !obj.contains_key(*k)) {
        return Err("update_invalid_manifest");
    }
    let get = |key| {
        doc.get(key)
            .and_then(serde_json::Value::as_str)
            .ok_or("update_invalid_manifest")
    };
    let next = get("version")?;
    if version(next)? <= version(current)? {
        return Err("update_version_not_newer");
    }
    if get("platform")? != "macos-universal" {
        return Err("update_wrong_platform");
    }
    let expires = doc["expires_at"].as_u64().ok_or("update_invalid_expiry")?;
    if expires <= now || expires > now.saturating_add(30 * 86400) {
        return Err("update_expired");
    }
    let url = get("url")?;
    if !admitted_url(url) || !url.ends_with(".app.tar.gz") {
        return Err("update_untrusted_url");
    }
    Ok(Manifest {
        version: next.to_owned(),
        url: url.to_owned(),
        digest: hex(get("sha256")?)?,
    })
}

#[cfg(any(target_os = "macos", test))]
fn validate_archive_listing(names: &str, detail: &str) -> Result<(), &'static str> {
    let expanded = detail.lines().try_fold(0u64, |sum, line| {
        let size = line
            .split_whitespace()
            .nth(4)
            .and_then(|v| v.parse::<u64>().ok())
            .ok_or("update_unsafe_archive")?;
        sum.checked_add(size)
            .filter(|total| *total <= 1024 * 1024 * 1024)
            .ok_or("update_archive_bounds")
    })?;
    if expanded == 0
        || names.lines().count() > 20000
        || names.lines().any(|p| {
            !(p == "Kodera.app/" || p.starts_with("Kodera.app/"))
                || p.split('/').any(|c| c == ".." || c == ".")
                || p.contains('\\')
                || p.len() > 1024
                || p.chars().any(char::is_control)
        })
        || detail
            .lines()
            .any(|p| !p.starts_with('-') && !p.starts_with('d'))
    {
        return Err("update_unsafe_archive");
    }
    Ok(())
}

#[cfg(any(target_os = "macos", test))]
fn copy_download(
    input: impl std::io::Read,
    output: &mut impl std::io::Write,
    limit: u64,
) -> Result<(), &'static str> {
    let bound = limit.checked_add(1).ok_or("update_download_bounds")?;
    let mut bounded = std::io::Read::take(input, bound);
    let count = std::io::copy(&mut bounded, output).map_err(|_| "update_download_failed")?;
    if count > limit {
        return Err("update_download_bounds");
    }
    Ok(())
}

// Parse only the bounded universal-binary header. Client machines do not need lipo or
// Xcode command-line tools, and malformed slice bounds never authorize an update.
#[cfg(any(target_os = "macos", test))]
fn verify_universal_macho(header: &[u8], file_len: u64) -> Result<(), &'static str> {
    if header.len() < 8 {
        return Err("update_invalid_architecture");
    }
    let magic = u32::from_be_bytes(header[..4].try_into().expect("bounded magic"));
    let (wide, little) = match magic {
        0xcafebabe => (false, false),
        0xbebafeca => (false, true),
        0xcafebabf => (true, false),
        0xbfbafeca => (true, true),
        _ => return Err("update_invalid_architecture"),
    };
    let read32 = |at| {
        let bytes = header[at..at + 4]
            .try_into()
            .expect("bounded architecture field");
        if little {
            u32::from_le_bytes(bytes)
        } else {
            u32::from_be_bytes(bytes)
        }
    };
    if read32(4) != 2 {
        return Err("update_invalid_architecture");
    }
    let stride = if wide { 32 } else { 20 };
    let header_len = 8 + 2 * stride;
    if header.len() < header_len {
        return Err("update_invalid_architecture");
    }
    let read64 = |at| {
        let bytes = header[at..at + 8]
            .try_into()
            .expect("bounded architecture field");
        if little {
            u64::from_le_bytes(bytes)
        } else {
            u64::from_be_bytes(bytes)
        }
    };
    let mut architectures = 0;
    let mut slices = [(0, 0); 2];
    for (i, slice) in slices.iter_mut().enumerate() {
        let at = 8 + i * stride;
        let bit = match read32(at) {
            0x01000007 => 1,
            0x0100000c => 2,
            _ => return Err("update_invalid_architecture"),
        };
        if architectures & bit != 0 {
            return Err("update_invalid_architecture");
        }
        architectures |= bit;
        let offset = if wide {
            read64(at + 8)
        } else {
            u64::from(read32(at + 8))
        };
        let size = if wide {
            read64(at + 16)
        } else {
            u64::from(read32(at + 12))
        };
        let end = offset
            .checked_add(size)
            .ok_or("update_invalid_architecture")?;
        if offset < header_len as u64 || size < 32 || end > file_len {
            return Err("update_invalid_architecture");
        }
        *slice = (offset, end);
    }
    if architectures != 3 || (slices[0].0 < slices[1].1 && slices[1].0 < slices[0].1) {
        return Err("update_invalid_architecture");
    }
    Ok(())
}

/// A ready value can only be constructed by native verification, never IPC deserialization.
#[derive(Debug)]
pub struct ReadyUpdate {
    pub version: String,
    stage: PathBuf,
    #[cfg(target_os = "macos")]
    archive_digest: [u8; 32],
    #[cfg(target_os = "macos")]
    installed_app: PathBuf,
}

impl Drop for ReadyUpdate {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.stage);
    }
}

/// Production check is intentionally unavailable without both immutable trust settings.
pub fn check() -> Result<ReadyUpdate, &'static str> {
    let feed = option_env!("KODERA_DESKTOP_UPDATE_FEED").ok_or("update_not_configured")?;
    let key = option_env!("KODERA_DESKTOP_UPDATE_PUBLIC_KEY").ok_or("update_not_configured")?;
    if !admitted_url(feed) || hex::<32>(key).is_err() {
        return Err("update_invalid_configuration");
    }
    #[cfg(target_os = "macos")]
    {
        macos::check(feed, key)
    }
    #[cfg(not(target_os = "macos"))]
    {
        Err("update_platform_unavailable")
    }
}

impl ReadyUpdate {
    /// Recheck the signed archive and native distribution signature before handing off.
    pub fn restart(self) -> Result<(), &'static str> {
        #[cfg(target_os = "macos")]
        {
            macos::restart(self)
        }
        #[cfg(not(target_os = "macos"))]
        {
            Err("update_platform_unavailable")
        }
    }
}

#[cfg(any(target_os = "macos", test))]
fn download_command(url: &str) -> std::process::Command {
    let mut command = crate::system_curl::command();
    command.args(["--fail", "--max-time", "180", "--", url]);
    command
}

#[cfg(target_os = "macos")]
mod macos {
    use super::*;
    use std::fs;
    use std::io::Read;
    use std::os::unix::fs::DirBuilderExt;
    use std::process::{Command, Stdio};
    fn run(bin: &str, args: &[&std::ffi::OsStr]) -> Result<Vec<u8>, &'static str> {
        let mut child = Command::new(bin)
            .args(args)
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()
            .map_err(|_| "update_command_failed")?;
        let mut bytes = Vec::new();
        let read = child
            .stdout
            .take()
            .ok_or("update_command_failed")?
            .take(4 * 1024 * 1024 + 1)
            .read_to_end(&mut bytes);
        if read.is_err() || bytes.len() > 4 * 1024 * 1024 {
            let _ = child.kill();
            let _ = child.wait();
            return Err("update_command_bounds");
        }
        if !child.wait().map_err(|_| "update_command_failed")?.success() {
            return Err("update_command_failed");
        }
        Ok(bytes)
    }

    fn download(url: &str, path: &Path, limit: u64) -> Result<(), &'static str> {
        // Bound streamed bytes independently of Content-Length and the platform curl version.
        // Redirects are refused, the user curl configuration is disabled, and TLS is mandatory.
        let mut child = download_command(url)
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()
            .map_err(|_| "update_download_failed")?;
        let copied: Result<(), &'static str> = (|| {
            let mut file = fs::OpenOptions::new()
                .write(true)
                .create_new(true)
                .open(path)
                .map_err(|_| "update_download_failed")?;
            let stream = child.stdout.take().ok_or("update_download_failed")?;
            copy_download(stream, &mut file, limit)?;
            Ok(())
        })();
        if copied.is_err() {
            let _ = child.kill();
        }
        let status = child.wait().map_err(|_| "update_download_failed")?;
        copied?;
        if !status.success() {
            return Err("update_download_failed");
        }
        Ok(())
    }

    fn signed_app(path: &Path) -> Result<(), &'static str> {
        let args = codesign_verify_args(path);
        run("/usr/bin/codesign", &args)?;
        run(
            "/usr/sbin/spctl",
            &[
                "--assess".as_ref(),
                "--type".as_ref(),
                "execute".as_ref(),
                path.as_os_str(),
            ],
        )?;
        Ok(())
    }
    fn extract(stage: &Path, expected_version: &str) -> Result<PathBuf, &'static str> {
        let archive = stage.join("update.app.tar.gz");
        let listing = run("/usr/bin/tar", &["-tzf".as_ref(), archive.as_os_str()])?;
        let types = run(
            "/usr/bin/tar",
            &[
                "--numeric-owner".as_ref(),
                "-tvzf".as_ref(),
                archive.as_os_str(),
            ],
        )?;
        let names = std::str::from_utf8(&listing).map_err(|_| "update_unsafe_archive")?;
        let detail = std::str::from_utf8(&types).map_err(|_| "update_unsafe_archive")?;
        validate_archive_listing(names, detail)?;
        let unpacked = stage.join("unpacked");
        let _ = fs::remove_dir_all(&unpacked);
        fs::create_dir(&unpacked).map_err(|_| "update_stage_failed")?;
        run(
            "/usr/bin/tar",
            &[
                "-xzf".as_ref(),
                archive.as_os_str(),
                "-C".as_ref(),
                unpacked.as_os_str(),
            ],
        )?;
        let app = unpacked.join("Kodera.app");
        signed_app(&app)?;
        let plist = app.join("Contents/Info.plist");
        for (field, expected) in [
            ("CFBundleIdentifier", crate::DESKTOP_APP_IDENTIFIER),
            ("CFBundleShortVersionString", expected_version),
        ] {
            let actual = run(
                "/usr/libexec/PlistBuddy",
                &[
                    "-c".as_ref(),
                    format!("Print:{field}").as_ref(),
                    plist.as_os_str(),
                ],
            )?;
            if std::str::from_utf8(&actual)
                .map_err(|_| "update_bundle_mismatch")?
                .trim()
                != expected
            {
                return Err("update_bundle_mismatch");
            }
        }
        let exe = app.join("Contents/MacOS/kodera-desktop");
        let binary = fs::File::open(exe).map_err(|_| "update_invalid_architecture")?;
        let size = binary
            .metadata()
            .map_err(|_| "update_invalid_architecture")?
            .len();
        let mut header = Vec::new();
        binary
            .take(72)
            .read_to_end(&mut header)
            .map_err(|_| "update_invalid_architecture")?;
        verify_universal_macho(&header, size)?;
        Ok(app)
    }
    pub(super) fn check(feed: &str, key: &str) -> Result<ReadyUpdate, &'static str> {
        let exe = std::env::current_exe().map_err(|_| "update_not_installed")?;
        let app = exe
            .parent()
            .and_then(Path::parent)
            .and_then(Path::parent)
            .ok_or("update_not_installed")?;
        if app.extension().and_then(|e| e.to_str()) != Some("app")
            || !app.join("Contents/Info.plist").is_file()
        {
            return Err("update_not_installed");
        }
        signed_app(app)?;
        // Stage beside the installed app to guarantee same-volume atomic rename and to prove
        // write access before offering Restart. No privilege escalation or admin prompt.
        let mut random = [0; 16];
        getrandom::fill(&mut random).map_err(|_| "update_entropy_failed")?;
        let suffix: String = random.iter().map(|v| format!("{v:02x}")).collect();
        let stage = app
            .parent()
            .ok_or("update_not_installed")?
            .join(format!(".kodera-update-{suffix}"));
        fs::DirBuilder::new()
            .mode(0o700)
            .create(&stage)
            .map_err(|_| "update_stage_failed")?;
        let mut ready = ReadyUpdate {
            version: String::new(),
            stage,
            archive_digest: [0; 32],
            installed_app: app.to_owned(),
        };
        let manifest_path = ready.stage.join("manifest.json");
        let signature_path = ready.stage.join("manifest.sig");
        download(feed, &manifest_path, MAX_MANIFEST_BYTES as u64)?;
        download(&format!("{feed}.sig"), &signature_path, 256)?;
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_err(|_| "update_invalid_clock")?
            .as_secs();
        let manifest = verify_manifest(
            &fs::read(manifest_path).map_err(|_| "update_manifest_missing")?,
            &fs::read_to_string(signature_path).map_err(|_| "update_signature_missing")?,
            key,
            crate::DESKTOP_APP_VERSION,
            now,
        )?;
        if !same_update_origin(feed, &manifest.url) {
            return Err("update_untrusted_url");
        }
        let archive = ready.stage.join("update.app.tar.gz");
        download(&manifest.url, &archive, MAX_ARCHIVE_BYTES)?;
        if kodera_rs::sha256(&fs::read(&archive).map_err(|_| "update_archive_missing")?)
            != manifest.digest
        {
            return Err("update_hash_mismatch");
        }
        extract(&ready.stage, &manifest.version)?;
        ready.version = manifest.version;
        ready.archive_digest = manifest.digest;
        Ok(ready)
    }
    pub(super) fn restart(ready: ReadyUpdate) -> Result<(), &'static str> {
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_err(|_| "update_invalid_clock")?
            .as_secs();
        let feed = option_env!("KODERA_DESKTOP_UPDATE_FEED").ok_or("update_not_configured")?;
        let manifest = verify_manifest(
            &fs::read(ready.stage.join("manifest.json")).map_err(|_| "update_manifest_missing")?,
            &fs::read_to_string(ready.stage.join("manifest.sig"))
                .map_err(|_| "update_signature_missing")?,
            option_env!("KODERA_DESKTOP_UPDATE_PUBLIC_KEY").ok_or("update_not_configured")?,
            crate::DESKTOP_APP_VERSION,
            now,
        )?;
        if !same_update_origin(feed, &manifest.url) {
            return Err("update_untrusted_url");
        }
        if manifest.version != ready.version || manifest.digest != ready.archive_digest {
            return Err("update_manifest_changed");
        }
        if kodera_rs::sha256(
            &fs::read(ready.stage.join("update.app.tar.gz"))
                .map_err(|_| "update_archive_missing")?,
        ) != ready.archive_digest
        {
            return Err("update_hash_mismatch");
        }
        let app = extract(&ready.stage, &manifest.version)?;
        let helper = ready.stage.join("restart.sh");
        fs::write(&helper, include_str!("../assets/restart-update.sh"))
            .map_err(|_| "update_helper_failed")?;
        // The fixed script receives paths solely as positional arguments, never executable text.
        Command::new("/bin/sh")
            .arg(&helper)
            .arg(std::process::id().to_string())
            .arg(&ready.installed_app)
            .arg(&app)
            .arg(&ready.stage)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .map_err(|_| "update_helper_failed")?;
        // Ownership transfers to the helper, which removes staging after replacement/rollback.
        std::mem::forget(ready);
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use ed25519_dalek::{Signer, SigningKey};

    #[test]
    fn update_download_uses_hardened_system_curl() {
        let command = download_command("https://releases.example.org/Kodera.app.tar.gz");
        crate::system_curl::assert_hardened(&command);
        let args: Vec<_> = command
            .get_args()
            .map(|arg| arg.to_str().unwrap())
            .collect();
        assert!(args.contains(&"--fail"));
        assert!(args.windows(2).any(|args| args == ["--max-time", "180"]));
        assert_eq!(
            &args[args.len() - 2..],
            ["--", "https://releases.example.org/Kodera.app.tar.gz"]
        );
        let leading_dash = download_command("-untrusted-url");
        let args: Vec<_> = leading_dash
            .get_args()
            .map(|arg| arg.to_str().unwrap())
            .collect();
        assert_eq!(&args[args.len() - 2..], ["--", "-untrusted-url"]);
    }
    fn fixture() -> (Vec<u8>, String, String) {
        // Deterministic throwaway fixture key, never a release trust anchor.
        let key = SigningKey::from_bytes(&[23; 32]);
        let raw = br#"{"version":"0.1.1","platform":"macos-universal","url":"https://releases.example.org/Kodera.app.tar.gz","sha256":"0101010101010101010101010101010101010101010101010101010101010101","expires_at":2000}"#.to_vec();
        let encode = |bytes: &[u8]| bytes.iter().map(|v| format!("{v:02x}")).collect::<String>();
        let sig = encode(&key.sign(&raw).to_bytes());
        (raw, sig, encode(key.verifying_key().as_bytes()))
    }
    #[test]
    fn accepts_only_signed_fresh_newer_manifest() {
        let (raw, sig, key) = fixture();
        assert_eq!(
            verify_manifest(&raw, &sig, &key, "0.1.0", 1000)
                .unwrap()
                .version,
            "0.1.1"
        );
        assert!(verify_manifest(&raw, "", &key, "0.1.0", 1000).is_err());
        assert!(verify_manifest(&raw, &sig, &"00".repeat(32), "0.1.0", 1000).is_err());
        assert!(verify_manifest(&raw, &sig, &key, "0.1.1", 1000).is_err());
        assert!(verify_manifest(&raw, &sig, &key, "0.2.0", 1000).is_err());
        assert!(verify_manifest(&raw, &sig, &key, "0.1.0", 2000).is_err());
        let mut tampered = raw;
        tampered[15] ^= 1;
        assert!(verify_manifest(&tampered, &sig, &key, "0.1.0", 1000).is_err());
    }
    #[test]
    fn signed_malformed_platform_url_and_expiry_are_refused() {
        let (raw, _, key) = fixture();
        let signer = SigningKey::from_bytes(&[23; 32]);
        for (from, to) in [
            ("macos-universal", "linux-x86_64"),
            ("https://", "http://"),
            ("releases.example.org", "evil@releases.example.org"),
            ("0.1.1", "01.1.1"),
            ("2000", "99999999"),
            ("sha256", "digest"),
        ] {
            let altered = String::from_utf8(raw.clone()).unwrap().replace(from, to);
            let sig: String = signer
                .sign(altered.as_bytes())
                .to_bytes()
                .iter()
                .map(|v| format!("{v:02x}"))
                .collect();
            assert!(
                verify_manifest(altered.as_bytes(), &sig, &key, "0.1.0", 1000).is_err(),
                "accepted {to}"
            );
        }
    }
    #[test]
    fn archive_listing_refuses_links_traversal_and_expansion() {
        let valid = "-rw-r--r--  0 501 20 128 Nov 17 00:00 Kodera.app/Contents/Info.plist\n";
        assert!(validate_archive_listing("Kodera.app/Contents/Info.plist\n", valid).is_ok());
        for names in [
            "../outside",
            "Kodera.app/../outside",
            "/Kodera.app/Contents",
            "Kodera.app/./file",
            "Kodera.app/line\tfile",
        ] {
            assert!(validate_archive_listing(names, valid).is_err());
        }
        for detail in [
            "lrwxr-xr-x 0 501 20 128 Nov 17 00:00 link",
            "hrw-r--r-- 0 501 20 128 Nov 17 00:00 link",
            "-rw-r--r-- 0 501 20 9999999999 Nov 17 00:00 file",
        ] {
            assert!(validate_archive_listing("Kodera.app/Contents/file", detail).is_err());
        }
    }
    #[test]
    fn streamed_download_bound_does_not_trust_a_declared_length() {
        let mut output = Vec::new();
        assert_eq!(
            copy_download(std::io::repeat(1), &mut output, 8),
            Err("update_download_bounds")
        );
        assert_eq!(output.len(), 9);
        output.clear();
        assert!(copy_download(&b"complete"[..], &mut output, 8).is_ok());
        assert_eq!(output, b"complete");
    }
    #[test]
    fn universal_headers_bind_both_architectures_and_bounded_distinct_slices() {
        for (wide, little) in [(false, false), (false, true), (true, false), (true, true)] {
            let stride = if wide { 32 } else { 20 };
            let mut header = vec![0u8; 8 + 2 * stride];
            header[..4]
                .copy_from_slice(&(if wide { 0xcafebabfu32 } else { 0xcafebabeu32 }).to_be_bytes());
            if little {
                header[..4].reverse();
            }
            let put32 = |out: &mut [u8], at, value: u32| {
                out[at..at + 4].copy_from_slice(&if little {
                    value.to_le_bytes()
                } else {
                    value.to_be_bytes()
                })
            };
            put32(&mut header, 4, 2);
            for (i, cpu) in [0x01000007u32, 0x0100000cu32].into_iter().enumerate() {
                let at = 8 + i * stride;
                put32(&mut header, at, cpu);
                let offset = 4096 + i as u64 * 4096;
                if wide {
                    header[at + 8..at + 16].copy_from_slice(&if little {
                        offset.to_le_bytes()
                    } else {
                        offset.to_be_bytes()
                    });
                    header[at + 16..at + 24].copy_from_slice(&if little {
                        4096u64.to_le_bytes()
                    } else {
                        4096u64.to_be_bytes()
                    });
                } else {
                    put32(&mut header, at + 8, offset as u32);
                    put32(&mut header, at + 12, 4096);
                }
            }
            assert!(verify_universal_macho(&header, 12288).is_ok());
            assert!(verify_universal_macho(&header, 12000).is_err());
            assert!(verify_universal_macho(&header[..20], 12288).is_err());
            let mut duplicate = header.clone();
            put32(&mut duplicate, 8 + stride, 0x01000007);
            assert!(verify_universal_macho(&duplicate, 12288).is_err());
            let mut unknown = header.clone();
            put32(&mut unknown, 8, 7);
            assert!(verify_universal_macho(&unknown, 12288).is_err());
            if wide {
                let mut overflow = header.clone();
                overflow[16..24].copy_from_slice(&if little {
                    u64::MAX.to_le_bytes()
                } else {
                    u64::MAX.to_be_bytes()
                });
                assert!(verify_universal_macho(&overflow, u64::MAX).is_err());
            }
            let mut thin = header.clone();
            put32(&mut thin, 4, 1);
            assert!(verify_universal_macho(&thin, 12288).is_err());
            let mut overlap = header.clone();
            overlap[8 + stride + 8..8 + stride + 8 + if wide { 8 } else { 4 }]
                .copy_from_slice(&header[16..16 + if wide { 8 } else { 4 }]);
            assert!(verify_universal_macho(&overlap, 12288).is_err());
        }
        assert!(verify_universal_macho(&[], 0).is_err());
    }

    #[test]
    fn admitted_url_and_origin_reject_ip_literals_and_cross_origin_archives() {
        assert!(admitted_url(
            "https://releases.kodera.io/desktop/Kodera-0.2.0.app.tar.gz"
        ));
        for rejected in [
            "https://127.0.0.1/Kodera.app.tar.gz",
            "https://10.0.0.1/Kodera.app.tar.gz",
            "https://2130706433/Kodera.app.tar.gz",
            "https://0177.0.0.1/Kodera.app.tar.gz",
            "https://0x7f.0.0.1/Kodera.app.tar.gz",
            "https://localhost/Kodera.app.tar.gz",
            "https://-bad.kodera.io/Kodera.app.tar.gz",
            "https://bad-.kodera.io/Kodera.app.tar.gz",
        ] {
            assert!(!admitted_url(rejected), "expected rejection for {rejected}");
        }
        assert!(same_update_origin(
            "https://releases.kodera.io/desktop/manifest.json",
            "https://RELEASES.KODERA.IO/desktop/Kodera-0.2.0.app.tar.gz"
        ));
        assert!(!same_update_origin(
            "https://releases.kodera.io/desktop/manifest.json",
            "https://cdn.evil.example/Kodera-0.2.0.app.tar.gz"
        ));
        assert!(!same_update_origin(
            "https://releases.kodera.io/desktop/manifest.json",
            "https://127.0.0.1/Kodera-0.2.0.app.tar.gz"
        ));
    }

    #[test]
    fn codesign_verify_pins_apple_team_designated_requirement() {
        let path = std::path::Path::new("/tmp/Kodera.app");
        let args = codesign_verify_args(path);
        assert_eq!(args[0], "--verify");
        assert_eq!(args[1], "--deep");
        assert_eq!(args[2], "--strict");
        assert_eq!(args[3], "-R");
        assert_eq!(
            args[4],
            r#"=anchor apple generic and certificate leaf[subject.OU] = "UF5852SF57""#
        );
        assert_eq!(args[5], path.as_os_str());
    }

    #[cfg(target_os = "macos")]
    #[test]
    fn codesign_verify_accepts_inline_equals_requirement_and_rejects_foreign_signer() {
        let output = std::process::Command::new("/usr/bin/codesign")
            .args(codesign_verify_args(Path::new("/usr/bin/true")))
            .output()
            .expect("codesign must execute on macOS");
        assert!(
            !output.status.success(),
            "system binary /usr/bin/true must not satisfy Kodera Team ID UF5852SF57"
        );
        let stderr = String::from_utf8_lossy(&output.stderr);
        assert!(
            !stderr.contains("No such file or directory")
                && !stderr.contains("invalid requirement specification"),
            "codesign must parse inline '=' requirement rather than treating it as a file path: {stderr}"
        );
    }
}
