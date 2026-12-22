#!/usr/bin/env python3
"""Refuse app resources that Xcode would build without complaint.

Xcode does not fail a build on any of these, and each ships silently:

- generated tokens edited by hand, or regenerated from an unqualified producer;
- an untranslated string, a key the code references that the catalogue lacks,
  or a Localizable.xcstrings key that no App/ string literal references, in
  release or DEBUG code (a dead key; InfoPlist.xcstrings keys are referenced by
  Info.plist and checked against it instead);
- a font file that drifted from its manifest, or one that is not registered;
- a missing font licence notice;
- an Info.plist that opens a callback scheme (CFBundleURLTypes), relaxes
  transport security, or declares background modes;
- a deployment key (Core origin, issuer origins, client ID, development
  issuer, offline access, Console origin) in Info.plist that is anything but its $(KODERA_…)
  build-setting reference — the checked-in app is unconfigured by design, and
  deployment values come only from build settings supplied outside the
  repository;
- a committed Config/Kodera.xcconfig that gives a deployment setting a value,
  that does not include Local.xcconfig on a line of its own, or that lacks
  the Release override emptying KODERA_DEV_ISSUER after that include;
- a Config/Local.xcconfig.example whose values are not loopback-only;
- a KODERA_ setting in project.yml or in any .xcconfig but those two (the
  untracked Config/Local.xcconfig excepted);
- missing or broadened associated domains, another entitlement, or a project
  binding that differs from the approved public app/team identity;
- in any App/**/*.swift: an http:// or https:// literal (any case), a client
  ID literal (`clientID: "…"`, any case, or "kodera-ios"/"kodera-android"),
  or a string literal passed to SignInConfiguration, CoreRequester or
  CoreDiscoveryConfiguration, or as a coreApiOrigin/admittedIssuerOrigins
  argument;
- a colour or font literal in App/ outside App/Generated/ (design values come
  only from the generated tokens and FontAssets);
- anything commercial: pricing, plan, upgrade, checkout, invoice, payment or
  subscription wording (English or French) or a price in the catalogue or
  Info.plist; such wording, a billing provider, a store purchase API or a
  billing address in App/**/*.swift, project.yml or the Swift packages; and
  any call in App/ that opens a page outside the app (openURL, Link, a web
  view). The app is a companion: it sells nothing, and sign-in, inside
  KoderaAuth, is the only page it opens in a browser;
- a snapshot reference PNG under AppTests/**/__Snapshots__/ that is not a
  well-formed PNG, or that carries a text, EXIF, provenance or signature chunk
  (the chunks the repository's vendor-attribution check refuses);
- a remote Swift package in project.yml (url: or github:) not pinned with a
  non-empty exactVersion, the snapshot library linked into the Kodera app
  target, its InlineSnapshotTesting or SnapshotTestingCustomDump products, or
  a KoderaAppTests source entry whose excludes list does not keep
  __Snapshots__ references out of the test bundle;
- a missing workspace lock swiftpm/Package.resolved, a pin in it without a
  released version and exact revision, or a remote package whose locked
  version differs from its exactVersion in project.yml.

- a mobile crypto bridge link input or binary while REL-10 export compliance
  and MPL-2.0 publication remain open (FFI-ADR-0002 §8). The optional release
  artifact check also detects statically linked UniFFI symbols.

Usage: check-app-resources.py [REPOSITORY_ROOT] [--release-app APP_OR_BINARY]
REPOSITORY_ROOT defaults to .; --release-app adds artifact inspection to the
normal source checks. A bundle must carry the current false export declaration;
a standalone Mach-O uses the source app's declaration.
Exit 0: clean. Exit 1: findings, one `::error::` line each. Exit 2: an input
could not be read, so nothing was decided.
"""

import argparse
import hashlib
import json
import os
import plistlib
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import unicodedata
import zlib
from pathlib import Path
from xml.parsers.expat import ExpatError

# The qualified token producer. Regenerating the tokens from another revision
# is a deliberate act: update this pin in the same change.
TOKEN_FORMAT = "kodera-native-tokens/1"
PRODUCER_COMMIT_PIN = "7ad616d0d7f4ca0121d0fcaa52be79bd54820916"
SOURCE_SHA256_PIN = "3a11550f7cc3c73d364e2f263945d39d4bc4355adcd6edf0a8d12f5a0cb37eeb"

LANGUAGES = ("fr", "en")
SOURCE_LANGUAGE = "en"
# Copy that assistive technologies depend on; its absence is not a style issue.
REQUIRED_KEYS = ("organisation.label", "discovery.unavailable", "login.unavailable", "input.clear")
LICENCE_NOTICES = 2
# Copy that states what a security action does. Sign-out revokes this app's grant, which ends
# its sessions on every device of the member, and only this app's: the Android app is another
# client (per OIDC client). The hint must say exactly that in each language. Changing it is a deliberate act: update this pin in the same change.
PINNED_COPY = {
    ("session.sign_out_hint", "fr"): "Vous déconnecte de l'application Kodera sur tous vos appareils Apple.",
    ("session.sign_out_hint", "en"): "Signs you out of the Kodera app on all your Apple devices.",
}

FORBIDDEN_PLIST_KEYS = ("CFBundleURLTypes", "NSAppTransportSecurity")
ASSOCIATED_DOMAINS = (
    "webcredentials:auth.kodera.io",
    "applinks:community.kodera.io",
    "applinks:app.kodera.io",
)
APP_ENTITLEMENTS = "App/Kodera.entitlements"
NSE_ENTITLEMENTS = "NotificationService/KoderaNotificationService.entitlements"
NSE_INFO_PLIST = "NotificationService/Info.plist"
NSE_LOCALIZABLE = "NotificationService/Resources/Localizable.xcstrings"
APP_KEYCHAIN_ACCESS_GROUPS = (
    "$(AppIdentifierPrefix)io.kodera.app",
    "$(AppIdentifierPrefix)io.kodera.app.notifications",
)
NSE_KEYCHAIN_ACCESS_GROUPS = ("$(AppIdentifierPrefix)io.kodera.app.notifications",)
NSE_REQUIRED_APPEX_NAME = "KoderaNotificationService.appex"
NSE_ALLOWED_DEPENDENCIES = frozenset({"KoderaDomain", "KoderaNotificationSession"})
NSE_FORBIDDEN_DEPENDENCIES = ("KoderaAuth", "KoderaClient", "KoderaMedia", "KoderaCryptoFFI", "SnapshotTesting")
APP_TEAM_ID = "UF5852SF57"
# Each deployment key is present ONLY as the reference to its build setting.
DEPLOYMENT_PLIST_KEYS = {
    "KoderaCoreOrigin": "KODERA_CORE_ORIGIN",
    "KoderaIssuerOrigins": "KODERA_ISSUER_ORIGINS",
    "KoderaClientID": "KODERA_IOS_CLIENT_ID",
    "KoderaDevelopmentIssuer": "KODERA_DEV_ISSUER",
    "KoderaOfflineAccess": "KODERA_OFFLINE_ACCESS",
    "KoderaConsoleOrigin": "KODERA_CONSOLE_ORIGIN",
}
# The committed example may point only at a developer's own machine.
LOOPBACK_VALUE = re.compile(r"(?:http:/\$\(\)/(?:localhost|127\.0\.0\.1):[1-9][0-9]{0,4}(?:/realms/[a-z0-9-]+)?\s*)+")
EXAMPLE_VALUES = {
    "KODERA_IOS_CLIENT_ID": re.compile(r"[a-z0-9-]{1,64}"),
    "KODERA_OFFLINE_ACCESS": re.compile(r"YES|NO"),
}
XCCONFIG_SETTING = re.compile(r"^\s*([A-Z0-9_]+)(\[[^\]]*\])?\s*=\s*(.*?)\s*$")
# The include and the Release override, each on a line of its own: a comment
# that merely quotes them must not satisfy the check.
INCLUDE_LINE = re.compile(r'^#include\? "Local\.xcconfig"', re.MULTILINE)
RELEASE_OVERRIDE_LINE = re.compile(r"^KODERA_DEV_ISSUER\[config=Release\][ \t]*=[ \t]*$", re.MULTILINE)
# Deployment settings live in these two files, and in the untracked Config/Local.xcconfig.
ALLOWED_XCCONFIG = {"Config/Kodera.xcconfig", "Config/Local.xcconfig"}
SKIPPED_DIRECTORIES = {".git", ".build", ".swiftpm", "DerivedData"}
# The ancillary PNG chunks .github/scripts/check-vendor-attribution.py refuses
# (FORBIDDEN_CHUNKS). Refusing them here too fails a recording locally, before
# the repository check sees it.
FORBIDDEN_PNG_CHUNKS = (b"tEXt", b"iTXt", b"zTXt", b"eXIf", b"caBX", b"dSIG")
PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"
SNAPSHOT_PACKAGE = "SnapshotTesting"
SNAPSHOT_EXCLUDE = re.compile(r"""^ {10}- ["']?\*\*/__Snapshots__/\*\*["']?[ \t]*$""", re.MULTILINE)
UNUSED_SNAPSHOT_PRODUCTS = re.compile(r"\b(?:InlineSnapshotTesting|SnapshotTestingCustomDump)\b")
# The committed lock a fresh checkout copies into the generated workspace.
WORKSPACE_LOCK = "swiftpm/Package.resolved"
REVISION = re.compile(r"[0-9a-f]{40}")

# FFI-ADR-0002 §8: changing a runtime flag does not remove linked crypto.
# Retiring this gate requires REL-10 evidence, MPL-2.0 source publication and
# coordinated export-declaration/check changes; a plist edit alone is no waiver.
REL10_LINK_NAME = re.compile(
    r"\b(?:KoderaCryptoSpikeFFI|KoderaCryptoSpike|KoderaCryptoFFI|KoderaCrypto|libkodera_rs_ffi|kodera_rs_ffi)\b"
    r"|-l[ \t]*(?:kodera_rs_ffi|KoderaCrypto\w*)\b"
    r"|[^\s\"']*(?:kodera_rs_ffi|KoderaCrypto)[^\s\"']*\.(?:xcframework|framework|a|dylib)\b",
    re.IGNORECASE,
)
REL10_SYMBOLS = (b"uniffi_kodera_rs_ffi_", b"ffi_kodera_rs_ffi_", b"KoderaCryptoFFI",
                 b"kodera_rs_ffi", b"KoderaCryptoSpikeFFI")
REL10_CHUNK_SIZE = 64 * 1024
REL10_MAX_FILE_BYTES = 256 * 1024 * 1024
REL10_MAX_TOTAL_BYTES = 512 * 1024 * 1024
REL10_MAX_BUNDLE_ENTRIES = 10_000
MACHO_MAGICS = {
    b"\xfe\xed\xfa\xce", b"\xce\xfa\xed\xfe", b"\xfe\xed\xfa\xcf", b"\xcf\xfa\xed\xfe",
    b"\xca\xfe\xba\xbe", b"\xbe\xba\xfe\xca", b"\xca\xfe\xba\xbf", b"\xbf\xba\xfe\xca",
}

# D-G3 combined incremental binary size budget (20,000,000 bytes after arm64 thinning & stripping,
# excluding .dSYM). Recorded arm64 libkodera_rs_ffi.a baseline comes from
# packages/kodera-rs-ffi/docs/g03-size-provenance.md; pre-LiveKit Release (origin/main post-G-10)
# arm64 Kodera executable baseline (`strip -x`) is 7,364,592 bytes (6,383,416 bytes with global
# SWIFT_OPTIMIZATION_LEVEL=-Osize across SwiftPM packages).
DG3_COMBINED_BUDGET_BYTES = 20_000_000
DG3_WARNING_HEADROOM_BYTES = 250_000
DG3_RUST_FFI_BASELINE_BYTES = 1_411_528
DG3_APP_BINARY_BASELINE_BYTES = 7_364_592
CPU_TYPE_ARM64 = 0x0100000C

# Deployment values written into app code. Each is matched on the whole file,
# so a call split over several lines is still read.
URL_LITERAL = re.compile(r"https?://", re.IGNORECASE)
CLIENT_ID_LITERAL = re.compile(r'\bclient_?id\s*[:=]\s*"', re.IGNORECASE)
CLIENT_NAME_LITERAL = re.compile(r'"kodera-(?:ios|android)"', re.IGNORECASE)
CONSTRUCTOR_LITERAL = re.compile(
    r'\b(?:SignInConfiguration|CoreRequester|CoreDiscoveryConfiguration)\s*\(\s*(?:[A-Za-z_]\w*\s*:\s*)?[\["]')
