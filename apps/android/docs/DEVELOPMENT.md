# Native development

Status: Native foundation; organisation entry, AppAuth sign-in, the sealed session and the Core `/me` client are implemented. The checked-in build is unconfigured.

## Source and stack

Kotlin, Jetpack Compose and Android platform APIs, with OkHttp/Gson in the networking client and AppAuth-Android (`net.openid:appauth` 0.11.1) for sign-in. The app targets Android API 26+; exact plugin, SDK and dependency pins live in the Gradle build files.

- `domain/`: Kotlin/JVM library for trust (issuer and origin admission), session and authorization boundaries. No Android dependency.
- `client/`: Kotlin/JVM library for bounded networking (discovery, `/me`, revocation) and the sign-in session owner, its token store and the backend interface AppAuth sits behind; depends on `domain`.
- `app/`: the Android application (`io.kodera.app`), Compose UI, the AppAuth adapter and Keystore key, design tokens, fonts and catalogues; depends on `client`. `src/debug` and `src/release` each hold a `DevelopmentBuild`: only the debug one admits plain-HTTP loopback and the development realm.

## Build and test

Requirements: JDK 17 or newer (CI uses Temurin 21). The Gradle wrapper is committed; do not use another Gradle. `:domain` and `:client` need no Android SDK. `:app` needs one: set `ANDROID_HOME` or write `sdk.dir` in an untracked `local.properties`; AGP installs the pinned platform and build-tools when their licences are accepted.

```sh
./gradlew :domain:test :client:test            # JVM modules, no Android SDK needed
./gradlew :domain:test :client:test testDebugUnitTest   # the unit tests CI runs
./gradlew test assembleDebug assembleRelease   # everything (release unsigned)
```

The build does not catch drifted tokens, fonts or licences, an incomplete French/English catalogue, a widened manifest or a default deployment; this check does, and CI runs it with its self-test:

```sh
python3 scripts/ci/check-app-resources.py .
bash scripts/ci/check-app-resources.selftest.sh
```

After the build, CI also runs it with `--merged` on the merged debug manifest and `--merged-release` on the merged release manifest (`app/build/intermediates/merged_manifest/{debug,release}/`). Each refuses any permission or exported component a dependency brings outside an explicit allowlist, and a merged `<application>` that allows backup or cleartext, drops the backup rules, or names a network security configuration other than the debug loopback one (release: none). AppAuth's `RedirectUriReceiverActivity` is allowlisted as an `<activity>` (never an `<activity-alias>`, never with a `targetActivity`) with exactly VIEW, DEFAULT and BROWSABLE: one filter for the PKCE `io.kodera.app` scheme and one auto-verified HTTPS filter for `app.kodera.io/espace/callback/android`. `--merged-release` also refuses `android:debuggable` and `android:testOnly` unless absent or `"false"`. The step after it prints a summary of both manifests, pass or fail. Adding a component updates that allowlist in the same change.

That a release build admits no plain-HTTP loopback or private-scheme conversation SSO callback and carries no development issuer is a host test, `app/src/testRelease` (`DevelopmentBuildReleaseTests`, run by `testReleaseUnitTest`), not a source-text rule. `SessionStorageTests` ties the sealed store's path to the backup and transfer rules the same way.

`:domain` and `:client` compile with `release` 17 and `-Xjdk-release=17`, so a JDK 21-only API fails the build rather than a JDK 17 runtime.

## Configuration, local Keycloak and the emulator

