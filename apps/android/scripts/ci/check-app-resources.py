#!/usr/bin/env python3
"""Refuse app resources that the Android build would accept without complaint.

Gradle and AGP do not fail a build on any of these, and each ships silently:

- generated tokens edited by hand, or regenerated from an unqualified producer;
- a French string with no English default, or an English string with no
  French translation, an empty string, or
  missing accessible copy, or a strings.xml key with no release or DEBUG reference;
- a font file that drifted from its source hash, one that is not bound, or a
  binding to another face; a font licence notice that is missing or drifted;
- an AndroidManifest.xml that allows backup or cleartext traffic, lacks the
  adaptive launcher icons, predictive-back callback opt-in or locale config,
  carries an unexpected application attribute, names a
  network security configuration, asks for a permission outside the reviewed foreground radio allowlist,
  declares an intent filter other than MAIN/LAUNCHER and the exact verified SSO
  App Link (the PKCE redirect filter arrives through the merger), or
  exports a provider, receiver or service;
- launcher icon resources whose palette or monogram vector geometry drifted
  from the approved Cobalt x Givre tokens and kodera_monogram.xml;
- backup and device-transfer rules that stop excluding the sealed session
  directory (app/src/test SessionStorageTests ties the store's path to them);
- a network security configuration anywhere but the debug source set, or a
  debug one that permits cleartext beyond the exact loopback hosts;
- a deployment value written as a literal: an http:// or https:// literal in
  any app Kotlin, XML or Gradle file, a client ID or a string passed to a
  deployment constructor in app Kotlin, a string literal of any kind in
  DeploymentConfiguration.kt, a KODERA_ build field not fed by its Gradle
  property, a kodera.* property in the committed gradle.properties, or a
  committed config/local.properties.example with values that are not
  loopback-only;
- a redirect scheme derived from anything but the literal io.kodera.app;
- the literal ADMIT_FOR_DEVELOPMENT in app Kotlin outside src/debug and the
  test source sets: only the debug DevelopmentBuild may admit plain-HTTP
  loopback, and other code asks LoopbackPolicy.admitsLoopback;
- a default deployment (io.kodera.android.CORE_ORIGIN / ISSUER_ORIGINS) in
  checked-in XML;
- anything commercial: pricing, plan, upgrade, checkout, invoice, payment or
  subscription wording (English or French) or a price in a string resource;
  such wording, a billing provider, a store purchase API or a billing address
  in shipped app Kotlin, in app XML, in the client and domain modules or in a
  Gradle file; and any call in shipped app Kotlin that opens a page outside
  the app (an ACTION_VIEW intent, startActivity, a Custom Tab, a web view).
  The app is a companion: it sells nothing, and sign-in, through AppAuth, is
  the only page it opens in a browser.

With --merged, it reads the manifest AGP merged from every dependency instead,
and refuses any permission or exported component outside an explicit
allowlist. A library brings its own components through the manifest merger,
where the source manifest never shows them. --merged is the debug manifest,
whose only network security configuration may be the debug loopback one;
--merged-release refuses any, and refuses android:debuggable or
android:testOnly unless absent or "false". An allowlisted component must be the
element it is listed as (AppAuth's redirect receiver an <activity>, never an
<activity-alias>) and name no targetActivity.

That a release build refuses plain-HTTP loopback and carries no development
issuer is proven by app/src/testRelease; the one text rule above only keeps the
admitting value's name inside the debug source set.

Usage: check-app-resources.py [REPOSITORY_ROOT]   (default: .)
       check-app-resources.py --merged MERGED_DEBUG_ANDROID_MANIFEST
       check-app-resources.py --merged-release MERGED_RELEASE_ANDROID_MANIFEST
       check-app-resources.py [REPOSITORY_ROOT] --release-archive APK_OR_AAB
With --release-archive alone, only the built archive is checked. With an
explicit root or merged manifest, both checks run. REL-10 checks Gradle inputs
and native library trees by default; the archive mode also checks native
entries and DEX content without extracting files. Combined mode confirms both
the source/merged-manifest check and the archive check in its success message.
Exit 0: clean. Exit 1: findings, one `::error::` line each. Exit 2: an input
could not be read, so nothing was decided.
"""

import argparse
import hashlib
import json
import lzma
import os
import re
import sys
import unicodedata
import struct
import zlib
import zipfile
import xml.etree.ElementTree as ET
from pathlib import Path

# The qualified token producer. Regenerating the tokens from another revision
# is a deliberate act: update this pin in the same change.
TOKEN_FORMAT = "kodera-native-tokens/1"
PRODUCER_COMMIT_PIN = "7ad616d0d7f4ca0121d0fcaa52be79bd54820916"
SOURCE_SHA256_PIN = "3a11550f7cc3c73d364e2f263945d39d4bc4355adcd6edf0a8d12f5a0cb37eeb"

CATALOGUES = ("values", "values-fr")
CATALOGUE_LANGUAGES = {"values": "en", "values-fr": "fr"}
# Copy that assistive technologies depend on; its absence is not a style issue.
REQUIRED_KEYS = ("organisation_label", "organisation_hint", "input_clear", "login_unavailable",
                 "signin_hint", "signin_in_progress", "session_loading", "session_restoring", "session_sign_out_hint")
LICENCE_NOTICES = 2
# Copy that states what a security action does. Sign-out revokes this app's grant, which ends
# its sessions on every device of the member, and only this app's: the iOS app is another client
# (per OIDC client). The hint must say exactly that in each language. Changing it is a deliberate act: update this pin in the same change.
PINNED_COPY = {
    ("values-fr", "session_sign_out_hint"): "Vous déconnecte de l’application Kodera sur tous vos appareils Android.",
    ("values", "session_sign_out_hint"): "Signs you out of the Kodera app on all your Android devices.",
    # Shared conversation-state wording and channel glossary.
    ('values-fr', 'conversation_status_connecting'): 'Chargement des messages…',
    ('values-fr', 'conversation_load_error'): 'Impossible de charger les messages.',
    ('values-fr', 'conversation_status_refresh_failed'): 'Connexion perdue. Nouvel essai en cours…',
    ('values-fr', 'conversation_empty_timeline'): "Aucun message dans ce salon pour l’instant.",
    ('values-fr', 'conversation_retry_send'): 'Réessayer',
    ('values-fr', 'conversation_status_secure_transport_required'): 'L’envoi n’est pas encore possible ici sur mobile.',
    ('values', 'conversation_status_connecting'): 'Loading messages…',
    ('values', 'conversation_load_error'): "Couldn\\'t load messages.",
    ('values', 'conversation_status_refresh_failed'): 'Connection lost. Retrying…',
    ('values', 'conversation_empty_timeline'): 'No messages in this channel yet.',
    ('values', 'conversation_retry_send'): 'Try again',
    ('values', 'conversation_status_secure_transport_required'): 'You can’t send messages here on mobile yet.',
}

ANDROID = "{http://schemas.android.com/apk/res/android}"
TOOLS = "{http://schemas.android.com/tools}"
ALLOWED_PERMISSIONS = ["android.permission.INTERNET", "android.permission.BLUETOOTH_ADVERTISE",
    "android.permission.BLUETOOTH_SCAN", "android.permission.BLUETOOTH_CONNECT",
    "android.permission.NEARBY_WIFI_DEVICES", "android.permission.MANAGE_OWN_CALLS",
    "android.permission.RECORD_AUDIO", "android.permission.ACCESS_NETWORK_STATE",
    "android.permission.MODIFY_AUDIO_SETTINGS", "android.permission.POST_NOTIFICATIONS",
    "android.permission.FOREGROUND_SERVICE", "android.permission.FOREGROUND_SERVICE_PHONE_CALL",
    "android.permission.FOREGROUND_SERVICE_MICROPHONE", "android.permission.CAMERA",
    "android.permission.FOREGROUND_SERVICE_CAMERA"]
ALLOWED_MANIFEST_PERMISSION_REMOVALS = {
    "android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION",
    "android.permission.BLUETOOTH",
}
ALLOWED_MANIFEST_SERVICE_REMOVALS = {
    "io.livekit.android.room.track.screencapture.ScreenCaptureService",
}
REQUIRED_MERGED_CAMERA_PERMISSIONS = (
    "android.permission.CAMERA",
    "android.permission.FOREGROUND_SERVICE_CAMERA",
)
JITPACK_AUDIOSWITCH_BLOCK = (
    'maven {\n'
    '            url = uri("https://jitpack.io")\n'
    '            content {\n'
    '                includeVersion("com.github.davidliu", "audioswitch", "039a35aefab7747c557242fa216c9ea11743b604")\n'
    '            }\n'
    '        }'
)
PROXIMITY_LOCATION_FREE = {"android.permission.BLUETOOTH_SCAN", "android.permission.NEARBY_WIFI_DEVICES"}
LAUNCHER_ACTIONS = {"android.intent.action.MAIN"}
LAUNCHER_CATEGORIES = {"android.intent.category.LAUNCHER"}
DEPLOYMENT_KEYS = ("io.kodera.android.CORE_ORIGIN", "io.kodera.android.ISSUER_ORIGINS")
ENDPOINT_SCHEMES = ("https://", "http://")
COMPONENT_TAGS = ("activity", "activity-alias", "service", "receiver", "provider")