ARGUMENT_LITERAL = re.compile(r'\b(?:coreApiOrigin|admittedIssuerOrigins)\s*:\s*\[?\s*"')
CODE_LITERALS = (
    (URL_LITERAL, "carries an http(s):// literal; endpoints come only from build settings"),
    (CLIENT_ID_LITERAL, "hard-codes a client ID"),
    (CLIENT_NAME_LITERAL, "hard-codes a client ID"),
    (CONSTRUCTOR_LITERAL, "passes a string literal to a deployment constructor"),
    (ARGUMENT_LITERAL, "passes a string literal as a deployment argument"),
)

# Design values reach the interface only through App/Generated/. Each family is
# a way to write a colour or a font that bypasses the tokens.
DESIGN_LITERALS = (
    ("a colour component literal",
     re.compile(r"\b(?:UI)?Color\(\s*(?:\.(?:sRGB|sRGBLinear|displayP3)\s*,\s*)?(?:red|hue|white|displayP3Red)\s*:")),
    ("a colour literal", re.compile(r"#colorLiteral\s*\(")),
    ("a system font size",
     re.compile(r"\.system\(\s*size\s*:"
                r"|\bUIFont\.(?:systemFont|boldSystemFont|italicSystemFont|monospacedSystemFont)\(\s*ofSize\s*:")),
    ("a literal custom font size",
     re.compile(r"(?:\.custom|\bUIFont)\([^)\n]*\b(?:fixedS|s)ize\s*:\s*[0-9]")),
)


# Sign-in is the only page the app opens, and KoderaAuth opens it. Nothing in App/ opens another:
# a link out is how a companion app ends up one tap away from a checkout.
EXTERNAL_OPEN = re.compile(
    r"\bopenURL\b|UIApplication\.shared\.open\b|\bLink\s*\(|SFSafariViewController|WKWebView"
    r"|ASWebAuthenticationSession")

# ── companion surface ──────────────────────────────────────────────────────
# The app is a companion to a workspace its organisation already has: no in-app
# purchase, no pricing screen, and no link that can reach a checkout or an
# upgrade page. Stems mean commerce wherever they stand, inside an identifier
# included (`openCheckout`, `show_paywall`); words only on their own.
_LETTER = r"[^\W\d_]"
COMMERCIAL_STEMS = (r"pricing|upgrad(?:e|es|ed|ing)|upsell|checkout|billing|invoic(?:e|es|ed|ing)|payment"
                    r"|purchas(?:e|es|ed|ing)|paywall|premium|tarification|abonnement|facturation|paiement")
COMMERCIAL_WORDS = (r"priced?|prices|billed|pay\s+now|free\s+trial|trial\s+period"
                    r"|(?:paid|pro|business|enterprise)\s+plan|buy(?:\s+now)?|credit\s+card"
                    r"|per\s+(?:seat|user|month)|tarifs?|prix|mise\s+à\s+niveau|s['’]abonner|factures?"
                    r"|achats?|acheter|essai\s+gratuit|carte\s+bancaire|par\s+mois")
# Copy only: in code these are ordinary identifiers (an observer `subscription`, a deployment `plan`).
COPY_STEMS = r"subscri(?:be|bes|bed|ber|bers|ption|ptions)"
COPY_WORDS = r"plans?|forfaits?"


def _words(pattern):
    return rf"(?<!{_LETTER})(?:{pattern})(?!{_LETTER})"


COMMERCIAL_CODE = re.compile(f"{COMMERCIAL_STEMS}|{_words(COMMERCIAL_WORDS)}", re.IGNORECASE)
COMMERCIAL_COPY = re.compile(
    f"{COMMERCIAL_STEMS}|{COPY_STEMS}|{_words(COMMERCIAL_WORDS + '|' + COPY_WORDS)}", re.IGNORECASE)
# Library code keeps its own vocabulary (a session "upgrade" is not a sale); only the unambiguous stems.
COMMERCIAL_LIBRARY = re.compile(r"pricing|paywall|upsell|checkout|billing|in-app\s+purchase", re.IGNORECASE)
# `$` is left to copy: in code it is a closure argument or a string template.
PRICE_CODE = re.compile(r"[€£]\s?\d|\d\s?(?:€|EUR\b|USD\b|GBP\b)")
PRICE_COPY = re.compile(r"[€$£]\s?\d|\d\s?(?:€|EUR\b|USD\b|GBP\b)")
BILLING_SDK = re.compile(
    r"\b(?:stripe|paypal|revenuecat|paddle|storekit|skpaymentqueue|skproduct|billingclient)\b"
    r"|com\.android\.billingclient|com\.android\.vending\.BILLING", re.IGNORECASE)
_BILLING_PATHS = r"billing|checkout|pricing|upgrade|invoices?|orders?|subscriptions?|payments?|plans?"
BILLING_DESTINATION = re.compile(
    rf"""(?:https?:)?//[^\s"'<>)]*\b(?:{_BILLING_PATHS})\b|["'`]/(?:{_BILLING_PATHS})(?:[/?#"'`]|$)""",
    re.IGNORECASE | re.MULTILINE)
COMPANION = "the app sells nothing and links to no billing page"
COPY_RULES = (
    (COMMERCIAL_COPY, "carries commercial wording"),
    (PRICE_COPY, "states a price"),
    (BILLING_SDK, "names a billing provider or store purchase API"),
    (BILLING_DESTINATION, "names a billing destination"),
)
APP_CODE_RULES = (
    (COMMERCIAL_CODE, "carries commercial wording"),
    (PRICE_CODE, "states a price"),
    (BILLING_SDK, "names a billing provider or store purchase API"),
    (BILLING_DESTINATION, "names a billing destination"),
    (EXTERNAL_OPEN, "opens a page outside the app"),
)
LIBRARY_RULES = (
    (COMMERCIAL_LIBRARY, "carries commercial wording"),
    (BILLING_SDK, "names a billing provider or store purchase API"),
    (BILLING_DESTINATION, "names a billing destination"),
)


def companion_findings(where, text, rules, numbered=True):
    """One finding per rule: the first match, quoted, at its line when the text is a file."""
    errors = []
    for pattern, reason in rules:
        match = pattern.search(text)
        if match:
            location = f"{where}:{text.count(chr(10), 0, match.start()) + 1}" if numbered else where
            errors.append(f'{location} {reason} ("{match.group(0)}"); {COMPANION}')
    return errors


class Unreadable(Exception):
    pass


def read_bytes(path):
    try:
        return path.read_bytes()
    except OSError as exc:
        raise Unreadable(f"cannot read {path}: {exc.strerror}") from exc


def read_json(path):
    try:
        return json.loads(read_bytes(path))
    except ValueError as exc:
        raise Unreadable(f"{path} is not valid JSON: {exc}") from exc


def sha256(path):
    return hashlib.sha256(read_bytes(path)).hexdigest()


def xcconfig_settings(path):
    """(name, condition, value) for every assignment line, comments stripped."""
    settings = []
    for line in read_bytes(path).decode("utf-8", "replace").splitlines():
        line = line.split("//", 1)[0]
        match = XCCONFIG_SETTING.match(line)
        if match:
            settings.append(match.groups())
    return settings


def config_findings(config):
    errors = []
    base = xcconfig_settings(config / "Kodera.xcconfig")
    names = set(DEPLOYMENT_PLIST_KEYS.values())
    for setting in sorted(names - {name for name, _, _ in base}):
        errors.append(f"Config/Kodera.xcconfig does not declare {setting}")
    for name, _, value in base:
        if name in names and value:
            errors.append(f"Config/Kodera.xcconfig gives {name} a value; committed deployment settings stay empty")
    text = read_bytes(config / "Kodera.xcconfig").decode("utf-8", "replace")
    include = INCLUDE_LINE.search(text)
    if not include:
        errors.append('Config/Kodera.xcconfig does not include? "Local.xcconfig" on a line of its own')
    override = RELEASE_OVERRIDE_LINE.search(text)
    if not override:
        errors.append("Config/Kodera.xcconfig lacks the line KODERA_DEV_ISSUER[config=Release] =")
    elif include and override.start() < include.start():
        errors.append("Config/Kodera.xcconfig empties KODERA_DEV_ISSUER for Release before it includes Local.xcconfig")
    for name, _, value in xcconfig_settings(config / "Local.xcconfig.example"):
        if name not in names:
            continue
        pattern = EXAMPLE_VALUES.get(name, LOOPBACK_VALUE)
        if not pattern.fullmatch(value):
            errors.append(f"Config/Local.xcconfig.example sets {name} to a value that is not loopback-only")
    return errors


def stray_setting_findings(root):
    """KODERA_ settings anywhere but the two files that may carry them."""
    errors = []
    for line in read_bytes(root / "project.yml").decode("utf-8", "replace").splitlines():
        if "KODERA_" in line.split("#", 1)[0]:
            errors.append("project.yml sets a KODERA_ value; deployment settings live only in Config/Kodera.xcconfig")
            break
    for path in sorted(root.rglob("*.xcconfig")):
        relative = path.relative_to(root)
        if SKIPPED_DIRECTORIES.intersection(relative.parts) or relative.as_posix() in ALLOWED_XCCONFIG:
            continue
        for name, _, _ in xcconfig_settings(path):
            if name.startswith("KODERA_"):
                errors.append(f"{relative.as_posix()} sets {name}; deployment settings live only in Config/Kodera.xcconfig")
    return errors


