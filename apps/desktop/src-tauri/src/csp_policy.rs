//! Compile-time and runtime desktop Content Security Policy (`CSP`) invariant verifier for the
//! `tao`/`wry` Tauri-compatible desktop manifest (`tauri.conf.json`).
//!
//! Security invariants (`WEB-ADR-0012` + Desktop WebView hardening):
//! - `default-src` MUST be strictly `'self'`.
//! - `script-src` MUST be strictly `'self' 'wasm-unsafe-eval'` so the confidential device Web
//!   Worker can compile its bundled Rust/WASM module without permitting JavaScript `eval()`,
//!   `'unsafe-eval'`, or `'unsafe-inline'` scripts.
//! - Baseline static `connect-src` MUST admit only `'self'` plus explicit path-scoped `https://`
//!   and `wss://` origins on `kodera.io` (`https://api.kodera.io/api/v1/`,
//!   `https://auth.kodera.io/realms/`, `https://*.kodera.io/.well-known/matrix/client`,
//!   `https://*.kodera.io/_matrix/`, `https://*.kodera.io/_kodera/rooms/token`,
//!   `wss://*.kodera.io/rtc*`, `wss://*.kodera.io/documents/collab`). Bare wildcards (`*`,
//!   `https:`, `wss:`, `https://*.kodera.io`) and cleartext schemes (`http:`, `ws:`) fail closed.
//! - Self-Host Wizard deployments extend `connect-src` dynamically at runtime via
//!   [`build_desktop_csp_for_self_host`] with ONLY explicit path-scoped `https://` / `wss://`
//!   origins for a host validated by [`kodera_rs::validate_docs_host`] (plus an optional external
//!   `https://<oidc_host>/realms/` origin) and re-validate the resulting policy fail-closed via
//!   [`verify_desktop_csp_for_host`].
//! - `object-src`, `base-uri`, and `frame-ancestors` MUST all be `'none'`.

use core::fmt;
use kodera_rs::validate_docs_host;
use std::collections::{BTreeMap, BTreeSet};

/// Approved baseline `connect-src` tokens in `apps/desktop/src-tauri/tauri.conf.json`.
pub const APPROVED_CONNECT_SOURCES: [&str; 11] = [
    "'self'",
    "https://api.kodera.io/api/v1/",
    "https://auth.kodera.io/realms/",
    "https://*.kodera.io/.well-known/matrix/client",
    "https://*.kodera.io/_matrix/",
    "https://*.kodera.io/_kodera/rooms/token",
    "wss://*.kodera.io/rtc",
    "wss://*.kodera.io/rtc/v1",
    "wss://*.kodera.io/rtc/validate",
    "wss://*.kodera.io/rtc/v1/validate",
    "wss://*.kodera.io/documents/collab",
];

/// Closed refusal codes for desktop CSP validation and self-host CSP construction.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CspPolicyError {
    EmptyPolicy,
    UnsafeEvalPresent,
    DuplicateDirective,
    UnapprovedDirective,
    MissingRequiredDirective,
    InvalidDirectiveSources,
    UnapprovedConnectOrigin,
    InvalidSelfHostDomain,
    InvalidOidcOrigin,
}

impl fmt::Display for CspPolicyError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let code = match self {
            Self::EmptyPolicy => "empty_policy",
            Self::UnsafeEvalPresent => "unsafe_eval_present",
            Self::DuplicateDirective => "duplicate_directive",
            Self::UnapprovedDirective => "unapproved_directive",
            Self::MissingRequiredDirective => "missing_required_directive",
            Self::InvalidDirectiveSources => "invalid_directive_sources",
            Self::UnapprovedConnectOrigin => "unapproved_connect_origin",
            Self::InvalidSelfHostDomain => "invalid_self_host_domain",
            Self::InvalidOidcOrigin => "invalid_oidc_origin",
        };
        f.write_str(code)
    }
}

impl std::error::Error for CspPolicyError {}