# Backup and transfer: the sealed session never leaves the device.
BACKUP_RULES = {"dataExtractionRules": "@xml/data_extraction_rules", "fullBackupContent": "@xml/backup_rules"}
APPLICATION_ATTRIBUTES = {
    "enableOnBackInvokedCallback": "true",
    "icon": "@mipmap/ic_launcher",
    "localeConfig": "@xml/locales_config",
    "roundIcon": "@mipmap/ic_launcher_round",
}
SOURCE_APPLICATION_ATTRIBUTES = {
    *BACKUP_RULES, *APPLICATION_ATTRIBUTES, "allowBackup", "label", "networkSecurityConfig",
    "supportsRtl", "theme", "usesCleartextTraffic",
}
MERGED_APPLICATION_ATTRIBUTES = SOURCE_APPLICATION_ATTRIBUTES | {
    "appComponentFactory", "debuggable", "extractNativeLibs", "testOnly",
}
LAUNCHER_COLORS = {
    "ic_launcher_background": "#08090A",
    "ic_launcher_foreground": "#EEF3F8",
}
WINDOW_COLOR = {"window_background": "#08090A"}
PIP_ICON_COLORS = {
    "kodera_pip_icon_foreground": "#EEF3F8",
    "kodera_pip_icon_background": "#00000000",
}
LAUNCHER_ICONS = ("ic_launcher.xml", "ic_launcher_round.xml")
LAUNCHER_LAYERS = (
    ("background", "@color/ic_launcher_background"),
    ("foreground", "@drawable/ic_launcher_foreground"),
    ("monochrome", "@drawable/ic_launcher_foreground"),
)
SESSION_EXCLUDE = {"domain": "file", "path": "session"}

# The one network security configuration: debug only, cleartext to loopback only.
DEBUG_NSC = "@xml/debug_loopback_cleartext"
DEBUG_NSC_FILE = "debug/res/xml/debug_loopback_cleartext.xml"
LOOPBACK_HOSTS = {"localhost", "127.0.0.1"}

# Literals. The two XML namespace URIs are names, not endpoints.
URL_LITERAL = re.compile(r"https?://", re.IGNORECASE)
XML_NAMESPACES = ('"http://schemas.android.com/apk/res/android"', '"http://schemas.android.com/tools"')
CLIENT_ID_LITERAL = re.compile(r'client_?id\s*[:=]\s*"', re.IGNORECASE)
CONSTRUCTOR_LITERAL = re.compile(
    r'(?:SignInConfiguration|CoreRequester|CoreDiscoveryClient|CoreDiscoveryConfiguration\.configured|DiscoveryTrust\.configured)\s*\(\s*"')
CLIENT_NAME_LITERAL = re.compile(r'"kodera-(?:android|ios)"', re.IGNORECASE)
# The one value that admits plain-HTTP loopback, as a single exact token. Only the
# debug source set may name it; the test source sets name it to prove both
# policies and ship in no build. Every other source set (main, release, any new
# one) is refused: an allowlist, not a list of known-bad sets.
LOOPBACK_ADMISSION = re.compile(r"\bADMIT_FOR_DEVELOPMENT\b")
LOOPBACK_ADMISSION_SETS = ("debug",)
TEST_SOURCE_SET = re.compile(r"^(?:test|androidTest)(?:[A-Z]\w*)?$")
CONFIGURATION_REFERENCES = ("BuildConfig.KODERA_CORE_ORIGIN", "BuildConfig.KODERA_ISSUER_ORIGINS", "BuildConfig.KODERA_CLIENT_ID",
                            "BuildConfig.KODERA_CONSOLE_ORIGIN")
# Each build field and the Gradle property that alone may feed it.
BUILD_FIELDS = {"KODERA_CORE_ORIGIN": "kodera.coreOrigin", "KODERA_ISSUER_ORIGINS": "kodera.issuerOrigins",
                "KODERA_CLIENT_ID": "kodera.clientId", "KODERA_OFFLINE_ACCESS": "kodera.offlineAccess",
                "KODERA_DEV_ISSUER": "kodera.devIssuer", "KODERA_CONSOLE_ORIGIN": "kodera.consoleOrigin"}
BUILD_FIELD_LINE = re.compile(r'buildConfigField\(\s*"String"\s*,\s*"(KODERA_[A-Z_]+)"\s*,\s*(.*?)\s*\)\s*$')
REDIRECT_PLACEHOLDER = 'manifestPlaceholders["appAuthRedirectScheme"] = "io.kodera.app"'
# The committed example may point only at a developer's own machine.
LOOPBACK_ORIGIN = r"http://(?:localhost|127\.0\.0\.1):[1-9][0-9]{0,4}"
EXAMPLE_VALUES = {
    "kodera.coreOrigin": re.compile(LOOPBACK_ORIGIN),
    "kodera.issuerOrigins": re.compile(rf"{LOOPBACK_ORIGIN}(?: {LOOPBACK_ORIGIN})*"),
    "kodera.clientId": re.compile(r"[a-z0-9-]{1,64}"),
    "kodera.offlineAccess": re.compile(r"true|false"),
    "kodera.devIssuer": re.compile(rf"{LOOPBACK_ORIGIN}/realms/[a-z0-9-]+"),
    "kodera.consoleOrigin": re.compile(LOOPBACK_ORIGIN),
}

# The merged debug manifest: everything the dependencies add. A component is
# exposed when it is exported, or carries an intent filter without saying.
MERGED_PERMISSIONS = [*ALLOWED_PERMISSIONS, "io.kodera.app.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"]
# androidx.core declares this one, signature-protected, for its own receivers.
MERGED_DECLARED_PERMISSIONS = {"io.kodera.app.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION": "signature"}
PROFILE_ACTIONS = ("INSTALL_PROFILE", "SKIP_FILE", "SAVE_PROFILE", "BENCHMARK_OPERATION")
# name -> (the element it must be, the permission a caller must hold, the
# intent filters it may carry as (actions, categories, data) triples). `data` is the exact set of <data>
# elements, each the exact set of its attributes: one allowed scheme per
# filter, never a blanket pass for any <data>.
SSO_RECEIVER = "net.openid.appauth.RedirectUriReceiverActivity"
APP_LINK_DATA = frozenset({frozenset({("scheme", "https"), ("host", "app.kodera.io"), ("path", "/espace/callback/android")})})
WORKSPACE_LINK_DATA = frozenset({
    frozenset({("scheme", "https"), ("host", "app.kodera.io"), ("pathPattern", "/.*/workspace/.*")}),
    frozenset({("scheme", "https"), ("host", "app.kodera.io"), ("path", "/join")}),
    frozenset({("scheme", "https"), ("host", "app.kodera.io"), ("pathPrefix", "/join/")}),
    frozenset({("scheme", "https"), ("host", "app.kodera.io"), ("pathPrefix", "/invite/")}),
    frozenset({("scheme", "https"), ("host", "app.kodera.io"), ("pathPrefix", "/invitations/accept/")}),
})
VIEW_ACTIONS = {"android.intent.action.VIEW"}
VIEW_CATEGORIES = {"android.intent.category.DEFAULT", "android.intent.category.BROWSABLE"}
REDIRECT_DATA = frozenset({frozenset({("scheme", "io.kodera.app")})})
CALL_SERVICE = "io.kodera.android.calls.KoderaConnectionService"
CALL_BIND_PERMISSION = "android.permission.BIND_TELECOM_CONNECTION_SERVICE"
CALL_SERVICE_ACTION = "android.telecom.ConnectionService"
UNIFIED_PUSH_RECEIVER = "io.kodera.android.push.UnifiedPushBroadcastReceiver"
UNIFIED_PUSH_DISTRIBUTOR_REGISTER_ACTION = "org.unifiedpush.android.distributor.REGISTER"
UNIFIED_PUSH_QUERY_INTENT = (
    frozenset({UNIFIED_PUSH_DISTRIBUTOR_REGISTER_ACTION}),
    frozenset(),
    frozenset(),
)
APPAUTH_BROWSER_QUERY_INTENT = (
    frozenset({"android.intent.action.VIEW"}),
    frozenset({"android.intent.category.BROWSABLE"}),
    frozenset({frozenset({("scheme", "https")})}),
)
UNIFIED_PUSH_ACTIONS = {
    "org.unifiedpush.android.connector.MESSAGE",
    "org.unifiedpush.android.connector.NEW_ENDPOINT",
    "org.unifiedpush.android.connector.REGISTRATION_FAILED",
    "org.unifiedpush.android.connector.UNREGISTERED",
}
MERGED_EXPORTED = {
    CALL_SERVICE: ("service", CALL_BIND_PERMISSION, [({CALL_SERVICE_ACTION}, set(), frozenset())]),
    UNIFIED_PUSH_RECEIVER: ("receiver", None, [(UNIFIED_PUSH_ACTIONS, set(), frozenset())]),
    "io.kodera.android.MainActivity": (
        "activity", None, [(LAUNCHER_ACTIONS, LAUNCHER_CATEGORIES, frozenset()),
                           (VIEW_ACTIONS, VIEW_CATEGORIES, WORKSPACE_LINK_DATA)]),
    "androidx.profileinstaller.ProfileInstallReceiver": (
        "receiver", "android.permission.DUMP", [({f"androidx.profileinstaller.action.{a}"}, set(), frozenset()) for a in PROFILE_ACTIONS]),
    # AppAuth receives PKCE codes via the private scheme and bearer SSO grants via the App Link. An
    # <activity-alias> of that name could forward the code to any activity.
    "net.openid.appauth.RedirectUriReceiverActivity": (
        "activity", None, [({"android.intent.action.VIEW"},
                VIEW_CATEGORIES, REDIRECT_DATA), (VIEW_ACTIONS, VIEW_CATEGORIES, APP_LINK_DATA)]),
}


# AppAuth alone opens sign-in. Inbound App Links are navigation requests, not external opens:
# a link out is how a companion app ends up one tap away from a checkout.
EXTERNAL_OPEN = re.compile(
    r"\bACTION_VIEW\b|\bstartActivity\s*\(|CustomTabsIntent|android\.webkit|\bWebView\s*\("
    r"|LocalUriHandler|\bopenUri\s*\(")