def association_findings(root):
    """Check the exact public capabilities and canonical target bindings for Kodera and KoderaNotificationService."""
    errors = []
    path = root / APP_ENTITLEMENTS
    if not path.is_file() or path.is_symlink():
        return ["App/Kodera.entitlements must be a regular, nonsymlink associated-domains plist"]
    try:
        entitlements = plistlib.loads(read_bytes(path))
    except (plistlib.InvalidFileException, ValueError, ExpatError):
        return ["App/Kodera.entitlements must be a valid associated-domains plist"]
    if isinstance(entitlements, dict) and "com.apple.security.application-groups" in entitlements:
        errors.append("App/Kodera.entitlements must not declare com.apple.security.application-groups")
    elif not isinstance(entitlements, dict) or set(entitlements) != {
        "com.apple.developer.associated-domains", "aps-environment", "keychain-access-groups"
    }:
        errors.append(
            "App/Kodera.entitlements must declare only associated domains, the reviewed push entitlement, "
            "and keychain-access-groups"
        )
    else:
        if entitlements["com.apple.developer.associated-domains"] != list(ASSOCIATED_DOMAINS):
            errors.append("App/Kodera.entitlements must declare exactly the three approved associated domains")
        if entitlements.get("aps-environment") != "$(APS_ENVIRONMENT)":
            errors.append("aps environment must follow the reviewed build setting")
        if entitlements.get("keychain-access-groups") != list(APP_KEYCHAIN_ACCESS_GROUPS):
            errors.append(
                "App/Kodera.entitlements keychain-access-groups must be exactly "
                '["$(AppIdentifierPrefix)io.kodera.app", "$(AppIdentifierPrefix)io.kodera.app.notifications"]'
            )

    nse_path = root / NSE_ENTITLEMENTS
    if not nse_path.is_file() or nse_path.is_symlink():
        errors.append("NotificationService/KoderaNotificationService.entitlements must be a regular, nonsymlink plist")
    else:
        try:
            nse_entitlements = plistlib.loads(read_bytes(nse_path))
        except (plistlib.InvalidFileException, ValueError, ExpatError):
            errors.append("NotificationService/KoderaNotificationService.entitlements must be a valid plist")
        else:
            if isinstance(nse_entitlements, dict) and "com.apple.security.application-groups" in nse_entitlements:
                errors.append(
                    "NotificationService/KoderaNotificationService.entitlements must not declare "
                    "com.apple.security.application-groups"
                )
            elif not isinstance(nse_entitlements, dict) or set(nse_entitlements) != {"keychain-access-groups"}:
                errors.append(
                    "NotificationService/KoderaNotificationService.entitlements must declare only "
                    "keychain-access-groups"
                )
            elif nse_entitlements.get("keychain-access-groups") != list(NSE_KEYCHAIN_ACCESS_GROUPS):
                errors.append(
                    "NotificationService/KoderaNotificationService.entitlements keychain-access-groups must be "
                    'exactly ["$(AppIdentifierPrefix)io.kodera.app.notifications"]'
                )

    nse_info_path = root / NSE_INFO_PLIST
    if not nse_info_path.is_file() or nse_info_path.is_symlink():
        errors.append("NotificationService/Info.plist must be a regular, nonsymlink plist")
    else:
        try:
            nse_info = plistlib.loads(read_bytes(nse_info_path))
        except (plistlib.InvalidFileException, ValueError, ExpatError):
            errors.append("NotificationService/Info.plist must be a valid plist")
        else:
            ns_ext = nse_info.get("NSExtension") if isinstance(nse_info, dict) else None
            if (
                not isinstance(ns_ext, dict)
                or ns_ext.get("NSExtensionPointIdentifier") != "com.apple.usernotifications.service"
                or ns_ext.get("NSExtensionPrincipalClass") != "$(PRODUCT_MODULE_NAME).NotificationService"
            ):
                errors.append(
                    "NotificationService/Info.plist NSExtension must bind NSExtensionPointIdentifier "
                    "= com.apple.usernotifications.service and NSExtensionPrincipalClass = $(PRODUCT_MODULE_NAME).NotificationService"
                )
            if not isinstance(nse_info, dict) or nse_info.get("KoderaAppIdentifierPrefix") != "$(AppIdentifierPrefix)":
                errors.append(
                    "NotificationService/Info.plist must declare KoderaAppIdentifierPrefix = $(AppIdentifierPrefix)"
                )

    project = read_bytes(root / "project.yml").decode("utf-8", "replace")
    # This gate intentionally admits the checked-in XcodeGen block form, not YAML
    # aliases or configuration overrides that could silently change the signed targets.
    active = "\n".join(line.split("#", 1)[0] for line in project.splitlines())
    target = re.search(r"^  Kodera:\n(.*?)(?=^  \S|\Z)", active, re.MULTILINE | re.DOTALL)
    settings = re.search(
        r"^    settings:\n      base:\n(.*?)(?=^ {0,6}\S|\Z)",
        target.group(1) if target else "",
        re.MULTILINE | re.DOTALL,
    )
    base = settings.group(1) if settings else ""
    nse_target = re.search(r"^  KoderaNotificationService:\n(.*?)(?=^  \S|\Z)", active, re.MULTILINE | re.DOTALL)
    nse_settings = re.search(
        r"^    settings:\n      base:\n(.*?)(?=^ {0,6}\S|\Z)",
        nse_target.group(1) if nse_target else "",
        re.MULTILINE | re.DOTALL,
    )
    nse_base = nse_settings.group(1) if nse_settings else ""

    ent_occurrences = re.findall(r"\bCODE_SIGN_ENTITLEMENTS\b", active)
    if (
        len(ent_occurrences) != 2
        or not re.search(r"^        CODE_SIGN_ENTITLEMENTS: " + re.escape(APP_ENTITLEMENTS) + r"[ \t]*$", base, re.MULTILINE)
        or not re.search(r"^        CODE_SIGN_ENTITLEMENTS: " + re.escape(NSE_ENTITLEMENTS) + r"[ \t]*$", nse_base, re.MULTILINE)
    ):
        errors.append(
            f"project.yml must bind Kodera and KoderaNotificationService settings.base CODE_SIGN_ENTITLEMENTS "
            f"exactly to {APP_ENTITLEMENTS} and {NSE_ENTITLEMENTS}, without overrides"
        )

    team_occurrences = re.findall(r"\bDEVELOPMENT_TEAM\b", active)
    if (
        len(team_occurrences) != 2
        or not re.search(r"^        DEVELOPMENT_TEAM: " + re.escape(APP_TEAM_ID) + r"[ \t]*$", base, re.MULTILINE)
        or not re.search(r"^        DEVELOPMENT_TEAM: " + re.escape(APP_TEAM_ID) + r"[ \t]*$", nse_base, re.MULTILINE)
    ):
        errors.append(
            f"project.yml must bind Kodera and KoderaNotificationService settings.base DEVELOPMENT_TEAM "
            f"exactly to {APP_TEAM_ID}, without overrides"
        )

    if not re.search(r'^        APPLICATION_EXTENSION_API_ONLY: "YES"[ \t]*$', nse_base, re.MULTILINE):
        errors.append('project.yml must set KoderaNotificationService APPLICATION_EXTENSION_API_ONLY: "YES"')

    nse_deps_match = re.search(
        r"^    dependencies:\n((?:      - [^\n]+\n(?:        [^\n]+\n)*)+)",
        nse_target.group(1) if nse_target else "",
        re.MULTILINE,
    )
    nse_deps_block = nse_deps_match.group(1) if nse_deps_match else ""
    nse_deps = re.findall(r"^      - (?:package|target|framework|sdk):[ \t]*([^\s#]+)", nse_deps_block, re.MULTILINE)
    forbidden_nse_deps = [dep for dep in nse_deps if dep in NSE_FORBIDDEN_DEPENDENCIES]
    if forbidden_nse_deps:
        errors.append(
            "project.yml KoderaNotificationService must not link forbidden dependency "
            + ", ".join(sorted(set(forbidden_nse_deps)))
        )
    elif set(nse_deps) != NSE_ALLOWED_DEPENDENCIES or len(nse_deps) != len(NSE_ALLOWED_DEPENDENCIES):
        errors.append(
            "project.yml KoderaNotificationService must depend only on KoderaDomain and KoderaNotificationSession"
        )
    elif not re.search(
        r"^      - package:[ \t]*KoderaDomain[ \t]*\n        product:[ \t]*KoderaDomainCore[ \t]*$",
        nse_deps_block,
        re.MULTILINE,
    ):
        errors.append(
            "project.yml KoderaNotificationService must link KoderaDomain with exact product: KoderaDomainCore"
        )

    app_deps_match = re.search(
        r"^    dependencies:\n((?:      - [^\n]+\n(?:        [^\n]+\n)*)+)",
        target.group(1) if target else "",
        re.MULTILINE,
    )
    app_deps_block = app_deps_match.group(1) if app_deps_match else ""
    if not re.search(
        r"^      - target:[ \t]*KoderaNotificationService[ \t]*\n(?:        [^\n]+\n)*?        embed:[ \t]*true[ \t]*$",
        app_deps_block,
        re.MULTILINE,
    ):
        errors.append("project.yml Kodera target must embed KoderaNotificationService with embed: true")

    exclusions = re.search(
        r"^    sources:\n      - path: App\n        excludes:\n((?:          - [^\n]+\n)+)",
        target.group(1) if target else "",
        re.MULTILINE,
    )
    if not exclusions or not re.search(r"^          - Kodera\.entitlements[ \t]*$", exclusions.group(1), re.MULTILINE):
        errors.append("project.yml must exclude Kodera.entitlements from the App source copy")
    nse_exclusions = re.search(
        r"^    sources:\n      - path: NotificationService\n        excludes:\n((?:          - [^\n]+\n)+)",
        nse_target.group(1) if nse_target else "",
        re.MULTILINE,
    )
    if not nse_exclusions or not re.search(
        r"^          - KoderaNotificationService\.entitlements[ \t]*$", nse_exclusions.group(1), re.MULTILINE
    ):
        errors.append(
            "project.yml must exclude KoderaNotificationService.entitlements from the NotificationService source copy"
        )
    return errors


def universal_link_host_findings(info, entitlements):
    """Keep parser admission aligned with the signed Universal Link hosts."""
    hosts = info.get("KoderaUniversalLinkHosts") if isinstance(info, dict) else None
    domains = entitlements.get("com.apple.developer.associated-domains") if isinstance(entitlements, dict) else None
    if not isinstance(hosts, list) or not all(isinstance(host, str) for host in hosts):
        return ["Info.plist KoderaUniversalLinkHosts must match the applinks hosts in App/Kodera.entitlements"]
    applinks = {
        domain[len("applinks:"):].split("?mode=", 1)[0].lower()
        for domain in domains if isinstance(domain, str) and domain.startswith("applinks:")
    } if isinstance(domains, list) else set()
    if not applinks or {host.lower() for host in hosts} != applinks:
        return ["Info.plist KoderaUniversalLinkHosts must match the applinks hosts in App/Kodera.entitlements"]
    return []


def png_chunk_types(raw):
    """Chunk types in file order, or None when the bytes are not a well-formed PNG."""
    if raw[:8] != PNG_SIGNATURE:
        return None
    types, pos = [], 8
    while pos + 12 <= len(raw):
        length, ctype = struct.unpack(">I4s", raw[pos : pos + 8])
        end = pos + 12 + length
        if end > len(raw) or zlib.crc32(raw[pos + 4 : pos + 8 + length]) != struct.unpack(">I", raw[end - 4 : end])[0]:
            return None
        types.append(ctype)
        pos = end
        if ctype == b"IEND":
            return types if pos == len(raw) else None
    return None


def snapshot_reference_findings(root):
    """Snapshot references are well-formed PNGs without metadata chunks."""
    errors = []
    tests = root / "AppTests"
    for path in sorted(tests.glob("**/__Snapshots__/**/*.png")):
        relative = path.relative_to(root).as_posix()
        types = png_chunk_types(read_bytes(path))
        if types is None:
            errors.append(f"{relative} is not a well-formed PNG; re-record it")
            continue
        for ctype in FORBIDDEN_PNG_CHUNKS:
            if ctype in types:
                errors.append(f"{relative} carries a {ctype.decode()} chunk, which the repository refuses; "
                              "re-record it through KoderaSnapshot, which strips it")
    return errors


def remote_packages(active):
    """(name, body, location) for each remote package under project.yml packages:.

    A package is remote when it names a url: or a github: source; local path:
    packages are not pinned here. Keys may carry hyphens and dots.
    """
    packages = re.search(r"^packages:\n(.*?)(?=^\S|\Z)", active, re.MULTILINE | re.DOTALL)
    found = []
    for name, body in re.findall(r"^  ([\w.-]+):[ \t]*\n((?:(?: {4,}.*)?\n)*)", packages.group(1) if packages else "", re.MULTILINE):
        source = re.search(r"^    (url|github):[ \t]*[\"']?([^\"'\s]*)", body, re.MULTILINE)
        if source:
            location = source.group(2) if source.group(1) == "url" else f"https://github.com/{source.group(2)}"
            found.append((name, body, location))
    return found


def package_identity(location):
    """SwiftPM's identity for a source-control location: its last path component, lowercased, without .git."""
    last = location.rstrip("/").rsplit("/", 1)[-1].lower()
    return last[:-4] if last.endswith(".git") else last


def snapshot_dependency_findings(root):
    """The snapshot library is pinned, test-only, locked, and its references stay out of the bundle."""
    errors = []
    project = read_bytes(root / "project.yml").decode("utf-8", "replace")
    active = "\n".join(line.split("#", 1)[0].rstrip() for line in project.splitlines()) + "\n"
    pinned = {}
    for name, body, location in remote_packages(active):
        versions = re.findall(r"^    (exactVersion|version|from|minorVersion|majorVersion|minVersion|maxVersion|branch|revision):",
                              body, re.MULTILINE)
        exact = re.search(r"^    exactVersion:[ \t]*[\"']?([^\"'\s]*)[\"']?[ \t]*$", body, re.MULTILINE)
        if versions != ["exactVersion"]:
            errors.append(f"project.yml package {name} must be pinned with exactVersion only")
        elif not exact or not exact.group(1):
            errors.append(f"project.yml package {name} has an empty exactVersion")
        else:
            pinned[name] = (package_identity(location), exact.group(1))
    app = re.search(r"^  Kodera:\n(.*?)(?=^  \S|\Z)", active, re.MULTILINE | re.DOTALL)
    if app and re.search(rf"\b{SNAPSHOT_PACKAGE}\b", app.group(1)):
        errors.append(f"project.yml links {SNAPSHOT_PACKAGE} into the Kodera app target; it is a KoderaAppTests-only dependency")
    unused = UNUSED_SNAPSHOT_PRODUCTS.search(active)
    if unused:
        errors.append(f"project.yml names {unused.group(0)}; only the SnapshotTesting product is approved")
    tests = re.search(r"^  KoderaAppTests:\n(.*?)(?=^  \S|\Z)", active, re.MULTILINE | re.DOTALL)
    entry = re.search(r"^      - path: AppTests\n((?: {8,}.*\n)*)", tests.group(1) if tests else "", re.MULTILINE)
    # The pattern must be an item of the excludes: list itself, not of a sibling key.
    excludes = re.search(r"^        excludes:\n((?: {10}- .*\n)*)", entry.group(1) if entry else "", re.MULTILINE)
    if not excludes or not SNAPSHOT_EXCLUDE.search(excludes.group(1)):
        errors.append('project.yml KoderaAppTests sources must exclude "**/__Snapshots__/**", '
                      "or two suites recording the same file name fail the build")
    errors += workspace_lock_findings(root, pinned)
    return errors


