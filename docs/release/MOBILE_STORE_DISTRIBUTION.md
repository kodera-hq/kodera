# Mobile Store Distribution Guide (iOS TestFlight & Android Play Internal)

Status: Active

This runbook documents the mobile store distribution pipeline for dogfooding and progressive rollout of the native Kodera companion applications (`io.kodera.app`) on Apple TestFlight / App Store Connect and Google Play Internal / Closed Testing.

---

## 1. Canonical Application Identity & Companion Posture

| Surface | Identifier / Binding | Notes |
| --- | --- | --- |
| **Bundle / Application ID** | `io.kodera.app` | Shared across iOS (`apps/ios/project.yml`) and Android (`apps/android/app/build.gradle.kts`). |
| **iOS Notification Service Extension (NSE)** | `io.kodera.app.notification-service` | Separate explicit App ID on Team `UF5852SF57` with its own provisioning profile (covered by automatic provisioning or listed in `ExportOptions.plist` for manual signing). Shares Keychain Access Group `$(AppIdentifierPrefix)io.kodera.app.notifications` with `io.kodera.app` (`apps/ios/App/Kodera.entitlements` and `apps/ios/NotificationService/KoderaNotificationService.entitlements`; items read while the device is locked require `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`, accessible once the device has been unlocked at least once after restart). |
| **Apple Developer Team** | `UF5852SF57` | Enforced by `apps/ios/scripts/ci/check-app-resources.py` and `apps/ios/Config/ExportOptions.plist`. |
| **Apple App ID Capabilities** | `Associated Domains`, `Push Notifications` | **Both** capabilities must be enabled on explicit App ID `io.kodera.app` (Team `UF5852SF57`) in Apple Developer Portal because `apps/ios/App/Kodera.entitlements` declares both `com.apple.developer.associated-domains` and `aps-environment`, which `xcodebuild -allowProvisioningUpdates` requires during automatic provisioning. `keychain-access-groups` requires no separate Apple Developer Portal capability toggle (provisioning profiles permit `$(AppIdentifierPrefix)*` groups automatically). |
| **Associated Domains / App Links** | `webcredentials:auth.kodera.io`, `applinks:community.kodera.io`, `applinks:app.kodera.io` | Declared in `apps/ios/App/Kodera.entitlements`. `kodera-server` serves `/.well-known/apple-app-site-association` (`KODERA_IOS_APP_IDS=UF5852SF57.io.kodera.app`, proxied on `community.kodera.io` and `app.kodera.io`), while `auth.kodera.io` serves its `webcredentials` association on the identity edge. |
| **Android App Links (`assetlinks.json`)** | `KODERA_ANDROID_ASSETLINKS_SHA256` | Comma-separated uppercase colon-delimited SHA-256 certificate fingerprints. When Play App Signing is active on Google Play, include **both** fingerprints: Google's App Signing certificate first, followed by the upload certificate. On Android 8–11 (`minSdk = 26`), App Links verification is all-or-nothing across **every** web host declared in the manifest's `http`/`https` intent filters: every declared web host must serve the complete matching fingerprint set before adding `community.kodera.io` alongside `app.kodera.io` in `apps/android/app/src/main/AndroidManifest.xml`. |
| **Android V1 Push Transport** | UnifiedPush (`org.unifiedpush.android.connector.*`) + Core Sygnal gateway (introduced in Core API `0.77.0`) | Payload-free wakeup via a user-installed UnifiedPush distributor app (`org.unifiedpush.android.distributor.REGISTER`) and Core's Sygnal-compatible push gateway (without a distributor installed on the device, background push wakeups are not delivered). Zero Google Play Services / Firebase / FCM SDK dependency is bundled in the V1 Android binary. |
| **OIDC Redirect Scheme (Android)** | `io.kodera.app:/oauth2redirect` | Pinned in `apps/android/app/build.gradle.kts` via AppAuth PKCE (`S256`). |
| **Privacy Policy & Account Deletion** | `https://kodera.io/confidentialite` (`/en/privacy`) & `https://kodera.io/confidentialite#suppression-compte` (`/en/privacy#account-deletion`) | Canonical URLs for App Store Connect / Review (`5.1.1(v)`) and Google Play Data Safety (see §3.3). |
| **Commercial Posture** | B2B Workspace Companion | Both mobile apps authenticate members into existing Kodera workspaces (`community.kodera.io` or organisation tenants). Neither mobile app offers in-app purchases, subscriptions, paywalls, or external billing links (Apple App Review Guideline `3.1.3(f)` / Google Play Payments policy). |