# Modules and build files beside app/: a billing dependency would be declared in one of them.
LIBRARY_MODULES = ("client", "domain")
GRADLE_FILES = ("build.gradle.kts", "settings.gradle.kts", "gradle.properties", "app/build.gradle.kts",
                "client/build.gradle.kts", "domain/build.gradle.kts")
GENERATED_KOTLIN = "main/kotlin/io/kodera/tokens/"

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
        checked = text
        if pattern is EXTERNAL_OPEN and where == "main/kotlin/io/kodera/android/auth/MatrixSsoCallbackHandler.kt":
            # Resolving a handler inspects package metadata; it never opens a page.
            # Exempt only this complete inspection expression, keeping line numbers intact.
            inspection = (
                "context.packageManager.resolveActivity(\n"
                "            Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE),\n"
                "            PackageManager.MATCH_DEFAULT_ONLY,\n"
                "        )?.activityInfo"
            )
            checked = text.replace(inspection, inspection.replace("ACTION_VIEW", " " * len("ACTION_VIEW")))
        if pattern is EXTERNAL_OPEN and where == "main/kotlin/io/kodera/android/MainActivity.kt":
            # This exact inbound comparison grants no permission to construct or launch a VIEW intent.
            inspection = "if (intent?.action != Intent.ACTION_VIEW) return"
            checked = checked.replace(inspection, inspection.replace("ACTION_VIEW", " " * len("ACTION_VIEW")))
        match = pattern.search(checked)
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


def read_text(path):
    return read_bytes(path).decode("utf-8", "replace")


def read_json(path):
    try:
        return json.loads(read_bytes(path))
    except ValueError as exc:
        raise Unreadable(f"{path} is not valid JSON: {exc}") from exc


def read_xml(path):
    try:
        return ET.fromstring(read_bytes(path))
    except ET.ParseError as exc:
        raise Unreadable(f"{path} is not valid XML: {exc}") from exc


def sha256(path):
    return hashlib.sha256(read_bytes(path)).hexdigest()


def unexpected_application_attributes(application, allowed, where):
    if application is None:
        return []
    unexpected = application.attrib.keys() - {ANDROID + name for name in allowed}
    return [f"{where} has unexpected <application> attribute {name.replace(ANDROID, 'android:', 1)}"
            for name in sorted(unexpected)]


# Keep this list identical to the repository attribution guard.
FORBIDDEN_PNG_CHUNKS = {b"tEXt", b"iTXt", b"zTXt", b"eXIf", b"caBX", b"dSIG"}


def snapshot_findings(root):
    errors = []
    for path in sorted((root / "app/src/test/snapshots").rglob("*")):
        if not path.is_file():
            continue
        if path.suffix.lower() != ".png":
            errors.append(f"{path.relative_to(root)}: snapshot reference must be a PNG")
            continue
        try:
            raw = path.read_bytes()
            if raw[:8] != b"\x89PNG\r\n\x1a\n":
                raise ValueError("invalid PNG signature")
            offset = 8
            ended = False
            while offset < len(raw):
                if offset + 12 > len(raw):
                    raise ValueError("truncated PNG chunk")
                length = struct.unpack_from(">I", raw, offset)[0]
                end = offset + length + 12
                if end > len(raw):
                    raise ValueError("truncated PNG payload")
                kind = raw[offset + 4:offset + 8]
                crc = struct.unpack_from(">I", raw, end - 4)[0]
                if zlib.crc32(raw[offset + 4:end - 4]) != crc:
                    raise ValueError("invalid PNG checksum")
                if kind in FORBIDDEN_PNG_CHUNKS:
                    errors.append(f"{path.relative_to(root)}: forbidden PNG chunk {kind.decode('ascii')}")
                offset = end
                if kind == b"IEND":
                    ended = True
                    break
            if not ended or offset != len(raw):
                raise ValueError("missing PNG end or trailing data")
        except OSError as exc:
            raise Unreadable(f"cannot read {path}: {exc}") from exc
        except ValueError as exc:
            errors.append(f"{path.relative_to(root)}: {exc}")
    return errors


# FFI-ADR-0002 §8: keep this gate closed until REL-10 counsel evidence,
# MPL-2.0 source publication and export declarations are qualified together.
# Direct JNA declarations remain forbidden in Gradle/source trees; in built release archives,
# LiveKit's transitive JNA 5.19.1 (libjnidispatch.so / com.sun.jna) is admitted ONLY when paired
# with LiveKit's WebRTC runtime (liblkjingle_peerconnection_so.so). Kodera's native crypto bridge
# remains 100% blocked everywhere.
REL10_DEPENDENCY = re.compile(
    r"(?<![\w.])(?:net\.java\.dev\.jna(?![\w])|kodera[_-]rs[_-]ffi"
    r"|io\.kodera\.crypto(?![A-Za-z0-9]))"
)
REL10_NATIVE_LIBRARIES = {"libkodera_rs_ffi.so"}
REL10_SOURCE_NATIVE_LIBRARIES = {"libkodera_rs_ffi.so", "libjnidispatch.so"}
REL10_TRANSITIVE_JNA_NATIVE = "libjnidispatch.so"
REL10_LIVEKIT_ANCHOR_NATIVE = "liblkjingle_peerconnection_so.so"
REL10_DEX_MARKERS = (b"Lio/kodera/crypto/", b"uniffi_kodera_rs_ffi_")
REL10_TRANSITIVE_JNA_DEX_MARKER = b"Lcom/sun/jna/"
REL10_READ_SIZE = 64 * 1024
REL10_MAX_ENTRIES = 10_000
REL10_MAX_DEX_BYTES = 128 * 1024 * 1024
REL10_MAX_TOTAL_DEX_BYTES = 512 * 1024 * 1024
REL10_REFUSAL = "REL-10 is open: native crypto bridge content is forbidden"

# D-G3 combined per-ABI size budget (< 20,000,000 B compressed download including
# libkodera_rs_ffi.so spike baseline from packages/kodera-rs-ffi/docs/g03-size-provenance.md).
DG3_COMBINED_BUDGET_BYTES = 20_000_000
DG3_CRYPTO_BASELINE_BYTES = {
    "arm64-v8a": 1_037_808,
    "armeabi-v7a": 687_268,
}
ABI_SO_PATTERN = re.compile(r"(?:^|/)lib/([^/]+)/[^/]+\.so$")


def rel10_findings(root):
    """Check build inputs and native drops, pruning generated and private trees."""
    errors = []
    gradle_files = set()
    ignored = {"build", ".gradle", ".git", "captures"}

    def walk_error(exc):
        raise exc

    try:
        if root.is_symlink():
            raise Unreadable(f"cannot inspect REL-10 source root {root}: symlink")
        # Inspect names only here: never read arbitrary files (in particular .env).
        for dirpath, dirnames, filenames in os.walk(root, followlinks=False, onerror=walk_error):
            dirnames[:] = sorted(name for name in dirnames if name not in ignored)
            for name in dirnames:
                path = Path(dirpath, name)
                if path.is_symlink():
                    raise Unreadable(f"cannot inspect REL-10 source directory {path}: symlink")
            for filename in sorted(filenames):
                path = Path(dirpath, filename)
                name = filename.lower()
                build_input = (name.endswith((".gradle", ".gradle.kts", ".versions.toml")) or (
                    name.endswith((".kt", ".groovy")) and
                    any(part in ("buildSrc", "build-logic") for part in path.relative_to(root).parts[:-1])))
                if path.is_symlink() and (build_input or name.endswith((".so", ".aar", ".jar"))):
                    raise Unreadable(f"cannot inspect REL-10 source input {path}: symlink")
                if build_input:
                    gradle_files.add(path)
                if name in REL10_SOURCE_NATIVE_LIBRARIES or (
                        name.endswith((".aar", ".jar")) and any(part in name for part in (
                            "jna", "kodera-crypto", "kodera_crypto", "kodera-rs-ffi", "kodera_rs_ffi"))):
                    errors.append(f"{path.relative_to(root)}: {REL10_REFUSAL}")
        for path in sorted(gradle_files):
            text = kotlin_without_comments(read_text(path), path.relative_to(root),
                                           toml=path.name.endswith(".versions.toml"),
                                           groovy=path.suffix == ".gradle" or path.suffix == ".groovy")
            for match in REL10_DEPENDENCY.finditer(text):
                line = text.count("\n", 0, match.start()) + 1
                errors.append(f"{path.relative_to(root)}:{line}: {REL10_REFUSAL} ({match.group()})")
    except (JargonInvalid, OSError) as exc:
        raise Unreadable(f"cannot inspect REL-10 source tree {root}: {exc}") from exc
    return errors