def workspace_lock_findings(root, pinned):
    """swiftpm/Package.resolved locks the whole graph and agrees with every exactVersion in project.yml."""
    lock = root / WORKSPACE_LOCK
    if not lock.is_file() or lock.is_symlink():
        return [f"{WORKSPACE_LOCK} is missing; it locks the generated workspace's package graph "
                "(see docs/DEVELOPMENT.md)"]
    data = read_json(lock)
    if not isinstance(data, dict) or data.get("version") != 3 or not isinstance(data.get("pins"), list):
        return [f"{WORKSPACE_LOCK} is not a version 3 Package.resolved with a pins list"]
    errors = []
    versions = {}
    for pin in data["pins"]:
        state = pin.get("state") if isinstance(pin, dict) else None
        identity = pin.get("identity") if isinstance(pin, dict) else None
        if not isinstance(state, dict) or not REVISION.fullmatch(str(state.get("revision", ""))) \
                or not state.get("version") or "branch" in state:
            errors.append(f"{WORKSPACE_LOCK} pin {identity!r} must name a released version and its exact revision")
            continue
        versions[identity] = state["version"]
    for name, (identity, version) in sorted(pinned.items()):
        if identity not in versions:
            errors.append(f"{WORKSPACE_LOCK} has no pin for {identity} (project.yml package {name})")
        elif versions[identity] != version:
            errors.append(f"{WORKSPACE_LOCK} pins {identity} {versions[identity]}, "
                          f"but project.yml package {name} has exactVersion {version}")
    return errors


def rel10_tree(root, *, prune_git=True):
    """Walk names without following symlinks or silently omitting unreadable directories."""
    def failed(exc):
        raise Unreadable(f"REL-10 cannot inspect {exc.filename}: {exc.strerror}") from exc

    if root.is_symlink():
        raise Unreadable(f"REL-10 {root} must not be a symlink directory")
    for directory, directories, files in os.walk(root, onerror=failed, followlinks=False):
        for name in directories:
            if prune_git and name == ".git":
                continue
            child = Path(directory) / name
            if child.is_symlink():
                raise Unreadable(f"REL-10 {child} must not be a symlink directory")
        # Never inspect private environment files, even in a supplied artifact.
        entries = sorted(name for name in directories + files if not (prune_git and name == ".git"))
        directories[:] = sorted(name for name in directories
                                if not (prune_git and name == ".git")
                                and name != ".env" and not name.startswith(".env."))
        for name in entries:
            yield Path(directory) / name


def rel10_yaml_active(text):
    """Remove YAML comments, preserving link input in quoted and block scalars.

    Quotes open at scalar boundaries, not at apostrophes inside plain scalars.
    Block scalars are scanned conservatively as link input too.
    """
    active, quote, i = [], None, 0
    scalar_start, flow_depth = True, 0
    block_base, block_indent = None, None
    while i < len(text):
        if (i == 0 or text[i - 1] == "\n") and block_base is not None:
            end = text.find("\n", i)
            end = len(text) if end < 0 else end + 1
            line = text[i:end]
            indent = len(line) - len(line.lstrip(" "))
            blank = not line.strip()
            if block_indent is None and not blank and indent > block_base:
                block_indent = indent
            if blank or (block_indent is not None and indent >= block_indent):
                active.append(line)
                i = end
                continue
            block_base, block_indent = None, None
        char = text[i]
        if quote:
            if char == "\\" and quote == '"' and i + 1 < len(text):
                continuation = re.match(r"\\\r?\n[ \t]*", text[i:])
                if continuation:
                    i += len(continuation.group(0))
                    continue
                # Only double-quoted YAML scalars interpret Unicode escapes.
                escape = re.match(r"\\(?:x([0-9a-fA-F]{2})|u([0-9a-fA-F]{4})|U([0-9a-fA-F]{8}))", text[i:])
                if escape:
                    active.append(chr(int(next(group for group in escape.groups() if group), 16)))
                    i += len(escape.group(0))
                    continue
                active.extend((char, text[i + 1]))
                i += 2
                continue
            active.append(char)
            if char == quote:
                if quote == "'" and text[i:i + 2] == "''":
                    active.append("'")
                    i += 2
                    continue
                quote = None
        elif char == "#" and (i == 0 or text[i - 1].isspace()):
            end = text.find("\n", i)
            end = len(text) if end < 0 else end
            active.append(" " * (end - i))
            i = end
            continue
        else:
            if char in "!&" and scalar_start:
                # Node properties precede the scalar and may be chained.
                if text.startswith("!<", i):
                    end = text.find(">", i + 2)
                    if end < 0:
                        raise ValueError("unterminated YAML verbatim tag")
                    end += 1
                else:
                    end = i + 1
                    while end < len(text) and not text[end].isspace() and text[end] not in ",[]{}":
                        end += 1
                active.append(text[i:end])
                i = end
                continue
            if char in "\"'" and scalar_start:
                quote = char
                scalar_start = False
            elif char in "|>" and scalar_start and re.match(
                    r"[|>](?:[1-9][+-]?|[+-][1-9]?)?[ \t]*(?:#[^\n]*)?(?:\r?\n|$)", text[i:]):
                line_start = text.rfind("\n", 0, i) + 1
                prefix = text[line_start:i]
                block_base = len(prefix) - len(prefix.lstrip(" "))
                digit = re.match(r"[|>][+-]?([1-9])", text[i:])
                block_indent = block_base + int(digit[1]) if digit else None
                scalar_start = False
            elif char == "\n":
                scalar_start = True
            elif char not in " \t\r":
                if char in "[{" and scalar_start:
                    flow_depth += 1
                    scalar_start = True
                elif char in "]}":
                    flow_depth = max(0, flow_depth - 1)
                    scalar_start = False
                elif char == "," and flow_depth:
                    scalar_start = True
                elif char == ":" and (flow_depth or i + 1 == len(text) or text[i + 1].isspace()):
                    scalar_start = True
                elif char in "-?" and scalar_start and (i + 1 == len(text) or text[i + 1].isspace()):
                    scalar_start = True
                else:
                    scalar_start = False
            active.append(char)
        i += 1
    return "".join(active)


def rel10_source_findings(root, info=None):
    """Normative REL-10 source/link gate, in addition to the entitlement allowlist."""
    errors = []
    manifests = {root / "project.yml"}
    for path in rel10_tree(root):
        if path.name == ".env" or path.name.startswith(".env."):
            if path.is_dir():
                raise Unreadable(f"REL-10 {path} is a private environment directory; content cannot be qualified")
            continue
        relative = path.relative_to(root)
        swift_manifest = path.name == "Package.swift" or (path.name.startswith("Package@swift-") and path.suffix == ".swift")
        manifest = swift_manifest or path.suffix.lower() in {".yml", ".yaml"}
        artifact = path.suffix.lower() in {".a", ".dylib", ".xcframework", ".framework"}
        if (manifest or artifact) and path.is_symlink():
            raise Unreadable(f"REL-10 {path} must not be a symlink link input")
        if manifest:
            manifests.add(path)
        if artifact and re.search(r"KoderaCrypto|kodera_rs_ffi", path.name, re.IGNORECASE):
            errors.append(f"REL-10 {relative.as_posix()} contains a forbidden crypto binary/framework; "
                          "export compliance and MPL-2.0 publication must close before linking")
    for path in sorted(manifests):
        if path.is_symlink() or not path.is_file():
            raise Unreadable(f"REL-10 {path} must be a regular, nonsymlink link-input file")
        try:
            text = read_bytes(path).decode("utf-8", "strict")
            active = rel10_swift_active(text, path) if path.suffix == ".swift" else rel10_yaml_active(text)
        except (UnicodeError, ValueError) as exc:
            raise Unreadable(f"REL-10 invalid link input {path}: {exc}") from exc
        match = REL10_LINK_NAME.search(active)
        if match:
            errors.append(f"REL-10 {path.relative_to(root).as_posix()} references {match.group(0)}; "
                          "crypto link inputs are forbidden until export compliance and MPL-2.0 publication close")
    return errors


class Rel10Reader:
    """Account for actual reads, sharing the byte budget across a release bundle."""
    def __init__(self, binary, path, budget):
        self.binary, self.path, self.budget = binary, path, budget
        self.file_bytes = 0

    def read(self, size):
        chunk = self.binary.read(min(size, REL10_MAX_FILE_BYTES - self.file_bytes + 1,
                                     REL10_MAX_TOTAL_BYTES - self.budget["bytes"] + 1))
        self.file_bytes += len(chunk)
        self.budget["bytes"] += len(chunk)
        if self.file_bytes > REL10_MAX_FILE_BYTES:
            raise Unreadable(f"REL-10 {self.path} exceeds the per-file byte limit")
        if self.budget["bytes"] > REL10_MAX_TOTAL_BYTES:
            raise Unreadable("REL-10 release artifact exceeds the total byte limit")
        return chunk


def rel10_binary_symbols(path, *, required=False, budget=None):
    """Bounded byte scan; overlap catches markers split across read boundaries."""
    try:
        with path.open("rb") as binary:
            reader = Rel10Reader(binary, path, budget if budget is not None else {"bytes": 0})
            header = reader.read(8)
            recognized = header[:4] in MACHO_MAGICS or header == b"!<arch>\n"
            if required and not recognized:
                raise Unreadable(f"REL-10 {path} must be a Mach-O binary or static archive")
            if not recognized:
                return []
            found, tail = set(), header
            overlap = max(map(len, REL10_SYMBOLS)) - 1
            while True:
                chunk = reader.read(REL10_CHUNK_SIZE)
                data = tail + chunk
                found.update(marker for marker in REL10_SYMBOLS if marker in data)
                if not chunk:
                    return sorted(found)
                tail = data[-overlap:]
    except OSError as exc:
        raise Unreadable(f"REL-10 cannot inspect binary {path}: {exc.strerror}") from exc


def rel10_release_findings(path):
    """Inspect final content, including static bridge code in the main executable."""
    if not str(path).strip() or "\x00" in str(path):
        raise Unreadable("REL-10 release artifact path must be nonempty and contain no NUL bytes")
    path = Path(path)
    budget = {"bytes": 0}
    plist = None
    if path.is_symlink():
        return [f"REL-10 release artifact {path} must not be a symlink"]
    if path.name == ".env" or path.name.startswith(".env."):
        return ["REL-10 a private environment file cannot be a release artifact"]
    if path.is_file():
        paths, executable = [path], path
    elif path.is_dir() and path.suffix.lower() == ".app":
        try:
            plist = path / "Info.plist"
            if plist.is_symlink() or not plist.is_file():
                raise Unreadable(f"REL-10 {plist} must be a regular, nonsymlink file")
            with plist.open("rb") as binary:
                reader = Rel10Reader(binary, plist, budget)
                chunks = []
                while chunk := reader.read(REL10_CHUNK_SIZE):
                    chunks.append(chunk)
            info = plistlib.loads(b"".join(chunks))
        except (OSError, Unreadable, plistlib.InvalidFileException, ValueError, ExpatError) as exc:
            raise Unreadable(f"REL-10 release Info.plist is missing or unreadable: {exc}") from exc
        if not isinstance(info, dict) or info.get("ITSAppUsesNonExemptEncryption") is not False:
            return ["REL-10 release Info.plist must declare ITSAppUsesNonExemptEncryption = false; "
                    "export declarations and release gates require coordinated qualification"]
        name = info.get("CFBundleExecutable")
        if not isinstance(name, str) or not name or name in {".", ".."} or name.casefold() == ".env" or \
                name.casefold().startswith(".env.") or "\x00" in name or "/" in name or "\\" in name or \
                any(unicodedata.category(char) == "Cc" for char in name) or Path(name).name != name:
            return ["REL-10 release Info.plist must name a bundle-local CFBundleExecutable"]
        executable = path / name
        if executable.is_symlink() or not executable.is_file():
            return ["REL-10 release CFBundleExecutable must exist as a regular, nonsymlink file"]
        try:
            if executable.resolve(strict=True).parent != path.resolve(strict=True):
                raise Unreadable("REL-10 release CFBundleExecutable must resolve inside its bundle")
        except (OSError, RuntimeError) as exc:
            raise Unreadable(f"REL-10 cannot resolve release executable: {exc}") from exc
        paths = rel10_tree(path, prune_git=False)
    else:
        raise Unreadable(f"REL-10 release artifact {path} is not an app bundle or binary")
    errors = []
    executable_checked = False
    for count, entry in enumerate(paths, 1):
        if count > REL10_MAX_BUNDLE_ENTRIES:
            raise Unreadable("REL-10 release artifact exceeds the bundle entry limit")
        relative = entry.relative_to(path) if path.is_dir() else Path(entry.name)
        library = entry.suffix.lower() in {".framework", ".xcframework", ".dylib", ".a"}
        embedded = {part.casefold() for part in relative.parts} & {"frameworks", "sharedframeworks", "plugins"}
        if (library or embedded or entry == path) and re.search(
                r"KoderaCrypto|kodera_rs_ffi", entry.name, re.IGNORECASE):
            errors.append(f"REL-10 release {relative} embeds a forbidden crypto framework/library")
        if entry.is_symlink():
            if "frameworks" in {part.casefold() for part in relative.parts}:
                raise Unreadable(f"D-G3 {entry} must not be a symlink")
            errors.append(f"REL-10 release {relative} must not be a symlink; its content cannot be qualified")
        elif entry.name == ".env" or entry.name.startswith(".env."):
            errors.append(f"REL-10 release {relative} is a private environment file; content was not read")
        elif entry.is_file():
            try:
                is_executable = os.path.samefile(entry, executable)
                is_plist = plist is not None and os.path.samefile(entry, plist)
            except OSError as exc:
                raise Unreadable(f"REL-10 cannot identify release file {entry}: {exc.strerror}") from exc
            if is_plist and not is_executable:
                continue
            markers = rel10_binary_symbols(entry, required=is_executable, budget=budget)
            if is_executable:
                executable_checked = True
            if markers:
                names = ", ".join(marker.decode() for marker in markers)
                errors.append(f"REL-10 release {relative} contains linked crypto symbol {names}; "
                              "export compliance and MPL-2.0 publication must close before release")
        elif not entry.is_dir():
            errors.append(f"REL-10 release {relative} is not a regular file or directory")
    if not executable_checked:
        raise Unreadable("REL-10 release CFBundleExecutable was not checked as a required binary")
    return errors


