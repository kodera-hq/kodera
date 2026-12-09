# p0-shell: the You tab without test cards, and no hard-coded workspace

Status: Planned. Wave V1. Tickets 0.5 and 0.6. Security-relevant: three reviewers (Lead decision 3).

## 1. Problem

Findings: IA-01 (P0), IA-05, IA-21, SI-06, ONB-01, ONB-13, VIS-16, MSG-30, AND-04.

What a member sees today, on both platforms:

- The third tab (iOS *Profil*, `SignedInView.swift:180-205`; Android `WorkspaceTab.PROFILE`, `SignedInScreen.kt:247-295`) shows a title, the member card, then seven cards: `CommunityWorkspaceCard`, `VoiceCallDockCard`, `PasskeyDeviceBindingCard`, `DocsWorkspaceCard`, `SoundPreferencesCard`, `ChannelPollCard` and `WorkspacePreferencesCard`. Most of their buttons are disabled, and their text reads like an engineering log ("No live voice transport is configured in this build…"). Sign out is at the very bottom, several screens down.
- `CommunityWorkspaceCard` shows a **second channel list**. It is hard-coded in `CommunityWorkspaceBlueprint` (iOS `packages/KoderaDomain/Sources/KoderaDomain/CommunityStructure.swift:88-130`; Android `domain/src/main/kotlin/io/kodera/android/domain/CommunityStructure.kt`). It lists 15 channels, including the internal channels `dev`, `strategy`, `ops-oncall` and `kodera-git-tracker` and the partner channels `partner-onboarding` and `partner-feedback`. **Every organisation sees it**, customers included. Its channels do not open, and each one has an Invite button.
- The real channel list also uses that blueprint:
  - iOS `SignedInView.swift:371-392` matches each category by id or name and adds an audience subtitle and a "Federated partner" badge.
  - Android `SignedInScreen.kt:623` and `:682` (`:636` and `:695` *(m0)*) **decide whether a channel shows Invite by comparing the channel name** with the blueprint's `PRIVATE_INTERNAL` list. `:638-677` add "private internal", "federated" and partner badges the same way.
- Invite links are built by `CommunityCategoryPresentation.makeInviteScope` (iOS `CommunityWorkspaceCard.swift:35-50`; Android `CommunityWorkspaceCard.kt`). Both platforms default the server name to `community.kodera.io` for every organisation, so a customer's invite link points at the Community server.

## 2. Required behaviour (iOS and Android)

### 2.1 You tab, Release builds

R1. From top to bottom, the tab shows: the title (existing key `session.title`, whose text p0-copy rewrites later), the member card in all its current states (loading, loaded, Kodera unavailable, no organisation yet, each with its current actions), and the Sign out button with its hint. Release builds show nothing else.

R2. Sign out is entirely visible without scrolling, at default text size, in a 393 × 852 pt (iOS) or dp (Android) viewport, in dark and light mode.

R3. Sign out behaviour, its hint and the `PINNED_COPY` pin stay unchanged.

### 2.2 Developer diagnostics, DEBUG builds only

R4. In DEBUG builds, one more row sits below Sign out: "Developer diagnostics" (`diagnostics.open`). It opens a full screen titled "Developer diagnostics", with a back control, that shows six cards in this order: `VoiceCallDockCard`, `PasskeyDeviceBindingCard`, `DocsWorkspaceCard`, `SoundPreferencesCard`, `ChannelPollCard`, `WorkspacePreferencesCard`. Cards, scopes and sessions are unchanged: what a card received in the Profile tab, it receives here.

R5. The diagnostics screen also has an "Invite sheet (first channel)" row. It opens the existing `ChannelInviteSheet` for the first active text channel of the loaded workspace. The sheet's server name comes from the session's Matrix domain, derived from the configured Core origin (`MatrixRoomClient.deriveMatrixDomain` on both platforms). It never comes from a constant. When that domain cannot be derived, or no workspace is loaded, the row is disabled.

R6. System back (Android) and the back control (iOS) leave diagnostics and return to the You tab. On Android this goes through the m0 navigation state (`WorkspaceNavigationState.kt` *(m0)*). Back from the You tab still returns to Channels.