def release_archive_metrics(path):
    """Inspect every shipped ABI and split/module DEX, returning (errors, dg3_summary)."""
    errors = []
    dex_count, total_dex_bytes = 0, 0
    dex_compressed_bytes, dex_uncompressed_bytes = 0, 0
    so_compressed = {}
    so_uncompressed = {}
    has_livekit_anchor = False
    jna_native_entries = []
    jna_dex_entries = []
    all_dex_markers = (*REL10_DEX_MARKERS, REL10_TRANSITIVE_JNA_DEX_MARKER)
    overlap = max(map(len, all_dex_markers)) - 1
    try:
        with zipfile.ZipFile(path) as archive:
            entries = archive.infolist()
            if len(entries) > REL10_MAX_ENTRIES:
                raise Unreadable(f"REL-10 release archive {path} exceeds entry limit ({REL10_MAX_ENTRIES})")
            for entry in entries:
                normalized = entry.filename.replace("\\", "/")
                name = normalized.rsplit("/", 1)[-1].lower()
                if entry.is_dir():
                    continue
                if name in REL10_NATIVE_LIBRARIES:
                    errors.append(f"{path}!{entry.filename}: {REL10_REFUSAL}")
                if name == REL10_LIVEKIT_ANCHOR_NATIVE:
                    has_livekit_anchor = True
                if name == REL10_TRANSITIVE_JNA_NATIVE:
                    jna_native_entries.append(entry.filename)
                abi_match = ABI_SO_PATTERN.search(normalized)
                if abi_match:
                    abi = abi_match.group(1)
                    so_compressed[abi] = so_compressed.get(abi, 0) + entry.compress_size
                    so_uncompressed[abi] = so_uncompressed.get(abi, 0) + entry.file_size
                if not name.endswith(".dex"):
                    continue
                dex_count += 1
                dex_compressed_bytes += entry.compress_size
                dex_uncompressed_bytes += entry.file_size
                dex_bytes = 0
                found, tail = set(), b""
                with archive.open(entry) as dex:
                    while True:
                        chunk = dex.read(REL10_READ_SIZE)
                        dex_bytes += len(chunk)
                        total_dex_bytes += len(chunk)
                        if dex_bytes > REL10_MAX_DEX_BYTES:
                            raise Unreadable(f"REL-10 release archive {path}!{entry.filename} exceeds DEX byte limit ({REL10_MAX_DEX_BYTES})")
                        if total_dex_bytes > REL10_MAX_TOTAL_DEX_BYTES:
                            raise Unreadable(f"REL-10 release archive {path} exceeds total DEX byte limit ({REL10_MAX_TOTAL_DEX_BYTES})")
                        if not chunk:
                            break
                        window = tail + chunk
                        found.update(marker for marker in all_dex_markers if marker in window)
                        tail = window[-overlap:]
                # Read to EOF even after a match so corruption is never clean.
                for marker in REL10_DEX_MARKERS:
                    if marker in found:
                        errors.append(f"{path}!{entry.filename}: {REL10_REFUSAL} ({marker.decode('ascii')})")
                if REL10_TRANSITIVE_JNA_DEX_MARKER in found:
                    jna_dex_entries.append(entry.filename)
    except (OSError, zipfile.BadZipFile, zipfile.LargeZipFile, RuntimeError,
            NotImplementedError, EOFError, ValueError, zlib.error, lzma.LZMAError) as exc:
        raise Unreadable(f"cannot inspect REL-10 release archive {path}: {exc}") from exc
    if not has_livekit_anchor:
        for entry_name in jna_native_entries:
            errors.append(f"{path}!{entry_name}: {REL10_REFUSAL}")
        for entry_name in jna_dex_entries:
            errors.append(f"{path}!{entry_name}: {REL10_REFUSAL} ({REL10_TRANSITIVE_JNA_DEX_MARKER.decode('ascii')})")
    if dex_count == 0 and not errors:
        raise Unreadable(f"REL-10 release archive {path} contains no DEX entries")
    dg3 = {}
    for abi in sorted(so_compressed):
        if abi not in DG3_CRYPTO_BASELINE_BYTES:
            errors.append(
                f"{path}: D-G3 unapproved shipped native ABI {abi} "
                f"(native={so_compressed[abi]:,} B compressed, {so_uncompressed[abi]:,} B uncompressed); "
                f"allowed release ABIs are {sorted(DG3_CRYPTO_BASELINE_BYTES)}"
            )
    for abi, baseline in DG3_CRYPTO_BASELINE_BYTES.items():
        native_comp = so_compressed.get(abi, 0)
        native_uncomp = so_uncompressed.get(abi, 0)
        comp_total = native_comp + dex_compressed_bytes + baseline
        uncomp_total = native_uncomp + dex_uncompressed_bytes + baseline
        dg3[abi] = {
            "native_compressed": native_comp,
            "native_uncompressed": native_uncomp,
            "dex_compressed": dex_compressed_bytes,
            "dex_uncompressed": dex_uncompressed_bytes,
            "crypto_baseline": baseline,
            "compressed_total": comp_total,
            "uncompressed_total": uncomp_total,
            "compressed_headroom": DG3_COMBINED_BUDGET_BYTES - comp_total,
            "uncompressed_headroom": DG3_COMBINED_BUDGET_BYTES - uncomp_total,
        }
        if comp_total >= DG3_COMBINED_BUDGET_BYTES:
            errors.append(
                f"{path}: D-G3 combined size budget exceeded for {abi}: "
                f"{comp_total:,} B compressed >= {DG3_COMBINED_BUDGET_BYTES:,} B "
                f"(native={native_comp:,} B, dex={dex_compressed_bytes:,} B, "
                f"crypto_baseline={baseline:,} B; uncompressed={uncomp_total:,} B)"
            )
    return errors, dg3


def release_archive_findings(path):
    """Inspect every ABI and split/module DEX, using bounded streaming reads."""
    errors, _ = release_archive_metrics(path)
    return errors