---

## 2. Automated Store Upload Workflow

Store candidate builds are produced and uploaded exclusively through `.github/workflows/publish-mobile-stores.yml` (`workflow_dispatch`, gated on the protected `release` GitHub Environment with required human reviewer approval):

- **iOS TestFlight (`ios-testflight` job)**:
  1. Verifies native design-token provenance, `App/PrivacyInfo.xcprivacy` (`CA92.1` `UserDefaults`), `ITSAppUsesNonExemptEncryption = false`, and `Config/ExportOptions.plist` (`method = app-store-connect`, `teamID = UF5852SF57`).
  2. Generates `Kodera.xcodeproj` via SHA256-pinned XcodeGen `2.44.1` and injects production runtime origins (`KODERA_CORE_ORIGIN`, `KODERA_ISSUER_ORIGINS`, `KODERA_IOS_CLIENT_ID`, `KODERA_CONSOLE_ORIGIN`) into an ephemeral `Config/Local.xcconfig` wiped on exit.
  3. Runs `xcodebuild archive` and `xcodebuild -exportArchive` with `-allowProvisioningUpdates` and App Store Connect API Key (`Admin` role) automatic Cloud-Managed Apple Distribution signing (with `Associated Domains` and `Push Notifications` enabled on `io.kodera.app`), exports `Kodera-iOS.ipa`, and uploads to TestFlight via `xcrun altool --upload-app`.
- **Android Google Play Internal (`android-play-internal` job)**:
  1. Runs `scripts/release/upload-play-internal.py --selftest` and `apps/android/scripts/ci/check-app-resources.py`.
  2. Builds `:app:bundleRelease` (`app-release.aab`) and validates the merged release `AndroidManifest.xml`.
  3. Signs `kodera-android.aab` with the release PKCS#12 upload keystore (`jarsigner` `SHA256withRSA`) and uploads it atomically to the `internal` track (`draft` or `completed`) via `scripts/release/upload-play-internal.py`.

### Protected `release` Environment Policy

All store signing keys and upload credentials live exclusively inside the GitHub `release` environment (**zero** repository-level signing secrets exist). Configure and retain the `release` environment with:

- **`required_reviewers`**: designated release operator reviewer(s), verified at job startup via the GitHub Environments API check in `.github/workflows/publish-mobile-stores.yml`.
- **`prevent_self_review = false`**: provides an explicit human confirmation gate while permitting single-operator `workflow_dispatch` + approval (switch to `true` with multiple reviewers when enforcing dual-operator separation of duties).
- **`can_admins_bypass = false`**: prevents repository administrators from bypassing the environment approval gate.
- **Custom deployment branch and tag policies**: admits **only** `main` (branch) and protected `v*` (tags), blocking feature or pull-request branches from accessing `release` secrets.

### Required `release` Environment Secrets

| Secret Name | Target | Purpose |
| --- | --- | --- |
| `ASC_API_KEY_ID` | iOS | App Store Connect API Key ID (**`Admin` role**: ephemeral `macos-15` CI runners have no pre-installed distribution certificate in Keychain and rely on `xcodebuild -allowProvisioningUpdates` to manage Cloud-Managed Apple Distribution certificates, which Apple restricts to `Admin`). Dedicate this key to CI release signing and rotate it immediately on operator offboarding. |
| `ASC_ISSUER_ID` | iOS | App Store Connect API Issuer UUID. |
| `ASC_API_PRIVATE_KEY_B64` | iOS | Base64-encoded `.p8` App Store Connect private key (`Admin` role). |
| `ANDROID_SIGNING_KEYSTORE_B64` | Android | Base64-encoded PKCS#12 Android release/upload keystore (shared with `release-binaries.yml` inside the `release` environment). |
| `ANDROID_SIGNING_KEY_ALIAS` | Android | Keystore alias for signing `.apk` and `.aab` artifacts. |
| `ANDROID_SIGNING_STORE_PASSWORD` | Android | Keystore and key password. |
| `GOOGLE_PLAY_SERVICE_ACCOUNT_JSON_B64` | Android | Base64-encoded Google Play Console Service Account JSON key granted `Release to testing tracks` on `io.kodera.app`. |

> **First-Time Google Play Bootstrap Note:** Google Play Console requires the very first `.aab` for a new `io.kodera.app` application record to be uploaded once manually in Play Console (`Testing -> Internal testing -> Create new release`) while the app is in `Draft` state; use `--release-status draft` until Play Console store listing and declarations are marked complete, then switch to `completed`. Once Play App Signing is enrolled, ensure `KODERA_ANDROID_ASSETLINKS_SHA256` includes both the App Signing certificate and upload certificate fingerprints (see §1).