def _validate_arm64_macho_header(slice_bytes, path):
    """Validate that `slice_bytes` begins with a 64-bit Mach-O header whose cputype is CPU_TYPE_ARM64."""
    if len(slice_bytes) < 8:
        raise Unreadable(f"D-G3 {path} is truncated and cannot be inspected as an arm64 Mach-O")
    if slice_bytes[:4] == b"\xcf\xfa\xed\xfe":  # 64-bit little-endian Mach-O
        cputype = struct.unpack("<I", slice_bytes[4:8])[0]
    elif slice_bytes[:4] == b"\xfe\xed\xfa\xcf":  # 64-bit big-endian Mach-O
        cputype = struct.unpack(">I", slice_bytes[4:8])[0]
    else:
        raise Unreadable(f"D-G3 {path} is not a 64-bit arm64 Mach-O binary")
    if cputype != CPU_TYPE_ARM64:
        raise Unreadable(f"D-G3 {path} Mach-O architecture (0x{cputype:x}) is not arm64")


def _extract_arm64_macho_slice(path):
    """Return (slice_bytes, slice_size) for a 64-bit arm64 Mach-O or the arm64 slice of a fat Mach-O.

    Fails closed (raises Unreadable) if a fat Mach-O lacks an arm64 slice, if an extracted slice's
    embedded Mach-O header disagrees with CPU_TYPE_ARM64, or if a thin Mach-O carries cputype 0 or
    any non-arm64 CPU type.
    """
    raw = read_bytes(path)
    if len(raw) < 8:
        raise Unreadable(f"D-G3 {path} is truncated and cannot be inspected as an arm64 Mach-O")
    magic = struct.unpack(">I", raw[:4])[0]
    if magic == 0xCAFEBABE:  # 32-bit fat Mach-O (big-endian)
        nfat = struct.unpack(">I", raw[4:8])[0]
        for idx in range(nfat):
            off = 8 + idx * 20
            if off + 20 > len(raw):
                break
            cputype, _sub, slice_off, slice_size, _align = struct.unpack(">IIIII", raw[off : off + 20])
            if cputype == CPU_TYPE_ARM64 and slice_off + slice_size <= len(raw) and slice_size > 0:
                slice_bytes = raw[slice_off : slice_off + slice_size]
                _validate_arm64_macho_header(slice_bytes, path)
                return slice_bytes, slice_size
        raise Unreadable(f"D-G3 {path} fat Mach-O contains no arm64 slice")
    if magic == 0xCAFEBABF:  # 64-bit fat Mach-O (big-endian)
        nfat = struct.unpack(">I", raw[4:8])[0]
        for idx in range(nfat):
            off = 8 + idx * 32
            if off + 32 > len(raw):
                break
            cputype, _sub, slice_off, slice_size, _align, _res = struct.unpack(">IIQQII", raw[off : off + 32])
            if cputype == CPU_TYPE_ARM64 and slice_off + slice_size <= len(raw) and slice_size > 0:
                slice_bytes = raw[slice_off : slice_off + slice_size]
                _validate_arm64_macho_header(slice_bytes, path)
                return slice_bytes, slice_size
        raise Unreadable(f"D-G3 {path} fat Mach-O contains no arm64 slice")
    _validate_arm64_macho_header(raw, path)
    return raw, len(raw)


def _stripped_arm64_binary_bytes(path):
    """Measure the stripped arm64 Mach-O size without mutating the supplied release bundle."""
    slice_bytes, slice_size = _extract_arm64_macho_slice(path)
    strip_bin = shutil.which("strip")
    if not strip_bin or slice_size < 4096:
        return slice_size
    try:
        with tempfile.TemporaryDirectory(prefix="kodera-dg3-") as tmpdir:
            candidate = Path(tmpdir) / "binary"
            candidate.write_bytes(slice_bytes)
            result = subprocess.run(
                [strip_bin, "-x", str(candidate)],
                capture_output=True,
                check=False,
            )
            if result.returncode == 0 and candidate.is_file():
                stripped_size = candidate.stat().st_size
                if 0 < stripped_size <= slice_size:
                    return stripped_size
    except OSError:
        pass
    return slice_size


def dg3_size_budget_findings(path):
    """Measure D-G3 combined incremental binary size on a Release .app bundle (< 20,000,000 B).

    Sums thinned/stripped arm64 embedded media frameworks (LiveKitWebRTC + RustLiveKitFFI + any
    other Frameworks binaries, excluding .dSYM), the stripped arm64 app binary delta over the
    measured pre-LiveKit Release baseline, and the recorded arm64 libkodera_rs_ffi.a baseline.
    Fails closed (raises Unreadable) if a .app bundle has missing/invalid Info.plist, executable,
    symlinked Frameworks, or non-arm64 Mach-O slices. Returns (errors, summary_line_or_none, warnings).
    """
    app_path = Path(path)
    if app_path.is_file() and not app_path.is_symlink():
        # Standalone Mach-O artifacts are verified by REL-10; D-G3 measures full .app bundles.
        return [], None, []
    if app_path.is_symlink() or not (app_path.is_dir() and app_path.suffix.lower() == ".app"):
        raise Unreadable(f"D-G3 release artifact {path} is not a regular .app bundle")
    plist_path = app_path / "Info.plist"
    if plist_path.is_symlink() or not plist_path.is_file():
        raise Unreadable(f"D-G3 {plist_path} must be a regular, nonsymlink file")
    try:
        info = plistlib.loads(read_bytes(plist_path))
    except (Unreadable, plistlib.InvalidFileException, ValueError, ExpatError) as exc:
        raise Unreadable(f"D-G3 {plist_path} is unreadable: {exc}") from exc
    exec_name = info.get("CFBundleExecutable") if isinstance(info, dict) else None
    if not isinstance(exec_name, str) or not exec_name or "/" in exec_name or "\\" in exec_name:
        raise Unreadable(f"D-G3 {plist_path} must name a valid bundle-local CFBundleExecutable")
    executable = app_path / exec_name
    if executable.is_symlink() or not executable.is_file():
        raise Unreadable(f"D-G3 executable {executable} must exist as a regular, nonsymlink file")

    stripped_app_bytes = _stripped_arm64_binary_bytes(executable)
    app_binary_delta = max(0, stripped_app_bytes - DG3_APP_BINARY_BASELINE_BYTES)

    livekit_webrtc_bytes = 0
    rust_livekit_ffi_bytes = 0
    other_frameworks_bytes = 0
    appex_bytes = 0

    frameworks_dir = app_path / "Frameworks"
    if frameworks_dir.is_symlink():
        raise Unreadable(f"D-G3 {frameworks_dir} must not be a symlink")
    if frameworks_dir.is_dir():
        for entry in sorted(frameworks_dir.iterdir()):
            if entry.is_symlink():
                raise Unreadable(f"D-G3 {entry} must not be a symlink")
            if entry.name.endswith(".dSYM"):
                continue
            if entry.is_dir() and entry.suffix == ".framework":
                fw_name = entry.stem
                fw_binary = entry / fw_name
                if fw_binary.is_symlink():
                    raise Unreadable(f"D-G3 {fw_binary} must not be a symlink")
                if fw_binary.is_file():
                    fw_size = _stripped_arm64_binary_bytes(fw_binary)
                else:
                    fw_size = 0
                    for child in entry.rglob("*"):
                        if child.is_symlink():
                            raise Unreadable(f"D-G3 {child} must not be a symlink")
                        if child.is_file() and not any(part.endswith(".dSYM") for part in child.parts):
                            fw_size += child.stat().st_size
                if fw_name == "LiveKitWebRTC":
                    livekit_webrtc_bytes += fw_size
                elif fw_name == "RustLiveKitFFI":
                    rust_livekit_ffi_bytes += fw_size
                else:
                    other_frameworks_bytes += fw_size
            elif entry.is_file() and entry.suffix == ".dylib":
                other_frameworks_bytes += _stripped_arm64_binary_bytes(entry)

    plugins_dir = app_path / "PlugIns"
    found_nse_appex = False
    if plugins_dir.is_symlink():
        raise Unreadable(f"D-G3 {plugins_dir} must not be a symlink")
    if plugins_dir.is_dir():
        for entry in sorted(plugins_dir.iterdir()):
            if entry.is_symlink():
                raise Unreadable(f"D-G3 {entry} must not be a symlink")
            if entry.name.endswith(".dSYM"):
                continue
            if entry.is_dir() and entry.suffix == ".appex":
                if entry.name == NSE_REQUIRED_APPEX_NAME:
                    found_nse_appex = True
                ext_plist = entry / "Info.plist"
                if ext_plist.is_symlink() or not ext_plist.is_file():
                    raise Unreadable(f"D-G3 {ext_plist} must be a regular, nonsymlink file")
                try:
                    ext_info = plistlib.loads(read_bytes(ext_plist))
                except (Unreadable, plistlib.InvalidFileException, ValueError, ExpatError) as exc:
                    raise Unreadable(f"D-G3 {ext_plist} is unreadable: {exc}") from exc
                ext_exec_name = ext_info.get("CFBundleExecutable") if isinstance(ext_info, dict) else None
                if not isinstance(ext_exec_name, str) or not ext_exec_name or "/" in ext_exec_name or "\\" in ext_exec_name:
                    raise Unreadable(f"D-G3 {ext_plist} must name a valid bundle-local CFBundleExecutable")
                ext_executable = entry / ext_exec_name
                if ext_executable.is_symlink() or not ext_executable.is_file():
                    raise Unreadable(f"D-G3 extension executable {ext_executable} must exist as a regular, nonsymlink file")
                appex_bytes += _stripped_arm64_binary_bytes(ext_executable)

    combined_bytes = (
        livekit_webrtc_bytes
        + rust_livekit_ffi_bytes
        + other_frameworks_bytes
        + appex_bytes
        + app_binary_delta
        + DG3_RUST_FFI_BASELINE_BYTES
    )
    breakdown = (
        f"LiveKitWebRTC={livekit_webrtc_bytes:,} B, "
        f"RustLiveKitFFI={rust_livekit_ffi_bytes:,} B, "
        f"other_frameworks={other_frameworks_bytes:,} B, "
        f"appex_binaries={appex_bytes:,} B, "
        f"app_binary_delta={app_binary_delta:,} B (stripped_arm64={stripped_app_bytes:,} B), "
        f"kodera_rs_ffi_baseline={DG3_RUST_FFI_BASELINE_BYTES:,} B"
    )
    remaining_bytes = DG3_COMBINED_BUDGET_BYTES - combined_bytes
    summary = (
        f"D-G3 size budget: {combined_bytes:,} B / {DG3_COMBINED_BUDGET_BYTES:,} B "
        f"(remaining={remaining_bytes:,} B; {breakdown})"
    )
    dg3_errors = []
    dg3_warnings = []
    if not found_nse_appex:
        dg3_errors.append(
            f"D-G3 release bundle must embed PlugIns/{NSE_REQUIRED_APPEX_NAME}"
        )
    if combined_bytes >= DG3_COMBINED_BUDGET_BYTES:
        dg3_errors.append(
            f"D-G3 combined release binary size ({combined_bytes:,} B) reaches or exceeds the "
            f"{DG3_COMBINED_BUDGET_BYTES:,} B budget ({breakdown})"
        )
    elif remaining_bytes < DG3_WARNING_HEADROOM_BYTES:
        dg3_warnings.append(
            f"D-G3 release binary headroom is below {DG3_WARNING_HEADROOM_BYTES:,} B "
            f"({remaining_bytes:,} B remaining; {combined_bytes:,} B / {DG3_COMBINED_BUDGET_BYTES:,} B; {breakdown})"
        )
    return dg3_errors, summary, dg3_warnings