/// Validates a canonical lowercase public DNS hostname for a Self-Host Wizard deployment.
///
/// Validation is strictly lexical (canonical lowercase public DNS syntax via
/// [`kodera_rs::validate_docs_host`]; does not perform DNS resolution). Rejects `kodera.io` and
/// any `*.kodera.io` subdomain (so first-party cloud hosts such as `auth.kodera.io` cannot be
/// supplied as a self-host domain to bypass path-scoped navigation restrictions), as well as
/// wildcards, IP literals, loopback, `.localhost`/`.local`/`.internal`, schemes, ports, paths,
/// userinfo, uppercase letters, whitespace, and control characters.
pub fn validate_self_host_domain(raw: &str) -> Result<String, CspPolicyError> {
    if raw.is_empty()
        || raw
            .bytes()
            .any(|b| b <= 0x20 || b >= 0x7F || matches!(b, b'/' | b':' | b'@' | b'*' | b'\\'))
    {
        return Err(CspPolicyError::InvalidSelfHostDomain);
    }
    validate_docs_host(raw).map_err(|_| CspPolicyError::InvalidSelfHostDomain)?;
    if raw == "kodera.io" || raw.ends_with(".kodera.io") {
        return Err(CspPolicyError::InvalidSelfHostDomain);
    }
    Ok(raw.to_owned())
}

/// Validates an optional external OIDC provider origin (`https://<valid-host>`) and returns its
/// canonical hostname.
///
/// Validation is strictly lexical (does not perform DNS resolution). Rejects `kodera.io` and
/// `*.kodera.io` (covered by the baseline policy), cleartext `http:`, ports, paths, queries,
/// fragments, userinfo, wildcards, IP literals, loopback, and control characters.
pub fn validate_self_host_oidc_origin(raw: &str) -> Result<String, CspPolicyError> {
    if raw.is_empty() || raw.bytes().any(|b| b <= 0x20 || b >= 0x7F) {
        return Err(CspPolicyError::InvalidOidcOrigin);
    }
    let Some(host) = raw.strip_prefix("https://") else {
        return Err(CspPolicyError::InvalidOidcOrigin);
    };
    validate_self_host_domain(host).map_err(|_| CspPolicyError::InvalidOidcOrigin)
}

/// Computes the exact explicit path-scoped `connect-src` origins required for a validated
/// Self-Host Wizard domain (and optional external `https://<oidc_host>` OIDC provider).
pub fn self_host_connect_sources(
    self_host_domain: &str,
    oidc_origin: Option<&str>,
) -> Result<Vec<String>, CspPolicyError> {
    let host = validate_self_host_domain(self_host_domain)?;
    let oidc_host = match oidc_origin {
        Some(origin) => Some(validate_self_host_oidc_origin(origin)?),
        None => None,
    };
    let mut sources = vec![
        format!("https://{host}/api/v1/"),
        format!("https://{host}/.well-known/matrix/client"),
        format!("https://{host}/_matrix/"),
        format!("https://{host}/_kodera/rooms/token"),
        format!("wss://{host}/rtc"),
        format!("wss://{host}/rtc/v1"),
        format!("wss://{host}/rtc/validate"),
        format!("wss://{host}/rtc/v1/validate"),
        format!("wss://{host}/documents/collab"),
    ];
    if let Some(oidc) = oidc_host {
        sources.push(format!("https://{oidc}/realms/"));
    }
    Ok(sources)
}

fn has_forbidden_unsafe_eval_token(raw_csp: &str) -> bool {
    raw_csp.split(';').any(|segment| {
        segment.split_whitespace().any(|token| {
            let lower = token.to_ascii_lowercase();
            lower.contains("unsafe-eval") && lower != "'wasm-unsafe-eval'"
        })
    })
}

/// Validates a raw Content Security Policy header/config string against Kodera Desktop's
/// strict baseline `kodera.io` WebView policy.
pub fn verify_desktop_csp(raw_csp: &str) -> Result<(), CspPolicyError> {
    verify_desktop_csp_for_host(raw_csp, None, None)
}

