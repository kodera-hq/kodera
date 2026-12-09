# Mobile Phase 0 specifications

Status: Planned. These specifications describe Phase 0 work on the iOS app (`apps/ios`) and the Android app (`apps/android`). Wave V0 is merged on `main` (#369, #367); waves V1 to V5 are not implemented yet. The repository's issues and GitHub Project hold the roadmap.

Phase 0 has one goal: a new member can use the apps, and the apps stop showing technical words. Each specification covers one bundle. A twin pair of pull requests implements it, one for iOS and one for Android, and both follow the same text. [p0-jargonci](p0-jargonci.md) is the exception: one pull request covers both platforms.

## Rules

1. **A specification is frozen once it is merged.** To change it, open a new pull request against this directory. Do not change it inside an implementation pull request. An implementation that has to differ from its specification stops and asks for a specification change first.
2. **Parity.** The required behaviour is the same on iOS and Android. A specification says so where a platform convention differs (system back, sheets, permission prompts).
3. **Files.** A lane changes only the files its specification lists under *Files allowed*, existing test files included, plus new test files. **Two lanes of the same wave never change the same file.** The only exceptions are:
   - the app's `CHANGELOG.md`;
   - catalogue keys under the lane's own prefix (rule 4);
   - **removing** jargon allowlist entries that the lane's own change made stale ([p0-jargonci §2.2](p0-jargonci.md#22-allowlist)).
   The ownership table below is the reference. A lane that needs a file outside its list stops and asks for a specification change.

   **Merge order.** Every V1 lane starts from `main` after the Android verified App Link fix for the Matrix sign-in return has merged, because that fix edits `apps/android/…/auth/AppAuthBackend.kt`, which p0-entry also changes. Inside V2, p0-theme's Android pull request merges after p0-jargonci, because it adds the `window_background` colour that p0-jargonci R4 admits in the Android checker. Otherwise, lanes of one wave merge in any order.
4. **Strings.** In waves V1 to V3, a lane adds keys in French and in English, and only under its own prefix (table below). No lane changes or deletes an existing key before wave V4. A lane may *use* an existing key without changing it. From wave V4 on, the copy lanes own every key.
5. **Keys.** The Android key is the iOS key with every `.` replaced by `_`. For example, `conversation.failed.retry` on iOS is `conversation_failed_retry` on Android. Apostrophes in values are typographic (`’`), so Android needs no escape.
6. **Line references** point to `main` at `3ee3c65f`, which includes wave V0. Lines move as later waves merge. When a line and a symbol disagree, the symbol is right.
7. **Visual proof.** Every UI pull request attaches captures to the pull request, not to the repository. Each set covers dark mode, light mode (system setting) and large text (iOS *Accessibility Extra Large*, AX3; Android font scale 2.0). Captures carry the same names on both platforms: `<lane>-<platform>-<screen>-<dark|light|large>.png`. From wave V2 on, snapshot tests with the same three variants are also required (see [p0-testinfra](p0-testinfra.md), which lands in V1).
8. **Security review.** Any specification or pull request that touches an authentication return address, a token or a session gets a review from the security angle **and** the dedicated security audit, before it merges (Lead answer 6). The index below marks the bundles concerned. Lead decision 3 adds a third reviewer for p0-shell.

## Waves

Each wave starts when the previous one has merged on both platforms. Inside a wave, the lanes run in parallel.

| Wave | Bundles | Why this order |
|---|---|---|
| V0 | m0-ios (#369), m0-android (#367) | Merged |
| V1 | [p0-shell](p0-shell.md) (0.5 + 0.6), [p0-entry](p0-entry.md) (0.10), [p0-testinfra](p0-testinfra.md) | The test harness lands first, so snapshots exist from V2 on |
| V2 | [p0-conv](p0-conv.md) (0.12), [p0-theme](p0-theme.md) (0.8), [p0-jargonci](p0-jargonci.md) | p0-conv shares session files with p0-entry; p0-theme shares `MainActivity.kt` with p0-entry; p0-jargonci shares both checkers and `DEVELOPMENT.md` with p0-testinfra |
| V3 | [p0-blocking](p0-blocking.md) (0.9 + 0.11) | Shares the shell, session and proximity files with V1 and V2 |
| V4 | [p0-copy](p0-copy.md) (0.7 purge + 0.14) | Rewrites copy in files every earlier wave touched |
| V5 | [p0-en-fallback](p0-en-fallback.md) | The last pull request on each platform, because it rewrites whole catalogue files (Lead decision 6) |
| G0 | Founder review on a real device | Exit criteria below |

Ticket numbers (0.5, 0.6 …) refer to the Phase 0 table of the 2026-12-09 mobile UX audit plan. Finding identifiers (IA-01, AND-14 …) refer to that audit. Neither document is in this repository. Each specification restates the facts it relies on, so it can be read on its own. The one exception, the copy review, is carried into the repository as [`p0-copy-table.csv`](p0-copy-table.csv).

## File ownership per wave

Paths are relative to `apps/ios/` and `apps/android/`; `S/` stands for `app/src/main/kotlin/io/kodera/android/`. Each specification's section 4 gives the full list and the limits on each file. A file appears at most once per wave.

| Wave | Lane | iOS | Android | Repository root |
|---|---|---|---|---|
| V1 | p0-shell | `App/SignedInView.swift`; `App/CommunityWorkspaceCard.swift`; `App/DeveloperDiagnosticsView.swift`; the 6 card files and `App/ChannelInviteSheet.swift`; `KoderaDomain` `CommunityStructure.swift` and its test; `AppTests/Wave5ParitySurfaceTests.swift`; `README.md` | `S/session/SignedInScreen.kt`; `S/session/CommunityWorkspaceCard.kt`; the 7 card and sheet files; `S/session/WorkspaceNavigationState.kt`; `app/src/{debug,release}/…/diagnostics/`; `domain` `CommunityStructure.kt` and its test; `Wave5ParitySessionTests.kt`; `README.md` | |
| V1 | p0-entry | `App/OrganisationEntryView.swift`; `App/OrganisationEntryModel.swift`; `App/AppSessionModel.swift`; `KoderaAuth` sign-in sources and tests; `AppTests/AppSessionModelTests.swift`; `scripts/ci/validate-app-session-results.py` | `S/entry/*`; `S/session/SessionController.kt`; `S/MainActivity.kt`; `client/…/{SignIn,KoderaSignInService,AuthorizationBackend}.kt`; `S/auth/{AppAuthBackend,BrowserStep}.kt`; their existing tests | |
| V1 | p0-testinfra | `project.yml`; `AppTests/Snapshots/**`; `scripts/ci/check-app-resources.py` and `.selftest.sh`; `docs/DEVELOPMENT.md` | `build.gradle.kts`; `app/build.gradle.kts`; `gradle.properties`; `app/src/test/snapshots/**`; `scripts/ci/check-app-resources.py`, `.selftest.sh`, `check-app-resources.merged-fixture.xml`; `docs/DEVELOPMENT.md` | `.github/workflows/ci-mobile.yml` |
| V2 | p0-conv | `App/ChannelConversationView.swift`; `App/AppSessionModel.swift`; `App/FailedSendStore.swift`; `KoderaClient` `MatrixTimelineReducer.swift`; `AppTests/{AppSessionModelTests,ConversationSceneLifecycleTests,Wave5ParitySurfaceTests}.swift`; `scripts/ci/validate-app-session-results.py` | `S/session/ChannelConversationScreen.kt`; `S/session/SessionController.kt`; `S/session/FailedSendStore.kt`; `client` `MatrixTimelineReducer.kt`; `SessionControllerTests.kt`, `NativeCallConversationTests.kt`, `Wave5ParitySessionTests.kt` | |
| V2 | p0-theme | `App/KoderaApp.swift` | `S/MainActivity.kt`; `res/values{,-night}/styles.xml`; `res/values/colors.xml`; `S/ui/theme/KoderaTheme.kt` | |
| V2 | p0-jargonci | `scripts/ci/check-app-resources.py` and `.selftest.sh`; `scripts/ci/jargon-terms.json`; `scripts/ci/jargon-allowlist.json`; `docs/DEVELOPMENT.md` | the same five files | |
| V3 | p0-blocking | `App/SignedInView.swift`; `App/BlockingStateView.swift`; `App/AppSessionModel.swift`; `KoderaClient` `OrganisationChannelsLoader.swift`; `App/Proximity/ProximityVoluntaryCheckInView.swift`; `App/ProximityCheckInCard.swift`; their tests; `validate-app-session-results.py` | `S/session/{SignedInScreen,SessionController,WorkspaceNavigationState}.kt`; `S/session/BlockingStateScreen.kt`; `S/session/ProximityCheckInCard.kt`; `S/proximity/ProximityVoluntaryCheckInScreen.kt`; `S/MainActivity.kt`; their tests | |
| V4 | p0-copy | both catalogues; `App/Info.plist`; the views listed in p0-copy §4; both checker files; `jargon-allowlist.json`; tests asserting copy | both catalogues; the screens listed in p0-copy §4; both checker files; `jargon-allowlist.json`; tests asserting copy | |
| V5 | p0-en-fallback | `App/Info.plist`; both catalogues; checker files; `project.yml` | catalogues; `res/xml/locales_config.xml`; `AndroidManifest.xml`; `app/build.gradle.kts`; checker files and merged fixture; one new test | |

## Key prefixes in waves V1 to V3

| Lane | iOS prefix | Android prefix | Notes |
|---|---|---|---|
| p0-shell | `diagnostics.*` | `diagnostics_*` | Referenced from DEBUG code only |
| p0-theme | `appearance.*` | `appearance_*` | Reserved. Phase 0 adds none, because the theme picker is Phase 2 |
| p0-entry | `signin.cancel*`, new `entry.*` | `signin_cancel*`, new `entry_*` | `signin.cancelled` and Android `signin_cancel` already exist and stay unchanged |
| p0-conv | `conversation.failed.*` | `conversation_failed_*` | |
| p0-blocking | `shell.blocked.*` | `shell_blocked_*` | |
| p0-jargonci, p0-testinfra | none | none | |
| p0-copy, p0-en-fallback | every key | every key | Waves V4 and V5 only |

## Exit gate G0

On a real device, with real Kodera Community content:

- an account created from scratch on a phone writes in #general within 3 minutes, without help;
- the jargon check is green and blocking, and its allowlist is empty;
- Sign out is visible on the *You* tab without scrolling;
- the app is dark on a phone whose system setting is light;
- on Android, system back from a conversation returns to the channel list (UI test owned by [p0-blocking](p0-blocking.md), criterion 9).

## Index

| Specification | Tickets | Wave | Security review (rule 8) |
|---|---|---|---|
| [p0-shell](p0-shell.md) | 0.5, 0.6 | V1 | Yes: security angle, plus a third reviewer (Lead decision 3) |
| [p0-entry](p0-entry.md) | 0.10 | V1 | Yes: security angle and the dedicated security audit (sign-in return, tokens, session) |
| [p0-testinfra](p0-testinfra.md) | test dependencies | V1 | Dependency review |
| [p0-conv](p0-conv.md) | 0.12 | V2 | Yes: security angle and the dedicated security audit (store bound to the session) |
| [p0-theme](p0-theme.md) | 0.8 | V2 | No |
| [p0-jargonci](p0-jargonci.md) | 0.7 (check) | V2 | No |
| [p0-blocking](p0-blocking.md) | 0.9, 0.11 | V3 | Yes: security angle and the dedicated security audit (session and member states) |
| [p0-copy](p0-copy.md) | 0.7 (purge), 0.14 | V4 | No |
| [p0-en-fallback](p0-en-fallback.md) | 0.7 (fallback language) | V5 | No |

Tickets 0.1 to 0.4 are covered by V0 and by the identity provider work. Ticket 0.13 (iOS background modes) has no specification here.