R7. **Release binaries contain no code that reaches these cards.**
- iOS: wrap the whole content of each card file, and of `ChannelInviteSheet.swift`, in `#if DEBUG` … `#endif`. Nothing else in those files changes. `DeveloperDiagnosticsView.swift` is new and also wrapped entirely. The scope builders in `SignedInView.swift` (`voiceScope`, `docsScope`, `soundScope`, `pollScope`, `preferencesScope`) move under `#if DEBUG`.
- Android:
  - The card composables move, unchanged apart from package and imports, to `app/src/debug/kotlin/io/kodera/android/diagnostics/`.
  - A same-named `DeveloperDiagnostics` object is declared in both `app/src/debug/…/diagnostics/` and `app/src/release/…/diagnostics/`, like `DevelopmentBuild.kt` does today. The release object renders nothing.
  - Types that main code needs stay in `app/src/main`. `PasskeySessionCoordinator` moves to its own file. The invite types (`ChannelInviteError` to `ChannelInviteCoordinator`, `ChannelInviteSheet.kt:47-298`) move to `session/ChannelInviteCoordinator.kt`. Only the `ChannelInviteSheet` composable moves to `src/debug`.
  - Main code never branches on `BuildConfig.DEBUG` for this.

### 2.3 Hard-coded workspace removed (Lead decision 3)

R8. `CommunityWorkspaceCard` is **deleted**, not moved to diagnostics: `App/CommunityWorkspaceCard.swift` and `session/CommunityWorkspaceCard.kt`.

R9. `CommunityWorkspaceBlueprint` and every type that exists only for it are deleted from both domain packages, with their tests. After this lane, no app or package source and no Gradle or XcodeGen file contains the internal channel or category names: `dev`, `strategy`, `ops-oncall`, `kodera-git-tracker`, `partner-onboarding`, `partner-feedback`, `Core Kodera`, `Design Partners`. Lead decision 8 keeps the `community.*` catalogue entries until p0-copy. They hold descriptions, not channel names.

R10. In the real channel list, a category header shows the server's `name` and nothing else: no audience subtitle and no "federated", "private internal" or partner badge. No visual choice may depend on a channel or category name.

R11. **No Invite button on any channel row, in any build.** See section 8.

## 3. Out of scope

- The You tab as a grouped settings list, with Appearance, Help and Version (Phase 2), and the theme picker (Phase 2, D3).
- Any change to the text of an existing key, including `session.title` and the tab label (p0-copy, wave V3).
- Blocking states and the Proximity tab (p0-blocking, wave V2). Channel row density (Phase 2).
- A new invite flow that shares the web link (Phase 2, after the backend ticket in section 8).
- The `ChannelInviteCoordinator` package and client code, other than the Android file split in R7.

## 4. Files allowed

| iOS (`apps/ios/`) | Android (`apps/android/`) |
|---|---|
| `App/SignedInView.swift` | `app/src/main/kotlin/io/kodera/android/session/SignedInScreen.kt` |
| `App/CommunityWorkspaceCard.swift` (delete) | `…/session/CommunityWorkspaceCard.kt` (delete) |
| `App/DeveloperDiagnosticsView.swift` (new) | `app/src/{debug,release}/kotlin/io/kodera/android/diagnostics/DeveloperDiagnostics.kt` (new) |
| `App/{VoiceCallDockCard,PasskeyDeviceBindingCard,DocsWorkspaceCard,SoundPreferencesCard,ChannelPollCard,WorkspacePreferencesCard,ChannelInviteSheet}.swift` (DEBUG wrap only) | the same seven files under `…/session/`, moved to `app/src/debug/kotlin/io/kodera/android/diagnostics/`; new `…/session/PasskeySessionCoordinator.kt` and `…/session/ChannelInviteCoordinator.kt` |
| `packages/KoderaDomain/Sources/KoderaDomain/CommunityStructure.swift` (delete) | `domain/src/main/kotlin/io/kodera/android/domain/CommunityStructure.kt` (delete) |
| `packages/KoderaDomain/Tests/KoderaDomainTests/CommunityStructureTests.swift` (delete) | `domain/src/test/kotlin/io/kodera/android/domain/CommunityStructureTests.kt` (delete) |
| `AppTests/Wave5ParitySurfaceTests.swift` (drop the community cases at `:143-180`) | `app/src/test/kotlin/io/kodera/android/session/Wave5ParitySessionTests.kt`; moved cases go to `app/src/testDebug/` |
| `App/Resources/Localizable.xcstrings` (add `diagnostics.*` only) | `app/src/main/res/values/strings.xml`, `values-en/strings.xml` (add `diagnostics_*` only) |
| | `…/session/SessionController.kt`, only if an import moves |

Shared with other lanes: `SignedInView.swift` and `SignedInScreen.kt` (p0-blocking in V2, p0-copy in V3), and the catalogues (every lane).

## 5. Strings

These are used from DEBUG code only. They still follow the product voice.