/// Validates a raw Content Security Policy string against Kodera Desktop's strict WebView policy,
/// optionally allowing the exact path-scoped `connect-src` origins for a validated Self-Host
/// Wizard domain and external OIDC provider origin.
pub fn verify_desktop_csp_for_host(
    raw_csp: &str,
    self_host_domain: Option<&str>,
    oidc_origin: Option<&str>,
) -> Result<(), CspPolicyError> {
    let trimmed = raw_csp.trim();
    if trimmed.is_empty() {
        return Err(CspPolicyError::EmptyPolicy);
    }
    if has_forbidden_unsafe_eval_token(trimmed) {
        return Err(CspPolicyError::UnsafeEvalPresent);
    }

    let (validated_host, validated_oidc_host, extra_connect_sources) =
        match (self_host_domain, oidc_origin) {
            (None, None) => (None, None, Vec::new()),
            (None, Some(_)) => return Err(CspPolicyError::InvalidSelfHostDomain),
            (Some(domain), oidc) => {
                let host = validate_self_host_domain(domain)?;
                let oidc_host = match oidc {
                    Some(origin) => Some(validate_self_host_oidc_origin(origin)?),
                    None => None,
                };
                let extras = self_host_connect_sources(&host, oidc)?;
                (Some(host), oidc_host, extras)
            }
        };

    let mut directives: BTreeMap<String, Vec<String>> = BTreeMap::new();
    for segment in trimmed.split(';') {
        let part = segment.trim();
        if part.is_empty() {
            continue;
        }
        let mut tokens = part.split_whitespace();
        let Some(name) = tokens.next() else {
            continue;
        };
        let sources: Vec<String> = tokens.map(str::to_owned).collect();
        if sources.is_empty() {
            return Err(CspPolicyError::InvalidDirectiveSources);
        }
        if directives.insert(name.to_owned(), sources).is_some() {
            return Err(CspPolicyError::DuplicateDirective);
        }
    }

    let expected_exact: [(&str, &[&str]); 13] = [
        ("default-src", &["'self'"]),
        ("script-src", &["'self'", "'wasm-unsafe-eval'"]),
        ("script-src-attr", &["'none'"]),
        ("img-src", &["'self'", "blob:"]),
        ("media-src", &["'self'", "blob:"]),
        ("worker-src", &["'self'", "blob:"]),
        ("style-src", &["'self'"]),
        ("style-src-attr", &["'none'"]),
        ("font-src", &["'self'"]),
        ("object-src", &["'none'"]),
        ("base-uri", &["'none'"]),
        ("form-action", &["'self'"]),
        ("frame-ancestors", &["'none'"]),
    ];

    if directives.len() != expected_exact.len() + 1 {
        let known: BTreeSet<&str> = expected_exact
            .iter()
            .map(|(k, _)| *k)
            .chain(core::iter::once("connect-src"))
            .collect();
        for key in directives.keys() {
            if !known.contains(key.as_str()) {
                return Err(CspPolicyError::UnapprovedDirective);
            }
        }
        return Err(CspPolicyError::MissingRequiredDirective);
    }

    for (name, expected_sources) in expected_exact {
        let Some(actual) = directives.get(name) else {
            return Err(CspPolicyError::MissingRequiredDirective);
        };
        let actual_set: BTreeSet<&str> = actual.iter().map(String::as_str).collect();
        let expected_set: BTreeSet<&str> = expected_sources.iter().copied().collect();
        if actual.len() != actual_set.len() || actual_set != expected_set {
            return Err(CspPolicyError::InvalidDirectiveSources);
        }
    }

    let Some(connect_sources) = directives.get("connect-src") else {
        return Err(CspPolicyError::MissingRequiredDirective);
    };
    let connect_set: BTreeSet<&str> = connect_sources.iter().map(String::as_str).collect();
    let approved_set: BTreeSet<&str> = APPROVED_CONNECT_SOURCES
        .iter()
        .copied()
        .chain(extra_connect_sources.iter().map(String::as_str))
        .collect();
    if connect_sources.len() != connect_set.len() || connect_set != approved_set {
        return Err(CspPolicyError::UnapprovedConnectOrigin);
    }

    for source in &connect_set {
        if *source != "'self'"
            && !is_explicit_path_scoped_secure_origin(
                source,
                validated_host.as_deref(),
                validated_oidc_host.as_deref(),
            )
        {
            return Err(CspPolicyError::UnapprovedConnectOrigin);
        }
    }

    Ok(())
}