def findings(root):
    src = root / "app/src"
    main = src / "main"
    provenance = main / "assets/provenance"
    errors = rel10_findings(root) + snapshot_findings(root)

    pin = read_json(provenance / "tokens.json")
    tokens = main / "kotlin/io/kodera/tokens/KoderaTokens.kt"
    token_manifest = provenance / "native-token-manifest.json"
    if sha256(tokens) != pin.get("generatedSha256"):
        errors.append("KoderaTokens.kt differs from tokens.json generatedSha256; regenerate it, do not edit it")
    if sha256(token_manifest) != pin.get("manifestSha256"):
        errors.append("native-token-manifest.json differs from tokens.json manifestSha256")
    if pin.get("format") != TOKEN_FORMAT:
        errors.append(f"tokens.json format is not {TOKEN_FORMAT}")
    if pin.get("producerCommit") != PRODUCER_COMMIT_PIN:
        errors.append("tokens.json producerCommit is not the qualified token producer")
    source_sha = pin.get("sourceSha256")
    manifest_source = read_json(token_manifest).get("source", {}).get("sha256")
    if source_sha != SOURCE_SHA256_PIN or source_sha != manifest_source or source_sha not in read_text(tokens):
        errors.append("the token source checksum differs between tokens.json, its manifest and KoderaTokens.kt")

    catalogues = []
    for folder in CATALOGUES:
        entries = read_xml(main / "res" / folder / "strings.xml").findall("string")
        catalogue = {e.get("name"): (e.text or "").strip() for e in entries}
        errors += [f"res/{folder}/strings.xml: {k} is empty" for k, v in catalogue.items() if not v]
        catalogues.append(catalogue)
        errors += [f"res/{folder}/strings.xml: {key} must read \"{want}\""
                   for (pinned, key), want in PINNED_COPY.items()
                   if pinned == folder and key in catalogue and catalogue[key] != want]
    english, french = catalogues
    errors += [f"res/values/strings.xml (English, the default) lacks {k}" for k in sorted(set(french) - set(english))]
    errors += [f"res/values-fr/strings.xml lacks {k}" for k in sorted(set(english) - set(french))]
    errors += [f"res/values/strings.xml lacks required accessible copy {k}" for k in REQUIRED_KEYS if k not in english]

    fonts = read_json(provenance / "font-assets-source.json")
    originals = {f["file"]: f for f in fonts.get("fonts", [])}
    bindings = read_json(provenance / "android-font-bindings.json").get("fonts", [])
    font_dir = main / "res/font"
    if not font_dir.is_dir():
        raise Unreadable(f"cannot read {font_dir}: not a directory")
    if {b["resourceFile"] for b in bindings} != {p.name for p in font_dir.iterdir()}:
        errors.append("res/font differs from android-font-bindings.json")
    if sorted(b["sourceFile"] for b in bindings) != sorted(originals):
        errors.append("android-font-bindings.json does not bind each font of font-assets-source.json once")
    for b in bindings:
        font, original = font_dir / b["resourceFile"], originals.get(b["sourceFile"], {})
        if not font.is_file() or sha256(font) != original.get("sha256"):
            errors.append(f"font {b['resourceFile']} differs from its source hash")
        if (b.get("postScriptName"), b.get("weight")) != (original.get("postScriptName"), original.get("weight")):
            errors.append(f"font {b['resourceFile']} is bound to a different face than its source")
    licences = main / "assets/licenses"
    notices = len(list(licences.glob("OFL-*.txt")))
    if notices != LICENCE_NOTICES:
        errors.append(f"expected {LICENCE_NOTICES} OFL font licence notices in assets/licenses, found {notices}")
    for notice in fonts.get("licences", []):
        licence = licences / Path(notice["file"]).name
        if not licence.is_file():
            errors.append(f"font licence {licence.name} listed in font-assets-source.json is missing")
        elif sha256(licence) != notice["sha256"]:
            errors.append(f"font licence {licence.name} differs from its source hash")

    manifest = read_xml(main / "AndroidManifest.xml")
    application = manifest.find("application")
    if application is None or application.get(ANDROID + "allowBackup") != "false":
        errors.append('AndroidManifest.xml does not set android:allowBackup="false"')
    if application is None or application.get(ANDROID + "usesCleartextTraffic") != "false":
        errors.append('AndroidManifest.xml does not set android:usesCleartextTraffic="false"')
    if application is not None and application.get(ANDROID + "networkSecurityConfig") is not None:
        errors.append("AndroidManifest.xml sets android:networkSecurityConfig; only the debug source set may")
    for attribute, value in {**BACKUP_RULES, **APPLICATION_ATTRIBUTES}.items():
        if application is None or application.get(ANDROID + attribute) != value:
            errors.append(f'AndroidManifest.xml does not set android:{attribute}="{value}"')
    errors += unexpected_application_attributes(application, SOURCE_APPLICATION_ATTRIBUTES, "AndroidManifest.xml")
    permission_elements = [p for tag in ("uses-permission", "uses-permission-sdk-23")
                           for p in manifest.findall(tag)]
    active_permissions = [p.get(ANDROID + "name") for p in permission_elements
                          if p.get(TOOLS + "node") != "remove"]
    removed_permissions = [p for p in permission_elements if p.get(TOOLS + "node") == "remove"]
    if active_permissions != ALLOWED_PERMISSIONS:
        errors.append("AndroidManifest.xml permissions differ from the reviewed foreground radio allowlist")
    for removal in removed_permissions:
        name = removal.get(ANDROID + "name")
        allowed_attrs = {ANDROID + "name", TOOLS + "node"}
        if name not in ALLOWED_MANIFEST_PERMISSION_REMOVALS or set(removal.attrib) != allowed_attrs:
            errors.append(f"AndroidManifest.xml declares unreviewed tools:node=\"remove\" permission ({name})")
    removed_permission_names = {p.get(ANDROID + "name") for p in removed_permissions}
    if not ALLOWED_MANIFEST_PERMISSION_REMOVALS.issubset(removed_permission_names):
        errors.append('AndroidManifest.xml must keep tools:node="remove" for forbidden permissions')
    camera_features = [f for f in manifest.findall("uses-feature")
                       if f.get(ANDROID + "name") == "android.hardware.camera"]
    if len(camera_features) != 1 or camera_features[0].get(ANDROID + "required") != "false":
        errors.append('AndroidManifest.xml must declare <uses-feature android:name="android.hardware.camera" android:required="false"/>')
    for declaration in manifest.findall("uses-permission"):
        if declaration.get(TOOLS + "node") == "remove":
            continue
        name = declaration.get(ANDROID + "name")
        if name in PROXIMITY_LOCATION_FREE and declaration.get(ANDROID + "usesPermissionFlags") != "neverForLocation":
            errors.append(f"AndroidManifest.xml {name} must assert neverForLocation")
    receivers = [c for c in manifest.iter("activity") if c.get(ANDROID + "name") == SSO_RECEIVER]
    if (len(receivers) != 1 or receivers[0].get(ANDROID + "exported") != "true"
            or len(receivers[0].findall("intent-filter")) != 1
            or not verified_sso_filter(receivers[0].find("intent-filter"))):
        errors.append("AndroidManifest.xml must declare the exact verified SSO App Link")
    main_activities = [c for c in manifest.iter("activity") if c.get(ANDROID + "name") == ".MainActivity"]
    if (len(main_activities) != 1 or main_activities[0].get(ANDROID + "exported") != "true"
            or main_activities[0].get(ANDROID + "launchMode") != "singleTask"
            or len(main_activities[0].findall("intent-filter")) != 2
            or sum(verified_workspace_filter(f) for f in main_activities[0].findall("intent-filter")) != 1):
        errors.append("AndroidManifest.xml must declare the exact verified workspace App Link on MainActivity")
    if len(main_activities) == 1 and main_activities[0].get(ANDROID + "supportsPictureInPicture") != "true":
        errors.append('AndroidManifest.xml MainActivity must set android:supportsPictureInPicture="true"')
    for intent_filter in manifest.iter("intent-filter"):
        if any(intent_filter in list(receiver) for receiver in receivers):
            continue
        if any(intent_filter in list(activity) for activity in main_activities) and verified_workspace_filter(intent_filter):
            continue
        actions = {a.get(ANDROID + "name") for a in intent_filter.findall("action")}
        categories = {c.get(ANDROID + "name") for c in intent_filter.findall("category")}
        is_call_service = any(intent_filter in list(service) and service.get(ANDROID + "name") == ".calls.KoderaConnectionService"
                              and service.get(ANDROID + "permission") == CALL_BIND_PERMISSION
                              and service.get(ANDROID + "exported") == "true" for service in manifest.iter("service"))
        if is_call_service:
            if actions != {CALL_SERVICE_ACTION} or categories or intent_filter.findall("data"):
                errors.append("Call service must carry only the Telecom binder action")
            continue
        is_up_receiver = any(intent_filter in list(receiver) and receiver.get(ANDROID + "name") == ".push.UnifiedPushBroadcastReceiver"
                             and receiver.get(ANDROID + "exported") == "true" for receiver in manifest.iter("receiver"))
        if is_up_receiver:
            if actions != UNIFIED_PUSH_ACTIONS or categories or intent_filter.findall("data"):
                errors.append("UnifiedPush receiver must carry only the standard connector actions")
            continue
        if actions != LAUNCHER_ACTIONS or categories != LAUNCHER_CATEGORIES or intent_filter.findall("data"):
            errors.append("AndroidManifest.xml declares an intent filter other than MAIN/LAUNCHER")
    for tag in ("provider", "receiver", "service"):
        for component in manifest.iter(tag):
            if component.get(TOOLS + "node") == "remove":
                comp_name = component.get(ANDROID + "name")
                if (tag != "service" or comp_name not in ALLOWED_MANIFEST_SERVICE_REMOVALS
                        or set(component.attrib) != {ANDROID + "name", TOOLS + "node"}):
                    errors.append(f"AndroidManifest.xml declares unreviewed tools:node=\"remove\" {tag} ({comp_name})")
                continue
            if (tag == "service" and component.get(ANDROID + "name") == ".calls.KoderaConnectionService"
                    and component.get(ANDROID + "permission") == CALL_BIND_PERMISSION
                    and component.get(ANDROID + "exported") == "true"):
                continue
            if (tag == "receiver" and component.get(ANDROID + "name") == ".push.UnifiedPushBroadcastReceiver"
                    and component.get(ANDROID + "exported") == "true"
                    and len(component.findall("intent-filter")) == 1):
                continue
            if exposed(component):
                errors.append(f"AndroidManifest.xml exports a {tag} ({component.get(ANDROID + 'name')})")

    services = list(manifest.iter("service"))
    removed_service_names = {c.get(ANDROID + "name") for c in services if c.get(TOOLS + "node") == "remove"}
    if not ALLOWED_MANIFEST_SERVICE_REMOVALS.issubset(removed_service_names):
        errors.append('AndroidManifest.xml must keep tools:node="remove" for ScreenCaptureService')
    call_services = [c for c in services if c.get(ANDROID + "name") == ".calls.KoderaConnectionService"]
    if len(call_services) != 1 or call_services[0].get(ANDROID + "foregroundServiceType") != "phoneCall|microphone|camera":
        errors.append("Call service must declare exactly phoneCall|microphone|camera foreground ownership")
    up_receivers = [c for c in manifest.iter("receiver") if c.get(ANDROID + "name") == ".push.UnifiedPushBroadcastReceiver"]
    if (len(up_receivers) != 1 or up_receivers[0].get(ANDROID + "exported") != "true"
            or len(up_receivers[0].findall("intent-filter")) != 1):
        errors.append("AndroidManifest.xml must declare exactly one exported UnifiedPushBroadcastReceiver with one intent-filter")
    errors += queries_findings(manifest, allowed_intents={UNIFIED_PUSH_QUERY_INTENT}, where="AndroidManifest.xml")
    errors += backup_findings(main)
    errors += launcher_icon_findings(main)
    errors += network_findings(src)

    for path in sorted(src.rglob("*.xml")):
        text = read_text(path)
        for key in DEPLOYMENT_KEYS:
            if key in text:
                errors.append(f"{path.relative_to(src)} carries default deployment key {key}; the checked-in app must stay unconfigured")
        for namespace in XML_NAMESPACES:
            text = text.replace(namespace, "")
        if URL_LITERAL.search(text):
            errors.append(f"{path.relative_to(src)} carries an http(s):// literal")

    kotlin = {path: read_text(path) for path in sorted(src.rglob("*.kt"))}
    for path, text in kotlin.items():
        name = path.relative_to(src)
        if URL_LITERAL.search(text):
            errors.append(f"{name} carries an http(s):// literal; endpoints come only from the build configuration")
        if CLIENT_ID_LITERAL.search(text) or CLIENT_NAME_LITERAL.search(text):
            errors.append(f"{name} hard-codes a client ID")
        if CONSTRUCTOR_LITERAL.search(text):
            errors.append(f"{name} passes a string literal to a deployment constructor")
        source_set = name.parts[0]
        if LOOPBACK_ADMISSION.search(text) and source_set not in LOOPBACK_ADMISSION_SETS \
                and not TEST_SOURCE_SET.match(source_set):
            errors.append(f"{name} names ADMIT_FOR_DEVELOPMENT; only app/src/debug may admit plain-HTTP loopback")

    configuration = read_text(main / "kotlin/io/kodera/android/entry/DeploymentConfiguration.kt")
    for scheme in ENDPOINT_SCHEMES:
        if scheme in configuration:
            errors.append(f"DeploymentConfiguration.kt hard-codes an {scheme} endpoint")
    if '"' in configuration:
        errors.append("DeploymentConfiguration.kt holds a string literal; deployment values come only from BuildConfig")
    for reference in CONFIGURATION_REFERENCES:
        if reference not in configuration:
            errors.append(f"DeploymentConfiguration.kt does not read {reference}")

    errors += build_findings(root)
    errors += commercial_findings(root)
    errors += dead_key_findings(root)
    errors += jargon_findings(root)
    return errors