def _paeth(a, b, c):
    p = a + b - c
    pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
    if pa <= pb and pa <= pc:
        return a
    return b if pb <= pc else c


def _decode_rgb8_png(raw_bytes):
    sig = b"\x89PNG\r\n\x1a\n"
    if len(raw_bytes) < 33 or raw_bytes[:8] != sig:
        return None, ["AppIcon-1024.png must be an opaque 1024x1024 8-bit RGB PNG without alpha"]
    pos = 8
    ihdr = None
    idat_parts = []
    saw_iend = False
    text_chunks = {b"tEXt", b"zTXt", b"iTXt"}
    errors = []
    while pos + 8 <= len(raw_bytes):
        length, ctype = struct.unpack(">I4s", raw_bytes[pos : pos + 8])
        pos += 8
        if pos + length + 4 > len(raw_bytes):
            return None, ["AppIcon-1024.png must be an opaque 1024x1024 8-bit RGB PNG without alpha"]
        data = raw_bytes[pos : pos + length]
        pos += length + 4
        if ctype in text_chunks:
            errors.append("AppIcon-1024.png carries PNG text metadata; strip all text chunks")
        elif ctype == b"IHDR":
            if length != 13:
                return None, ["AppIcon-1024.png must be an opaque 1024x1024 8-bit RGB PNG without alpha"]
            ihdr = struct.unpack(">IIBBBBB", data)
        elif ctype == b"IDAT":
            idat_parts.append(data)
        elif ctype == b"IEND":
            saw_iend = True
            break
    if ihdr is None or not saw_iend or not idat_parts:
        return None, errors or ["AppIcon-1024.png must be an opaque 1024x1024 8-bit RGB PNG without alpha"]
    width, height, bit_depth, color_type, comp, filt, interlace = ihdr
    if (width, height, bit_depth, color_type, comp, filt, interlace) != (1024, 1024, 8, 2, 0, 0, 0):
        errors.append("AppIcon-1024.png must be an opaque 1024x1024 8-bit RGB PNG without alpha")
        return None, errors
    try:
        inflated = zlib.decompress(b"".join(idat_parts))
    except zlib.error:
        errors.append("AppIcon-1024.png must be an opaque 1024x1024 8-bit RGB PNG without alpha")
        return None, errors
    stride = width * 3
    if len(inflated) != height * (stride + 1):
        errors.append("AppIcon-1024.png must be an opaque 1024x1024 8-bit RGB PNG without alpha")
        return None, errors
    pixels = bytearray(height * stride)
    for y in range(height):
        fbyte = inflated[y * (stride + 1)]
        src_off = y * (stride + 1) + 1
        dst_off = y * stride
        prev_off = (y - 1) * stride
        if fbyte == 0:
            pixels[dst_off : dst_off + stride] = inflated[src_off : src_off + stride]
        elif fbyte == 1:
            for i in range(stride):
                left = pixels[dst_off + i - 3] if i >= 3 else 0
                pixels[dst_off + i] = (inflated[src_off + i] + left) & 0xFF
        elif fbyte == 2:
            for i in range(stride):
                up = pixels[prev_off + i] if y > 0 else 0
                pixels[dst_off + i] = (inflated[src_off + i] + up) & 0xFF
        elif fbyte == 3:
            for i in range(stride):
                left = pixels[dst_off + i - 3] if i >= 3 else 0
                up = pixels[prev_off + i] if y > 0 else 0
                pixels[dst_off + i] = (inflated[src_off + i] + ((left + up) >> 1)) & 0xFF
        elif fbyte == 4:
            for i in range(stride):
                left = pixels[dst_off + i - 3] if i >= 3 else 0
                up = pixels[prev_off + i] if y > 0 else 0
                up_left = pixels[prev_off + i - 3] if (y > 0 and i >= 3) else 0
                pixels[dst_off + i] = (inflated[src_off + i] + _paeth(left, up, up_left)) & 0xFF
        else:
            errors.append("AppIcon-1024.png must be an opaque 1024x1024 8-bit RGB PNG without alpha")
            return None, errors
    return pixels, errors


def app_icon_findings(root):
    errors = []
    project = read_bytes(root / "project.yml").decode("utf-8", "replace")
    active = "\n".join(line.split("#", 1)[0] for line in project.splitlines())
    if not re.search(r"^[ \t]*-[ \t]*path:[ \t]*App/Resources/Assets\.xcassets[ \t]*$", active, re.MULTILINE):
        errors.append("project.yml must bundle App/Resources/Assets.xcassets")
    target = re.search(r"^  Kodera:\n(.*?)(?=^  \S|\Z)", active, re.MULTILINE | re.DOTALL)
    settings = re.search(
        r"^    settings:\n      base:\n(.*?)(?=^ {0,6}\S|\Z)",
        target.group(1) if target else "",
        re.MULTILINE | re.DOTALL,
    )
    base = settings.group(1) if settings else ""
    if not re.search(r"^        ASSETCATALOG_COMPILER_APPICON_NAME: AppIcon[ \t]*$", base, re.MULTILINE):
        errors.append("project.yml must bind Kodera settings.base ASSETCATALOG_COMPILER_APPICON_NAME to AppIcon")

    iconset = root / "App/Resources/Assets.xcassets/AppIcon.appiconset"
    contents = read_json(iconset / "Contents.json")
    want_images = [{"filename": "AppIcon-1024.png", "idiom": "universal", "platform": "ios", "size": "1024x1024"}]
    if contents.get("images") != want_images:
        errors.append("AppIcon.appiconset/Contents.json must declare a single 1024x1024 universal iOS icon AppIcon-1024.png")

    png_bytes = read_bytes(iconset / "AppIcon-1024.png")
    pixels, png_errors = _decode_rgb8_png(png_bytes)
    errors.extend(png_errors)
    if pixels is not None:
        stride = 1024 * 3
        corners = [
            tuple(pixels[0:3]),
            tuple(pixels[(1023 * 3) : (1023 * 3 + 3)]),
            tuple(pixels[(1023 * stride) : (1023 * stride + 3)]),
            tuple(pixels[(1023 * stride + 1023 * 3) : (1023 * stride + 1023 * 3 + 3)]),
        ]
        if any(c != (8, 9, 10) for c in corners):
            errors.append("AppIcon-1024.png background must be exact Noir 950 (#08090A), never blue or light")
        has_givre = False
        for y in range(256, 768, 4):
            row = y * stride
            for x in range(256, 768, 4):
                off = row + x * 3
                if (pixels[off], pixels[off + 1], pixels[off + 2]) == (238, 243, 248):
                    has_givre = True
                    break
            if has_givre:
                break
        if not has_givre:
            errors.append("AppIcon-1024.png lacks the Givre (#EEF3F8) Kodera monogram")
    return errors


def store_distribution_findings(root, info):
    errors = []
    if info.get("ITSAppUsesNonExemptEncryption") is not False:
        errors.append("Info.plist must declare ITSAppUsesNonExemptEncryption = false for TestFlight export compliance")

    privacy_path = root / "App/PrivacyInfo.xcprivacy"
    try:
        privacy_manifest = plistlib.loads(read_bytes(privacy_path))
    except (plistlib.InvalidFileException, ValueError, ExpatError) as exc:
        raise Unreadable(f"App/PrivacyInfo.xcprivacy is not a valid property list: {exc}") from exc
    if not isinstance(privacy_manifest, dict):
        errors.append("App/PrivacyInfo.xcprivacy must be a property-list dictionary")
    else:
        if privacy_manifest.get("NSPrivacyTracking") is not False:
            errors.append("App/PrivacyInfo.xcprivacy must declare NSPrivacyTracking = false")
        if privacy_manifest.get("NSPrivacyTrackingDomains") != []:
            errors.append("App/PrivacyInfo.xcprivacy must declare empty NSPrivacyTrackingDomains")
        collected = privacy_manifest.get("NSPrivacyCollectedDataTypes")
        want_collected_types = [
            "NSPrivacyCollectedDataTypeName",
            "NSPrivacyCollectedDataTypeEmailAddress",
            "NSPrivacyCollectedDataTypeUserID",
            "NSPrivacyCollectedDataTypeEmailsOrTextMessages",
            "NSPrivacyCollectedDataTypeAudioData",
            "NSPrivacyCollectedDataTypeOtherUserContent",
        ]
        if (
            not isinstance(collected, list)
            or [item.get("NSPrivacyCollectedDataType") for item in collected if isinstance(item, dict)] != want_collected_types
            or any(
                item.get("NSPrivacyCollectedDataTypeLinked") is not True
                or item.get("NSPrivacyCollectedDataTypeTracking") is not False
                or item.get("NSPrivacyCollectedDataTypePurposes") != ["NSPrivacyCollectedDataTypePurposeAppFunctionality"]
                for item in collected
                if isinstance(item, dict)
            )
        ):
            errors.append("App/PrivacyInfo.xcprivacy must declare non-tracking AppFunctionality collected data types")
        want_api = [{
            "NSPrivacyAccessedAPIType": "NSPrivacyAccessedAPICategoryUserDefaults",
            "NSPrivacyAccessedAPITypeReasons": ["CA92.1"],
        }]
        if privacy_manifest.get("NSPrivacyAccessedAPITypes") != want_api:
            errors.append("App/PrivacyInfo.xcprivacy must declare NSPrivacyAccessedAPICategoryUserDefaults with reason CA92.1")

    project = read_bytes(root / "project.yml").decode("utf-8", "replace")
    active = "\n".join(line.split("#", 1)[0] for line in project.splitlines())
    has_resource = bool(re.search(r"^[ \t]*-[ \t]*path:[ \t]*App/PrivacyInfo\.xcprivacy[ \t]*$", active, re.MULTILINE))
    has_exclude = bool(re.search(r"^          - PrivacyInfo\.xcprivacy[ \t]*$", active, re.MULTILINE))
    if not (has_resource and has_exclude):
        errors.append("project.yml must bundle App/PrivacyInfo.xcprivacy as a resource and exclude it from App sources")

    export_path = root / "Config/ExportOptions.plist"
    try:
        export_options = plistlib.loads(read_bytes(export_path))
    except (plistlib.InvalidFileException, ValueError, ExpatError) as exc:
        raise Unreadable(f"Config/ExportOptions.plist is not a valid property list: {exc}") from exc
    if (not isinstance(export_options, dict)
            or export_options.get("method") != "app-store-connect"
            or export_options.get("teamID") != APP_TEAM_ID):
        errors.append("Config/ExportOptions.plist must bind method = app-store-connect and teamID = UF5852SF57")
    return errors