| Key (iOS) | French | English |
|---|---|---|
| `diagnostics.open` | Diagnostics développeur | Developer diagnostics |
| `diagnostics.title` | Diagnostics développeur | Developer diagnostics |
| `diagnostics.notice` | Visible uniquement dans les versions de développement. | Only shown in development builds. |
| `diagnostics.invite_sheet` | Feuille d’invitation (premier salon) | Invite sheet (first channel) |
| `diagnostics.back` | Retour | Back |

## 6. Acceptance criteria

1. The Release configuration builds on both platforms (CI "Unsigned release-configuration simulator build"; `:app:assembleRelease`).
2. A Release host or unit test shows that the You tab's sections are exactly {title, member, sign out}. iOS uses a pure function such as `ProfileLayout.sections(isDebug:)`. Android uses `DeveloperDiagnostics.available == false` in `src/testRelease`.
3. A Debug test shows the diagnostics row and the six cards plus the invite row, in the order of R4.
4. `grep` over `apps/ios/App`, `apps/ios/packages/*/Sources`, `apps/android/app/src/main` and `apps/android/domain/src/main` finds none of the names in R9.
5. No source under `app/src/main` (Android) or outside a `#if DEBUG` region (iOS) refers to any of the seven card or sheet symbols.
6. No channel row in any build has an Invite control. The category header shows the server name only.
7. Visual proof, simulator and emulator captures (README rule 7):
   - `p0-shell-<platform>-you-{dark,light,large}.png` in a Release-configuration build; Sign out is visible in the dark and light captures;
   - `p0-shell-<platform>-channels-{dark,light}.png`, with no badge and no Invite;
   - `p0-shell-<platform>-diagnostics-dark.png` in a Debug build.
8. The existing tests pass after the changes listed in section 7.

## 7. Tests to add

- iOS (`KoderaAppTests`):
  - `ProfileLayoutTests`: Release and Debug sections.
  - A test that the category presentation of a snapshot whose names include `strategy` or `Core Kodera` adds nothing: no subtitle and no badge.
  - The Wave5 community cases are removed together with the blueprint.
- Android:
  - `src/testRelease/…/DeveloperDiagnosticsReleaseTests.kt` (diagnostics absent).
  - `src/testDebug/…/DeveloperDiagnosticsDebugTests.kt` (order of the entries).
  - A JVM test of the channel-row model: no Invite and no badge, whatever the names.
  - The Wave5 cases that use moved symbols move to `src/testDebug`.

## 8. Security notes (Lead decision 3)

**Visibility and the right to invite come from server data, never from comparing names.** This lane removes every decision taken from a channel or category name.

What Core exposes today, checked in `packages/api-contract/core-api.openapi.yaml`:

- `getWorkspace` (`GET /organisations/{organisation_id}/workspace`) is **filtered server-side**: "A channel is returned only when the caller's current membership may view it … A channel the caller may not view is absent, never redacted." So whether a member may see a channel is already answered by the channel being in the payload. The app must show exactly what it receives and add nothing.
- `WorkspaceChannel` has exactly `id`, `kind`, `name`, `template_key`, `topic`, `lifecycle`, `room_state` and `is_confidential`. **No field says whether a channel is private or public, and none says whether the caller may invite.** The workspace role permission enum (`channel.view`, `message.post` …) has no invite permission either. The per-channel access document (`getChannelAccess`) is for `org_owner` and `org_admin` only. `createWorkspaceInviteLink` is for owners and admins, and the apps do not call it.
- `is_confidential` describes message handling. It is not an audience or invite signal, and must not be used to show or hide Invite.

The field does not exist, so the safe fallback applies: **no Invite in any build's channel list**, and the diagnostics invite row stays DEBUG-only. The Lead opens a backend ticket for one of two things: a member-readable invite right per channel (for example `can_invite` on `WorkspaceChannel`, or the caller's effective permissions), or a server-issued share link that needs no client-side guess of the server name. Invite returns in Phase 2 only through that field.

Other notes:

- The Community structure, the internal names and `community.kodera.io` as a default server name leave the binary with the code (R9). The `community.*` descriptions stay in the catalogue until p0-copy deletes them (decision 8). They contain no channel name.
- DEBUG builds are not meant for distribution: TestFlight archives and the Play internal bundle (`:app:bundleRelease`) use the Release configuration. The lane confirms this in the release scripts before merging. Even so, the diagnostics invite row derives its server name from the session (R5), never from a constant.
- Three reviewers, one of them focused on security, review the twin pull requests.