def commercial_findings(root):
    src = root / "app/src"
    errors = []
    for folder in CATALOGUES:
        for entry in read_xml(src / "main/res" / folder / "strings.xml").findall("string"):
            where = f"res/{folder}/strings.xml: {entry.get('name')}"
            errors += companion_findings(where, f"{entry.get('name')}\n{''.join(entry.itertext())}", COPY_RULES,
                                         numbered=False)
    for path in sorted(src.rglob("*.xml")):
        if path.name == "strings.xml" and path.parent.name in CATALOGUES:
            continue
        text = read_text(path)
        for namespace in XML_NAMESPACES:
            text = text.replace(namespace, "")
        errors += companion_findings(path.relative_to(src).as_posix(), text, LIBRARY_RULES)
    for path in sorted(src.rglob("*.kt")):
        name = path.relative_to(src).as_posix()
        # Test source sets ship in no build; the generated tokens are checked by their own pin.
        if TEST_SOURCE_SET.match(path.relative_to(src).parts[0]) or name.startswith(GENERATED_KOTLIN):
            continue
        errors += companion_findings(name, read_text(path), APP_CODE_RULES)
    for module in LIBRARY_MODULES:
        sources = sorted((root / module / "src/main").rglob("*.kt"))
        if not sources:
            raise Unreadable(f"cannot read {root / module / 'src/main'}: no Kotlin sources")
        for path in sources:
            name = path.relative_to(root).as_posix()
            text = read_text(path)
            if name == "client/src/main/kotlin/io/kodera/android/client/CoreProximityClient.kt":
                text = text.replace('"/api/v1/proximity/checkout"', '""')
            errors += companion_findings(name, text, LIBRARY_RULES)
    for name in GRADLE_FILES:
        errors += companion_findings(name, read_text(root / name), LIBRARY_RULES)
    return errors


def excludes_session(section):
    return section is not None and any(
        {k: e.get(k) for k in SESSION_EXCLUDE} == SESSION_EXCLUDE for e in section.findall("exclude"))


def backup_findings(main):
    errors = []
    extraction = read_xml(main / "res/xml/data_extraction_rules.xml")
    for section in ("cloud-backup", "device-transfer"):
        if extraction.tag != "data-extraction-rules" or not excludes_session(extraction.find(section)):
            errors.append(f"data_extraction_rules.xml does not exclude the session directory from {section}")
    backup = read_xml(main / "res/xml/backup_rules.xml")
    if backup.tag != "full-backup-content" or not excludes_session(backup):
        errors.append("backup_rules.xml does not exclude the session directory from full backup")
    return errors


def launcher_icon_findings(main):
    errors = []
    colors_path = main / "res/values/colors.xml"
    colors = read_xml(colors_path)
    entries = list(colors)
    declared_colors = {c.get("name"): (c.text or "").strip().upper() for c in entries if c.tag == "color"}
    if (colors.tag != "resources" or len(entries) != len(declared_colors)
            or any(c.tag != "color" or list(c) for c in entries)
            or declared_colors not in (
                LAUNCHER_COLORS,
                {**LAUNCHER_COLORS, **WINDOW_COLOR},
                {**LAUNCHER_COLORS, **PIP_ICON_COLORS},
                {**LAUNCHER_COLORS, **WINDOW_COLOR, **PIP_ICON_COLORS},
            )):
        errors.append("res/values/colors.xml must define only the approved Cobalt x Givre launcher palette")
    for extra in sorted((main / "res").glob("values*/colors*.xml")):
        if extra != colors_path:
            errors.append(f"{extra.relative_to(main).as_posix()} defines unreviewed colour resources")

    monogram = read_xml(main / "res/drawable/kodera_monogram.xml")
    monogram_paths = [p.get(ANDROID + "pathData") for p in monogram.iter("path")]
    foreground = read_xml(main / "res/drawable/ic_launcher_foreground.xml")
    viewport = (
        foreground.get(ANDROID + "width"),
        foreground.get(ANDROID + "height"),
        foreground.get(ANDROID + "viewportWidth"),
        foreground.get(ANDROID + "viewportHeight"),
    )
    if foreground.tag != "vector" or viewport != ("108dp", "108dp", "108", "108"):
        errors.append("res/drawable/ic_launcher_foreground.xml must declare a 108dp x 108dp adaptive-icon viewport")
    fg_paths = list(foreground.iter("path"))
    if [p.get(ANDROID + "pathData") for p in fg_paths] != monogram_paths:
        errors.append("res/drawable/ic_launcher_foreground.xml path geometry differs from kodera_monogram.xml")
    if any(p.get(ANDROID + "fillColor") != "@color/ic_launcher_foreground" for p in fg_paths):
        errors.append("res/drawable/ic_launcher_foreground.xml must fill every path with @color/ic_launcher_foreground")

    for icon_name in LAUNCHER_ICONS:
        adaptive = read_xml(main / "res/mipmap-anydpi-v26" / icon_name)
        layers = [(c.tag, c.get(ANDROID + "drawable")) for c in adaptive]
        if adaptive.tag != "adaptive-icon" or layers != list(LAUNCHER_LAYERS):
            errors.append(
                f"res/mipmap-anydpi-v26/{icon_name} must bind adaptive background, foreground and monochrome launcher layers"
            )
    return errors


def network_findings(src):
    errors = []
    for manifest_path in sorted(src.glob("*/AndroidManifest.xml")):
        set_name = manifest_path.parent.name
        if set_name == "main":
            continue  # reported with the main manifest above
        application = read_xml(manifest_path).find("application")
        value = None if application is None else application.get(ANDROID + "networkSecurityConfig")
        if value is not None and (set_name != "debug" or value != DEBUG_NSC):
            errors.append(f"{set_name}/AndroidManifest.xml names network security configuration {value}; only debug may, as {DEBUG_NSC}")
    for path in sorted(src.rglob("*.xml")):
        name = str(path.relative_to(src))
        root = read_xml(path)
        if root.tag != "network-security-config":
            continue
        if name != DEBUG_NSC_FILE:
            errors.append(f"{name} is a network security configuration outside {DEBUG_NSC_FILE}")
            continue
        children = list(root)
        bases = [c for c in children if c.tag == "base-config"]
        domains = [c for c in children if c.tag == "domain-config"]
        if len(children) != 2 or len(bases) != 1 or len(domains) != 1:
            errors.append(f"{name} must hold exactly one base-config and one domain-config")
            continue
        if bases[0].get("cleartextTrafficPermitted") != "false" or list(bases[0]):
            errors.append(f"{name}: base-config must refuse cleartext and keep the default trust anchors")
        config = domains[0]
        hosts = [d.text.strip() if d.text else "" for d in config]
        if (config.get("cleartextTrafficPermitted") != "true" or any(d.tag != "domain" for d in config)
                or any(d.get("includeSubdomains") != "false" for d in config) or sorted(hosts) != sorted(LOOPBACK_HOSTS)):
            errors.append(f"{name}: cleartext must reach exactly {sorted(LOOPBACK_HOSTS)}, without subdomains or trust overrides")
    return errors


def build_findings(root):
    errors = []
    gradle = read_text(root / "app/build.gradle.kts")
    for name in ("app/build.gradle.kts", "build.gradle.kts", "settings.gradle.kts", "gradle.properties"):
        text = read_text(root / name)
        if name == "settings.gradle.kts":
            text = text.replace(JITPACK_AUDIOSWITCH_BLOCK, "", 1)
        if URL_LITERAL.search(text):
            errors.append(f"{name} carries an http(s):// literal")
    declared = {}
    for line in gradle.splitlines():
        if "KODERA_" not in line or line.strip().startswith("//"):
            continue
        match = BUILD_FIELD_LINE.search(line)
        if not match:
            errors.append(f"app/build.gradle.kts sets a KODERA_ value outside a buildConfigField fed by its property: {line.strip()}")
            continue
        field, value = match.groups()
        declared[field] = declared.get(field, 0) + 1
        if field not in BUILD_FIELDS or value != f'buildConfigString("{BUILD_FIELDS[field]}")':
            errors.append(f"app/build.gradle.kts gives {field} a value other than buildConfigString(\"{BUILD_FIELDS.get(field, '?')}\")")
    for field in BUILD_FIELDS:
        if declared.get(field) != 1:
            errors.append(f"app/build.gradle.kts declares {field} {declared.get(field, 0)} times, not once")
    if "resValue(" in gradle:
        errors.append("app/build.gradle.kts uses resValue; deployment values reach the app only as BuildConfig fields")
    if gradle.count(REDIRECT_PLACEHOLDER) != 1 or gradle.count("appAuthRedirectScheme") != 1:
        errors.append("app/build.gradle.kts must set appAuthRedirectScheme exactly once, to the literal io.kodera.app")
    for name in ("gradle.properties", "build.gradle.kts", "settings.gradle.kts"):
        if re.search(r"(?m)^\s*kodera\.|KODERA_", read_text(root / name)):
            errors.append(f"{name} sets a deployment value; only untracked local.properties or ~/.gradle may")
    example = {}
    for line in read_text(root / "config/local.properties.example").splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        key, _, value = line.partition("=")
        example[key.strip()] = value.strip()
    if set(example) != set(EXAMPLE_VALUES):
        errors.append(f"config/local.properties.example must set exactly {sorted(EXAMPLE_VALUES)}")
    for key, pattern in EXAMPLE_VALUES.items():
        if key in example and not pattern.fullmatch(example[key]):
            errors.append(f"config/local.properties.example sets {key} to a value that is not loopback-only")
    return errors


def filter_parts(intent_filter):
    return (
        {a.get(ANDROID + "name") for a in intent_filter.findall("action")},
        {c.get(ANDROID + "name") for c in intent_filter.findall("category")},
        frozenset(frozenset((k.removeprefix(ANDROID), v) for k, v in d.attrib.items())
                  for d in intent_filter.findall("data")),
    )


