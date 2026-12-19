# Native development

Status: Native foundation; organisation entry, AppAuth sign-in, Keychain session and the Core `/me` client are implemented.

## Source and stack

Swift 6 strict concurrency, SwiftUI, Foundation/URLSession and local Swift packages. The foundation targets iOS 16+ on iPhone and iPad.

`App/` holds the native interface, `packages/KoderaDomain/` the trust and session boundaries, `packages/KoderaClient/` bounded networking (discovery, `/me`), and `packages/KoderaAuth/` sign-in: AppAuth, the Keychain store and revocation. `project.yml` (XcodeGen) is the only project definition: `Kodera.xcodeproj` is generated and gitignored. Bundle ID `io.kodera.app`; OAuth redirect `io.kodera.app:/oauth2redirect` (see [native-auth.md](native-auth.md)).

KoderaAuth depends on AppAuth-iOS, pinned `exact:` in `Package.swift` and locked in its committed `Package.resolved`. It builds for Apple platforms only. KoderaDomain and KoderaClient have no remote dependency. The `KoderaAppTests` bundle alone links the snapshot library (see [Snapshot tests](#snapshot-tests)); the app target links no test dependency.

## Delivery sequence

1. Native foundation and organisation entry.
2. System-browser authorization code flow with PKCE S256 (AppAuth), protected deployment configuration and authenticated Core access. Implemented; interactive and staging proof pending.
3. Device validation of sign-in, cancellation, account switching, lifecycle and accessibility.
4. V1 text channels and audio/video, followed by release qualification and store distribution.
5. V2 collaborative Docs.

The Core and identity services have their own repositories and owners. These clients consume published contracts; they do not define provider registrations, fabricate membership or reuse Console credentials. A Core session and a future collaboration/media session are distinct.

## Interface and security

Use generated Kodera design tokens and the shared Cobalt × Kodera — givre direction. French and English product copy belongs in catalogues. Test loading, empty, cancellation and safe error states as part of each user journey. Validate actual device layouts, text scaling, screen-reader focus, keyboard/insets and platform lifecycle behavior.

Avoid SwiftUI `Binding(get:set:)` with a `String` setter: Xcode 26.6 (Swift 6.3.3) crashes in IRGen on its `@isolated(any)` setter thunk. Bind a model property instead (see `OrganisationEntryModel.slugInput`). Colour and font literals (`Color(red:)`, `#colorLiteral`, `.system(size:)`, a literal `.custom(…, size:)`) are refused outside `App/Generated/` by `check-app-resources.py`; use the generated tokens.

Keep request ownership and cancellation explicit. Configuration must come from the protected platform configuration. Never derive service trust from form text, a deep link or an unverified response. Do not log credentials, authorization codes, tokens or raw provider errors. Use the platform's system browser and secure storage when those integrations are implemented.

## Configuration and a local identity provider

Deployment values reach the app only as build settings (see [native-auth.md](native-auth.md#configuration)). For local work:

```sh
cp Config/Local.xcconfig.example Config/Local.xcconfig   # untracked; Debug builds admit loopback origins
docker compose -f dev/keycloak/compose.yml up -d --wait  # Keycloak 26.8.2 on 127.0.0.1 and [::1], port 8080
curl http://localhost:8080/realms/kodera-dev/.well-known/openid-configuration
xcodegen generate
```

`dev/keycloak/` runs Keycloak in dev mode with the `kodera-dev` realm, the same realm as kodera-android's. It holds the `kodera-ios` and `kodera-android` clients, configured as in every organisation realm plus the optional `offline_access` scope, and one user:

- user `dev.member`, password `kodera-local-dev-only`, holding the `offline_access` realm role (mapped into both clients' scope). **Development only**: this password is public, the realm exists only inside this container, and the port is bound to loopback. Never import this realm anywhere else.
- The browser flow requires password then OTP, as in the realm template. The user has OTP as a required action, so the first sign-in asks to enrol an authenticator app, and `amr` then holds `pwd` and `otp`.

Until Core discovery (I-1) runs locally, organisation search shows "unavailable". A Debug build with `KODERA_DEV_ISSUER` set offers "Sign in to the development realm" instead, and the issuer still goes through the trust check. `/me` then reports "Core unavailable" unless Core's compose stack answers on `KODERA_CORE_ORIGIN`. Stop Keycloak with `docker compose -f dev/keycloak/compose.yml down`; nothing persists.

## Checks

The monorepo mobile workflow selects Xcode 26.3 on `macos-15`, builds the simulator app and runs `KoderaAppTests` on one pinned simulator: an **iPhone 17 Pro** on the iOS runtime of that Xcode's simulator SDK, created with `xcrun simctl create` when absent. Both hosted-test steps use it; there is no fallback to another model or runtime. [XcodeGen](https://github.com/yonaskolb/XcodeGen) 2.44.1 or later generates the project.

```sh
# Swift packages (host tests; Domain and Client also run on Linux in CI)
(cd packages/KoderaDomain && swift test --force-resolved-versions)
(cd packages/KoderaClient && swift test --force-resolved-versions)
(cd packages/KoderaAuth && swift test --force-resolved-versions)   # macOS only

# App: generate the project, then build unsigned for the simulator, as CI does
# (use 'generic/platform=iOS Simulator' for a simulator build)
xcodegen generate
xcodebuild -project Kodera.xcodeproj -scheme Kodera \
  -destination 'generic/platform=iOS Simulator' build CODE_SIGNING_ALLOWED=NO

# App resources and repository policy
python3 scripts/ci/check-app-resources.py .
python3 ../../.github/scripts/check-vendor-attribution.py ../..
python3 ../../.github/scripts/check-required-clauses.py ../..
```

The monorepo `../../../.github/workflows/ci-ios.yml` runs all three Swift package suites, resource self-tests and checks, an unsigned simulator build, and the hosted `KoderaAppTests`. The root workflow selects iOS changes and aggregates this reusable workflow into `ci-ok`.

The app resource checker blocks technical jargon in French and English release copy, including permission descriptions, plural forms and array items. Both apps carry byte-identical `scripts/ci/jargon-terms.json` policies; only keys proven to be used exclusively in DEBUG code are exempt. Existing findings are covered by exact key/language/term entries in `scripts/ci/jargon-allowlist.json`: stale entries fail and must be removed with the copy change; additions require a written Lead decision (p0-jargonci §2.2). Run `python3 scripts/ci/check-app-resources.py .` and `bash scripts/ci/check-app-resources.selftest.sh` from the app directory (`--jargon-only` runs the focused refusal cases). For the initial seed after rebasing this lane, `bash scripts/ci/check-app-resources.selftest.sh --seed-merge-base` regenerates findings from tracked sources and catalogues at `git merge-base HEAD main`, never from working copy edits; after seeding, only removals or written exceptions are allowed. Android text resources are checked in every values XML file in any non-test, non-debug source set, including string items, plurals and arrays; unknown locales are conservatively checked against both language policies. The existing mobile CI steps run the check and its self-tests without new dependencies.

## Snapshot tests

`KoderaAppTests` carries a snapshot harness built on [swift-snapshot-testing](https://github.com/pointfreeco/swift-snapshot-testing). Every snapshot goes through `AppTests/Snapshots/KoderaSnapshot.swift`, which fixes the precision (0.99 per pixel, 0.98 perceptual), the display scale (3x) and the record mode. `WitnessSnapshotTests` snapshots the monogram tile in the three variants every UI pull request captures: `dark`, `light` and `large` (Accessibility Extra Large, dark). From wave V2 on, UI pull requests add snapshot suites for their screens in the same way.

- **References** live in `__Snapshots__/<Suite>/<test>.<variant>.png` next to the test file. They are read from the source tree, never from the test bundle: `project.yml` excludes `**/__Snapshots__/**` from `KoderaAppTests`, otherwise two suites recording the same file name fail the build with "Multiple commands produce".
- **Canvas.** Each variant has its own fixed canvas: the scaled tile plus 8 pt. A one-point layout change then moves enough of the image to fail all three variants at 0.99; one large shared canvas dilutes it below the threshold in `dark` and `light`.
- **Device and toolchain.** References are recorded on the CI pin: Xcode 26.3, its iOS simulator runtime, and an iPhone 17 Pro simulator. Another model or runtime can fail the comparison; never loosen the precision to make it pass, re-record on the pin instead. The witness references in the tree were recorded on Xcode 27.2 with the iOS 26.5 runtime, because Xcode 26.3 is not installed on the machine that recorded them; the first CI run on the pin verifies them, and they are re-recorded on the pin if it fails.
- **Recording is local only.** With `SNAPSHOT_RECORD=1` in the test runner's environment the suite records every reference and fails, to be run again in normal mode. Without it, a missing reference is a failure and nothing is written. The CI step refuses to run with the variable set.
- **Metadata.** The recorder strips the `tEXt`, `iTXt`, `zTXt`, `eXIf`, `caBX` and `dSIG` chunks, which `check-vendor-attribution.py` refuses; `check-app-resources.py` refuses them in any `AppTests/**/__Snapshots__/` PNG, and refuses a reference that is not a well-formed PNG.

```sh
# Record (local only), then verify; $UDID is an iPhone 17 Pro simulator on Xcode 26.3's runtime.
TEST_RUNNER_SNAPSHOT_RECORD=1 xcodebuild -project Kodera.xcodeproj -scheme KoderaAppTests \
  -destination "platform=iOS Simulator,id=$UDID" \
  -only-testing:KoderaAppTests/WitnessSnapshotTests test CODE_SIGNING_ALLOWED=NO
xcodebuild -project Kodera.xcodeproj -scheme KoderaAppTests \
  -destination "platform=iOS Simulator,id=$UDID" \
  -only-testing:KoderaAppTests/WitnessSnapshotTests test CODE_SIGNING_ALLOWED=NO
```

After source edits that are later reverted, an incremental test build has once run a stale copy of the view; if a reference fails right after such a round trip, run `xcodebuild … clean` before re-recording.

### Test dependency record

Approved test dependency (founder decision, 2026-12-09). It is declared in `project.yml` `packages:` with `exactVersion:` and linked by `KoderaAppTests` only, with the `SnapshotTesting` product alone; `check-app-resources.py` refuses a range pin, a link from the `Kodera` app target, and the `InlineSnapshotTesting` or `SnapshotTestingCustomDump` products. The Release app binary links none of it (`otool -L` and `nm` find no `SnapshotTesting`).

| Package | Version | Revision | Licence | Why it is resolved |
|---|---|---|---|---|
| swift-snapshot-testing | 1.19.7 (exact; released 2026-10-21) | `1488390b0735e726564b948bf08b384398bdab5c` | MIT | Direct, `SnapshotTesting` product |
| swift-custom-dump | 1.7.3 | `4fb9e7cbb4b8f5a7354005db39447f570d6b3e19` | MIT | Required by the package manifest (`from: 1.3.3`); Xcode 26.3 reads its `Package@swift-6.1.swift`; not built |
| xctest-dynamic-overlay | 1.13.1 | `d9308ad679143c26a30dec52daefe82f54af2b82` | MIT | Required by that swift-custom-dump manifest (`from: 1.13.0`); Xcode 26.3 reads its `Package@swift-6.0.swift`, which needs no other package; not built |
| swift-syntax | 604.0.0 | `050f1a346fbbac0ca2cfb15a95274f7bd1cf0ccf` | Apache-2.0 | Required by the package manifest (`509.0.0..<605.0.0`); not built |

SwiftPM resolves the transitive packages even though `KoderaAppTests` builds only `SnapshotTesting`, which has no dependency of its own. `Kodera.xcodeproj` is generated and ignored, so the whole resolved graph (AppAuth 3.0.0 and the four packages above, each at its exact revision) is locked in the committed `swiftpm/Package.resolved`. The lock describes the graph of the CI toolchain (Xcode 26.3, Swift 6.2.3), which reads the version-specific manifests above; a toolchain with Swift 6.4 or later reads the main `Package.swift` of swift-custom-dump instead, which asks for swift-issue-reporting 2.x (the same repository under its new name), so it resolves a different graph. CI copies it into the generated workspace and every `xcodebuild` runs with `-disableAutomaticPackageResolution -onlyUsePackageVersionsFromResolvedFile`, so a version cannot move without a reviewed change to the lock; a lock missing a package fails with "an out-of-date resolved file was detected". On a resolver error or a rewritten lock, the CI step prints the committed lock, the workspace lock and their difference into the job log, then fails; correct `swiftpm/Package.resolved` from that output. `check-app-resources.py` refuses a missing lock, a pin without a released version and exact revision, and a remote package whose locked version differs from its `exactVersion`. To move a version, change `exactVersion` and the lock together. The lock has no `originHash`; CI's `cmp` proves that Xcode 26.3 accepts it and leaves it byte-identical. Measured on a cold DerivedData with Xcode 27.2 (its graph, with swift-issue-reporting in place of xctest-dynamic-overlay): package resolution 7 s before, 35 s after; checkouts +34.9 MB (snapshot-testing 19.5 MB, swift-syntax 12.4 MB, issue-reporting 2.1 MB, custom-dump 0.9 MB); the global SwiftPM repository cache +121.8 MB; the hosted test bundle +2.8 MB (17.1 to 19.9 MB). `scripts/ci/check-licenses.py` reads only the root `package-lock.json`, so this table is the licence evidence.

## Actual App model harness

`KoderaAppTests/AppSessionModelTests` runs the real App model, sign-in service, coordinator, requester and member/workspace parsers. Its allowlisted cases (enforced by `apps/ios/scripts/ci/validate-app-session-results.py`) use private finite backend/store/HTTP fixtures and unique defaults suites. Member and workspace tasks are acknowledged separately through their actual reducers; sign-in/sign-out keep internal completion handles without changing the public actions. The production initializer still constructs the same Keychain/AppAuth service, standard defaults and ordinary public requester.

Use a fresh isolated checkout without ignored deployment configuration, existing resolved dependencies and an installed simulator runtime. Never read or copy `Config/Local.xcconfig`; its presence or symlink is a stop. Every harness test command must build the independently launched host with ALL deployment values empty/off, as below. Smoke asserts its actual bundled configuration is unconfigured, so the normal host startup exits before FirstLaunch/storage work. Injected test models have separate synthetic configuration and defaults.

Strict locked qualification uses the CI Xcode (26.3), because the committed lock is the graph of that toolchain. A newer local Xcode (Swift 6.4 or later) resolves a different graph and refuses the committed lock: there, resolve once with network into the generated workspace (`xcodebuild -resolvePackageDependencies` without the two strict flags), drop the two flags from the command below, and never commit or copy back that workspace file. That run qualifies the model, not the lock. CI remains pinned to 26.3 and qualifies its own compiler, hosted imports and result schema separately. No tool/runtime/dependency installation, graph re-resolution or automatic retry is part of this harness. Use an owned result/DerivedData directory, register the heavy job, retain the disk floor plus all projected growth, and select ONE existing available Shutdown iPhone. The workflow resolves one iPhone 17 Pro on its Xcode's simulator runtime and creates it when absent; it never erases a device. For local qualification, select one existing Shutdown iPhone 17 Pro explicitly.

```sh
export DEVELOPER_DIR=/Applications/Xcode_26.3.app/Contents/Developer
test ! -e Config/Local.xcconfig && test ! -L Config/Local.xcconfig
xcodegen generate --spec project.yml
# In this NEW isolated checkout only, stage the committed workspace lock (the whole graph, not the KoderaAuth one).
mkdir -p Kodera.xcodeproj/project.xcworkspace/xcshareddata/swiftpm
cp swiftpm/Package.resolved Kodera.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved
cmp swiftpm/Package.resolved Kodera.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved
git check-ignore -v Kodera.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved
# Confirm the generated destination is untracked and all paths are owned, contained and non-symlinks.
# Set A2_DEVICE_UDID to that single selected existing Shutdown iPhone.
# Set A2_RESULTS to an absolute NEW owned result path, outside tracked product files.
xcodebuild -project Kodera.xcodeproj -scheme KoderaAppTests -configuration Debug \
  -destination "platform=iOS Simulator,id=$A2_DEVICE_UDID" -destination-timeout 30 \
  -parallel-testing-enabled NO -maximum-concurrent-test-simulator-destinations 1 \
  -disableAutomaticPackageResolution -onlyUsePackageVersionsFromResolvedFile \
  -derivedDataPath "$A2_RESULTS/DerivedData" -resultBundlePath "$A2_RESULTS/run.xcresult" \
  -only-testing:KoderaAppTests/AppSessionModelTests test \
  CODE_SIGNING_ALLOWED=NO ENABLE_TESTABILITY=YES \
  KODERA_CORE_ORIGIN= KODERA_ISSUER_ORIGINS= KODERA_IOS_CLIENT_ID= \
  KODERA_DEV_ISSUER= KODERA_CONSOLE_ORIGIN= KODERA_OFFLINE_ACCESS=NO
xcrun xcresulttool get test-results summary --path "$A2_RESULTS/run.xcresult" > "$A2_RESULTS/summary.json"
xcrun xcresulttool get test-results tests --path "$A2_RESULTS/run.xcresult" > "$A2_RESULTS/tests.json"
```

Never copy packages, checkouts, artifacts, private configuration or old workspace metadata. Record source/destination lock hashes and byte equality before and after the run; a lock schema/graph mismatch stops the attempt without rewriting it or resolving packages. Shut down only the selected device if this invocation booted it, and release every fixture gate/whole worker before cleanup. Preserve all logs and result bundles.

Run the same checked-in result validator that mobile CI uses, including its refusal tests:

```sh
python3 -m unittest discover -s scripts/ci -p test_app_session_results.py
python3 scripts/ci/validate-app-session-results.py "$A2_RESULTS/summary.json" "$A2_RESULTS/tests.json"
```

The validator rejects zero, missing, duplicate, unknown or skipped methods and mismatched summary totals, and its unit suite proves refusal of malformed, empty and omitted-method evidence. A successful build with zero tests is not acceptance. For the first smoke, filter only `.../testActualCompositionSmoke` and set validator `A2_EXPECTED_METHODS=testActualCompositionSmoke`. A separately scoped sensitivity run removes only the actual App `FirstLaunch.requireWipe(defaults: defaults)` call: filter `.../testCurrentLateFailedWipeRearmsNextLaunch` and validate with that method plus `A2_EXPECT_FAILURE=1`. Require its named marker failure after the genuine failed wipe; compiler/discovery/timeouts are not sensitivity. Restore exact source bytes before the full class green. Attempts and time/disk limits must be allocated in advance; a setup or behavior surprise stops without an automatic extra run.

Cancelled old member/workspace cases prove actual URLProtocol stop and whole-worker cleanup with independent G2 success. They do not prove late decoded old data. The old sign-out case uses a test-only public bounded revocation wait of zero and a held synthetic revoke to deliver its captured failed-wipe completion after G2 loads; production defaults stay unchanged. The current-owner failed-wipe case uses a NEW service/coordinator on simulated next launch over the same retained store/defaults. These source checks do not qualify real Keychain/reinstall interruption, provider revocation safety, browser/device UX, signing, distribution or the later accepted-owner bridge. The identity reader remains unwired.

Source checks, host tests, unsigned builds, simulators and physical-device tests are separate evidence classes.