### Instant Team Dogfooding Fast-Paths

- **iOS Internal TestFlight (zero External Beta App Review wait)**: Invite teammates in App Store Connect *Users and Access* (for example with the `Customer Support` or `Marketing` role, granting app access to `Kodera`) and add them to an **Internal Testing** group in TestFlight. Internal testers receive builds immediately once App Store Connect finishes processing `Kodera-iOS.ipa`, bypassing the ~48h External Beta App Review queue.
- **Android Google Play Internal App Sharing (instant install link while `internal` track is `draft`)**: Upload `kodera-android.aab` to **Google Play Console -> Setup -> Internal app sharing** for an immediate Play-served install link while `internal` track declarations remain in `draft` (authorized testers enable *Internal app sharing* in Play Store settings; note that Google re-signs Internal App Sharing bundles with a separate test certificate, so append that SHA-256 fingerprint to `KODERA_ANDROID_ASSETLINKS_SHA256` only if testing verified Android App Links on those builds).

---

## 3. Apple App Privacy & Google Play Data Safety Matrix

### 3.1 Apple Privacy Manifest (`apps/ios/App/PrivacyInfo.xcprivacy`)

- **Tracking (`NSPrivacyTracking`)**: `false` (zero IDFA, zero third-party analytics/ad SDKs, zero cross-app tracking domains).
- **Required Reason API**: `NSPrivacyAccessedAPICategoryUserDefaults` -> `CA92.1` (*Access info from same app, per documentation*: stores local first-launch vault reset marker and non-secret UI preferences; OIDC tokens and E2EE keys live exclusively in iOS Keychain with `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`).
- **Export Compliance (`ITSAppUsesNonExemptEncryption`)**: currently set to `false` in `apps/ios/App/Info.plist` **pending final release-artifact cryptographic inventory and export-compliance legal sign-off** before any App Store Connect upload beyond internal testing or public Google Play distribution. Release mobile builds exclude the native confidential bridge (`KoderaCryptoFFI` / `libkodera_rs_ffi.so`) at build time (verified by `check-app-resources.py --release-app` / `--release-archive` when run), while shipped binaries still include OS TLS 1.3, WebRTC DTLS-SRTP (bundled via LiveKit's WebRTC stack), and `KDV1` AES-256-GCM session sealing. Before store submission—and again before enabling custom MLS/Megolm confidential E2EE in Release builds—complete legal sign-off covering the Apple App Store Connect encryption declaration, Google Play Developer Distribution Agreement (DDA) export compliance, US EAR 15 CFR §740.17(b)(1)/(e)(3) annual self-classification reporting (Supplement No. 8 to Part 742) where applicable, 15 CFR §742.15(b) publicly available encryption source code notification where applicable, and French ANSSI cryptology declaration requirements (LCEN Art. 30).

### 3.2 App Store Nutrition Labels & Play Data Safety Declarations

| Data Category | Collected? | Shared with Third Parties? | Purpose | Encrypted in Transit? |
| --- | --- | --- | --- | --- |
| **Account Identifiers** (Workspace email / Matrix user ID) | Yes | No | App functionality & authentication | Yes (TLS 1.3) |
| **Messages & Shared Files** (Channel messages, attachments) | Yes | No | App functionality (workspace collaboration) | Yes (TLS 1.3 + E2EE in confidential rooms) |
| **Audio Data** (Voice calls, streamed live — not recorded by default) | Ephemeral | No | App functionality (real-time voice rooms) | Yes (DTLS-SRTP / E2EE media) |
| **Precise / Coarse Location** | **No** | No | Never requested (`neverForLocation` on Android BLE/Wi-Fi proximity; zero `NSLocation*` keys on iOS) | N/A |
| **Advertising / Cross-App Identifiers** | **No** | No | None | N/A |

### 3.3 Canonical Privacy Policy & Account Deletion URLs

- **Application Privacy Policy URL** (App Store Connect *App Privacy* & Google Play *Store presence*): `https://kodera.io/confidentialite` (English: `https://kodera.io/en/privacy`)
- **Account Deletion URL** (Google Play *Data safety -> Delete account URL* & App Store Review Guideline `5.1.1(v)` notes): `https://kodera.io/confidentialite#suppression-compte` (English: `https://kodera.io/en/privacy#account-deletion`). Neither companion app offers in-app account creation (members authenticate into pre-existing workspaces).

---

## 4. Android 14+ Foreground Service Play Console Declaration

`apps/android/app/src/main/AndroidManifest.xml` declares `FOREGROUND_SERVICE_PHONE_CALL`, `FOREGROUND_SERVICE_MICROPHONE`, and `FOREGROUND_SERVICE_CAMERA` for `KoderaConnectionService` (`android.telecom.ConnectionService`). When submitting the **Foreground Service Permissions** form in Google Play Console (`App content -> Foreground service permissions`), enter:

- **`FOREGROUND_SERVICE_PHONE_CALL` justification**:
  > Kodera provides real-time workspace voice and video channels and incoming workspace calls integrated with Android `ConnectionService` (`MANAGE_OWN_CALLS`). Keeping the active call alive when the member locks the screen or switches apps is core user-initiated call functionality; terminating the service would drop the ongoing call.
- **`FOREGROUND_SERVICE_MICROPHONE` justification**:
  > During an active, user-joined workspace voice or video call, Kodera captures microphone audio (when unmuted by the member) while displaying the persistent Android active-call notification so colleagues continue hearing the speaker when switching to another app or locking the device.
- **`FOREGROUND_SERVICE_CAMERA` justification**:
  > During an active, user-joined workspace video call, Kodera publishes local camera video only when explicitly toggled on by the member (default off) while the persistent Android active-call notification is visible, and releases camera capture immediately when toggled off or when the call ends.
- **Video Walkthrough Checklist** (required by Google Play Review for FGS):
  1. Open Kodera on an Android device signed into a test workspace.
  2. Join an active voice/video channel (or answer a test workspace call), unmute microphone, and optionally toggle camera on/off.
  3. Swipe home / lock screen to show the persistent Android system call notification while the active call continues.
  4. Hang up from the notification or in-app dock and show the foreground service stopping immediately.

---

## 5. Bilingual Store Listing Copy (FR / EN)

### French (`fr-FR`)
- **Name**: `Kodera`
- **Subtitle (iOS, <= 30 chars)**: `Espaces d'équipe souverains`
- **Short Description (Play, <= 80 chars)**: `Messagerie temps réel, salons vocaux et collaboration souveraine d'équipe.`
- **Description**:
  > Kodera réunit la messagerie structurée par salons, les appels vocaux à faible latence, les documents collaboratifs et la présence volontaire de proximité au sein d'un espace de travail européen rapide et respectueux de la confidentialité.
  >
  > Conçue comme compagnon mobile des espaces Kodera existants (`community.kodera.io` et organisations dédiées), l'application offre :
  > - Authentification OIDC sécurisée (PKCE S256) et clés d'appareil Passkey
  > - Salons texte, fils de discussion, réactions et pièces jointes vérifiées
  > - Salons vocaux natifs intégrés à CallKit (iOS) et Telecom ConnectionService (Android)
  > - Signalement de présence locale volontaire sans géolocalisation GPS
  > - Conformité stricte aux préférences d'accessibilité et de réduction des animations

### English (`en-US` / `en-GB`)
- **Name**: `Kodera`
- **Subtitle (iOS, <= 30 chars)**: `Sovereign team workspaces`
- **Short Description (Play, <= 80 chars)**: `Real-time channels, low-latency voice rooms, and sovereign team collaboration.`
- **Description**:
  > Kodera brings structured channel messaging, low-latency voice rooms, collaborative docs, and voluntary nearby check-ins together in a fast, privacy-first European workspace.
  >
  > Built as the native mobile companion for existing Kodera workspaces (`community.kodera.io` and dedicated organisation realms), the app includes:
  > - Standards-based OIDC sign-in (PKCE S256) and hardware Passkey device binding
  > - Real-time channel timelines, replies, reactions, and verified attachments
  > - Native voice rooms integrated with iOS CallKit and Android ConnectionService
  > - Voluntary foreground proximity check-in with zero GPS location permissions
  > - Full dark/light theme parity and reduced-motion accessibility support

### App Review Sign-In Instructions (App Store Review & Google Play App Access)
> Kodera is a companion app for members of existing Kodera workspaces (no in-app account purchase). To test sign-in and live channels:
> 1. Enter workspace address `community.kodera.io` (or tap the preconfigured workspace prompt).
> 2. Sign in on `auth.kodera.io` using the dedicated reviewer credentials stored in App Store Connect / Play Console App Access notes.
> 3. Open `#general` to test messaging/reactions, and join the test audio channel to verify CallKit / ConnectionService voice controls.