def findings(root):
    app = root / "App"
    # Validate link-input paths before the other checks can read through them.
    errors = rel10_source_findings(root)
    errors += config_findings(root / "Config")
    errors += stray_setting_findings(root)
    errors += association_findings(root)
    errors += app_icon_findings(root)
    errors += snapshot_reference_findings(root)
    errors += snapshot_dependency_findings(root)

    pin = read_json(app / "Generated/TokenProvenance.json")
    tokens = app / "Generated/KoderaTokens.swift"
    if sha256(tokens) != pin.get("generatedSha256"):
        errors.append("App/Generated/KoderaTokens.swift differs from TokenProvenance.json generatedSha256; regenerate it, do not edit it")
    if pin.get("format") != TOKEN_FORMAT:
        errors.append(f"TokenProvenance.json format is not {TOKEN_FORMAT}")
    if pin.get("producerCommit") != PRODUCER_COMMIT_PIN:
        errors.append("TokenProvenance.json producerCommit is not the qualified token producer")
    source_sha = pin.get("sourceSha256")
    if source_sha != SOURCE_SHA256_PIN or source_sha not in read_bytes(tokens).decode("utf-8", "replace"):
        errors.append("KoderaTokens.swift does not carry the sourceSha256 recorded in TokenProvenance.json")

    catalogue = read_json(app / "Resources/Localizable.xcstrings")
    strings = catalogue.get("strings", {})
    if catalogue.get("sourceLanguage") != SOURCE_LANGUAGE:
        errors.append(f"Localizable.xcstrings sourceLanguage is not {SOURCE_LANGUAGE}")
    for key, entry in sorted(strings.items()):
        for lang in LANGUAGES:
            unit = (entry or {}).get("localizations", {}).get(lang, {}).get("stringUnit", {})
            if unit.get("state") != "translated" or not unit.get("value"):
                errors.append(f"Localizable.xcstrings: {key} has no {lang} translation")
    for (key, lang), want in PINNED_COPY.items():
        value = (strings.get(key) or {}).get("localizations", {}).get(lang, {}).get("stringUnit", {}).get("value")
        if value is not None and value != want:
            errors.append(f"Localizable.xcstrings: {key} ({lang}) must read \"{want}\"")
    for key in REQUIRED_KEYS:
        if key not in strings:
            errors.append(f"Localizable.xcstrings lacks required accessible copy {key}")
    # Reuse complete lexical literals for missing-copy checks and DEBUG
    # classification. Keep prefix recognition only to identify missing keys:
    # ordinary dotted strings such as SF Symbol names are not catalogue keys.
    references = None
    try:
        references = jargon_references(root)
    except JargonInvalid as exc:
        errors.append(str(exc))
    prefixes = sorted({key.split(".", 1)[0] for key in [*strings, *REQUIRED_KEYS] if "." in key})
    key_shape = re.compile(r"(?:" + "|".join(map(re.escape, prefixes)) + r")\.[a-z0-9_.-]+")
    used = {literal for literal in (references or {}) if key_shape.fullmatch(literal)}
    for key in sorted(used - set(strings)):
        errors.append(f"Localizable.xcstrings lacks {key}, referenced in App/")
    # Dead keys (p0-copy R2): every Localizable key has at least one reference, release or DEBUG, as the
    # jargon lexer defines it (p0-jargonci §2.3): a complete string literal in code, never a comment.
    # InfoPlist.xcstrings is outside this rule: Info.plist, not Swift, names its keys (checked below).
    if references is not None:
        for key in sorted(set(strings) - set(references)):
            errors.append(f"Localizable.xcstrings: {key} is referenced nowhere in App/; delete the unused key")

    try:
        info = plistlib.loads(read_bytes(app / "Info.plist"))
        try:
            entitlements = plistlib.loads(read_bytes(root / APP_ENTITLEMENTS))
        except (Unreadable, plistlib.InvalidFileException, ValueError, ExpatError):
            entitlements = None
        if entitlements is not None:
            errors += universal_link_host_findings(info, entitlements)
    except plistlib.InvalidFileException as exc:
        raise Unreadable(f"App/Info.plist is not a valid property list: {exc}") from exc
    fonts = read_json(app / "Resources/Fonts/manifest.json").get("fonts", [])
    if set(info.get("UIAppFonts", [])) != {"Fonts/" + f["file"] for f in fonts}:
        errors.append("Info.plist UIAppFonts differs from Resources/Fonts/manifest.json")
    for font in fonts:
        if sha256(app / "Resources/Fonts" / font["file"]) != font["sha256"]:
            errors.append(f"font {font['file']} differs from its manifest hash")
    notices = len(list((app / "Resources/Licenses").glob("OFL-*.txt")))
    if notices != LICENCE_NOTICES:
        errors.append(f"expected {LICENCE_NOTICES} OFL font licence notices in Resources/Licenses, found {notices}")

    for key in FORBIDDEN_PLIST_KEYS:
        if key in info:
            errors.append(f"Info.plist declares {key}, a capability this app has not qualified")
    if info.get("UIBackgroundModes") != ["audio", "fetch", "remote-notification"]:
        errors.append("Info.plist must declare exactly audio, fetch and remote-notification background modes (no voip)")
    for swift_file in sorted(app.rglob("*.swift")):
        if not swift_file.is_file() or swift_file.is_symlink():
            continue
        swift_text = read_bytes(swift_file).decode("utf-8", errors="replace")
        if "PKPushRegistry" in swift_text:
            rel = swift_file.relative_to(root).as_posix()
            errors.append(f"{rel}: direct PKPushRegistry usage is forbidden while PushKit VoIP is unprovisioned")
    if info.get("BGTaskSchedulerPermittedIdentifiers") != ["io.kodera.app.matrix-reexchange"]:
        errors.append("Info.plist must declare exactly the session renewal background identifier")
    if info.get("NSBonjourServices") != ["_kodera-prox._udp"]:
        errors.append("Info.plist must declare only the foreground proximity Bonjour service")
    for key in info:
        if key.startswith("NSLocation"):
            errors.append("Info.plist requests location access; proximity uses no location permission")
    if info.get("CFBundleDevelopmentRegion") != SOURCE_LANGUAGE:
        errors.append(f"Info.plist CFBundleDevelopmentRegion must be {SOURCE_LANGUAGE}")
    if info.get("KoderaAppIdentifierPrefix") != "$(AppIdentifierPrefix)":
        errors.append("Info.plist must declare KoderaAppIdentifierPrefix = $(AppIdentifierPrefix)")
    nse_cat_path = root / NSE_LOCALIZABLE
    if not nse_cat_path.is_file() or nse_cat_path.is_symlink():
        errors.append("NotificationService/Resources/Localizable.xcstrings must exist as a regular file")
    else:
        nse_cat = read_json(nse_cat_path)
        nse_strings = nse_cat.get("strings", {}) if isinstance(nse_cat, dict) else {}
        nse_required = {"push.new_message", "push.new_confidential_message"}
        if nse_cat.get("sourceLanguage") != SOURCE_LANGUAGE or set(nse_strings) != nse_required:
            errors.append("NotificationService/Resources/Localizable.xcstrings must define exactly push.new_message and push.new_confidential_message")
        else:
            for key in sorted(nse_required):
                for lang in LANGUAGES:
                    nse_val = (nse_strings.get(key) or {}).get("localizations", {}).get(lang, {}).get("stringUnit", {}).get("value")
                    app_val = (strings.get(key) or {}).get("localizations", {}).get(lang, {}).get("stringUnit", {}).get("value")
                    if not nse_val or (app_val and nse_val != app_val):
                        errors.append(f"NotificationService/Resources/Localizable.xcstrings: {key} ({lang}) must match App/Resources/Localizable.xcstrings")
    if "path: NotificationService/Resources/Localizable.xcstrings" not in read_bytes(root / "project.yml").decode("utf-8"):
        errors.append("project.yml must bundle NotificationService/Resources/Localizable.xcstrings")
    privacy = read_json(app / "Resources/InfoPlist.xcstrings")
    privacy_keys = {
        "NSBluetoothAlwaysUsageDescription",
        "NSCameraUsageDescription",
        "NSLocalNetworkUsageDescription",
        "NSMicrophoneUsageDescription",
    }
    if privacy.get("sourceLanguage") != SOURCE_LANGUAGE or set(privacy.get("strings", {})) != privacy_keys:
        errors.append("InfoPlist.xcstrings must contain exactly the English-source proximity permission descriptions")
    for key in sorted(privacy_keys):
        if not isinstance(info.get(key), str) or not info[key].strip():
            errors.append(f"Info.plist lacks the foreground proximity permission description {key}")
        for language in LANGUAGES:
            unit = privacy.get("strings", {}).get(key, {}).get("localizations", {}).get(language, {}).get("stringUnit", {})
            if unit.get("state") != "translated" or not unit.get("value"):
                errors.append(f"InfoPlist.xcstrings: {key} has no {language} translation")
        english = privacy.get("strings", {}).get(key, {}).get("localizations", {}).get("en", {}).get("stringUnit", {}).get("value")
        if info.get(key) and english and info[key] != english:
            errors.append(f"Info.plist {key} differs from its English permission description")
    if "path: App/Resources/InfoPlist.xcstrings" not in read_bytes(root / "project.yml").decode("utf-8"):
        errors.append("project.yml must bundle the localized proximity permission descriptions")
    for key, setting in DEPLOYMENT_PLIST_KEYS.items():
        reference = f"$({setting})"
        if key not in info:
            errors.append(f"Info.plist lacks {key}; it must be the build-setting reference {reference}")
        elif info[key] != reference:
            errors.append(f"Info.plist sets {key} to a literal; only the build-setting reference {reference} is allowed")

    for source in sorted(app.rglob("*.swift")):
        relative = source.relative_to(app)
        text = read_bytes(source).decode("utf-8", "replace")
        for pattern, finding in CODE_LITERALS:
            for match in pattern.finditer(text):
                number = text.count("\n", 0, match.start()) + 1
                errors.append(f"App/{relative.as_posix()}:{number} {finding}")
        if relative.parts[0] == "Generated":
            continue
        for number, line in enumerate(text.splitlines(), 1):
            for family, pattern in DESIGN_LITERALS:
                if pattern.search(line):
                    errors.append(f"App/{relative.as_posix()}:{number} writes {family}; use the generated tokens")

    errors += store_distribution_findings(root, info)
    errors += commercial_findings(root, strings, info)
    if references is not None:
        errors += jargon_findings(root, references)
    return errors


def plist_strings(value):
    """Every key and string value of a property list, at any depth."""
    if isinstance(value, dict):
        for key, item in value.items():
            yield key
            yield from plist_strings(item)
    elif isinstance(value, list):
        for item in value:
            yield from plist_strings(item)
    elif isinstance(value, str):
        yield value


def commercial_findings(root, strings, info):
    errors = []
    for key, entry in sorted(strings.items()):
        errors += companion_findings(f"Localizable.xcstrings: {key}", key, COPY_RULES, numbered=False)
        for lang, localization in sorted((entry or {}).get("localizations", {}).items()):
            value = localization.get("stringUnit", {}).get("value") or ""
            errors += companion_findings(f"Localizable.xcstrings: {key} ({lang})", value, COPY_RULES, numbered=False)
    errors += companion_findings("Info.plist", "\n".join(plist_strings(info)), COPY_RULES, numbered=False)

    app = root / "App"
    for source in sorted(app.rglob("*.swift")):
        relative = source.relative_to(app)
        if relative.parts[0] == "Generated":
            continue
        errors += companion_findings(f"App/{relative.as_posix()}", read_bytes(source).decode("utf-8", "replace"),
                                     APP_CODE_RULES)

    errors += companion_findings("project.yml", read_bytes(root / "project.yml").decode("utf-8", "replace"),
                                 LIBRARY_RULES)
    packages = root / "packages"
    library = sorted(packages.glob("*/Package.swift")) + sorted(packages.glob("*/Sources/**/*.swift"))
    if len(library) < 2:
        raise Unreadable(f"cannot read {packages}: no Swift package manifest and sources")
    for source in library:
        text = read_bytes(source).decode("utf-8", "replace")
        if source.relative_to(root).as_posix() == "packages/KoderaClient/Sources/KoderaClient/Proximity/CoreProximityClient.swift":
            text = text.replace('"/api/v1/proximity/checkout"', '""')
        errors += companion_findings(source.relative_to(root).as_posix(), text, LIBRARY_RULES)
    return errors


JARGON_OTHER_PLATFORM = "android"

# Jargon policy is deliberately self-contained in each mobile checker: either
# mobile job can run without importing the other platform's tooling.
class JargonInvalid(ValueError):
    pass


def canonical_json(value):
    return (json.dumps(value, ensure_ascii=False, indent=2) + "\n").encode("utf-8")


def one_line(value, limit):
    return isinstance(value, str) and bool(value.strip()) and len(value) <= limit and not any(
        c in value for c in "\r\n\v\f\x85\u2028\u2029"
    )


def jargon_terms(root):
    path = root / "scripts/ci/jargon-terms.json"
    raw = read_bytes(path)
    # The platform is fixed by the checker, including for scratch fixture roots.
    other = JARGON_OTHER_PLATFORM
    if raw != read_bytes(root.resolve().parent / other / "scripts/ci/jargon-terms.json"):
        raise JargonInvalid(f"jargon-terms.json differs from apps/{other}/scripts/ci/jargon-terms.json")
    data = read_json(path)
    if (not isinstance(data, dict) or set(data) != {"format", "terms"}
            or data["format"] != "kodera-mobile-jargon-terms/1" or not isinstance(data["terms"], list)):
        raise JargonInvalid("jargon-terms.json: invalid format or terms list")
    terms = []
    seen = set()
    for term in data["terms"]:
        if not isinstance(term, dict) or set(term) != {"id", "patterns", "case_sensitive", "languages", "reason"}:
            raise JargonInvalid("jargon-terms.json: each term must have exactly the five policy fields")
        identity = term["id"]
        if not isinstance(identity, str) or not re.fullmatch(r"[a-z][a-z0-9_]*", identity) or identity in seen:
            raise JargonInvalid("jargon-terms.json: invalid or duplicate term id")
        seen.add(identity)
        if (type(term["case_sensitive"]) is not bool or term["languages"] not in (["en", "fr"], ["fr"])
                or not one_line(term["reason"], 120) or not isinstance(term["patterns"], list) or not term["patterns"]
                or any(not isinstance(p, str) or not p for p in term["patterns"])):
            raise JargonInvalid(f"jargon-terms.json: invalid fields for {identity}")
        try:
            for pattern in term["patterns"]:
                re.compile(pattern)
                re.compile(r"(?<![\w#])(?:" + pattern + r")(?![\w])", 0 if term["case_sensitive"] else re.IGNORECASE)
        except re.error as exc:
            raise JargonInvalid(f"jargon-terms.json: invalid pattern for {identity}: {exc}") from exc
        terms.append({key: term[key] for key in ("id", "patterns", "case_sensitive", "languages", "reason")})
    canonical = {"format": data["format"], "terms": sorted(terms, key=lambda t: t["id"])}
    if raw != canonical_json(canonical):
        raise JargonInvalid("jargon-terms.json: noncanonical serialisation")
    return terms