def queries_findings(manifest, allowed_intents, where):
    errors = []
    queries_blocks = manifest.findall("queries")
    seen_intents = []
    for block in queries_blocks:
        if block.attrib:
            errors.append(f"{where} <queries> carries unexpected attributes")
        for child in list(block):
            if child.tag != "intent" or child.attrib:
                errors.append(f"{where} <queries> declares unreviewed entry <{child.tag}>")
                continue
            if any(sub.tag not in ("action", "category", "data") for sub in list(child)):
                errors.append(f"{where} <queries> <intent> carries unexpected child element")
                continue
            actions, categories, data = filter_parts(child)
            if len(child.findall("data")) != len(data):
                errors.append(f"{where} <queries> <intent> carries duplicate <data> elements")
                continue
            spec = (frozenset(actions), frozenset(categories), data)
            if spec not in allowed_intents:
                errors.append(f"{where} <queries> declares unreviewed intent ({sorted(actions)})")
            else:
                seen_intents.append(spec)
    if seen_intents.count(UNIFIED_PUSH_QUERY_INTENT) != 1:
        errors.append(f"{where} must declare exactly one UnifiedPush distributor <queries> intent")
    return errors


def verified_sso_filter(intent_filter):
    return (intent_filter is not None and intent_filter.get(ANDROID + "autoVerify") == "true"
            and len(intent_filter.findall("data")) == 1
            and filter_parts(intent_filter) == (VIEW_ACTIONS, VIEW_CATEGORIES, APP_LINK_DATA))


def verified_workspace_filter(intent_filter):
    return (intent_filter is not None and intent_filter.attrib == {ANDROID + "autoVerify": "true"}
            and len(intent_filter.findall("action")) == 1
            and len(intent_filter.findall("category")) == 2
            and len(intent_filter.findall("data")) == len(WORKSPACE_LINK_DATA)
            and len(list(intent_filter)) == 3 + len(WORKSPACE_LINK_DATA)
            and all(set(child.attrib) == {ANDROID + "name"}
                    for child in list(intent_filter) if child.tag in ("action", "category"))
            and filter_parts(intent_filter) == (VIEW_ACTIONS, VIEW_CATEGORIES, WORKSPACE_LINK_DATA))


def exposed(component):
    # Anything but an explicit "false" may export: "TRUE", or a @bool/
    # resource resolved at build time. Absent, an intent filter exports it.
    exported = component.get(ANDROID + "exported")
    if exported is None:
        return component.find("intent-filter") is not None
    return exported != "false"


def merged_findings(path, release=False):
    manifest = read_xml(path)
    errors = []
    permissions = sorted(p.get(ANDROID + "name") for tag in ("uses-permission", "uses-permission-sdk-23")
                         for p in manifest.findall(tag))
    for name in permissions:
        if name not in MERGED_PERMISSIONS:
            errors.append(f"merged manifest asks for {name}, outside the allowlist")
    for required_perm in REQUIRED_MERGED_CAMERA_PERMISSIONS:
        if required_perm not in permissions:
            errors.append(f"merged manifest is missing required camera permission {required_perm}")
    camera_features = [f for f in manifest.findall("uses-feature")
                       if f.get(ANDROID + "name") == "android.hardware.camera"]
    if len(camera_features) != 1 or camera_features[0].get(ANDROID + "required") != "false":
        errors.append('merged manifest must declare <uses-feature android:name="android.hardware.camera" android:required="false"/>')
    for declaration in manifest.findall("uses-permission"):
        name = declaration.get(ANDROID + "name")
        if name in PROXIMITY_LOCATION_FREE and declaration.get(ANDROID + "usesPermissionFlags") != "neverForLocation":
            errors.append(f"merged manifest {name} must assert neverForLocation")
    for declared in manifest.findall("permission"):
        name = declared.get(ANDROID + "name")
        if name not in MERGED_DECLARED_PERMISSIONS or MERGED_DECLARED_PERMISSIONS[name] != declared.get(ANDROID + "protectionLevel"):
            errors.append(f"merged manifest declares permission {name}, outside the allowlist")
    application = manifest.find("application")
    # Libraries contribute application attributes through the merger too.
    for attribute in ("allowBackup", "usesCleartextTraffic"):
        if application is None or application.get(ANDROID + attribute) != "false":
            errors.append(f'merged manifest does not set android:{attribute}="false"')
    configuration = None if application is None else application.get(ANDROID + "networkSecurityConfig")
    if configuration is not None and (release or configuration != DEBUG_NSC):
        errors.append(f"merged manifest sets android:networkSecurityConfig to {configuration}; "
                      + ("a release build names none" if release else f"only {DEBUG_NSC} is allowed"))
    for attribute, value in {**BACKUP_RULES, **APPLICATION_ATTRIBUTES}.items():
        if application is None or application.get(ANDROID + attribute) != value:
            errors.append(f'merged manifest does not set android:{attribute}="{value}"')
    errors += unexpected_application_attributes(application, MERGED_APPLICATION_ATTRIBUTES, "merged manifest")
    if release and application is not None:
        # A release build is never debuggable or test-only: anything but an
        # explicit "false" (or nothing) is refused, a @bool/ resource included.
        for attribute in ("debuggable", "testOnly"):
            value = application.get(ANDROID + attribute)
            if value is not None and value != "false":
                errors.append(f'merged release manifest sets android:{attribute}="{value}"')
    main_activities = [c for c in manifest.iter("activity")
                       if c.get(ANDROID + "name") == "io.kodera.android.MainActivity"]
    if (len(main_activities) != 1 or main_activities[0].get(ANDROID + "exported") != "true"
            or main_activities[0].get(ANDROID + "launchMode") != "singleTask"
            or len(main_activities[0].findall("intent-filter")) != 2
            or sum(verified_workspace_filter(f) for f in main_activities[0].findall("intent-filter")) != 1):
        errors.append("merged manifest must retain the exact verified workspace App Link on MainActivity")
    if len(main_activities) == 1 and main_activities[0].get(ANDROID + "supportsPictureInPicture") != "true":
        errors.append('merged manifest MainActivity must set android:supportsPictureInPicture="true"')
    exported_allowlist = dict(MERGED_EXPORTED)
    if not release:
        exported_allowlist["androidx.activity.ComponentActivity"] = ("activity", None, [])
    components = [] if application is None else [c for tag in COMPONENT_TAGS for c in application.findall(tag)]
    merged_call_services = [c for c in components if c.tag == "service" and c.get(ANDROID + "name") == CALL_SERVICE]
    if len(merged_call_services) != 1 or merged_call_services[0].get(ANDROID + "foregroundServiceType") != "phoneCall|microphone|camera":
        errors.append("merged call service must declare exactly phoneCall|microphone|camera foreground ownership")
    merged_up_receivers = [c for c in components if c.tag == "receiver" and c.get(ANDROID + "name") == UNIFIED_PUSH_RECEIVER]
    if (len(merged_up_receivers) != 1 or merged_up_receivers[0].get(ANDROID + "exported") != "true"
            or len(merged_up_receivers[0].findall("intent-filter")) != 1):
        errors.append("merged manifest must retain exactly one exported UnifiedPushBroadcastReceiver with one intent-filter")
    errors += queries_findings(
        manifest,
        allowed_intents={UNIFIED_PUSH_QUERY_INTENT, APPAUTH_BROWSER_QUERY_INTENT},
        where="merged manifest",
    )
    for component in components:
        comp_name = component.get(ANDROID + "name")
        if component.tag == "service" and comp_name in ALLOWED_MANIFEST_SERVICE_REMOVALS:
            errors.append(f"merged manifest retains forbidden service {comp_name}")
            continue
        if not exposed(component):
            continue
        name = component.get(ANDROID + "name")
        if name not in exported_allowlist:
            errors.append(f"merged manifest exports {component.tag} {name}, outside the allowlist")
            continue
        tag, permission, allowed = exported_allowlist[name]
        if component.tag != tag:
            errors.append(f"merged manifest exports {name} as <{component.tag}>, not <{tag}>")
        if component.get(ANDROID + "targetActivity") is not None:
            errors.append(f"merged manifest gives {name} a targetActivity")
        if permission is not None and component.get(ANDROID + "permission") != permission:
            errors.append(f"merged manifest exports {name} without requiring {permission}")
        if name == SSO_RECEIVER and sum(verified_sso_filter(f) for f in component.findall("intent-filter")) != 1:
            errors.append("merged manifest must retain the exact verified SSO App Link")
        for intent_filter in component.findall("intent-filter"):
            actions = {a.get(ANDROID + "name") for a in intent_filter.findall("action")}
            categories = {c.get(ANDROID + "name") for c in intent_filter.findall("category")}
            data = frozenset(frozenset((k.removeprefix(ANDROID), v) for k, v in d.attrib.items())
                             for d in intent_filter.findall("data"))
            if len(intent_filter.findall("data")) != len(data) or (actions, categories, data) not in allowed:
                errors.append(f"merged manifest gives {name} an intent filter outside the allowlist")
    return errors


JARGON_OTHER_PLATFORM = "ios"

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


def android_resource_text(value):
    """Decode Android resource escapes once, before normalising visible text."""
    escapes = {"n": "\n", "t": "\t", "r": "\r", "b": "\b", "f": "\f",
               "'": "'", '"': '"', "\\": "\\", "@": "@", "?": "?"}

    def decode(match):
        escaped = match[1]
        if len(escaped) == 5 and escaped.startswith("u"):
            return chr(int(escaped[1:], 16))
        if escaped == "u":
            return match[0]
        return escapes.get(escaped, escaped)

    return re.sub(r"\\(u[0-9a-fA-F]{4}|.)", decode, value)


