//! System HTTPS transport with no executable lookup or ambient curl configuration.

use std::process::Command;

pub(crate) fn command() -> Command {
    #[cfg(not(target_os = "windows"))]
    let mut command = sanitized_command("/usr/bin/curl");
    #[cfg(target_os = "windows")]
    let mut command = windows_command();

    // --disable must be the first argument so curl never reads a user configuration file.
    command.args([
        "--disable",
        "--silent",
        "--show-error",
        "--globoff",
        "--noproxy",
        "*",
        "--proto",
        "=https",
        "--tlsv1.2",
        "--connect-timeout",
        "5",
        "--max-redirs",
        "0",
    ]);
    command
}

fn sanitized_command(program: impl AsRef<std::ffi::OsStr>) -> Command {
    let mut command = Command::new(program);
    command.env_clear();
    command
}

#[cfg(any(target_os = "windows", test))]
fn windows_command() -> Command {
    // Pin both the executable and its minimal environment; never trust the parent SystemRoot.
    let mut command = sanitized_command(r"C:\Windows\System32\curl.exe");
    command
        .env("SYSTEMROOT", r"C:\Windows")
        .env("SystemDrive", "C:");
    command
}

#[cfg(test)]
pub(crate) fn assert_hardened(command: &Command) {
    #[cfg(not(target_os = "windows"))]
    {
        assert_eq!(command.get_program(), "/usr/bin/curl");
        assert_eq!(command.get_envs().count(), 0);
    }
    #[cfg(target_os = "windows")]
    {
        assert_eq!(command.get_program(), r"C:\Windows\System32\curl.exe");
        let environment: Vec<_> = command.get_envs().collect();
        assert_eq!(environment.len(), 2);
        assert!(environment.contains(&("SYSTEMROOT".as_ref(), Some(r"C:\Windows".as_ref()))));
        assert!(environment.contains(&("SystemDrive".as_ref(), Some("C:".as_ref()))));
    }
    for name in [
        "PATH",
        "HTTPS_PROXY",
        "HTTP_PROXY",
        "ALL_PROXY",
        "NO_PROXY",
        "CURL_CA_BUNDLE",
        "CURL_HOME",
        "SSL_CERT_FILE",
        "LD_PRELOAD",
        "DYLD_INSERT_LIBRARIES",
    ] {
        assert!(!command
            .get_envs()
            .any(|(key, _)| key.eq_ignore_ascii_case(name)));
    }
    let args: Vec<_> = command
        .get_args()
        .map(|arg| arg.to_str().unwrap())
        .collect();
    assert_eq!(args.first(), Some(&"--disable"));
    for flag in [
        "--noproxy",
        "--proto",
        "--max-redirs",
        "--connect-timeout",
        "--disable",
    ] {
        assert_eq!(
            args.iter()
                .filter(|arg| arg.split('=').next() == Some(flag))
                .count(),
            1,
            "expected exactly one {flag}"
        );
    }
    for arg in &args {
        let flag = arg.split('=').next().unwrap();
        assert!(
            !matches!(
                flag,
                "-L" | "--location"
                    | "--location-trusted"
                    | "-k"
                    | "--insecure"
                    | "-x"
                    | "--proxy"
                    | "--preproxy"
                    | "--socks4"
                    | "--socks4a"
                    | "--socks5"
                    | "--socks5-hostname"
                    | "--cacert"
                    | "--capath"
                    | "--proxy-cacert"
                    | "--netrc"
                    | "--netrc-file"
                    | "--netrc-optional"
                    | "-K"
                    | "--proto-redir"
                    | "--proto-default"
            ),
            "weakening flag {arg}"
        );
    }
    for (index, arg) in args.iter().enumerate() {
        if arg.split('=').next() == Some("--config") {
            assert_eq!(
                *arg, "--config",
                "config must use a separate stdin argument"
            );
            assert_eq!(args.get(index + 1), Some(&"-"), "config must use stdin");
        }
    }
    for flag in ["--silent", "--show-error", "--globoff", "--tlsv1.2"] {
        assert!(args.contains(&flag), "missing {flag}");
    }
    for pair in [
        ["--noproxy", "*"],
        ["--proto", "=https"],
        ["--connect-timeout", "5"],
        ["--max-redirs", "0"],
    ] {
        assert!(args.windows(2).any(|args| args == pair), "missing {pair:?}");
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn system_transport_has_hardened_defaults() {
        assert_hardened(&command());
    }

    #[test]
    fn windows_transport_has_pinned_path_and_minimal_environment() {
        let command = windows_command();
        assert_eq!(command.get_program(), r"C:\Windows\System32\curl.exe");
        let environment: Vec<_> = command.get_envs().collect();
        assert_eq!(environment.len(), 2);
        assert!(environment.contains(&("SYSTEMROOT".as_ref(), Some(r"C:\Windows".as_ref()))));
        assert!(environment.contains(&("SystemDrive".as_ref(), Some("C:".as_ref()))));
    }

    #[test]
    fn windows_transport_ignores_parent_system_root() {
        // Override only a child environment, keeping parallel tests free of global mutations.
        let output = Command::new(std::env::current_exe().unwrap())
            .args([
                "--exact",
                "system_curl::tests::windows_transport_has_pinned_path_and_minimal_environment",
            ])
            .env("SystemRoot", r"D:\untrusted")
            .env("SystemDrive", "D:")
            .output()
            .unwrap();
        assert!(output.status.success(), "{output:?}");
        assert!(String::from_utf8_lossy(&output.stdout).contains("1 passed"));
    }

    #[test]
    fn hardened_assertion_rejects_duplicate_flags() {
        for flag in [
            "--noproxy",
            "--proto",
            "--max-redirs",
            "--connect-timeout",
            "--disable",
        ] {
            for duplicate in [flag.to_owned(), format!("{flag}=override")] {
                assert!(std::panic::catch_unwind(|| {
                    let mut command = command();
                    command.arg(&duplicate);
                    assert_hardened(&command);
                })
                .is_err());
            }
        }
    }

    #[test]
    fn hardened_assertion_rejects_weakening_flags_and_file_config() {
        for flag in [
            "-L",
            "--location",
            "--location-trusted",
            "-k",
            "--insecure",
            "-x",
            "--proxy",
            "--preproxy",
            "--socks4",
            "--socks4a",
            "--socks5",
            "--socks5-hostname",
            "--cacert",
            "--capath",
            "--proxy-cacert",
            "--netrc",
            "--netrc-file",
            "--netrc-optional",
            "-K",
            "--proto-redir",
            "--proto-default",
            "--proxy=http://proxy.example.org",
            "--proto-redir=all",
            "--config=config.txt",
            "--config=-",
            "--config",
        ] {
            assert!(std::panic::catch_unwind(|| {
                let mut command = command();
                command.arg(flag);
                assert_hardened(&command);
            })
            .is_err());
        }
        assert!(std::panic::catch_unwind(|| {
            let mut file_config = command();
            file_config.args(["--config", "config.txt"]);
            assert_hardened(&file_config);
        })
        .is_err());
        let mut stdin_config = command();
        stdin_config.args(["--config", "-"]);
        assert_hardened(&stdin_config);
    }

    #[test]
    #[cfg(unix)]
    fn child_really_has_an_empty_environment() {
        // Inspect a spawned process too: get_envs cannot detect missing env_clear.
        let output = sanitized_command("/usr/bin/env").output().unwrap();
        assert!(output.status.success());
        assert!(output.stdout.is_empty());
        let mut curl = command();
        curl.arg("--version");
        assert!(curl.output().unwrap().status.success());
    }
}