def normalise_jargon(value, *, placeholders=True):
    value = value.replace(r"\'", "'").replace(r'\"', '"').replace(r"\n", "\n")
    value = unicodedata.normalize("NFC", value).replace("’", "'")
    if placeholders:
        # Space is deliberately not a printf flag here: "% pairs" is prose.
        value = re.sub(r"%(?:%|(?:\d+\$)?[-+#0]*(?:\d+|\*)?(?:\.(?:\d+|\*))?(?:hh|ll|[hljztL])?[@diuoxXfFeEgGaAcsp])", " ", value)
    # Collapse Unicode spacing after substitution, including adjacent spaces.
    return " ".join(value.split())


def jargon_matches(values, debug_only, terms):
    """One finding per (key, language, term), including nested value variants."""
    hits = {}
    for key, language, where, value in values:
        if key in debug_only:
            continue
        # Keep visible prose as well: even an ambiguous embedded % conversion
        # must not erase a word. The stripped form finds words split by formats.
        candidates = (normalise_jargon(value, placeholders=False), normalise_jargon(value))
        for term in terms:
            if language not in term["languages"]:
                continue
            for pattern in term["patterns"]:
                # Preserve acronym case while admitting ordinary plural suffixes.
                if term["case_sensitive"] and not pattern.endswith(("s", "s?")):
                    pattern = "(?:" + pattern + ")s?"
                matches = (re.search(r"(?<![\w#])(?:" + pattern + r")(?![\w])", candidate,
                                     0 if term["case_sensitive"] else re.IGNORECASE) for candidate in candidates)
                match = next((found for found in matches if found), None)
                if match:
                    hits.setdefault((key, language, term["id"]),
                                    f'{where}: {key.removeprefix("InfoPlist:")} ({language}) uses "{match.group()}" [{term["id"]}]: {term["reason"]}')
                    break
    return hits


def jargon_allowlist(root, keys, terms, hits):
    data = read_json(root / "scripts/ci/jargon-allowlist.json")
    if (not isinstance(data, dict) or set(data) != {"format", "entries"}
            or data["format"] != "kodera-mobile-jargon-allowlist/1" or not isinstance(data["entries"], list)):
        raise JargonInvalid("jargon-allowlist.json: invalid format or entries list")
    entries = []
    term_ids = {term["id"] for term in terms}
    for entry in data["entries"]:
        if not isinstance(entry, dict) or set(entry) != {"key", "language", "term", "reason", "decision"}:
            raise JargonInvalid("jargon-allowlist.json: each entry must have exactly the five policy fields")
        if not isinstance(entry["key"], str) or entry["key"] not in keys:
            raise JargonInvalid(f'jargon-allowlist.json: unknown key {entry["key"]!r}')
        if entry["language"] not in ("en", "fr"):
            raise JargonInvalid("jargon-allowlist.json: language must be fr or en")
        if not isinstance(entry["term"], str) or entry["term"] not in term_ids:
            raise JargonInvalid(f'jargon-allowlist.json: unknown term id {entry["term"]!r}')
        if not one_line(entry["reason"], 200) or not one_line(entry["decision"], 200):
            raise JargonInvalid("jargon-allowlist.json: reason and decision must be nonempty single lines of at most 200 characters")
        if not re.search(r"(?:[\w./-]+\.md\s+(?:§|section\s+)\S+|Lead decision\s+\S+)", entry["decision"]):
            raise JargonInvalid("jargon-allowlist.json: decision must name a document section or Lead decision id")
        entries.append((entry["key"], entry["language"], entry["term"]))
    if len(set(entries)) != len(entries):
        raise JargonInvalid("jargon-allowlist.json: duplicate entry")
    if entries != sorted(entries):
        raise JargonInvalid("jargon-allowlist.json: entries must be sorted by (key, language, term)")
    allowed = set(entries)
    stale = [f"jargon-allowlist.json: {key} ({language}) [{term}]: stale allowlist entry: remove it"
             for key, language, term in entries if (key, language, term) not in hits]
    return stale + [message for identity, message in sorted(hits.items()) if identity not in allowed]


def jargon_findings(root, references=None):
    try:
        terms = jargon_terms(root)
        keys, values = jargon_catalogues(root)
        references = jargon_references(root) if references is None else references
        debug_only = {key for key, uses in references.items() if uses == {True}}
        hits = jargon_matches(values, debug_only, terms)
        return jargon_allowlist(root, keys, terms, hits)
    except JargonInvalid as exc:
        return [str(exc)]


def catalogue_units(node):
    """Walk variations and substitutions as well as a direct stringUnit."""
    if isinstance(node, dict):
        unit = node.get("stringUnit")
        if isinstance(unit, dict) and isinstance(unit.get("value"), str):
            yield unit["value"]
        for key, child in node.items():
            if key != "stringUnit":
                yield from catalogue_units(child)
    elif isinstance(node, list):
        for child in node:
            yield from catalogue_units(child)


def jargon_catalogues(root):
    keys, values = set(), []
    for filename, prefix in (("Localizable.xcstrings", ""), ("InfoPlist.xcstrings", "InfoPlist:")):
        strings = read_json(root / "App/Resources" / filename)["strings"]
        for key, entry in sorted(strings.items()):
            keys.add(prefix + key)
            for language in ("en", "fr"):
                for value in catalogue_units(entry.get("localizations", {}).get(language, {})):
                    values.append((prefix + key, language, filename, value))
    return keys, values


class SwiftReferences:
    """A lexical scan, with recursive string/interpolation states and directives.

    Only exact #if DEBUG frames grant exemption. Parsing uncertainty refuses the
    file; comments and string contents can never change a directive frame.
    """

    def __init__(self, text, path):
        self.text, self.path, self.i = text, path, 0
        self.line, self.first = 1, True
        self.frames, self.references = [], {}

    def fail(self):
        raise JargonInvalid(f"cannot read {self.path}:{self.line}: unbalanced Swift directives or unterminated literal/comment/interpolation")

    def advance(self, count=1):
        end = self.i + count
        while self.i < end:
            c = self.text[self.i]
            self.i += 1
            if c == "\n":
                self.line, self.first = self.line + 1, True
            elif not c.isspace():
                self.first = False

    def comment(self):
        first, line = self.first, self.line
        if self.text.startswith("//", self.i):
            while self.i < len(self.text) and self.text[self.i] != "\n":
                self.advance()
            self.first = first
            return True
        if not self.text.startswith("/*", self.i):
            return False
        self.advance(2)
        depth = 1
        while self.i < len(self.text):
            if self.text.startswith("/*", self.i):
                depth += 1
                self.advance(2)
            elif self.text.startswith("*/", self.i):
                depth -= 1
                self.advance(2)
                if depth == 0:
                    self.first = first if self.line == line else True
                    return True
            else:
                self.advance()
        self.fail()

    def string(self):
        start = self.i
        hashes = 0
        while start + hashes < len(self.text) and self.text[start + hashes] == "#":
            hashes += 1
        quote_at = start + hashes
        if quote_at == len(self.text) or self.text[quote_at] != '"':
            return False
        # A Swift multiline opener must be followed by a newline. In #"""#
        # the first quote opens a single-line raw string containing one quote.
        multiline = re.match(r'"""[ \t]*\r?\n', self.text[quote_at:])
        quote = '"""' if multiline else '"'
        self.advance(hashes + len(quote))
        closing, escape = quote + "#" * hashes, "\\" + "#" * hashes
        content, interpolated = [], False
        while self.i < len(self.text):
            if self.text.startswith(closing, self.i):
                self.advance(len(closing))
                if not interpolated:
                    self.references.setdefault("".join(content), set()).add(any(self.frames))
                return True
            if self.text.startswith(escape, self.i):
                self.advance(len(escape))
                if self.i == len(self.text):
                    self.fail()
                if self.text[self.i] == "(":
                    interpolated = True
                    self.advance()
                    self.code(interpolation=True)
                else:
                    c = self.text[self.i]
                    if c == "u" and self.text.startswith("u{", self.i):
                        match = re.match(r"u\{([0-9a-fA-F]{1,8})\}", self.text[self.i:])
                        if not match:
                            self.fail()
                        try:
                            content.append(chr(int(match[1], 16)))
                        except ValueError:
                            self.fail()
                        self.advance(len(match[0]))
                    else:
                        content.append({"n": "\n", "r": "\r", "t": "\t", "0": "\0"}.get(c, c))
                        self.advance()
            else:
                if len(quote) == 1 and self.text[self.i] == "\n":
                    self.fail()
                content.append(self.text[self.i])
                self.advance()
        self.fail()

    def code(self, interpolation=False):
        depth = 1 if interpolation else 0
        while self.i < len(self.text):
            if self.comment() or self.string():
                continue
            c = self.text[self.i]
            if c == "#" and self.first and not interpolation:
                directive = re.match(r"#(if|elseif|else|endif)\b", self.text[self.i:])
                if directive:
                    kind = directive[1]
                    self.advance(len(directive[0]))
                    # Lex the tail too: comments may open on a directive line,
                    # span lines, and contain text that looks like directives.
                    line, condition = self.line, []
                    while self.i < len(self.text) and self.line == line and self.text[self.i] != "\n":
                        if self.comment():
                            condition.append(" ")
                        elif self.string():
                            condition.append("<literal>")
                        else:
                            condition.append(self.text[self.i])
                            self.advance()
                    if kind == "if":
                        self.frames.append("".join(condition).strip() == "DEBUG")
                    elif not self.frames:
                        self.fail()
                    elif kind == "endif":
                        self.frames.pop()
                    else:
                        self.frames[-1] = False
                    continue
            if interpolation:
                if c == "(":
                    depth += 1
                elif c == ")":
                    depth -= 1
                    if depth == 0:
                        self.advance()
                        return
            self.advance()
        if interpolation or self.frames:
            self.fail()


def jargon_references(root):
    references = {}
    for path in sorted((root / "App").rglob("*.swift")):
        if path.relative_to(root / "App").parts[0] == "Generated":
            continue
        raw = read_bytes(path)
        try:
            text = raw.decode("utf-8")
        except UnicodeDecodeError as exc:
            line = raw[:exc.start].count(b"\n") + 1
            raise JargonInvalid(f"cannot read {path.relative_to(root)}:{line}: invalid UTF-8") from exc
        lexer = SwiftReferences(text, path.relative_to(root))
        lexer.code()
        for key, uses in lexer.references.items():
            references.setdefault(key, set()).update(uses)
    return references


def rel10_swift_active(text, path):
    """Reuse Swift's nested comment/raw string/interpolation lexer for manifests."""
    class LinkInputs(SwiftReferences):
        def comment(self):
            start = self.i
            matched = super().comment()
            if matched:
                spans.append((start, self.i))
            return matched

    spans = []
    lexer = LinkInputs(text, path)
    try:
        lexer.code()
    except JargonInvalid as exc:
        raise Unreadable(f"REL-10 invalid Swift link input: {exc}") from exc
    active, start = [], 0
    for left, right in spans:
        active.extend((text[start:left], re.sub(r"[^\n]", " ", text[left:right])))
        start = right
    # Decoded literals also catch Unicode escapes without treating string URLs
    # or raw strings containing comment delimiters as actual comments.
    return "".join(active) + text[start:] + "\n" + "\n".join(lexer.references)


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", nargs="?", default=".", metavar="REPOSITORY_ROOT")
    parser.add_argument("--release-app", type=str, metavar="APP_OR_BINARY")
    try:
        args = parser.parse_args(argv[1:])
    except SystemExit as exc:
        return exc.code
    root = Path(args.root)
    try:
        if args.release_app is not None and (not args.release_app.strip() or "\x00" in args.release_app):
            raise Unreadable("REL-10 release artifact path must be nonempty and contain no NUL bytes")
        errors = findings(root)
        dg3_summary = None
        dg3_warnings = []
        if args.release_app is not None:
            errors += rel10_release_findings(args.release_app)
            if not errors:
                dg3_errors, dg3_summary, dg3_warnings = dg3_size_budget_findings(args.release_app)
                errors += dg3_errors
    except Unreadable as exc:
        print(f"::error::{exc}. Nothing was checked.")
        return 2
    for warning in dg3_warnings:
        print(f"::warning::{warning}")
    for error in errors:
        print(f"::error::{error}")
    if errors:
        if dg3_summary:
            print(dg3_summary)
        print(f"{len(errors)} app resource finding(s)")
        return 1
    if dg3_summary:
        print(dg3_summary)
    print("app resources are complete and match their pins")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