Deployment values reach the app only as Gradle properties (see [native-auth.md](native-auth.md#configuration)). For local work:

```sh
cat config/local.properties.example >> local.properties   # untracked; next to sdk.dir
docker compose -f dev/keycloak/compose.yml up -d --wait   # Keycloak 26.8.2 on localhost:8080
curl http://localhost:8080/realms/kodera-dev/.well-known/openid-configuration
emulator -avd kodera-api36 &                              # or start it from Android Studio
adb wait-for-device
adb reverse tcp:8080 tcp:8080                             # the emulator's localhost:8080 is the host's
adb reverse tcp:8000 tcp:8000                             # Core, when its compose stack runs
./gradlew installDebug
```

`adb reverse` is the one way the emulator reaches the host here, so the app, the emulator's browser and the host all use `http://localhost:8080`, and Keycloak advertises the same issuer to each (and to the iOS app). Run `adb reverse` again after every emulator boot. The emulator's own `10.0.2.2` alias is not admitted: it would give Keycloak a second issuer. The compose file binds both `127.0.0.1` and `[::1]`, so `localhost` never stalls on an IPv6 attempt.

`dev/keycloak/` runs Keycloak in dev mode with the `kodera-dev` realm. Its realm file is the same as kodera-ios's, byte for byte but for its `koderaRealmSource` label: it holds the `kodera-android` and `kodera-ios` clients, configured as in every organisation realm, each with `offline_access` as its one optional scope, and one user:

- user `dev.member`, password `kodera-local-dev-only`, holding the `offline_access` realm role (mapped into both clients' scope). **Development only**: this password is public, the realm exists only inside this container, and the port is bound to loopback. Never import this realm anywhere else.
- The browser flow requires password then OTP, as in the realm template. The user has OTP as a required action, so the first sign-in asks to enrol an authenticator app, and `amr` then holds `pwd` and `otp`.
- The realm's offline sessions are configured as: idle 14 days, max 90 days, refresh tokens rotated with reuse detection. The example sets `kodera.offlineAccess=true`, so a local build requests `offline_access`; the organisation realms do not offer it yet (I-2), so a build for them leaves it unset.

kodera-ios has its own `dev/keycloak/` on the same port: run one at a time. Debug builds allow cleartext only to `localhost` and `127.0.0.1` (`app/src/debug/res/xml/debug_loopback_cleartext.xml`); a release build refuses plain HTTP before any socket opens.

A debug build with `kodera.devIssuer` set offers "Sign in to the development realm" on organisation entry, and the issuer still goes through the trust check. Organisation search needs Core discovery (I-1) on `kodera.coreOrigin`; until it runs, search reports the service unavailable. `/me` then reports "Core unavailable" unless Core's compose stack answers. Stop everything with `docker compose -f dev/keycloak/compose.yml down` and `adb emu kill`; nothing persists.

## Delivery sequence

1. Native foundation and organisation entry.
2. System-browser authorization code flow with PKCE S256 (AppAuth), protected deployment configuration and authenticated Core access. Implemented; interactive and staging proof pending.
3. Device validation of sign-in, cancellation, account switching, lifecycle and accessibility.
4. V1 text channels and audio/video, followed by release qualification and store distribution.
5. V2 collaborative Docs.

The Core and identity services have their own repositories and owners. These clients consume published contracts; they do not define provider registrations, fabricate membership or reuse Console credentials. A Core session and a future collaboration/media session are distinct.

## Interface and security

Use generated Kodera design tokens and the shared Cobalt × Kodera — givre direction. French and English product copy belongs in catalogues. Test loading, empty, cancellation and safe error states as part of each user journey. Validate actual device layouts, text scaling, screen-reader focus, keyboard/insets and platform lifecycle behavior.

Keep request ownership and cancellation explicit. Configuration must come from the protected platform configuration. Never derive service trust from form text, a deep link or an unverified response. Do not log credentials, authorization codes, tokens or raw provider errors. Sign-in uses the system browser (Custom Tabs) and the Android Keystore.

## Checks and pull requests

Repository policy checks:

```sh
python3 ../../.github/scripts/check-vendor-attribution.py ../..
python3 ../../.github/scripts/check-required-clauses.py ../..
bash ../../.github/scripts/check-vendor-attribution.selftest.sh
bash ../../.github/scripts/check-required-clauses.selftest.sh
```

Source checks, host tests, unsigned builds, simulators and physical-device tests are separate evidence classes.

## Conversation sign-in App Link

Release conversation sign-in uses `https://app.kodera.io/espace/callback/android`,
which deliberately keeps Synapse confirmation: the bounded HTTPS web grant
does not admit the Android sub-path. Before opening the browser, the app requires
its exact default receiver; Android 12+ also requires a verified, enabled App Link.
The operator must configure the release signing fingerprint and serve the
association on that exact host; see [Community Android sign-in](../../../deploy/community/README.md#android-conversation-sign-in).
The debug `DevelopmentBuild` alone selects the private-scheme callback for local
development. Core OIDC sign-in continues to use its PKCE-bound private scheme.

The app resource checker blocks technical jargon in French and English release copy, including permission descriptions, plural forms and array items. Both apps carry byte-identical `scripts/ci/jargon-terms.json` policies; only keys proven to be used exclusively in DEBUG code are exempt. Existing findings are covered by exact key/language/term entries in `scripts/ci/jargon-allowlist.json`: stale entries fail and must be removed with the copy change; additions require a written Lead decision (p0-jargonci §2.2). Run `python3 scripts/ci/check-app-resources.py .` and `bash scripts/ci/check-app-resources.selftest.sh` from the app directory (`--jargon-only` runs the focused refusal cases). For the initial seed after rebasing this lane, `bash scripts/ci/check-app-resources.selftest.sh --seed-merge-base` regenerates findings from tracked sources and catalogues at `git merge-base HEAD main`, never from working copy edits; after seeding, only removals or written exceptions are allowed. Android text resources are checked in every values XML file in any non-test, non-debug source set, including string items, plurals and arrays; unknown locales are conservatively checked against both language policies. The existing mobile CI steps run the check and its self-tests without new dependencies.

## Snapshot and Compose test harness

Status: Harness and scaled large reference qualified locally on SDK 36. Remote
CI qualification is separate.

The app's test dependencies are pinned to Robolectric **4.16.1** (MIT, with
Apache-2.0 Android-derived sources) and Roborazzi **1.79.0** (Apache-2.0), including
its Compose integration, JUnit rule and Gradle plugin. Compose `ui-test-junit4`
and debug-only `ui-test-manifest` resolve to **1.12.1** (Apache-2.0) through the
existing **2026.09.00** BOM. Licence evidence: the tagged
[Robolectric licence](https://github.com/robolectric/robolectric/blob/robolectric-4.16.1/LICENSE),
[Roborazzi licence](https://github.com/takahirom/roborazzi/blob/1.79.0/LICENSE), and
[AndroidX licence](https://android.googlesource.com/platform/frameworks/support/+/androidx-main/LICENSE.txt).
No repository beyond `google()` and `mavenCentral()` is needed.

Use JDK 21. Witnesses pin SDK **36**, because Robolectric 4.16.1 supports Android
through API 36; the app still compiles against API 37 and targets API 36. They use
native graphics, `w393dp-h852dp-xxhdpi`, explicit night/notnight, and font scale
2.0 for large text, configured before the test activity is created. The monogram
is the production token-driven tile, with 1% changed-pixel tolerance. The witness
passes Compose's font scale into its tile metric: 48 dp at default size, 96 dp at
scale 2.0, with a constant token-driven padding. The default canvas is 64 dp;
the large canvas is 112 dp. `largeReferenceDiffersFromDefault` rejects identical
reference bytes and requires the larger canvas dimensions.

```sh
./gradlew --offline test                    # verifies; missing references fail
./gradlew --offline recordRoborazziDebug     # explicit local recording
```

References live in `app/src/test/snapshots/`. `SnapshotReference` captures a
local temporary image, removes `tEXt`, `iTXt`, `zTXt`, `eXIf`, `caBX` and `dSIG`,
then writes the reference. Recording is refused when `CI` is set (except `false`).
Comparison images and reports stay under `app/build/`; verification never
creates a missing reference. Disabled comparison fails before capture, including
plain JUnit launches without the plugin's verification properties. Mixed
verify/record modes compare a temporary copy of the real baseline; pure recording
starts with a nonexistent image path. Review all reference changes before committing.
Run the resource checker and its self-test after recording.

`WitnessSnapshotTests` covers dark, light and large text. `ComposeHarnessTests`
asserts a semantics node and drives the activity's back dispatcher through a
test host wired to `WorkspaceNavigationState` and `BackHandler`. The host proves
that back closes a fake conversation, displays the channel-list placeholder,
and keeps the activity alive. It does not qualify production conversation
navigation. Every suite using the debug Compose host must extend
`io.kodera.android.snapshots.DebugComposeTest`, from any package, or carry
`@Category(DebugManifestTest::class)` if it owns a different Compose rule.
`DebugComposeTest` supplies the v2 Compose rule and an inherited JUnit category.
Release unit tests exclude that category, including new suites, without build
file edits; ordinary helper and existing release tests still run. The Roborazzi
plugin is applied for aggregate/debug runs, but skipped when every requested
task names a release variant (for example `assembleRelease bundleRelease`).
Its root `apply false` declaration still resolves its buildscript classpath.
The debug merged manifest admits exactly `androidx.activity.ComponentActivity`
as an exported activity with no intent filter; the release checker refuses it.

For a fresh cache, first resolve the pinned test dependencies online, run the
witnesses once to populate Robolectric's framework cache, then repeat with
`--offline`. Robolectric fetches its instrumented Android framework from Maven
Central at test time into `~/.m2/repository/org/robolectric/`, independently of
Gradle's `~/.gradle/caches/`. Gradle `--offline` alone does not control that fetch;
an offline qualification must also have this framework cached. This project has
no Gradle dependency lockfiles or dependency-verification metadata. Qualification
records the resolved graph and measures both caches, including the framework
jar, rather than counting only the declared dependencies.
CI currently caches Gradle's home, not this Maven framework cache, so each fresh
Android CI worker also fetches the approximately 204 MiB framework jar at test
time. Gradle dependency checksums/lockfiles and caching or verifying this runtime
download remain follow-up work; the documented checksum is not enforced by CI.

To prohibit Robolectric network resolution as well as Gradle resolution after
that first fetch, point its offline resolver at the cached framework directory:

```sh
export JAVA_TOOL_OPTIONS="-Drobolectric.offline=true -Drobolectric.dependency.dir=$HOME/.m2/repository/org/robolectric/android-all-instrumented/16-robolectric-13921718-i7"
./gradlew --offline test
unset JAVA_TOOL_OPTIONS
```

The SDK 36 instrumented jar is 213,431,622 bytes, SHA-256
`16f1f751643d1d3d5592008846bbdfc1e57cff15e6ec303d26584de3b6ac25ec`.
The local first-resolution cache measurement was +544,479,746 bytes in Gradle
and +213,433,269 bytes in the framework cache (757,913,015 bytes combined).
These are observed cache deltas on a shared machine, including transformed
artefacts, rather than a claim about compressed network transfer. The successful
recording run took 20.22 seconds; the first offline witness verification took
15.58 seconds. The full offline unit/lint/packaging qualification took 115.19
seconds after the caches were populated. CI job-time deltas are measured
separately on the pull request.

Local packaging measurements (bytes):

| Artefact | Before | After | Delta |
|---|---:|---:|---:|
| Debug APK | 17,616,897 | 17,617,136 | +239 |
| Release APK | 13,242,799 | 13,242,799 | 0 |
| Release AAB | 12,564,170 | 12,564,170 | 0 |

The release APK and release merged manifest are byte-identical to the baseline.
All 467 uncompressed AAB entries are identical; its ZIP container hash differs.
Both release archives' DEX type tables contain 28,928 types and no class under
`org.robolectric`, `com.github.takahirom.roborazzi`,
`io.github.takahirom.roborazzi` or `androidx.compose.ui.test`.
The debug delta is confined to its test-host manifest, Compose test-manifest
version marker and resource class DEX. The one-dp padding control fails in all
three variants at the committed 1% tolerance; missing references fail without
recording. Default baseline images are 192 × 192 pixels; the re-recorded large
reference is 336 × 336 pixels. All carry no forbidden metadata. The scaled-metric
qualification passed 921 unit tests (204 app debug, 198 app release, 367 client,
152 domain), plus both lint variants, in 98 seconds. Local recording took 49
seconds. A temporary suite in another package inherited all three snapshot tests
in debug and was excluded from release without any build-file change; six
ordinary navigation tests still ran in that filtered release invocation.