def normalise_jargon(value, *, placeholders=True):
    value = android_resource_text(value)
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


def jargon_findings(root):
    try:
        terms = jargon_terms(root)
        keys, values = jargon_catalogues(root)
        references = jargon_references(root)
        debug_only = {key for key, uses in references.items() if uses == {True}}
        hits = jargon_matches(values, debug_only, terms)
        return jargon_allowlist(root, keys, terms, hits)
    except JargonInvalid as exc:
        return [str(exc)]


def dead_key_findings(root):
    """Every strings.xml key needs a release or DEBUG use; tests never keep it alive."""
    try:
        references = jargon_references(root)
        errors = []
        src = root / "app/src"
        for path in sorted(src.glob("*/res/values*/strings.xml")):
            source_set = path.relative_to(src).parts[0]
            if source_set.startswith(("test", "androidTest")):
                continue
            for entry in read_xml(path):
                key = entry.get("name")
                if key and key not in references:
                    errors.append(f"{path.relative_to(src)}: {key} has no release or DEBUG reference")
        return errors
    except JargonInvalid as exc:
        return [str(exc)]


def jargon_catalogues(root):
    keys, values = set(), []
    src = root / "app/src"
    # Any non-debug, non-test source set may contribute to a release variant.
    # Inspect all values XML names, since Android permits strings in any file.
    for path in sorted(src.glob("*/res/values*/*.xml")):
        source_set = path.relative_to(src).parts[0]
        if source_set == "debug" or source_set.startswith(("test", "androidTest")):
            continue
        folder = path.parent.name
        language = CATALOGUE_LANGUAGES.get(folder)
        if language is None:
            locale = re.search(r"-(?:b\+([a-z]{2,3})(?:\+|$)|([a-z]{2,3})(?:-|$))", folder)
            if locale is None:
                language = CATALOGUE_LANGUAGES["values"]
            else:
                language = locale.group(1) or locale.group(2)
        # Unrecognised locales are checked against both language policies.
        languages = (language,) if language in CATALOGUE_LANGUAGES.values() else ("en", "fr")
        relative = path.relative_to(src / source_set)
        where = str(relative) if source_set == "main" else f"{source_set}/{relative}"
        for entry in read_xml(path):
            scalar = entry.tag == "string" or (entry.tag == "item" and entry.get("type") == "string")
            if not scalar and entry.tag not in ("plurals", "string-array"):
                continue
            key = entry.get("name")
            keys.add(key)
            nodes = [entry] if scalar else entry.findall("item")
            values.extend((key, language, where, "".join(node.itertext()))
                          for language in languages for node in nodes)
    return keys, values


def kotlin_without_comments(text, path, *, toml=False, groovy=False):
    """Keep strings (including nested interpolation), blank nested comments.

    Gradle Groovy also has triple-single-quoted strings. Version catalogues
    use hash comments and literal strings, without Kotlin interpolation.
    """
    chars, i, line = list(text), 0, 1

    def fail():
        raise JargonInvalid(f"cannot read {path}:{line}: unterminated Kotlin literal/comment/interpolation")

    def comment():
        nonlocal i, line
        if text.startswith("#" if toml else "//", i):
            while i < len(text) and text[i] != "\n":
                chars[i] = " "
                i += 1
            return True
        if toml or not text.startswith("/*", i):
            return False
        depth = 1
        chars[i:i + 2] = "  "
        i += 2
        while i < len(text):
            if not groovy and text.startswith("/*", i):
                depth += 1
                chars[i:i + 2] = "  "
                i += 2
            elif text.startswith("*/", i):
                depth -= 1
                chars[i:i + 2] = "  "
                i += 2
                if not depth:
                    return True
            else:
                if text[i] == "\n":
                    line += 1
                else:
                    chars[i] = " "
                i += 1
        fail()

    def string():
        nonlocal i, line
        if text[i] not in ('"', "'"):
            return False
        quote = ('"""' if text.startswith('"""', i) else
                 "'''" if (toml or groovy) and text.startswith("'''", i) else text[i])
        i += len(quote)
        while i < len(text):
            if text.startswith(quote, i):
                if len(quote) == 3:
                    # Kotlin closes at the final three quotes in a quote run;
                    # earlier quotes in that run belong to the raw string.
                    while i < len(text) and text[i] == quote[0]:
                        i += 1
                else:
                    i += len(quote)
                return True
            escapes = ((len(quote) == 1 and not (toml and quote == "'")) or
                       (groovy and quote in ('"""', "'''")) or (toml and quote == '"""'))
            if escapes and text[i] == "\\":
                if i + 1 >= len(text):
                    fail()
                if text[i + 1] in "\r\n" and not (toml and quote == '"""'):
                    fail()
                if text[i + 1] == "\n":
                    line += 1
                i += 2
            elif not toml and quote[0] != "'" and text.startswith("${", i):
                i += 2
                code(interpolation=True)
            else:
                if text[i] == "\n":
                    if len(quote) == 1:
                        fail()
                    line += 1
                i += 1
        fail()

    def code(interpolation=False):
        nonlocal i, line
        depth = 1 if interpolation else 0
        while i < len(text):
            if comment() or string():
                continue
            if text[i] == "\n":
                line += 1
            if interpolation:
                if text[i] == "{":
                    depth += 1
                elif text[i] == "}":
                    depth -= 1
                    if not depth:
                        i += 1
                        return
            i += 1
        if interpolation:
            fail()

    code()
    return "".join(chars)


def jargon_references(root):
    references = {}
    src = root / "app/src"
    for path in sorted(src.rglob("*")):
        relative = path.relative_to(src)
        source_set = relative.parts[0]
        if source_set.startswith(("test", "androidTest")) or path.suffix not in (".kt", ".xml") or not path.is_file():
            continue
        text = read_text(path)
        if path.suffix == ".kt":
            text = kotlin_without_comments(text, path.relative_to(root))
            if re.search(r"\bgetIdentifier\s*\(", text):
                raise JargonInvalid(f"{path.relative_to(root)}: getIdentifier( can hide resource references")
            if re.search(r"\bimport\s+io\s*\.\s*kodera\s*\.\s*android\s*\.\s*R\s*\.\s*(?:string\b|plurals\b|array\b|\*)", text):
                raise JargonInvalid(f"{path.relative_to(root)}: static resource class import can hide resource references")
            matches = re.findall(r"\bR\s*\.\s*(?:string|plurals|array)\s*\.\s*([A-Za-z_][A-Za-z0-9_]*)", text)
        else:
            text = re.sub(r"<!--.*?-->", "", text, flags=re.DOTALL)
            if "<!--" in text:
                raise JargonInvalid(f"cannot read {path.relative_to(root)}: unterminated XML comment")
            if path.name == "strings.xml" and path.parent.name.startswith("values") and path.parent.parent.name == "res":
                continue
            matches = re.findall(r"@(?:string|plurals|array)/([A-Za-z_][A-Za-z0-9_]*)", text)
        if source_set in ("main", "debug", "release"):
            for key in matches:
                references.setdefault(key, set()).add(source_set == "debug")
    return references


def main(argv):
    parser = argparse.ArgumentParser(prog=Path(argv[0]).name if argv else None,
                                     description=__doc__.splitlines()[0])
    parser.add_argument("root", nargs="?", metavar="REPOSITORY_ROOT")
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--merged", metavar="MANIFEST")
    modes.add_argument("--merged-release", metavar="MANIFEST")
    parser.add_argument("--release-archive", metavar="APK_OR_AAB")
    try:
        args = parser.parse_args(argv[1:])
        for name in ("root", "merged", "merged_release", "release_archive"):
            if getattr(args, name) == "":
                parser.error(f"{name.replace('_', '-')} must not be empty")
        merged = args.merged if args.merged is not None else args.merged_release
        if args.root is not None and merged is not None:
            parser.error("a root cannot be combined with a merged manifest")
    except SystemExit as exc:
        return exc.code
    try:
        errors = []
        dg3_metrics = None
        if merged is not None:
            errors += merged_findings(Path(merged), release=args.merged_release is not None)
        elif args.root is not None or args.release_archive is None:
            errors += findings(Path(args.root if args.root is not None else "."))
        if args.release_archive is not None:
            archive_errors, dg3_metrics = release_archive_metrics(Path(args.release_archive))
            errors += archive_errors
    except Unreadable as exc:
        print(f"::error::{exc}. Nothing was checked.")
        return 2
    except (KeyError, TypeError, AttributeError) as exc:
        print(f"::error::an app resource input has an unexpected shape ({exc!r}). Nothing was checked.")
        return 2
    for error in errors:
        print(f"::error::{error}")
    if errors:
        print(f"{len(errors)} app resource finding(s)")
        return 1
    if dg3_metrics is not None:
        parts = []
        for abi, stats in dg3_metrics.items():
            parts.append(
                f"{abi}: compressed={stats['compressed_total']:,} B "
                f"(native={stats['native_compressed']:,} B + dex={stats['dex_compressed']:,} B + "
                f"crypto_baseline={stats['crypto_baseline']:,} B, headroom={stats['compressed_headroom']:,} B), "
                f"uncompressed={stats['uncompressed_total']:,} B (headroom={stats['uncompressed_headroom']:,} B)"
            )
        print(f"D-G3 size budget (<{DG3_COMBINED_BUDGET_BYTES:,} B): " + "; ".join(parts))
    messages = []
    if merged is not None:
        messages.append("the merged manifest stays inside its allowlist")
    elif args.root is not None or args.release_archive is None:
        messages.append("app resources are complete and match their pins")
    if args.release_archive is not None:
        messages.append("REL-10 release archive contains no native crypto bridge")
    print("; ".join(messages))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