/// Builds a strictly validated runtime CSP by extending the baseline `tauri.conf.json` policy's
/// `connect-src` directive with ONLY explicit path-scoped origins for `self_host_domain` (and
/// optional external `oidc_origin`), then re-validating fail-closed via
/// [`verify_desktop_csp_for_host`].
pub fn build_desktop_csp_for_self_host(
    base_csp: &str,
    self_host_domain: &str,
    oidc_origin: Option<&str>,
) -> Result<String, CspPolicyError> {
    verify_desktop_csp(base_csp)?;
    let extra_sources = self_host_connect_sources(self_host_domain, oidc_origin)?;

    let mut rebuilt_segments: Vec<String> = Vec::new();
    let mut updated_connect_src = false;
    for segment in base_csp.split(';') {
        let part = segment.trim();
        if part.is_empty() {
            continue;
        }
        let mut tokens = part.split_whitespace();
        let Some(name) = tokens.next() else {
            continue;
        };
        if name == "connect-src" {
            let mut merged: Vec<String> = tokens.map(str::to_owned).collect();
            let mut seen: BTreeSet<String> = merged.iter().cloned().collect();
            for extra in &extra_sources {
                if seen.insert(extra.clone()) {
                    merged.push(extra.clone());
                }
            }
            rebuilt_segments.push(format!("connect-src {}", merged.join(" ")));
            updated_connect_src = true;
        } else {
            rebuilt_segments.push(part.to_owned());
        }
    }

    if !updated_connect_src {
        return Err(CspPolicyError::MissingRequiredDirective);
    }

    let built = rebuilt_segments.join("; ");
    verify_desktop_csp_for_host(&built, Some(self_host_domain), oidc_origin)?;
    Ok(built)
}

/// Resolves the runtime WebView CSP from a validated baseline policy and optional Self-Host
/// Wizard configuration (`None` preserves the strict `kodera.io`-only baseline unchanged).
pub fn resolve_desktop_csp(
    base_csp: &str,
    self_host_domain: Option<&str>,
    oidc_origin: Option<&str>,
) -> Result<String, CspPolicyError> {
    match (self_host_domain, oidc_origin) {
        (None, None) => {
            verify_desktop_csp(base_csp)?;
            Ok(base_csp.to_owned())
        }
        (None, Some(_)) => Err(CspPolicyError::InvalidSelfHostDomain),
        (Some(domain), oidc) => build_desktop_csp_for_self_host(base_csp, domain, oidc),
    }
}

fn is_explicit_path_scoped_secure_origin(
    source: &str,
    self_host_domain: Option<&str>,
    oidc_host: Option<&str>,
) -> bool {
    let rest = if let Some(r) = source.strip_prefix("https://") {
        r
    } else if let Some(r) = source.strip_prefix("wss://") {
        r
    } else {
        return false;
    };
    let Some((host, path)) = rest.split_once('/') else {
        // Bare host without path scope (e.g. `https://*.kodera.io`) is forbidden per WEB-ADR-0012.
        return false;
    };
    if host.is_empty() || path.is_empty() {
        return false;
    }
    host.ends_with(".kodera.io")
        || host == "kodera.io"
        || self_host_domain.is_some_and(|allowed| host == allowed)
        || oidc_host.is_some_and(|allowed| host == allowed)
}

/// Extracts and verifies the embedded `tauri.conf.json` CSP at runtime / self-check time.
pub fn verify_embedded_tauri_conf_csp() -> Result<String, CspPolicyError> {
    const TAURI_CONF: &str = include_str!("../tauri.conf.json");
    let marker = "\"csp\":";
    let Some(idx) = TAURI_CONF.find(marker) else {
        return Err(CspPolicyError::EmptyPolicy);
    };
    let after = TAURI_CONF[idx + marker.len()..].trim_start();
    let Some(rest) = after.strip_prefix('"') else {
        return Err(CspPolicyError::EmptyPolicy);
    };
    let Some(end_quote) = rest.find('"') else {
        return Err(CspPolicyError::EmptyPolicy);
    };
    let csp = &rest[..end_quote];
    verify_desktop_csp(csp)?;
    Ok(csp.to_owned())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn verifies_embedded_tauri_conf_csp_and_rejects_unsafe_mutations() {
        let embedded = verify_embedded_tauri_conf_csp().unwrap();
        assert!(embedded.contains("default-src 'self'"));
        assert!(embedded.contains("script-src 'self' 'wasm-unsafe-eval'"));
        assert!(embedded.contains("script-src-attr 'none'"));
        assert!(embedded.contains("style-src-attr 'none'"));
        assert!(!embedded.contains("'unsafe-eval'"));
        assert!(!embedded.contains("unsafe-inline"));

        // Injecting 'unsafe-eval' anywhere fails closed even alongside 'wasm-unsafe-eval'.
        let with_eval = embedded.replace(
            "script-src 'self' 'wasm-unsafe-eval'",
            "script-src 'self' 'wasm-unsafe-eval' 'unsafe-eval'",
        );
        assert_eq!(
            verify_desktop_csp(&with_eval),
            Err(CspPolicyError::UnsafeEvalPresent)
        );
        let unquoted_wasm_eval = embedded.replace("'wasm-unsafe-eval'", "wasm-unsafe-eval");
        assert_eq!(
            verify_desktop_csp(&unquoted_wasm_eval),
            Err(CspPolicyError::UnsafeEvalPresent)
        );
        let eval_in_default =
            embedded.replace("default-src 'self'", "default-src 'self' 'unsafe-eval'");
        assert_eq!(
            verify_desktop_csp(&eval_in_default),
            Err(CspPolicyError::UnsafeEvalPresent)
        );

        // Reintroducing unsafe-inline on style-src-attr or script-src-attr fails closed.
        let inline_style_attr =
            embedded.replace("style-src-attr 'none'", "style-src-attr 'unsafe-inline'");
        assert_eq!(
            verify_desktop_csp(&inline_style_attr),
            Err(CspPolicyError::InvalidDirectiveSources)
        );
        let inline_script_attr =
            embedded.replace("script-src-attr 'none'", "script-src-attr 'unsafe-inline'");
        assert_eq!(
            verify_desktop_csp(&inline_script_attr),
            Err(CspPolicyError::InvalidDirectiveSources)
        );

        // Removing script-src-attr or style-src-attr fails closed.
        let missing_script_attr = embedded.replace("script-src-attr 'none'; ", "");
        assert_eq!(
            verify_desktop_csp(&missing_script_attr),
            Err(CspPolicyError::MissingRequiredDirective)
        );

        // Widening script-src with an external origin fails closed.
        let widened_script = embedded.replace(
            "script-src 'self' 'wasm-unsafe-eval'",
            "script-src 'self' 'wasm-unsafe-eval' https://cdn.example.org",
        );
        assert_eq!(
            verify_desktop_csp(&widened_script),
            Err(CspPolicyError::InvalidDirectiveSources)
        );

        // Adding an unapproved directive fails closed.
        let extra_directive = format!("{embedded}; child-src 'self'");
        assert_eq!(
            verify_desktop_csp(&extra_directive),
            Err(CspPolicyError::UnapprovedDirective)
        );

        // Bare wildcard or cleartext connect-src fails closed.
        let bare_wildcard = embedded.replace("https://*.kodera.io/_matrix/", "https://*.kodera.io");
        assert_eq!(
            verify_desktop_csp(&bare_wildcard),
            Err(CspPolicyError::UnapprovedConnectOrigin)
        );

        let cleartext = embedded.replace(
            "https://api.kodera.io/api/v1/",
            "http://api.kodera.io/api/v1/",
        );
        assert_eq!(
            verify_desktop_csp(&cleartext),
            Err(CspPolicyError::UnapprovedConnectOrigin)
        );

        // Weakening default-src fails closed.
        let weak_default = embedded.replace("default-src 'self'", "default-src *");
        assert_eq!(
            verify_desktop_csp(&weak_default),
            Err(CspPolicyError::InvalidDirectiveSources)
        );
    }

    #[test]
    fn builds_and_verifies_path_scoped_self_host_csp_and_rejects_untrusted_hosts() {
        let baseline = verify_embedded_tauri_conf_csp().unwrap();

        // No self-host configured -> preserves exact baseline unchanged.
        assert_eq!(
            resolve_desktop_csp(&baseline, None, None),
            Ok(baseline.clone())
        );
        assert_eq!(
            resolve_desktop_csp(&baseline, None, Some("https://id.acme.example")),
            Err(CspPolicyError::InvalidSelfHostDomain)
        );

        // Valid self-host domain without external OIDC.
        let self_hosted = build_desktop_csp_for_self_host(&baseline, "chat.acme.example", None)
            .expect("valid self-host domain builds verified CSP");
        assert!(self_hosted.contains("https://chat.acme.example/api/v1/"));
        assert!(self_hosted.contains("https://chat.acme.example/.well-known/matrix/client"));
        assert!(self_hosted.contains("https://chat.acme.example/_matrix/"));
        assert!(self_hosted.contains("https://chat.acme.example/_kodera/rooms/token"));
        assert!(self_hosted.contains("wss://chat.acme.example/rtc"));
        assert!(self_hosted.contains("wss://chat.acme.example/rtc/v1"));
        assert!(self_hosted.contains("wss://chat.acme.example/rtc/validate"));
        assert!(self_hosted.contains("wss://chat.acme.example/rtc/v1/validate"));
        assert!(self_hosted.contains("wss://chat.acme.example/documents/collab"));
        assert!(!self_hosted.contains("https://chat.acme.example/realms/"));
        assert_eq!(
            verify_desktop_csp_for_host(&self_hosted, Some("chat.acme.example"), None),
            Ok(())
        );
        // Baseline verifier MUST still reject self-hosted CSP (zero weakening of default posture).
        assert_eq!(
            verify_desktop_csp(&self_hosted),
            Err(CspPolicyError::UnapprovedConnectOrigin)
        );
        // Verifying against a different host fails closed.
        assert_eq!(
            verify_desktop_csp_for_host(&self_hosted, Some("other.acme.example"), None),
            Err(CspPolicyError::UnapprovedConnectOrigin)
        );

        // Valid self-host domain + external OIDC origin adds strict `/realms/` path scope.
        let with_oidc = build_desktop_csp_for_self_host(
            &baseline,
            "chat.acme.example",
            Some("https://sso.acme.example"),
        )
        .expect("valid self-host + external OIDC builds verified CSP");
        assert!(with_oidc.contains("https://sso.acme.example/realms/"));
        assert_eq!(
            verify_desktop_csp_for_host(
                &with_oidc,
                Some("chat.acme.example"),
                Some("https://sso.acme.example"),
            ),
            Ok(())
        );
        // Bare OIDC host without `/realms/` fails closed.
        let bare_oidc = with_oidc.replace(
            "https://sso.acme.example/realms/",
            "https://sso.acme.example",
        );
        assert_eq!(
            verify_desktop_csp_for_host(
                &bare_oidc,
                Some("chat.acme.example"),
                Some("https://sso.acme.example"),
            ),
            Err(CspPolicyError::UnapprovedConnectOrigin)
        );

        // Reject wildcards, IP literals, loopback, first-party kodera.io hosts, schemes, ports,
        // paths, userinfo, whitespace, and control chars.
        for bad_domain in [
            "",
            "kodera.io",
            "auth.kodera.io",
            "app.kodera.io",
            "community.kodera.io",
            "*.acme.example",
            "127.0.0.1",
            "[::1]",
            "localhost",
            "chat.localhost",
            "chat.local",
            "chat.internal",
            "http://chat.acme.example",
            "https://chat.acme.example",
            "ws://chat.acme.example",
            "chat.acme.example:8443",
            "chat.acme.example/path",
            "user@chat.acme.example",
            "CHAT.ACME.EXAMPLE",
            " chat.acme.example ",
            "chat.acme.example; script-src 'unsafe-inline'",
            "chat.acme.example\n",
        ] {
            assert_eq!(
                build_desktop_csp_for_self_host(&baseline, bad_domain, None),
                Err(CspPolicyError::InvalidSelfHostDomain),
                "must reject invalid self-host domain: {bad_domain:?}"
            );
        }

        for bad_oidc in [
            "",
            "https://kodera.io",
            "https://auth.kodera.io",
            "https://app.kodera.io",
            "http://sso.acme.example",
            "ws://sso.acme.example",
            "sso.acme.example",
            "https://*.acme.example",
            "https://127.0.0.1",
            "https://localhost",
            "https://sso.acme.example:8443",
            "https://sso.acme.example/realms/main",
            "https://sso.acme.example/",
            "https://user@sso.acme.example",
            " https://sso.acme.example ",
            "https://sso.acme.example; default-src *",
        ] {
            assert_eq!(
                build_desktop_csp_for_self_host(&baseline, "chat.acme.example", Some(bad_oidc)),
                Err(CspPolicyError::InvalidOidcOrigin),
                "must reject invalid OIDC origin: {bad_oidc:?}"
            );
        }

        // Tampered base CSP fails closed before building.
        let tampered_base = baseline.replace("default-src 'self'", "default-src *");
        assert_eq!(
            build_desktop_csp_for_self_host(&tampered_base, "chat.acme.example", None),
            Err(CspPolicyError::InvalidDirectiveSources)
        );
    }

    #[test]
    fn enforces_attribute_csp_parity_with_web_static_server() {
        const WEB_STATIC_MJS: &str = include_str!("../../../web/server/static.mjs");
        let embedded = verify_embedded_tauri_conf_csp().unwrap();
        let desktop_directives: BTreeMap<&str, Vec<&str>> = embedded
            .split(';')
            .filter_map(|seg| {
                let mut tokens = seg.split_whitespace();
                let name = tokens.next()?;
                Some((name, tokens.collect()))
            })
            .collect();

        for directive in ["script-src-attr", "style-src-attr", "img-src", "font-src"] {
            let prefix = format!("\"{directive} ");
            let web_line = WEB_STATIC_MJS
                .lines()
                .map(str::trim)
                .find(|line| line.starts_with(&prefix))
                .unwrap_or_else(|| panic!("missing {directive} in apps/web/server/static.mjs"));
            let trimmed_quote = web_line
                .trim_end_matches(',')
                .strip_prefix('"')
                .and_then(|s| s.strip_suffix('"'))
                .expect("quoted CSP directive literal in static.mjs");
            let web_sources: Vec<&str> = trimmed_quote.split_whitespace().skip(1).collect();
            assert_eq!(
                desktop_directives.get(directive).map(Vec::as_slice),
                Some(web_sources.as_slice()),
                "desktop CSP {directive} drifted from apps/web/server/static.mjs"
            );
        }
    }
}
